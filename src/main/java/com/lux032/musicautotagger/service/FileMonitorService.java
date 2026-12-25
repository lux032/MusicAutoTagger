package com.lux032.musicautotagger.service;

import lombok.extern.slf4j.Slf4j;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ProcessResult;
import com.lux032.musicautotagger.util.AudioFileOrdering;
import com.lux032.musicautotagger.util.I18nUtil;
import com.lux032.musicautotagger.util.FileSystemUtils;

import java.io.File;
import java.io.IOException;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Predicate;

/**
 * 文件监控服务
 * 监控指定目录的音乐文件变化
 */
@Slf4j
public class FileMonitorService {
    
    private final MusicConfig config;
    private final FileSystemUtils fileSystemUtils;
    private final WatchService watchService;
    private final ExecutorService watcherExecutorService;  // 用于长期运行的监控线程
    private final ScheduledExecutorService fileCheckExecutorService;  // 有界定时池：用于非阻塞文件/目录稳定性轮询与增量补扫
    private final BlockingQueue<File> fileQueue;
    private final BlockingQueue<FailedFile> failedFileQueue;  // 失败文件重试队列
    private final Map<String, Long> processedFiles;
    private final Set<String> activeQueuedPaths = ConcurrentHashMap.newKeySet(); // 队列与稳定检测中的去重集合
    private final Map<String, PendingFolderState> pendingStableFolders = new ConcurrentHashMap<>(); // 专辑目录静默稳定追踪表
    private final Set<String> supportedExtensions;
    private final ProcessedFileLogger processedLogger;
    private final Map<WatchKey, Path> watchKeys;
    private final MonitorTaskHealth health = new MonitorTaskHealth();
    private final Map<String, Future<?>> taskFutures = new ConcurrentHashMap<>();
    private final Object admissionLock = new Object();
    private final Object processingLock = new Object();
    private final Map<File, RuntimeException> unrecordedFailures = new ConcurrentHashMap<>();
    private final Set<String> manualRequeuedPaths = ConcurrentHashMap.newKeySet();
    private volatile TelegramNotificationService telegramNotificationService;
    private volatile Predicate<File> autoProcessingSkipPredicate;

    public void setTelegramNotificationService(TelegramNotificationService telegramNotificationService) {
        this.telegramNotificationService = telegramNotificationService;
    }

    /** 仅冲刷在主队列、重试队列与稳定性检查集合中均无在途曲目的专辑聚合摘要，避免重试中的专辑被提前拆包。 */
    private void flushInactivePendingAlbums() {
        TelegramNotificationService notifier = this.telegramNotificationService;
        if (notifier == null || !notifier.isSuccessCategoryEnabled()) {
            return;
        }
        Set<String> activeFolders = new HashSet<>();
        for (File queued : fileQueue) {
            addActiveFolderCandidates(activeFolders, queued, fileSystemUtils);
        }
        for (FailedFile failed : failedFileQueue) {
            if (failed != null) {
                addActiveFolderCandidates(activeFolders, failed.getFile(), fileSystemUtils);
            }
        }
        for (String pathStr : activeQueuedPaths) {
            if (pathStr != null && !pathStr.isBlank()) {
                addActiveFolderCandidates(activeFolders, new File(pathStr), fileSystemUtils);
            }
        }
        activeFolders.addAll(pendingStableFolders.keySet());
        notifier.flushPendingAlbumsExcept(activeFolders);
    }

    private static void addActiveFolderCandidates(Set<String> activeFolders, File file, FileSystemUtils fsUtils) {
        if (file == null) {
            return;
        }
        File parent = file.getParentFile();
        if (parent != null) {
            activeFolders.add(parent.getAbsolutePath());
        }
        try {
            File albumRoot = fsUtils.getAlbumRootDirectory(file);
            if (albumRoot != null) {
                activeFolders.add(albumRoot.getAbsolutePath());
            }
        } catch (Exception ignored) {
            // fallback to parent already added
        }
    }
    private volatile boolean closed;
    private volatile boolean running;
    private volatile boolean paused;  // 暂停状态标志
    private volatile long lastDebounceCleanupAt = System.currentTimeMillis();
    // 每个文件处理间隔。MusicBrainz 客户端自带请求级限流，AcoustID / 歌词每首仅一次请求，
    // 这里只需留一点余量，不必再用 5 秒
    private static final long PROCESS_INTERVAL = 2000;
    private static final int MAX_STABILITY_CHECKS = 60;
    private static final long FOLDER_STABILITY_POLL_MS = 500L;
    private static final long TEMP_DEFERRED_POLL_MS = 5000L;
    private volatile long folderStabilityPollMsOverride = -1L;
    private volatile long folderStabilityMaxWaitMsOverride = -1L;
    private final int maxFileRetries; // 单个文件最大重试次数（从配置读取）

    void setFolderStabilityTimingsForTesting(long pollMs, long maxWaitMs) {
        this.folderStabilityPollMsOverride = pollMs;
        this.folderStabilityMaxWaitMsOverride = maxWaitMs;
    }

    private long resolveFolderPollIntervalMs() {
        return folderStabilityPollMsOverride > 0L ? folderStabilityPollMsOverride : FOLDER_STABILITY_POLL_MS;
    }

    private long resolveFolderMaxWaitNanos(int stabilitySec) {
        if (folderStabilityMaxWaitMsOverride > 0L) {
            return TimeUnit.MILLISECONDS.toNanos(folderStabilityMaxWaitMsOverride);
        }
        long maxWaitSec = Math.min(300L, Math.max(60L, (long) stabilitySec * 6L));
        return TimeUnit.SECONDS.toNanos(maxWaitSec);
    }
    
    public FileMonitorService(MusicConfig config, ProcessedFileLogger processedLogger) throws IOException {
        this.config = config;
        this.fileSystemUtils = new FileSystemUtils(config);
        this.maxFileRetries = config.getMaxRetries(); // 从配置读取最大重试次数
        this.watchService = FileSystems.getDefault().newWatchService();
        // 分离长期运行的守护线程和短期任务线程
        this.watcherExecutorService = Executors.newFixedThreadPool(3);  // 监控循环 + 队列消费者 + 重试队列处理
        this.fileCheckExecutorService = Executors.newScheduledThreadPool(2, r -> {
            Thread t = new Thread(r, "monitor-file-check");
            t.setDaemon(true);
            return t;
        });
        this.fileQueue = new LinkedBlockingQueue<>();
        this.failedFileQueue = new LinkedBlockingQueue<>();
        this.processedFiles = new ConcurrentHashMap<>();
        this.supportedExtensions = new HashSet<>();
        if (config.getSupportedFormats() != null) {
            for (String fmt : config.getSupportedFormats()) {
                if (fmt != null && !fmt.isBlank()) {
                    this.supportedExtensions.add(fmt.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        this.processedLogger = processedLogger;
        this.watchKeys = new ConcurrentHashMap<>();
        this.running = false;
        this.paused = false;
    }
    
    /**
     * 启动文件监控
     */
    public synchronized void start() {
        if (closed) throw new IllegalStateException("Stopped monitor cannot be restarted");
        if (running || !taskFutures.isEmpty()) {
            log.warn(I18nUtil.getMessage("monitor.already.running"));
            return;
        }
        
        try {
            // 注册监控目录
            Path monitorPath = Paths.get(config.getMonitorDirectory());
            if (!Files.isDirectory(monitorPath)) {
                log.error(I18nUtil.getMessage("monitor.directory.not.exist"), monitorPath);
                return;
            }
            
            // 递归注册所有子目录
            registerDirectoryRecursively(monitorPath);
            
            log.info(I18nUtil.getMessage("monitor.start.monitoring"), monitorPath);
            
            running = true;
            log.info("JVM maxMemory={} bytes", Runtime.getRuntime().maxMemory());
            // 首次扫描现有文件
            scanExistingFiles(monitorPath);
            
            // 启动监控线程
            submitTask("watcher", this::watchLoop);
            
            // 启动文件处理队列线程
            submitTask("consumer", this::processFileQueue);
            
            // 启动失败文件重试线程
            submitTask("retry", this::processFailedFileQueue);
            
        } catch (IOException | RuntimeException e) {
            running = false;
            health.update("watcher", "FAULTED", null, "startup", e);
            log.error("启动文件监控失败", e);
        }
    }
    
    /**
     * 停止文件监控
     */
    public synchronized void stop() {
        synchronized (admissionLock) {
            if (closed) return;
            closed = true;
            running = false;
        }
        pendingStableFolders.clear();
        watcherExecutorService.shutdownNow();
        
        try {
            watchService.close();
            
            // 关闭文件检查线程池
            fileCheckExecutorService.shutdown();
            if (!fileCheckExecutorService.awaitTermination(5, TimeUnit.SECONDS)) {
                fileCheckExecutorService.shutdownNow();
            }
            
            // 关闭监控线程池
            watcherExecutorService.shutdown();
            if (!watcherExecutorService.awaitTermination(5, TimeUnit.SECONDS)) {
                watcherExecutorService.shutdownNow();
            }
            log.info(I18nUtil.getMessage("monitor.service.stopped"));
        } catch (IOException e) {
            log.error("停止文件监控失败", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("停止文件监控被中断", e);
        }
    }

    /**
     * 暂停文件监控
     */
    public void pause() {
        if (!running) {
            log.warn("监控服务未运行，无法暂停");
            return;
        }
        if (paused) {
            log.warn("监控服务已处于暂停状态");
            return;
        }
        paused = true;
        log.info("监控服务已暂停");
        LogCollector.addLog("INFO", "监控服务已暂停");
    }

    /**
     * 恢复文件监控
     */
    public void resume() {
        if (!running) {
            log.warn("监控服务未运行，无法恢复");
            return;
        }
        if (!paused) {
            log.warn("监控服务未处于暂停状态");
            return;
        }
        paused = false;
        log.info("监控服务已恢复");
        LogCollector.addLog("INFO", "监控服务已恢复");

        // 恢复时重新扫描目录，确保暂停期间新增的文件被处理
        log.info("重新扫描监控目录...");
        LogCollector.addLog("INFO", "重新扫描监控目录以检测暂停期间新增的文件");
        Path monitorPath = Paths.get(config.getMonitorDirectory());
        if (Files.exists(monitorPath)) {
            scanExistingFiles(monitorPath);
        }
    }

    /**
     * 检查监控服务是否暂停
     */
    public boolean isPaused() {
        return paused;
    }

    /**
     * 检查监控服务是否正在运行
     */
    public boolean isRunning() {
        return running;
    }

    /**
     * 监控循环
     */
    private void watchLoop() {
        while (running) {
            try {
                WatchKey key = watchService.poll(1, TimeUnit.SECONDS);
                long now = System.currentTimeMillis();
                if (now - lastDebounceCleanupAt > TimeUnit.MINUTES.toMillis(10)) {
                    lastDebounceCleanupAt = now;
                    cleanupOldRecords();
                }
                if (key == null) {
                    continue;
                }
                
                boolean overflowed = false;
                for (WatchEvent<?> event : key.pollEvents()) {
                    WatchEvent.Kind<?> kind = event.kind();
                    
                    if (kind == StandardWatchEventKinds.OVERFLOW) {
                        overflowed = true;
                        continue;
                    }
                    
                    @SuppressWarnings("unchecked")
                    WatchEvent<Path> ev = (WatchEvent<Path>) event;
                    Path filename = ev.context();
                    Path dir = watchKeys.get(key);
                    if (dir == null) continue;
                    Path fullPath = dir.resolve(filename);
                    
                    // 如果是新建/移入的目录,递归注册监控并交由目录稳定追踪（或关闭防抖时补扫）
                    if (kind == StandardWatchEventKinds.ENTRY_CREATE && Files.isDirectory(fullPath)) {
                        try {
                            registerDirectoryRecursively(fullPath);
                            log.info(I18nUtil.getMessage("monitor.new.subdirectory"), fullPath);
                            if (!paused) {
                                if (config.getFolderStabilitySeconds() > 0) {
                                    scheduleFolderStabilityForDirectoryTree(fullPath);
                                } else {
                                    scheduleDirectoryRescan(fullPath);
                                }
                            }
                        } catch (IOException e) {
                            log.error(I18nUtil.getMessage("monitor.register.failed"), fullPath, e);
                        }
                    }
                    
                    if (isMusicFile(fullPath)) {
                        // 暂停时不处理新文件事件，避免文件数量统计错误
                        if (paused) {
                            log.debug("监控已暂停，跳过文件事件: {}", fullPath.getFileName());
                            continue;
                        }
                        handleFileEvent(fullPath, kind);
                    } else if (!paused && config.getFolderStabilitySeconds() > 0
                        && (kind == StandardWatchEventKinds.ENTRY_DELETE || !Files.isDirectory(fullPath))) {
                        // 非音频辅助文件（如 .part / .cue / 封面）写入或删除/重命名时刷新/唤醒同目录静默追踪
                        handleAuxiliaryOrDeleteEvent(fullPath, kind);
                    }
                }
                
                if (overflowed && !paused) {
                    Path affectedDir = watchKeys.get(key);
                    Path scanTarget = affectedDir != null ? affectedDir : Paths.get(config.getMonitorDirectory());
                    log.warn("检测到文件系统 WatchService OVERFLOW 事件，触发增量补扫: {}", scanTarget);
                    scheduleDirectoryRescan(scanTarget);
                }

                if (!key.reset()) {
                    watchKeys.remove(key);
                }
                
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private void scheduleDirectoryRescan(Path dir) {
        if (!running || dir == null) return;
        try {
            fileCheckExecutorService.schedule(() -> {
                if (running && !paused && Files.isDirectory(dir)) {
                    scanExistingFiles(dir);
                }
            }, 1, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            if (running) log.debug("无法调度目录补扫: {}", dir);
        }
    }
    
    /**
     * 处理文件事件
     */
    private void handleFileEvent(Path filePath, WatchEvent.Kind<?> kind) {
        String filePathStr = filePath.toAbsolutePath().normalize().toString();
        if (activeQueuedPaths.contains(filePathStr)) {
            return;
        }

        // 专辑子目录内的新增/修改事件走目录级静默稳定窗口（监控根散曲仍保持单文件稳定检测，不拖慢单曲入库）
        File fileObj = filePath.toFile();
        if (config.getFolderStabilitySeconds() > 0 && !fileSystemUtils.isLooseFileInMonitorRoot(fileObj)) {
            if ((processedLogger != null && processedLogger.isFileProcessed(fileObj)) || shouldSkipForReview(fileObj)) {
                return;
            }
            File albumRoot = fileSystemUtils.getAlbumRootDirectory(fileObj);
            if (albumRoot != null && albumRoot.isDirectory()) {
                if (kind == StandardWatchEventKinds.ENTRY_CREATE) {
                    log.info(I18nUtil.getMessage("monitor.new.file"), filePath.getFileName());
                }
                scheduleFolderStabilityCheck(albumRoot);
                return;
            }
        }

        long currentTime = System.currentTimeMillis();
        if (kind == StandardWatchEventKinds.ENTRY_CREATE) {
            Long lastProcessTime = processedFiles.get(filePathStr);
            if (lastProcessTime != null && (currentTime - lastProcessTime) < 5000) {
                return;
            }
            processedFiles.put(filePathStr, currentTime);
            log.info(I18nUtil.getMessage("monitor.new.file"), filePath.getFileName());
            addToQueue(filePath, true);
        } else if (kind == StandardWatchEventKinds.ENTRY_MODIFY) {
            // 若文件此前因 0 字节被跳过、后续写入完成触发 ENTRY_MODIFY，重新纳入稳定检测，避免永久丢失
            try {
                if (Files.isRegularFile(filePath) && Files.size(filePath) > 0) {
                    File file = filePath.toFile();
                    if ((processedLogger == null || !processedLogger.isFileProcessed(file))
                        && !shouldSkipForReview(file)) {
                        Long lastProcessTime = processedFiles.get(filePathStr);
                        if (lastProcessTime == null || (currentTime - lastProcessTime) >= 5000) {
                            processedFiles.put(filePathStr, currentTime);
                            scheduleFileStabilityCheck(filePath, filePathStr, Files.size(filePath), 0);
                        }
                    }
                }
            } catch (IOException ignored) {
            }
        }
    }

    /**
     * 新建或移入目录树（例如 mv Artist/ 或单个专辑目录）时，为其中每个独立专辑根目录注册静默稳定检测。
     * 使用容错 walkFileTree，单个子目录消失或不可读时不中断其余合法专辑根的登记。
     */
    private void scheduleFolderStabilityForDirectoryTree(Path dirPath) {
        if (!running || closed || dirPath == null || !Files.isDirectory(dirPath)) {
            return;
        }
        Set<File> roots = new LinkedHashSet<>();
        File dirFile = dirPath.toFile();
        File resolvedSelf = FileSystemUtils.resolveAlbumRootForFolder(dirFile, config.getMonitorDirectory());
        if (resolvedSelf != null && resolvedSelf.isDirectory()) {
            roots.add(resolvedSelf);
        }
        try {
            Files.walkFileTree(dirPath, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path sub, java.nio.file.attribute.BasicFileAttributes attrs) {
                    File subFile = sub.toFile();
                    if (!FileSystemUtils.isDiscFolderName(subFile.getName())) {
                        File root = FileSystemUtils.resolveAlbumRootForFolder(subFile, config.getMonitorDirectory());
                        if (root != null && root.isDirectory()) {
                            roots.add(root);
                        }
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFileFailed(Path file, IOException exc) {
                    log.debug("遍历新建目录树跳过不可访问路径: {} - {}", file, exc == null ? "" : exc.getMessage());
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) {
                    if (exc != null) {
                        log.debug("遍历新建目录树子目录异常（已忽略并继续）: {} - {}", dir, exc.getMessage());
                    }
                    return FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.debug("遍历新建目录树收集专辑根失败: {} - {}", dirPath, e.getMessage());
        }
        for (File albumRoot : roots) {
            scheduleFolderStabilityCheck(albumRoot);
        }
    }

    private void handleAuxiliaryOrDeleteEvent(Path filePath, WatchEvent.Kind<?> kind) {
        if (filePath == null) {
            return;
        }
        File parent = filePath.toFile().getParentFile();
        if (parent == null) {
            return;
        }
        File albumRoot = FileSystemUtils.resolveAlbumRootForFolder(parent, config.getMonitorDirectory());
        if (albumRoot == null || !albumRoot.isDirectory()) {
            return;
        }
        Path monitorRootNorm = Paths.get(config.getMonitorDirectory()).toAbsolutePath().normalize();
        Path albumRootNorm = albumRoot.toPath().toAbsolutePath().normalize();
        if (albumRootNorm.equals(monitorRootNorm)) {
            return;
        }

        String key = albumRootNorm.toString();
        long nowNanos = System.nanoTime();
        long[] wakeToken = {-1L};
        boolean[] existed = {false};
        pendingStableFolders.computeIfPresent(key, (k, existing) -> {
            existed[0] = true;
            existing.eventGeneration++;
            existing.lastEventNanos = nowNanos;
            if (existing.tempDeferred) {
                existing.tempDeferred = false;
                existing.tempWaitWarned = false;
                existing.firstSeenNanos = nowNanos;
                existing.pollToken++;
                wakeToken[0] = existing.pollToken;
            }
            return existing;
        });

        if (wakeToken[0] >= 0L) {
            log.debug("检测到临时文件状态变化，提前唤醒专辑目录静默检测: {}", albumRoot.getName());
            scheduleNextFolderPoll(key, wakeToken[0], resolveFolderPollIntervalMs());
            return;
        }

        if (!existed[0] && kind == StandardWatchEventKinds.ENTRY_DELETE) {
            Path fileName = filePath.getFileName();
            if (fileName != null && FileSystemUtils.isTempDownloadFileName(fileName.toString())) {
                scheduleFolderStabilityCheck(albumRoot);
            }
        }
    }

    /**
     * 为专辑根目录登记/刷新文件夹级静默稳定检查（watcher 线程仅推进代次与时间戳，不做整夹 stat 扫描）。
     */
    private void scheduleFolderStabilityCheck(File albumRoot) {
        if (!running || closed || albumRoot == null || !albumRoot.isDirectory()) {
            return;
        }
        String folderKey = albumRoot.toPath().toAbsolutePath().normalize().toString();
        long nowNanos = System.nanoTime();
        long[] tokenToSchedule = {-1L};
        boolean[] newlyRegistered = {false};
        pendingStableFolders.compute(folderKey, (k, existing) -> {
            if (existing == null) {
                PendingFolderState created = new PendingFolderState(albumRoot, nowNanos);
                newlyRegistered[0] = true;
                tokenToSchedule[0] = created.pollToken;
                return created;
            }
            existing.eventGeneration++;
            existing.lastEventNanos = nowNanos;
            if (existing.tempDeferred) {
                existing.tempDeferred = false;
                existing.tempWaitWarned = false;
                existing.firstSeenNanos = nowNanos;
                existing.pollToken++;
                tokenToSchedule[0] = existing.pollToken;
            }
            return existing;
        });
        if (tokenToSchedule[0] >= 0L) {
            if (newlyRegistered[0]) {
                log.debug("已登记专辑目录静默稳定检测（{}秒）: {}",
                    config.getFolderStabilitySeconds(), albumRoot.getName());
            }
            scheduleNextFolderPoll(folderKey, tokenToSchedule[0], resolveFolderPollIntervalMs());
        }
    }

    private void scheduleNextFolderPoll(String folderKey, long expectedToken, long delayMs) {
        if (!running || closed) {
            pendingStableFolders.remove(folderKey);
            return;
        }
        try {
            fileCheckExecutorService.schedule(() -> checkFolderStability(folderKey, expectedToken),
                Math.max(50L, delayMs), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException e) {
            pendingStableFolders.remove(folderKey);
        }
    }

    private void checkFolderStability(String folderKey, long expectedToken) {
        final long[] meta = new long[2]; // [0]=observedGen, [1]=matched(1/0)
        final FileSystemUtils.FolderAudioSnapshot[] prevPolledHolder = new FileSystemUtils.FolderAudioSnapshot[1];
        final File[] albumRootHolder = new File[1];
        final boolean[] pausedHold = {false};
        final long[] pausedNextToken = {-1L};

        pendingStableFolders.computeIfPresent(folderKey, (k, state) -> {
            if (state.pollToken != expectedToken) {
                return state;
            }
            if (!running || closed || !state.albumRoot.isDirectory()) {
                return null;
            }
            if (paused) {
                state.pollToken++;
                pausedNextToken[0] = state.pollToken;
                pausedHold[0] = true;
                return state;
            }
            meta[0] = state.eventGeneration;
            meta[1] = 1L;
            prevPolledHolder[0] = state.lastPolledSnapshot;
            albumRootHolder[0] = state.albumRoot;
            return state;
        });

        if (pausedHold[0]) {
            scheduleNextFolderPoll(folderKey, pausedNextToken[0], 1000L);
            return;
        }
        if (meta[1] == 0L || albumRootHolder[0] == null) {
            return;
        }

        long observedGen = meta[0];
        File albumRoot = albumRootHolder[0];
        FileSystemUtils.FolderAudioSnapshot previousPolled = prevPolledHolder[0];

        // 在 map 锁外采集目录快照与受限音频列表，避免阻塞事件线程
        FileSystemUtils.FolderAudioCapture capture = fileSystemUtils.captureFolderAudio(albumRoot, false);
        FileSystemUtils.FolderAudioSnapshot current = capture.getSnapshot();
        long nowNanos = System.nanoTime();

        int stabilitySec = Math.max(0, config.getFolderStabilitySeconds());
        long stabilityNanos = TimeUnit.SECONDS.toNanos(stabilitySec);
        long maxWaitNanos = resolveFolderMaxWaitNanos(stabilitySec);
        long pollIntervalMs = resolveFolderPollIntervalMs();

        @SuppressWarnings("unchecked")
        final List<File>[] filesToAdmit = new List[1];
        final long[] nextToken = {-1L};
        final long[] nextDelayMs = {-1L};
        final String[] outcome = {null};
        final int[] admittedCount = {0};

        pendingStableFolders.computeIfPresent(folderKey, (k, state) -> {
            if (state.pollToken != expectedToken) {
                return state;
            }
            if (!running || closed || !state.albumRoot.isDirectory()) {
                return null;
            }
            if (paused) {
                state.pollToken++;
                nextToken[0] = state.pollToken;
                nextDelayMs[0] = 1000L;
                return state;
            }

            boolean genAdvanced = state.eventGeneration != observedGen;
            boolean maxWaitReached = (nowNanos - state.firstSeenNanos) >= maxWaitNanos;
            boolean firstPoll = (state.lastPolledSnapshot == null);
            boolean snapshotChanged = firstPoll || !current.equals(state.lastPolledSnapshot);
            boolean hasTemp = current.hasTempFiles();
            boolean hasZeroByte = current.hasZeroByteAudio();
            boolean busy = genAdvanced || snapshotChanged || hasTemp || hasZeroByte;

            // 超时策略在 busy 与 quiet-wait 两个分支均统一生效
            if (maxWaitReached) {
                state.lastPolledSnapshot = current;
                if (hasTemp) {
                    // 存在临时文件时保留低频延迟追踪态，待临时文件移除（ENTRY_DELETE 或轮询）后自动恢复放行
                    state.tempDeferred = true;
                    if (!state.tempWaitWarned) {
                        state.tempWaitWarned = true;
                        outcome[0] = "TEMP_DEFERRED";
                    }
                    state.pollToken++;
                    nextToken[0] = state.pollToken;
                    nextDelayMs[0] = Math.min(TEMP_DEFERRED_POLL_MS, Math.max(pollIntervalMs * 2L, 500L));
                    return state;
                }
                if (current.getAudioFileCount() == 0) {
                    outcome[0] = "TIMEOUT_EMPTY";
                    return null;
                }
                List<File> stableFiles = selectStableUnadmittedFiles(
                    state.albumRoot, capture.getAudioFiles(), previousPolled, current, state.admittedAudioSignatures);
                int alreadyAdmittedStable = countUnchangedAdmittedFiles(current, state.admittedAudioSignatures);
                boolean allAudioAccounted = !genAdvanced
                    && !hasZeroByte
                    && (stableFiles.size() + alreadyAdmittedStable >= current.getAudioFileCount());
                if (!stableFiles.isEmpty()) {
                    recordAdmittedSignatures(state.albumRoot, stableFiles, current, state.admittedAudioSignatures);
                    filesToAdmit[0] = stableFiles;
                    admittedCount[0] = stableFiles.size();
                }
                if (allAudioAccounted) {
                    outcome[0] = "TIMEOUT_ADMIT_ALL";
                    return null;
                }
                // 仍有正在增长或刚出现的文件：只放行已稳定文件，其余重置等待窗口继续观察，绝不放行半截文件
                state.firstSeenNanos = nowNanos;
                state.lastSnapshotChangedNanos = nowNanos;
                state.tempDeferred = false;
                state.tempWaitWarned = false;
                state.pollToken++;
                nextToken[0] = state.pollToken;
                nextDelayMs[0] = pollIntervalMs;
                outcome[0] = stableFiles.isEmpty() ? "TIMEOUT_DEFER_GROWING" : "TIMEOUT_ADMIT_PARTIAL";
                return state;
            }

            if (busy) {
                state.tempDeferred = false;
                state.tempWaitWarned = false;
                if (firstPoll) {
                    state.lastPolledSnapshot = current;
                    state.lastSnapshotChangedNanos = (hasTemp || hasZeroByte) ? nowNanos : state.lastEventNanos;
                } else if (snapshotChanged || hasTemp || hasZeroByte) {
                    state.lastPolledSnapshot = current;
                    state.lastSnapshotChangedNanos = nowNanos;
                }
                state.pollToken++;
                nextToken[0] = state.pollToken;
                nextDelayMs[0] = pollIntervalMs;
                return state;
            }

            state.tempDeferred = false;
            state.tempWaitWarned = false;
            long lastActivityNanos = Math.max(state.lastEventNanos, state.lastSnapshotChangedNanos);
            long quietNanos = nowNanos - lastActivityNanos;
            if (quietNanos < stabilityNanos) {
                long remainingMs = TimeUnit.NANOSECONDS.toMillis(stabilityNanos - quietNanos);
                long remainingToMaxMs = Math.max(50L, TimeUnit.NANOSECONDS.toMillis(maxWaitNanos - (nowNanos - state.firstSeenNanos)));
                state.pollToken++;
                nextToken[0] = state.pollToken;
                nextDelayMs[0] = Math.min(pollIntervalMs, Math.min(remainingToMaxMs, Math.max(50L, remainingMs)));
                return state;
            }

            // 原子移除并仅放行本次校验快照中尚未放行的稳定文件集合
            List<File> toAdmit = filterUnadmittedFiles(state.albumRoot, capture.getAudioFiles(), current, state.admittedAudioSignatures);
            if (!toAdmit.isEmpty()) {
                filesToAdmit[0] = toAdmit;
                admittedCount[0] = toAdmit.size();
                outcome[0] = "STABLE_ADMIT";
            }
            return null;
        });

        if ("TEMP_DEFERRED".equals(outcome[0])) {
            log.warn("目录长时间存在临时文件，转入低频等待（临时文件清理后将自动恢复入队）: {}",
                albumRoot.getName());
        } else if ("TIMEOUT_EMPTY".equals(outcome[0])) {
            log.warn("目录长时间无有效音频文件，结束静默等待: {}", albumRoot.getName());
        } else if ("TIMEOUT_ADMIT_ALL".equals(outcome[0])) {
            log.warn("目录持续收到辅助事件超过最大等待时长（{}秒），放行 {} 个已稳定音频文件: {}",
                TimeUnit.NANOSECONDS.toSeconds(maxWaitNanos), admittedCount[0], albumRoot.getName());
        } else if ("TIMEOUT_ADMIT_PARTIAL".equals(outcome[0])) {
            log.warn("目录持续变动超过最大等待时长（{}秒），先放行 {} 个已稳定文件，仍在增长的文件继续等待: {}",
                TimeUnit.NANOSECONDS.toSeconds(maxWaitNanos), admittedCount[0], albumRoot.getName());
        } else if ("TIMEOUT_DEFER_GROWING".equals(outcome[0])) {
            log.warn("目录内音频文件仍在持续写入（已达 {} 秒上限），暂不放行半截文件，继续等待稳定: {}",
                TimeUnit.NANOSECONDS.toSeconds(maxWaitNanos), albumRoot.getName());
        } else if ("STABLE_ADMIT".equals(outcome[0])) {
            log.info("专辑目录已静默稳定（{}秒，共 {} 个音乐文件），准备整体入队: {}",
                stabilitySec, admittedCount[0], albumRoot.getName());
        }

        if (nextToken[0] >= 0L) {
            scheduleNextFolderPoll(folderKey, nextToken[0], nextDelayMs[0]);
        }
        if (filesToAdmit[0] != null && !filesToAdmit[0].isEmpty()) {
            enqueueVerifiedFiles(albumRoot, filesToAdmit[0], current);
        }
    }

    private static String relativeKeyOf(Path rootPath, File file) {
        try {
            return rootPath.relativize(file.toPath().toAbsolutePath().normalize())
                .toString().replace('\\', '/');
        } catch (IllegalArgumentException e) {
            return file.getAbsolutePath().replace('\\', '/');
        }
    }

    private static List<File> selectStableUnadmittedFiles(
            File albumRoot,
            List<File> currentFiles,
            FileSystemUtils.FolderAudioSnapshot previousPolled,
            FileSystemUtils.FolderAudioSnapshot current,
            Map<String, String> admittedSignatures) {
        if (previousPolled == null || currentFiles == null || currentFiles.isEmpty()) {
            return Collections.emptyList();
        }
        Path rootPath = albumRoot.toPath().toAbsolutePath().normalize();
        List<File> stable = new ArrayList<>();
        Map<String, String> currentSigs = current.getAudioEntrySignatures();
        Map<String, String> prevSigs = previousPolled.getAudioEntrySignatures();
        for (File file : currentFiles) {
            if (file == null) continue;
            String relKey = relativeKeyOf(rootPath, file);
            String curSig = currentSigs.get(relKey);
            if (curSig == null || curSig.startsWith("0|")) {
                continue;
            }
            if (curSig.equals(admittedSignatures.get(relKey))) {
                continue;
            }
            if (curSig.equals(prevSigs.get(relKey))) {
                stable.add(file);
            }
        }
        return stable;
    }

    private static int countUnchangedAdmittedFiles(FileSystemUtils.FolderAudioSnapshot current,
                                                   Map<String, String> admittedSignatures) {
        if (admittedSignatures.isEmpty()) {
            return 0;
        }
        int count = 0;
        for (Map.Entry<String, String> entry : current.getAudioEntrySignatures().entrySet()) {
            if (entry.getValue().equals(admittedSignatures.get(entry.getKey()))) {
                count++;
            }
        }
        return count;
    }

    private static void recordAdmittedSignatures(File albumRoot,
                                                 List<File> files,
                                                 FileSystemUtils.FolderAudioSnapshot current,
                                                 Map<String, String> admittedSignatures) {
        Path rootPath = albumRoot.toPath().toAbsolutePath().normalize();
        Map<String, String> currentSigs = current.getAudioEntrySignatures();
        for (File file : files) {
            String relKey = relativeKeyOf(rootPath, file);
            String sig = currentSigs.get(relKey);
            if (sig != null) {
                admittedSignatures.put(relKey, sig);
            }
        }
    }

    private static List<File> filterUnadmittedFiles(File albumRoot,
                                                    List<File> currentFiles,
                                                    FileSystemUtils.FolderAudioSnapshot current,
                                                    Map<String, String> admittedSignatures) {
        if (currentFiles == null || currentFiles.isEmpty()) {
            return Collections.emptyList();
        }
        if (admittedSignatures.isEmpty()) {
            return new ArrayList<>(currentFiles);
        }
        Path rootPath = albumRoot.toPath().toAbsolutePath().normalize();
        Map<String, String> currentSigs = current.getAudioEntrySignatures();
        List<File> out = new ArrayList<>();
        for (File file : currentFiles) {
            String relKey = relativeKeyOf(rootPath, file);
            String sig = currentSigs.get(relKey);
            if (sig != null && sig.equals(admittedSignatures.get(relKey))) {
                continue;
            }
            out.add(file);
        }
        return out;
    }

    private void enqueueVerifiedFiles(File albumRoot,
                                      List<File> verifiedFiles,
                                      FileSystemUtils.FolderAudioSnapshot verifiedSnapshot) {
        if (!running || closed || albumRoot == null || !albumRoot.isDirectory()
            || verifiedFiles == null || verifiedFiles.isEmpty()) {
            return;
        }
        Path rootPath = albumRoot.toPath().toAbsolutePath().normalize();
        List<File> ready = new ArrayList<>();
        boolean mutatedAfterCapture = false;
        for (File file : verifiedFiles) {
            if (!file.isFile()) {
                continue;
            }
            long len = file.length();
            long mod = file.lastModified();
            if (len <= 0L) {
                mutatedAfterCapture = true;
                continue;
            }
            String relKey = relativeKeyOf(rootPath, file);
            if (verifiedSnapshot != null && !verifiedSnapshot.matchesAudioEntry(relKey, len, mod)) {
                mutatedAfterCapture = true;
                continue;
            }
            if (processedLogger != null && processedLogger.isFileProcessed(file)) {
                continue;
            }
            if (shouldSkipForReview(file)) {
                return;
            }
            ready.add(file);
        }
        if (!ready.isEmpty()) {
            AudioFileOrdering.sort(ready);
            for (File file : ready) {
                String key = file.toPath().toAbsolutePath().normalize().toString();
                if (activeQueuedPaths.add(key)) {
                    enqueueDeduped(file, key);
                }
            }
        }
        if (mutatedAfterCapture) {
            scheduleFolderStabilityCheck(albumRoot);
        }
    }

    private static final class PendingFolderState {
        final File albumRoot;
        long firstSeenNanos;
        long lastEventNanos;
        long lastSnapshotChangedNanos;
        long eventGeneration;
        long pollToken;
        boolean tempDeferred;
        boolean tempWaitWarned;
        FileSystemUtils.FolderAudioSnapshot lastPolledSnapshot;
        final Map<String, String> admittedAudioSignatures = new HashMap<>();

        PendingFolderState(File albumRoot, long nowNanos) {
            this.albumRoot = albumRoot;
            this.firstSeenNanos = nowNanos;
            this.lastEventNanos = nowNanos;
            this.lastSnapshotChangedNanos = nowNanos;
            this.eventGeneration = 1L;
            this.pollToken = 1L;
        }
    }

    /**
     * 准入检查并入队：先检查已处理记录和待确认状态（避免无谓的稳定等待），
     * waitForStability=true 时通过非阻塞定时器等待文件写入完成。
     */
    private void addToQueue(Path filePath, boolean waitForStability) {
        if (!running || closed || filePath == null || !Files.isRegularFile(filePath)) {
            return;
        }
        File file = filePath.toFile();
        if (processedLogger != null && processedLogger.isFileProcessed(file)) {
            return;
        }
        if (shouldSkipForReview(file)) {
            return;
        }
        String key = filePath.toAbsolutePath().normalize().toString();
        if (waitForStability) {
            scheduleFileStabilityCheck(filePath, key, -1L, 0);
        } else if (activeQueuedPaths.add(key)) {
            enqueueDeduped(file, key);
        }
    }

    /**
     * 非阻塞定时文件稳定性检查：不阻塞线程 sleep，文件持续写入时不提前把半截文件塞进处理队列。
     */
    private void scheduleFileStabilityCheck(Path filePath, String key, long lastSize, int attempts) {
        if (!running || closed) {
            activeQueuedPaths.remove(key);
            return;
        }
        if (attempts == 0 && !activeQueuedPaths.add(key)) {
            return;
        }
        long delaySec = attempts < 10 ? 1L : 3L;
        try {
            fileCheckExecutorService.schedule(() -> checkFileStability(filePath, key, lastSize, attempts),
                delaySec, TimeUnit.SECONDS);
        } catch (RejectedExecutionException e) {
            activeQueuedPaths.remove(key);
        }
    }

    private void checkFileStability(Path filePath, String key, long lastSize, int attempts) {
        try {
            if (!running || closed || !Files.isRegularFile(filePath)) {
                activeQueuedPaths.remove(key);
                return;
            }
            File file = filePath.toFile();
            if ((processedLogger != null && processedLogger.isFileProcessed(file)) || shouldSkipForReview(file)) {
                activeQueuedPaths.remove(key);
                return;
            }
            long currentSize = Files.size(filePath);
            if (currentSize > 0 && currentSize == lastSize) {
                enqueueDeduped(file, key);
                return;
            }
            if (attempts + 1 < MAX_STABILITY_CHECKS) {
                scheduleFileStabilityCheck(filePath, key, currentSize, attempts + 1);
                return;
            }
            if (currentSize == 0) {
                log.warn(I18nUtil.getMessage("monitor.file.size.zero"), filePath);
            } else {
                log.warn("文件长时间持续变化未稳定，暂不入队半截文件（后续写入事件将重新触发）: {}", filePath);
            }
            activeQueuedPaths.remove(key);
        } catch (IOException e) {
            log.error("添加文件到队列失败: {}", filePath, e);
            activeQueuedPaths.remove(key);
        }
    }

    private boolean enqueueDeduped(File file, String key) {
        if (!running || closed) {
            activeQueuedPaths.remove(key);
            return false;
        }
        fileQueue.offer(file);
        log.info(I18nUtil.getMessage("monitor.file.queued"),
            file.getName(), fileQueue.size());
        return true;
    }
    
    /**
     * 处理文件队列(顺序处理,带间隔防止限流)
     */
    private void processFileQueue() {
        log.info(I18nUtil.getMessage("monitor.queue.thread.started"));
        
        int reviewSkipped = 0;
        while (running) {
            try {
                if (health.state("retry").equals("FAULTED")) {
                    Thread.sleep(1000);
                    continue;
                }
                // 检查是否暂停
                if (paused) {
                    health.update("consumer", "PAUSED", null, null, null);
                    Thread.sleep(1000);
                    continue;
                }

                // 从队列取出文件(阻塞等待)
                health.update("consumer", "RUNNING", null, null, null);
                File file = fileQueue.poll(1, TimeUnit.SECONDS);
                if (file == null) {
                    logReviewSkips(reviewSkipped);
                    reviewSkipped = 0;
                    flushInactivePendingAlbums();
                    continue;
                }
                activeQueuedPaths.remove(file.toPath().toAbsolutePath().normalize().toString());

                boolean skippedForReview = false;
                try {
                    skippedForReview = processOne("consumer", file, 0);
                } catch (RuntimeException e) {
                    if (running && !Thread.currentThread().isInterrupted()) recordFileFailure(file, e);
                }
                
                if (skippedForReview) {
                    if (++reviewSkipped >= 100) {
                        logReviewSkips(reviewSkipped);
                        reviewSkipped = 0;
                    }
                    continue;
                }
                logReviewSkips(reviewSkipped);
                reviewSkipped = 0;
                // 等待指定间隔后再处理下一个文件
                if (!fileQueue.isEmpty()) {
                    log.info(I18nUtil.getMessage("monitor.wait.interval"), PROCESS_INTERVAL);
                    Thread.sleep(PROCESS_INTERVAL);
                }
                
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        
        logReviewSkips(reviewSkipped);
        log.info(I18nUtil.getMessage("monitor.queue.thread.stopped"));
    }
    
    /**
     * 处理失败文件重试队列
     */
    private void processFailedFileQueue() {
        log.info(I18nUtil.getMessage("monitor.retry.thread.started"));

        int reviewSkipped = 0;
        while (running) {
            try {
                if (health.state("consumer").equals("FAULTED")) {
                    Thread.sleep(1000);
                    continue;
                }
                health.update("retry", paused ? "PAUSED" : "RUNNING", null, null, null);
                if (paused) {
                    Thread.sleep(1000);
                    continue;
                }
                // 先检查队列是否有内容
                if (failedFileQueue.isEmpty()) {
                    logReviewSkips(reviewSkipped);
                    reviewSkipped = 0;
                    if (fileQueue.isEmpty()) {
                        flushInactivePendingAlbums();
                    }
                    // 队列为空时才等待
                    Thread.sleep(1000);
                    continue;
                }

                // 如果主队列还在处理中，等待主队列处理完毕再开始重试
                if (!fileQueue.isEmpty()) {
                    Thread.sleep(5000); // 短暂等待后再检查
                    continue;
                }

                // Take one at a time: a fatal exit must not discard the rest of the retry queue.
                FailedFile failedFile = failedFileQueue.poll();
                if (failedFile != null) {
                    boolean skippedForReview = false;
                    try {
                        synchronized (processingLock) {
                            if (!canProcess()) {
                                // Preserve the original item/count across a stop or fault race.
                                // The interval below and top-of-loop fault gate prevent busy re-polling.
                                failedFileQueue.offer(failedFile);
                            } else if (shouldSkipForReview(failedFile.getFile())) {
                                skippedForReview = true;
                            } else if (failedFile.getRetryCount() >= maxFileRetries) {
                                log.warn(I18nUtil.getMessage("monitor.retry.max.reached"),
                                    failedFile.getFile().getName(), maxFileRetries);
                                String retryKey = failedFile.getFile().toPath().toAbsolutePath().normalize().toString();
                                boolean manuallyRequeued = manualRequeuedPaths.remove(retryKey);
                                moveToFailedDirectory(failedFile.getFile());
                                TelegramNotificationService notifier = this.telegramNotificationService;
                                if (notifier != null && !manuallyRequeued) {
                                    notifier.notifyRetryExhausted(
                                        failedFile.getFile().getName(),
                                        failedFile.getFile().getAbsolutePath(),
                                        maxFileRetries);
                                }
                            } else {
                                log.info(I18nUtil.getMessage("monitor.processing.retry.queue"), failedFileQueue.size() + 1);
                                if (failedFile.getRetryCount() > 0) {
                                    log.info(I18nUtil.getMessage("monitor.retry.file"),
                                        failedFile.getFile().getName(), failedFile.getRetryCount(), maxFileRetries);
                                } else {
                                    log.info(I18nUtil.getMessage("monitor.delay.retry.file"), failedFile.getFile().getName());
                                }
                                processOneChecked("retry", failedFile.getFile(), failedFile.getRetryCount());
                            }
                        }
                    } catch (RuntimeException e) {
                        if (running && !Thread.currentThread().isInterrupted())
                            recordFileFailure(failedFile.getFile(), e);
                    }
                    if (skippedForReview) {
                        if (++reviewSkipped >= 100) {
                            logReviewSkips(reviewSkipped);
                            reviewSkipped = 0;
                        }
                        continue;
                    }
                    logReviewSkips(reviewSkipped);
                    reviewSkipped = 0;
                    // 重试之间也需要间隔
                    Thread.sleep(PROCESS_INTERVAL);
                }
                
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        
        logReviewSkips(reviewSkipped);
        log.info(I18nUtil.getMessage("monitor.retry.thread.stopped"));
    }
    
    /**
     * 添加文件到失败队列
     */
    private void addToFailedQueue(File file, int retryCount) {
        FailedFile failedFile = new FailedFile(file, retryCount);
        failedFileQueue.offer(failedFile);
        log.info(I18nUtil.getMessage("monitor.file.added.to.retry"),
            file.getName(), retryCount, failedFileQueue.size());
    }
    
    /**
     * 递归注册目录监控
     */
    private void registerDirectoryRecursively(Path directory) throws IOException {
        Files.walkFileTree(directory, new SimpleFileVisitor<Path>() {
            @Override
            public FileVisitResult preVisitDirectory(Path dir, java.nio.file.attribute.BasicFileAttributes attrs) throws IOException {
                WatchKey key = dir.register(
                    watchService,
                    StandardWatchEventKinds.ENTRY_CREATE,
                    StandardWatchEventKinds.ENTRY_MODIFY,
                    StandardWatchEventKinds.ENTRY_DELETE
                );
                watchKeys.put(key, dir);
                log.debug("已注册监控目录: {}", dir);
                return FileVisitResult.CONTINUE;
            }
        });
    }
    
    /**
     * 扫描现有文件 - 按文件夹分组批量处理
     */
    private void scanExistingFiles(Path directory) {
        log.info(I18nUtil.getMessage("monitor.scan.existing"));
        
        try {
            List<Path> musicFiles = new ArrayList<>();
            try (java.util.stream.Stream<Path> paths = Files.walk(directory)) {
                paths.filter(Files::isRegularFile).filter(this::isMusicFile).forEach(musicFiles::add);
            }
            
            log.info(I18nUtil.getMessage("monitor.scan.complete"), musicFiles.size());
            
            // 按文件夹分组
            Map<String, List<Path>> filesByFolder = new LinkedHashMap<>();
            for (Path path : musicFiles) {
                String folderPath = path.getParent().toString();
                filesByFolder.computeIfAbsent(folderPath, k -> new ArrayList<>()).add(path);
            }
            
            log.info(I18nUtil.getMessage("monitor.file.distribution"), filesByFolder.size());
            
            // 统计已处理和待处理的文件数
            int totalSkipped = 0;
            int totalQueued = 0;
            int reviewFiles = 0;
            Set<String> reviewAlbums = new HashSet<>();
            int stabilitySec = Math.max(0, config.getFolderStabilitySeconds());
            long stabilityWindowMs = stabilitySec * 1000L;
            
            // 按文件夹逐个处理
            for (Map.Entry<String, List<Path>> entry : filesByFolder.entrySet()) {
                String folderPath = entry.getKey();
                List<Path> folderFiles = entry.getValue();
                
                // 过滤掉已处理的文件
                List<Path> unprocessedFiles = new ArrayList<>();
                int skippedInFolder = 0;
                
                for (Path path : folderFiles) {
                    File file = path.toFile();
                    if (processedLogger != null && processedLogger.isFileProcessed(file)) {
                        skippedInFolder++;
                    } else {
                        unprocessedFiles.add(path);
                    }
                }
                
                totalSkipped += skippedInFolder;
                
                if (unprocessedFiles.isEmpty()) {
                    log.debug(I18nUtil.getMessage("monitor.folder.all.processed"), new File(folderPath).getName());
                    continue;
                }
                
                Path monitorRootNorm = Paths.get(config.getMonitorDirectory()).toAbsolutePath().normalize();
                boolean isMonitorRootDir = Paths.get(folderPath).toAbsolutePath().normalize().equals(monitorRootNorm);
                if (!isMonitorRootDir && shouldSkipForReview(unprocessedFiles.get(0).toFile())) {
                    reviewFiles += unprocessedFiles.size();
                    try {
                        File albumRoot = fileSystemUtils.getAlbumRootDirectory(unprocessedFiles.get(0).toFile());
                        if (albumRoot != null) reviewAlbums.add(albumRoot.getAbsolutePath());
                    } catch (RuntimeException e) {
                        log.debug("Cannot resolve skipped album for scan statistics: {}", folderPath, e);
                    }
                    continue;
                }

                // 专辑目录若正处于目录级静默追踪中，或疑似仍在拷入（存在临时文件、0 字节文件或最近写入在静默窗口内），
                // 转交目录级静默检测而非抢跑入队；已静默超过窗口且未在追踪中的老目录保持零等待直接入队。
                if (!isMonitorRootDir && stabilityWindowMs > 0) {
                    File albumRoot = fileSystemUtils.getAlbumRootDirectory(unprocessedFiles.get(0).toFile());
                    if (albumRoot != null && albumRoot.isDirectory()) {
                        String albumRootKey = albumRoot.toPath().toAbsolutePath().normalize().toString();
                        if (pendingStableFolders.containsKey(albumRootKey)) {
                            log.info("扫描发现仍在目录级静默追踪中的专辑目录，继续等待稳定: {}",
                                albumRoot.getName());
                            scheduleFolderStabilityCheck(albumRoot);
                            continue;
                        }
                        FileSystemUtils.FolderAudioSnapshot snapshot =
                            fileSystemUtils.captureFolderAudioSnapshot(albumRoot, false);
                        long ageMs = snapshot.getLatestAudioModifiedMs() > 0
                            ? (System.currentTimeMillis() - snapshot.getLatestAudioModifiedMs())
                            : Long.MAX_VALUE;
                        if (snapshot.hasTempFiles() || snapshot.hasZeroByteAudio() || ageMs < stabilityWindowMs) {
                            log.info("扫描发现最近写入的专辑目录，转入 {} 秒目录级静默等待: {}",
                                stabilitySec, albumRoot.getName());
                            scheduleFolderStabilityCheck(albumRoot);
                            continue;
                        }
                    }
                }

                log.info(I18nUtil.getMessage("monitor.folder.status"),
                    new File(folderPath).getName(), unprocessedFiles.size(), skippedInFolder);
                
                // 将该文件夹的所有待处理文件按顺序加入队列（带去重防止 pause/resume 或 OVERFLOW 重复入队）
                for (Path path : unprocessedFiles) {
                    try {
                        if (!running || Thread.currentThread().isInterrupted()) continue;
                        if (isMonitorRootDir && shouldSkipForReview(path.toFile())) {
                            reviewFiles++;
                            continue;
                        }
                        if (Files.size(path) == 0) {
                            log.warn(I18nUtil.getMessage("monitor.file.size.zero"), path);
                            continue;
                        }
                        String queueKey = path.toAbsolutePath().normalize().toString();
                        if (activeQueuedPaths.add(queueKey)) {
                            fileQueue.offer(path.toFile());
                            totalQueued++;
                        }
                    } catch (IOException e) {
                        log.error("添加文件到队列失败: {}", path, e);
                    }
                }
            }
            
            log.info("========================================");
            log.info(I18nUtil.getMessage("monitor.scan.review.summary"),
                totalSkipped, totalQueued, reviewAlbums.size(), reviewFiles);
            log.info(I18nUtil.getMessage("monitor.process.strategy"));
            log.info("========================================");
            
        } catch (IOException e) {
            log.error("扫描现有文件失败", e);
        }
    }
    
    /**
     * 把指定文件重新加入处理队列（处理记录管理页「重新识别」使用）。
     * 调用方需先删除这些文件的已处理记录，否则入队时会被当作已处理跳过。
     * 按文件夹分组、组内按路径排序后入队，与启动扫描的顺序保持一致。
     * @return 实际入队的文件数（监控未运行、文件不存在或不是支持的格式时不入队）
     */
    public int requeueFiles(java.util.Collection<File> files) {
        return requeueFiles(files, () -> {});
    }

    /** Record removal and admission share the stop/fault lock. */
    public int requeueFiles(java.util.Collection<File> files, Runnable beforeEnqueue) {
        synchronized (admissionLock) {
        if (!isConsumerAvailable() || files == null) {
            throw new IllegalStateException("File consumer unavailable");
        }
        Map<String, List<Path>> byFolder = new java.util.TreeMap<>();
        for (File file : files) {
            Path path = file.toPath();
            if (isMusicFile(path) && path.getParent() != null) {
                byFolder.computeIfAbsent(path.getParent().toString(), k -> new ArrayList<>()).add(path);
            }
        }
        beforeEnqueue.run();
        int queued = 0;
        for (List<Path> folderFiles : byFolder.values()) {
            folderFiles.sort(null);
            for (Path path : folderFiles) {
                String key = path.toAbsolutePath().normalize().toString();
                processedFiles.remove(path.toString());
                processedFiles.remove(key);
                if (activeQueuedPaths.add(key)) {
                    manualRequeuedPaths.add(key);
                    fileQueue.offer(path.toFile());
                    queued++;
                }
            }
        }
        if (queued > 0) {
            log.info("已将 {} 个文件重新加入处理队列（手动重新识别）", queued);
            LogCollector.addLog("INFO", "手动重新识别：已将 " + queued + " 个文件加入处理队列");
        }
        return queued;
        }
    }

    public boolean isConsumerAvailable() {
        String state = health.state("consumer");
        return running && !closed && !health.state("retry").equals("FAULTED")
            && !state.equals("FAULTED") && !state.equals("STOPPED")
            && !state.equals("NOT_STARTED");
    }

    public Map<String, Object> getHealthSnapshot() {
        Map<String, Map<String, Object>> tasks = health.snapshot();
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("mainQueueSize", fileQueue.size());
        result.put("retryQueueSize", failedFileQueue.size());
        result.put("tasks", tasks);
        result.put("unrecordedFailureCount", unrecordedFailures.size());
        Map<String, Object> active = tasks.get("consumer");
        if (!active.containsKey("currentFile")) active = tasks.get("retry");
        for (String key : List.of("currentFile", "currentStage", "currentStartedAt", "lastActivityAt"))
            result.put(key, active.get(key));
        Object lastFault = null;
        long latest = -1;
        for (Map<String, Object> task : tasks.values()) {
            if (task.get("lastFault") instanceof Map<?, ?> fault && (Long) fault.get("at") > latest) {
                latest = (Long) fault.get("at");
                lastFault = fault;
            }
        }
        result.put("lastFault", lastFault);
        return Collections.unmodifiableMap(result);
    }

    private void submitTask(String task, Runnable body) {
        health.update(task, "RUNNING", null, null, null);
        taskFutures.put(task, watcherExecutorService.submit(() -> {
            try {
                body.run();
                if (running && !Thread.currentThread().isInterrupted())
                    throw new IllegalStateException("Long-running task returned unexpectedly");
                synchronized (admissionLock) {
                    health.update(task, "STOPPED", null, null, null);
                }
            } catch (RuntimeException | Error failure) {
                Map<String, Object> previous = health.snapshot().get(task);
                String file = (String) previous.get("currentFile");
                synchronized (admissionLock) {
                    boolean faulted = failure instanceof Error || (running && !Thread.currentThread().isInterrupted());
                    health.update(task, faulted ? "FAULTED" : "STOPPED", file,
                        (String) previous.get("currentStage"), faulted ? failure : null);
                }
                if (health.state(task).equals("STOPPED")) return;
                try {
                    Runtime rt = Runtime.getRuntime();
                    log.error("Monitor task={} file={} mainQueue={} retryQueue={} heap max={} total={} free={}",
                        task, file, fileQueue.size(), failedFileQueue.size(), rt.maxMemory(), rt.totalMemory(), rt.freeMemory(), failure);
                    LogCollector.addLog("ERROR", "Monitor task " + task + " exited: " + failure.getClass().getName());
                    TelegramNotificationService notifier = this.telegramNotificationService;
                    if (notifier != null) {
                        notifier.notifyMonitorTaskFaulted(task, failure);
                    }
                } catch (RuntimeException | Error loggingFailure) {
                    // State is published first; logging under memory pressure is best effort.
                }
                throw failure;
            }
        }));
    }

    /** Only a positive live review check may waive the processing interval. */
    private boolean processOne(String task, File file, int retryCount) {
        synchronized (processingLock) {
            if (!canProcess()) return false;
            if (shouldSkipForReview(file)) return true;
            processOneChecked(task, file, retryCount);
            return false;
        }
    }

    private boolean canProcess() {
        return running && !Thread.currentThread().isInterrupted()
            && !health.state("consumer").equals("FAULTED") && !health.state("retry").equals("FAULTED");
    }

    /** Optional live PENDING_REVIEW lookup; RuntimeException falls back to normal processing. */
    public void setAutoProcessingSkipPredicate(Predicate<File> predicate) {
        autoProcessingSkipPredicate = predicate;
    }

    private boolean shouldSkipForReview(File file) {
        Predicate<File> predicate = autoProcessingSkipPredicate;
        if (predicate == null) return false;
        try {
            boolean skip = predicate.test(file);
            if (skip) log.debug(I18nUtil.getMessage("monitor.review.file.skipped"), file);
            return skip;
        } catch (RuntimeException e) {
            log.debug("Review check failed; retaining normal processing for {}", file, e);
            return false;
        }
    }

    private void logReviewSkips(int count) {
        if (count > 0) {
            log.info(I18nUtil.getMessage("monitor.review.skip.summary"), count);
            LogCollector.addLog("INFO", "已跳过 " + count + " 个处于「待人工确认」队列中的文件");
        }
    }

    /** Caller holds processingLock and has checked lifecycle and review state. */
    private void processOneChecked(String task, File file, int retryCount) {
        String relative = getRelativePathFromMonitorDir(file);
        health.update(task, "PROCESSING", relative, "processing", null);
        MonitorTaskHealth.bind(stage -> health.update(task, "PROCESSING", relative, stage, null));
        String normalizedKey = file.toPath().toAbsolutePath().normalize().toString();
        boolean manuallyRequeued = manualRequeuedPaths.remove(normalizedKey);
        try {
            try {
                ProcessResult result;
                if (manuallyRequeued) {
                    try (AutoCloseable ignored = TelegramNotificationService.suppressCurrentThread()) {
                        result = Objects.requireNonNull(notifyFileReadyWithResult(file), "Null processing result");
                    } catch (RuntimeException re) {
                        throw re;
                    } catch (Exception ex) {
                        throw new RuntimeException(ex);
                    }
                } else {
                    result = Objects.requireNonNull(notifyFileReadyWithResult(file), "Null processing result");
                }
                if (running && !Thread.currentThread().isInterrupted() && result.shouldRetry()) {
                    if (manuallyRequeued) {
                        manualRequeuedPaths.add(normalizedKey);
                    }
                    addToFailedQueue(file, retryCount + (result.shouldIncrementRetryCount() ? 1 : 0));
                }
            } finally {
                MonitorTaskHealth.clear();
            }
        } catch (RuntimeException e) {
            if (running && !Thread.currentThread().isInterrupted()) {
                if (manuallyRequeued) {
                    try (AutoCloseable ignored = TelegramNotificationService.suppressCurrentThread()) {
                        recordFileFailure(file, e);
                    } catch (Exception ignoredClose) {
                        // no-op
                    }
                } else {
                    recordFileFailure(file, e);
                }
            }
        } catch (Error e) {
            synchronized (admissionLock) {
                health.update(task, "FAULTED", relative,
                    (String) health.snapshot().get(task).get("currentStage"), e);
            }
            throw e;
        }
        health.update(task, "RUNNING", null, null, null);
    }

    private void recordFileFailure(File file, RuntimeException failure) {
        unrecordedFailures.put(file, failure);
        try {
            if (processedLogger == null) throw new IllegalStateException("No processed file logger");
            String oldTarget = ReidentifyReplacementRegistry.forReviewQueuePath(config.getReviewQueuePath())
                .findOldTarget(file).map(Path::toString).orElse(null);
            processedLogger.markFailureAsProcessed(file, failure.getClass().getSimpleName(), oldTarget);
            unrecordedFailures.remove(file);
        } catch (RuntimeException recordingFailure) {
            try {
                log.error("Cannot persist FAILED record for {} (retained in memory)", file, recordingFailure);
                LogCollector.addLog("ERROR", "FAILED record could not be persisted; file retained for manual recovery");
            } catch (RuntimeException loggingFailure) { /* retention remains observable */ }
        }
        try {
            log.error("File processing failed: {}", file, failure);
            LogCollector.addLog("ERROR", "File processing failed: " + file.getName());
            TelegramNotificationService notifier = this.telegramNotificationService;
            if (notifier != null) {
                notifier.notifyProcessingException(file.getName(), file.getAbsolutePath(), failure);
            }
        } catch (RuntimeException loggingFailure) { /* do not mask processing outcome */ }
    }

    /**
     * 判断是否为音乐文件
     */
    private boolean isMusicFile(Path path) {
        if (!Files.isRegularFile(path)) {
            return false;
        }
        
        String fileName = path.getFileName().toString().toLowerCase();
        return supportedExtensions.stream()
            .anyMatch(ext -> fileName.endsWith("." + ext));
    }
    
    /**
     * 通知文件已准备好处理
     * 这个方法将被 Main 类覆盖以注入实际的处理逻辑
     */
    private void notifyFileReady(File file) {
        if (fileReadyCallback != null) {
            fileReadyCallback.accept(file);
        }
    }
    
    /**
     * 通知文件已准备好处理，并返回处理结果
     */
    private ProcessResult notifyFileReadyWithResult(File file) {
        if (fileReadyCallbackWithResult != null) {
            return fileReadyCallbackWithResult.apply(file);
        }
        // 如果没有设置带返回值的回调，使用原来的回调并返回成功
        notifyFileReady(file);
        return ProcessResult.SUCCESS;
    }
    
    private java.util.function.Consumer<File> fileReadyCallback;
    private java.util.function.Function<File, ProcessResult> fileReadyCallbackWithResult;
    
    public void setFileReadyCallback(java.util.function.Consumer<File> callback) {
        this.fileReadyCallback = callback;
    }
    
    public void setFileReadyCallbackWithResult(java.util.function.Function<File, ProcessResult> callback) {
        this.fileReadyCallbackWithResult = callback;
    }
    
    /**
     * 获取队列中待处理文件数量
     */
    public int getQueueSize() {
        return fileQueue.size();
    }
    
    /**
     * 获取已处理文件数量
     */
    public int getProcessedFileCount() {
        return processedFiles.size();
    }
    
    /**
     * 清理指定文件路径在监控服务中的事件防抖记录，确保删除处理记录后短时间内重扫或重新触发事件不被 5 秒防抖吞掉。
     */
    public void clearDebounceForPaths(Collection<String> paths) {
        if (paths == null || paths.isEmpty()) {
            return;
        }
        for (String raw : paths) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            processedFiles.remove(raw);
            try {
                Path p = Paths.get(raw);
                processedFiles.remove(p.toAbsolutePath().normalize().toString());
                processedFiles.remove(p.toFile().getCanonicalPath());
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * 清理过期的处理记录
     */
    public void cleanupOldRecords() {
        long currentTime = System.currentTimeMillis();
        long expirationTime = 24 * 60 * 60 * 1000; // 24小时
        
        processedFiles.entrySet().removeIf(entry ->
            currentTime - entry.getValue() > expirationTime
        );
    }
    
    /**
     * 复制失败文件到失败目录，保留完整的相对路径结构
     *
     * 关键修复：
     * - 复制单个失败文件（而非移动）
     * - 保留从监控目录到文件的完整相对路径结构
     * - 只复制这一个失败的文件，不复制整个专辑文件夹
     *
     * 例如：
     * - 监控目录：/MusicDownload
     * - 失败文件：/MusicDownload/Artist - Album/Disc 1/03 song.flac
     * - 失败目录：/failed_files
     * - 结果：/failed_files/Artist - Album/Disc 1/03 song.flac
     */
    private void moveToFailedDirectory(File file) {
        // 记录到数据库，标记为处理失败（无论是否配置失败目录，都必须记录；若属于重识别失败，保留原归档路径）
        if (processedLogger != null) {
            try {
                String oldTarget = ReidentifyReplacementRegistry.forReviewQueuePath(config.getReviewQueuePath())
                    .findOldTarget(file).map(Path::toString).orElse(null);
                processedLogger.markFailureAsProcessed(file, "重试失败", oldTarget);
                log.info(I18nUtil.getMessage("monitor.failed.file.recorded"), file.getName());
            } catch (RuntimeException e) {
                recordFileFailure(file, e);
            }
        }

        String failedDir = config.getFailedDirectory();
        if (failedDir == null || failedDir.trim().isEmpty()) {
            log.warn(I18nUtil.getMessage("monitor.failed.dir.not.configured"), file.getName());
            return;
        }

        try {
            Path failedDirPath = Paths.get(failedDir);
            if (!Files.exists(failedDirPath)) {
                Files.createDirectories(failedDirPath);
                log.info(I18nUtil.getMessage("monitor.failed.dir.created"), failedDir);
            }

            // 计算相对路径（保留文件夹结构）
            Path sourcePath = file.toPath();
            String relativePath = getRelativePathFromMonitorDir(file);
            Path targetPath = failedDirPath.resolve(relativePath);

            // 创建目标目录（保留文件夹结构）
            Path targetDir = targetPath.getParent();
            if (targetDir != null && !Files.exists(targetDir)) {
                Files.createDirectories(targetDir);
                log.debug("创建失败文件目录结构: {}", targetDir);
            }

            // 如果目标文件已存在，添加时间戳
            if (Files.exists(targetPath)) {
                String baseName = file.getName();
                int dotIndex = baseName.lastIndexOf('.');
                String name = dotIndex > 0 ? baseName.substring(0, dotIndex) : baseName;
                String ext = dotIndex > 0 ? baseName.substring(dotIndex) : "";
                String timestamp = String.valueOf(System.currentTimeMillis());
                targetPath = targetDir.resolve(name + "_" + timestamp + ext);
            }

            // 复制文件（而非移动），保留原文件
            Files.copy(sourcePath, targetPath);
            ReidentifyReplacementRegistry.forReviewQueuePath(config.getReviewQueuePath())
                .recordAlias(sourcePath, targetPath);
            String monitorDir = config.getMonitorDirectory();
            Path monitorRoot = (monitorDir == null || monitorDir.isBlank()) ? null : Paths.get(monitorDir.trim());
            RecoveryOriginRegistry.forReviewQueuePath(config.getReviewQueuePath())
                .recordFromMonitor(targetPath, sourcePath, monitorRoot);
            log.info("✓ 失败文件已复制到: {} (保留原文件)", targetPath);
            LogCollector.addLog("ERROR", "重试达到上限，已移入失败记录: " + file.getName());

        } catch (IOException e) {
            log.error(I18nUtil.getMessage("monitor.move.failed.error"), file.getName(), failedDir, e);
        }
    }
    
    /**
     * 获取文件相对于监控目录的相对路径
     */
    private String getRelativePathFromMonitorDir(File file) {
        try {
            String monitorDirPath = new File(config.getMonitorDirectory()).getCanonicalPath();
            String filePath = file.getCanonicalPath();
            
            if (filePath.startsWith(monitorDirPath)) {
                String relativePath = filePath.substring(monitorDirPath.length());
                // 去掉开头的分隔符
                if (relativePath.startsWith(File.separator)) {
                    relativePath = relativePath.substring(1);
                }
                return relativePath;
            }
        } catch (IOException e) {
            log.warn("获取相对路径失败，使用文件名: {}", e.getMessage());
        }
        
        // 如果无法获取相对路径，返回文件名
        return file.getName();
    }
    
    /**
     * 失败文件信息
     */
    private static class FailedFile {
        private final File file;
        private final int retryCount;
        
        public FailedFile(File file, int retryCount) {
            this.file = file;
            this.retryCount = retryCount;
        }
        
        public File getFile() {
            return file;
        }
        
        public int getRetryCount() {
            return retryCount;
        }
    }
}
