package com.lux032.musicautotagger.service;

import lombok.extern.slf4j.Slf4j;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.service.llm.LlmArtistSplitter;
import com.lux032.musicautotagger.util.ArtistCreditSupport;
import com.lux032.musicautotagger.util.FileSystemUtils;
import com.lux032.musicautotagger.util.I18nUtil;
import com.lux032.musicautotagger.util.MetadataUtils;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 专辑批量处理服务
 * 负责专辑的批量处理和待处理文件管理
 */
@Slf4j
public class AlbumBatchProcessor {
    
    private final MusicConfig config;
    private final FolderAlbumCache folderAlbumCache;
    private final TagWriterService tagWriter;
    private final ProcessedFileLogger processedLogger;
    private final CoverArtService coverArtService;
    private final AlbumArtistPolicy albumArtistPolicy;
    private final LlmArtistSplitter artistSplitter;
    private final ReidentifyReplacementRegistry replacementRegistry;
    /** 用于按锁定 Release 获取唯一权威的专辑级标签。 */
    private MusicBrainzClient musicBrainzClient;
    /** 封面应用策略：AUTO 自动查找、EXPLICIT 仅用显式传入封面、NONE 明确保持无封面（跳过全部查图） */
    public enum CoverPolicy {
        AUTO,
        EXPLICIT,
        NONE
    }

    /** 人工确认队列（阶段六，可选） */
    private ReviewQueueService reviewQueueService;
    /** 失败处置服务（可选；当置信度模型判定 Decision.REJECT 时路由至失败处置而非直接入库） */
    private FailedFileHandler failedFileHandler;
    /** Telegram 单向推送通知服务（可选） */
    private TelegramNotificationService telegramNotificationService;
    
    public AlbumBatchProcessor(MusicConfig config, FolderAlbumCache folderAlbumCache,
                               TagWriterService tagWriter, ProcessedFileLogger processedLogger,
                               CoverArtService coverArtService) {
        this(config, folderAlbumCache, tagWriter, processedLogger, coverArtService,
            new LlmArtistSplitter(config),
            ReidentifyReplacementRegistry.forReviewQueuePath(config.getReviewQueuePath()));
    }

    AlbumBatchProcessor(MusicConfig config, FolderAlbumCache folderAlbumCache,
                        TagWriterService tagWriter, ProcessedFileLogger processedLogger,
                        CoverArtService coverArtService, LlmArtistSplitter artistSplitter,
                        ReidentifyReplacementRegistry replacementRegistry) {
        this.config = config;
        this.folderAlbumCache = folderAlbumCache;
        this.tagWriter = tagWriter;
        this.processedLogger = processedLogger;
        this.coverArtService = coverArtService;
        this.albumArtistPolicy = new AlbumArtistPolicy(config);
        this.artistSplitter = artistSplitter;
        this.replacementRegistry = replacementRegistry;
    }

    /**
     * 注入人工确认队列（阶段六 #18）。
     * 用 setter 保持现有构造器签名兼容。
     */
    public void setReviewQueueService(ReviewQueueService reviewQueueService) {
        this.reviewQueueService = reviewQueueService;
    }

    public void setMusicBrainzClient(MusicBrainzClient musicBrainzClient) {
        this.musicBrainzClient = musicBrainzClient;
    }

    public void setFailedFileHandler(FailedFileHandler failedFileHandler) {
        this.failedFileHandler = failedFileHandler;
    }

    public void setTelegramNotificationService(TelegramNotificationService telegramNotificationService) {
        this.telegramNotificationService = telegramNotificationService;
    }

    /**
     * 处理并写入单个文件并返回实际输出路径（失败时返回 null）。
     */
    public File processAndWriteFileReturningTarget(File audioFile, File originalFile, MusicMetadata metadata,
                                                   byte[] coverArtData, boolean isQuickScanMode) {
        TagWriterService.TagProcessResult res =
            processAndWriteFileInternal(audioFile, originalFile, metadata, coverArtData, isQuickScanMode);
        return res.isSuccess() ? res.getTargetFile() : null;
    }

    /**
     * 处理并写入单个文件
     * @param audioFile 音频文件
     * @param originalFile 原始文件（用于日志和去重记录）
     * @param metadata 元数据
     * @param coverArtData 封面数据
     * @param isQuickScanMode 是否为快速扫描模式（用于区分日志显示）
     * @return true 表示标签写入与归档成功；false 表示失败（已记录到数据库）
     */
    public boolean processAndWriteFile(File audioFile, File originalFile, MusicMetadata metadata, byte[] coverArtData, boolean isQuickScanMode) {
        return processAndWriteFileInternal(audioFile, originalFile, metadata, coverArtData, isQuickScanMode).isSuccess();
    }

    private TagWriterService.TagProcessResult processAndWriteFileInternal(File audioFile, File originalFile, MusicMetadata metadata, byte[] coverArtData, boolean isQuickScanMode) {
        File displayFile = originalFile != null ? originalFile : audioFile;
        try (var libraryWrite = LibraryWriteGuard.acquire()) {
            log.info("正在写入文件标签: {}", displayFile.getName());
            boolean recoveryWorkspaceActive = tagWriter.isOutputRootOverridden();
            Path oldTarget = null;
            if (!recoveryWorkspaceActive) {
                oldTarget = replacementRegistry != null
                    ? replacementRegistry.findOldTarget(displayFile).orElse(null) : null;
                if (oldTarget == null && processedLogger != null) {
                    String logged = processedLogger.findTargetPath(displayFile);
                    if (logged != null) oldTarget = Path.of(logged);
                }
            }

            TagWriterService.TagProcessResult writeResult =
                tagWriter.processFileWithResult(audioFile, metadata, coverArtData, oldTarget);
            boolean success = writeResult.isSuccess();
            
            if (success) {
                if (isQuickScanMode) {
                    log.info("? 文件处理成功（快速扫描模式）: {}", displayFile.getName());
                    LogCollector.addLog("SUCCESS", I18nUtil.getMessage("main.process.success.quick.scan", displayFile.getName()));
                } else {
                    log.info("? 文件处理成功: {}", displayFile.getName());
                    LogCollector.addLog("SUCCESS", I18nUtil.getMessage("main.process.success.fingerprint", displayFile.getName()));
                }
                
                // 记录文件已处理
                processedLogger.markFileAsProcessed(
                    displayFile,
                    metadata.getRecordingId(),
                    metadata.getArtist(),
                    metadata.getTitle(),
                    metadata.getAlbum(),
                    // 封面缓存以 Release Group ID 为 key，记下来仪表板才能直接从缓存取缩略图
                    metadata.getReleaseGroupId(),
                    writeResult.getTargetFile() == null ? null : writeResult.getTargetFile().getAbsolutePath(),
                    metadata.getReleaseId(),
                    metadata.getMbMissingCredits(),
                    metadata.getAcoustIdMissing()
                );

                if (!recoveryWorkspaceActive && writeResult.getTargetFile() != null
                    && config.getOutputDirectory() != null && !config.getOutputDirectory().isBlank()) {
                    Path outputRoot = Path.of(config.getOutputDirectory()).toAbsolutePath().normalize();
                    Path newTarget = writeResult.getTargetFile().toPath().toAbsolutePath().normalize();
                    if (newTarget.startsWith(outputRoot)) {
                        if (oldTarget != null) {
                            ReidentifyReplacementRegistry.deleteReplacedFileAndEmptyParents(
                                oldTarget, newTarget, outputRoot, config.isExportLyricsToFile());
                            if (replacementRegistry != null
                                    && (oldTarget.equals(newTarget) || java.nio.file.Files.notExists(oldTarget))) {
                                replacementRegistry.remove(displayFile);
                            }
                        }
                    }
                }
                return writeResult;
            } else {
                log.error("? 文件处理失败: {}", displayFile.getName());
                LogCollector.addLog("ERROR", I18nUtil.getMessage("main.process.error", displayFile.getName()));
                // 关键修复：写入失败也要记录到数据库，避免文件"静默丢失"
                processedLogger.markFileAsProcessed(
                    displayFile,
                    "WRITE_FAILED",
                    metadata.getArtist() != null ? metadata.getArtist() : "Unknown Artist",
                    metadata.getTitle() != null ? metadata.getTitle() : displayFile.getName(),
                    metadata.getAlbum() != null ? metadata.getAlbum() : "Unknown Album"
                );
                log.info("已将写入失败文件记录到数据库: {}", displayFile.getName());
                return writeResult;
            }
        } catch (Exception e) {
            log.error(I18nUtil.getMessage("main.write.exception"), displayFile.getName(), e);
            // 关键修复：异常时也要记录到数据库，避免文件"静默丢失"
            try {
                processedLogger.markFileAsProcessed(
                    displayFile,
                    "EXCEPTION",
                    metadata.getArtist() != null ? metadata.getArtist() : "Unknown Artist",
                    metadata.getTitle() != null ? metadata.getTitle() : displayFile.getName(),
                    metadata.getAlbum() != null ? metadata.getAlbum() : "Unknown Album"
                );
                log.info("已将异常文件记录到数据库: {}", displayFile.getName());
            } catch (Exception recordError) {
                log.error("记录异常文件到数据库失败: {} - {}", displayFile.getName(), recordError.getMessage());
            }
            return TagWriterService.TagProcessResult.failed();
        }
    }

    /**
     * 兼容旧调用：处理并写入单个文件
     */
    public boolean processAndWriteFile(File audioFile, MusicMetadata metadata, byte[] coverArtData, boolean isQuickScanMode) {
        return processAndWriteFile(audioFile, audioFile, metadata, coverArtData, isQuickScanMode);
    }



    /**
     * 批量处理结果（阶段六审查 #5）
     *
     * 以前 `processPendingFilesWithAlbum()` 返回 void，内部逐文件捕获异常，
     * 调用方（尤其是人工确认链路）根本无从得知有没有文件写失败，
     * 于是总是把条目标为「已确认」——用户看到成功，实际只归档了一部分。
     */
    public static class BatchProcessResult {
        private final int successCount;
        private final List<String> failedFiles;
        private final boolean queuedForMissingCover;
        private final boolean deferringForMissingCover;
        private final String queuedReviewItemId;
        private final List<String> writtenTargetPaths;

        public BatchProcessResult(int successCount, List<String> failedFiles) {
            this(successCount, failedFiles, false, false, null, List.of());
        }

        public BatchProcessResult(int successCount, List<String> failedFiles, List<String> writtenTargetPaths) {
            this(successCount, failedFiles, false, false, null, writtenTargetPaths);
        }

        private BatchProcessResult(int successCount, List<String> failedFiles,
                                   boolean queuedForMissingCover, boolean deferringForMissingCover,
                                   String queuedReviewItemId, List<String> writtenTargetPaths) {
            this.successCount = successCount;
            this.failedFiles = failedFiles == null ? new ArrayList<>() : failedFiles;
            this.queuedForMissingCover = queuedForMissingCover;
            this.deferringForMissingCover = deferringForMissingCover;
            this.queuedReviewItemId = queuedReviewItemId;
            this.writtenTargetPaths = writtenTargetPaths == null ? new ArrayList<>() : new ArrayList<>(writtenTargetPaths);
        }

        public int getSuccessCount() {
            return successCount;
        }

        public List<String> getFailedFiles() {
            return failedFiles;
        }

        public int getFailedCount() {
            return failedFiles.size();
        }

        public List<String> getWrittenTargetPaths() {
            return writtenTargetPaths;
        }

        public boolean isFullySuccessful() {
            return failedFiles.isEmpty() && successCount > 0;
        }

        public boolean isQueuedForMissingCover() {
            return queuedForMissingCover;
        }

        public boolean isDeferringForMissingCover() {
            return deferringForMissingCover;
        }

        public String getQueuedReviewItemId() {
            return queuedReviewItemId;
        }

        public static BatchProcessResult empty() {
            return new BatchProcessResult(0, new ArrayList<>());
        }

        public static BatchProcessResult queuedForMissingCover(String reviewItemId) {
            return new BatchProcessResult(0, new ArrayList<>(), true, false, reviewItemId, List.of());
        }

        public static BatchProcessResult deferringForMissingCover() {
            return new BatchProcessResult(0, new ArrayList<>(), false, true, null, List.of());
        }
    }

    /**
     * 批量处理文件夹内的待处理文件，统一应用确定的专辑信息
     */
    public BatchProcessResult processPendingFilesWithAlbum(String folderPath, FolderAlbumCache.CachedAlbumInfo albumInfo) {
        return processPendingFilesWithAlbum(folderPath, albumInfo, false, null, CoverPolicy.AUTO, true, true);
    }

    /**
     * 批量处理文件夹内的待处理文件，统一应用确定的专辑信息
     *
     * @param unresolvedAlbum 是否为「专辑未确定」模式。为 true 时会显式清空年份标签，
     *                        避免原文件里旧专辑的年份残留下来。
     */
    public BatchProcessResult processPendingFilesWithAlbum(String folderPath, FolderAlbumCache.CachedAlbumInfo albumInfo,
                                                           boolean unresolvedAlbum) {
        return processPendingFilesWithAlbum(folderPath, albumInfo, unresolvedAlbum, null, CoverPolicy.AUTO, true, true);
    }

    /**
     * 批量处理文件夹内的待处理文件，支持外部传入已选封面以及控制是否拦截缺封面。
     *
     * @param explicitCoverArt 用户在「缺少封面」页补全的封面（已压缩），null 表示按自动策略获取
     * @param allowMissingCoverIntercept 是否在无封面时拦截进入「缺少封面」队列；
     *                                   用户明确确认「保持无封面入库」时传 false
     */
    public BatchProcessResult processPendingFilesWithAlbum(String folderPath, FolderAlbumCache.CachedAlbumInfo albumInfo,
                                                           boolean unresolvedAlbum, byte[] explicitCoverArt,
                                                           boolean allowMissingCoverIntercept) {
        CoverPolicy policy = (explicitCoverArt != null && explicitCoverArt.length > 0)
            ? CoverPolicy.EXPLICIT : CoverPolicy.AUTO;
        return processPendingFilesWithAlbum(folderPath, albumInfo, unresolvedAlbum,
            explicitCoverArt, policy, allowMissingCoverIntercept, true);
    }

    /**
     * 批量处理文件夹内的待处理文件。
     *
     * @param allFilesCollected 当前待处理队列是否已收齐整个文件夹的全部文件。
     *                          投票在第 3 首锁定专辑时为 false：若此时缺少封面，不能只把前 3 首提前入「缺少封面」队列，
     *                          必须标记 {@code folderCoverMissing} 继续收集剩余曲目，收齐后再整张专辑一并入队。
     */
    public BatchProcessResult processPendingFilesWithAlbum(String folderPath, FolderAlbumCache.CachedAlbumInfo albumInfo,
                                                           boolean unresolvedAlbum, byte[] explicitCoverArt,
                                                           boolean allowMissingCoverIntercept,
                                                           boolean allFilesCollected) {
        CoverPolicy policy = (explicitCoverArt != null && explicitCoverArt.length > 0)
            ? CoverPolicy.EXPLICIT : CoverPolicy.AUTO;
        return processPendingFilesWithAlbum(folderPath, albumInfo, unresolvedAlbum,
            explicitCoverArt, policy, allowMissingCoverIntercept, allFilesCollected);
    }

    /**
     * 批量处理文件夹内的待处理文件（带显式 {@link CoverPolicy} 策略，确认保持无封面时跳过全部自动查图）。
     */
    public BatchProcessResult processPendingFilesWithAlbum(String folderPath, FolderAlbumCache.CachedAlbumInfo albumInfo,
                                                           boolean unresolvedAlbum, byte[] explicitCoverArt,
                                                           CoverPolicy coverPolicy,
                                                           boolean allowMissingCoverIntercept,
                                                           boolean allFilesCollected) {
        CoverPolicy effectivePolicy = coverPolicy != null ? coverPolicy
            : ((explicitCoverArt != null && explicitCoverArt.length > 0) ? CoverPolicy.EXPLICIT : CoverPolicy.AUTO);
        List<FolderAlbumCache.PendingFile> pendingFiles = folderAlbumCache.getPendingFiles(folderPath);
        
        if (pendingFiles == null || pendingFiles.isEmpty()) {
            log.warn("文件夹没有待处理文件: {}", folderPath);
            return BatchProcessResult.empty();
        }
        
        log.info("开始批量处理 {} 个待处理文件 (封面策略: {})", pendingFiles.size(), effectivePolicy);
        
        // 获取专辑封面：NONE 显式跳过全部查图与兜底；EXPLICIT 仅使用外部传入封面；AUTO 走 CAA / 本地目录 / 内嵌降级
        byte[] correctCoverArt = null;
        if (effectivePolicy == CoverPolicy.NONE) {
            log.info("已确认保持无封面，跳过全部封面查询与本地兜底");
        } else if (effectivePolicy == CoverPolicy.EXPLICIT) {
            if (explicitCoverArt != null && explicitCoverArt.length > 0) {
                correctCoverArt = coverArtService.compressCover(explicitCoverArt);
                if (correctCoverArt != null && correctCoverArt.length > 0
                    && albumInfo.getReleaseGroupId() != null && !albumInfo.getReleaseGroupId().isEmpty()) {
                    coverArtService.cacheCoverForReleaseGroup(albumInfo.getReleaseGroupId(), correctCoverArt);
                }
            }
        } else {
            if (albumInfo.getReleaseGroupId() != null && !albumInfo.getReleaseGroupId().isEmpty()) {
                try {
                    log.info("尝试获取锁定专辑的封面 (Release Group ID: {})", albumInfo.getReleaseGroupId());
                    correctCoverArt = coverArtService.getCoverArtByReleaseGroupId(
                        albumInfo.getReleaseGroupId(), folderPath);
                    
                    if (correctCoverArt != null && correctCoverArt.length > 0) {
                        log.info("✓ 成功获取锁定专辑的封面，将替换所有文件的封面");
                    } else {
                        log.warn("未能获取锁定专辑的封面，尝试检查本地与文件原有封面");
                    }
                } catch (Exception e) {
                    log.warn("获取锁定专辑封面失败，尝试检查本地与文件原有封面: {}", e.getMessage());
                }
            } else {
                correctCoverArt = coverArtService.findFallbackCoverForFolder(folderPath);
            }

            if (correctCoverArt == null || correctCoverArt.length == 0) {
                for (FolderAlbumCache.PendingFile pending : pendingFiles) {
                    if (pending.getCoverArtData() != null && pending.getCoverArtData().length > 0) {
                        correctCoverArt = coverArtService.compressCover(pending.getCoverArtData());
                        if (correctCoverArt != null && correctCoverArt.length > 0) {
                            break;
                        }
                    }
                }
            }
        }

        if (effectivePolicy != CoverPolicy.NONE
            && (correctCoverArt == null || correctCoverArt.length == 0)
            && allowMissingCoverIntercept
            && reviewQueueService != null
            && config != null
            && config.isCoverMissingRequireReview()) {
            if (!allFilesCollected) {
                // 投票阶段刚锁定专辑但文件夹内其余曲目尚未扫描完成：
                // 保留 pendingFiles 与已锁定专辑缓存，标记缺封面继续收集整张专辑，
                // 避免只把前 3 首提前送进「缺少封面」导致后续曲目被入口跳过。
                log.warn("专辑「{}」已锁定但缺少封面，当前仅收集 {}/整张专辑，继续收集其余文件后再统一入「缺少封面」队列",
                    albumInfo.getAlbumTitle(), pendingFiles.size());
                folderAlbumCache.markFolderCoverMissing(folderPath);
                return BatchProcessResult.deferringForMissingCover();
            }
            ReviewItem.MissingCover details = new ReviewItem.MissingCover();
            details.setMode(ReviewItem.MissingCover.Mode.STAGED_IMPORT);
            details.setSourcePipeline(tagWriter.isOutputRootOverridden() ? "REIDENTIFY" : "AUTO_SCAN");
            details.setAlbumTitle(albumInfo.getAlbumTitle());
            details.setAlbumArtist(albumInfo.getAlbumArtist());
            if (albumInfo.getAlbumArtists() != null && !albumInfo.getAlbumArtists().isEmpty()) {
                details.setAlbumArtists(new ArrayList<>(albumInfo.getAlbumArtists()));
            }
            details.setReleaseGroupId(albumInfo.getReleaseGroupId());
            details.setReleaseId(albumInfo.getReleaseId());
            details.setReleaseDate(albumInfo.getReleaseDate());
            details.setReleaseType(albumInfo.getReleaseType());
            details.setCompilation(albumInfo.isCompilation());
            details.setUnresolvedAlbum(unresolvedAlbum);

            ReviewItem queued = reviewQueueService.enqueueMissingCover(
                folderPath, pendingFiles, details,
                "已识别专辑「" + albumInfo.getAlbumTitle() + "」但缺少封面，等待补全或确认无封面入库");
            if (queued != null) {
                folderAlbumCache.clearPendingFiles(folderPath);
                folderAlbumCache.clearFolderCoverMissing(folderPath);
                return BatchProcessResult.queuedForMissingCover(queued.getId());
            }
            log.error("缺少封面条目入队失败，回退为继续处理: {}", folderPath);
        }
        folderAlbumCache.clearFolderCoverMissing(folderPath);
        
        MusicBrainzClient.ReleaseTagBundle releaseTags = null;
        if (!unresolvedAlbum && musicBrainzClient != null
            && albumInfo.getReleaseId() != null && !albumInfo.getReleaseId().isEmpty()) {
            try {
                releaseTags = musicBrainzClient.fetchReleaseTagBundle(albumInfo.getReleaseId());
            } catch (Exception e) {
                log.warn("获取锁定 Release 的专辑级标签失败，将保留文件现有专辑级标签: {}", e.getMessage());
            }
        }

        // 将尚未完整绑定到当前锁定 Release 的待处理文件对齐到选定版本：
        // 1) 仅从已完整绑定到锁定 Release 的文件预收集已占用槽位，避免未绑定文件残留的旧源曲号污染槽位；
        // 2) 两阶段解析：先解析带真实 MB recordingId 的强身份文件并登记槽位，再解析无 recordingId 的文件，
        //    避免同长度的原唱/伴奏或未识别轨抢占已识别曲目的位置。
        if (!unresolvedAlbum && albumInfo.getReleaseId() != null && !albumInfo.getReleaseId().isEmpty()) {
            String lockedReleaseId = albumInfo.getReleaseId();
            java.util.Set<String> claimedPositions = new java.util.HashSet<>();
            for (FolderAlbumCache.PendingFile pending : pendingFiles) {
                MusicMetadata md = (MusicMetadata) pending.getMetadata();
                if (isBoundToLockedRelease(md, lockedReleaseId) && !md.isExtraTrack()
                    && md.getTrackNo() != null && !md.getTrackNo().isBlank()) {
                    recordClaimedPosition(claimedPositions, md);
                }
            }
            LockedReleaseTrackResolver resolver = new LockedReleaseTrackResolver(musicBrainzClient);
            // Pass 1: 优先解析已识别出 recordingId 但尚未完整绑定到当前锁定 Release 的曲目
            for (FolderAlbumCache.PendingFile pending : pendingFiles) {
                MusicMetadata md = (MusicMetadata) pending.getMetadata();
                if (md == null || isBoundToLockedRelease(md, lockedReleaseId)
                    || !MetadataUtils.hasMusicBrainzRecordingId(md)) {
                    continue;
                }
                resolvePendingAgainstLockedRelease(pending, md, resolver, albumInfo, lockedReleaseId, claimedPositions);
            }
            // Pass 2: 再解析指纹未识别（无有效 MB recordingId）的曲目
            for (FolderAlbumCache.PendingFile pending : pendingFiles) {
                MusicMetadata md = (MusicMetadata) pending.getMetadata();
                if (md == null || isBoundToLockedRelease(md, lockedReleaseId)
                    || MetadataUtils.hasMusicBrainzRecordingId(md)) {
                    continue;
                }
                resolvePendingAgainstLockedRelease(pending, md, resolver, albumInfo, lockedReleaseId, claimedPositions);
            }
        }

        int successCount = 0;
        int failCount = 0;
        int autoSuccessCount = 0;
        int autoFailCount = 0;
        MusicMetadata singleAutoMeta = null;
        File singleAutoFile = null;
        List<File> failedFiles = new ArrayList<>();
        // 写入失败也要计入失败（processAndWriteFile 内部会吃掉异常），
        // 否则人工确认链路会把「写失败」当成成功。
        List<String> failedFileNames = new ArrayList<>();
        List<String> writtenTargetPaths = new ArrayList<>();

        try (AutoCloseable ignoredBatchGuard = tagWriter.batchNoIntraClobberScope()) {
        for (FolderAlbumCache.PendingFile pending : pendingFiles) {
            try {
                File audioFile = pending.getProcessingFile() != null ? pending.getProcessingFile() : pending.getAudioFile();
                MusicMetadata metadata = (MusicMetadata) pending.getMetadata();
                // 关键修复：CoverPolicy.NONE 时绝不嵌入任何封面；其余情况优先使用统一封面
                byte[] coverArtData = effectivePolicy == CoverPolicy.NONE
                    ? null
                    : ((correctCoverArt != null && correctCoverArt.length > 0) ? correctCoverArt : pending.getCoverArtData());
                
                log.info("批量处理文件 [{}/{}]: {}",
                    successCount + failCount + 1, pendingFiles.size(), audioFile.getName());
                
                // 注意：metadata已经通过指纹识别获取了完整的单曲信息
                // 只需要覆盖专辑相关字段
                metadata.setAlbum(albumInfo.getAlbumTitle());
                metadata.setReleaseGroupId(albumInfo.getReleaseGroupId());
                metadata.setReleaseId(albumInfo.getReleaseId());
                metadata.setReleaseType(albumInfo.getReleaseType());
                metadata.setCompilation(albumInfo.isCompilation());
                // 选项 A 仅在成功取得 MusicBrainz 权威快照时执行；网络故障不能触发误清空。
                if (releaseTags != null) {
                    metadata.setAlbumArtist(albumInfo.getAlbumArtist());
                    metadata.setClearAlbumLevelTags(true);
                    releaseTags.applyTo(metadata);
                } else {
                    if (unresolvedAlbum) {
                        ensureTrackStructuredArtists(metadata);
                    }
                    ArtistCreditSupport.applyAlbumArtistCredit(
                        metadata, albumInfo.getAlbumArtist(), albumInfo.getAlbumArtists(), albumArtistPolicy);
                }
                boolean hasAuthoritativeDate = releaseTags != null
                    && releaseTags.getReleaseDate() != null && !releaseTags.getReleaseDate().isBlank();
                if (unresolvedAlbum) {
                    // 专辑未确定：宁可没有年份，也不能保留旧专辑的年份。
                    // 注意：releaseDate 置空只会让写入逻辑「跳过不写」，原文件的 YEAR 仍会残留，
                    // 因此必须同时置 clearReleaseDate 标志，让 TagWriter 显式删除该字段。
                    metadata.setReleaseDate(null);
                    metadata.setClearReleaseDate(true);
                    metadata.setClearAlbumLevelTags(true);
                    metadata.setClearReleaseType(true);
                } else if (!hasAuthoritativeDate
                    && albumInfo.getReleaseDate() != null && !albumInfo.getReleaseDate().isEmpty()) {
                    metadata.setReleaseDate(albumInfo.getReleaseDate());
                    metadata.setClearReleaseDate(false);
                }
                
                // 写入文件（metadata已包含作词、作曲、风格等信息）
                File targetOut = processAndWriteFileReturningTarget(audioFile, pending.getAudioFile(), metadata, coverArtData, false);
                if (targetOut != null) {
                    successCount++;
                    if (!pending.isTelegramSuppressed()) {
                        autoSuccessCount++;
                        if (autoSuccessCount == 1) {
                            singleAutoMeta = metadata;
                            singleAutoFile = pending.getAudioFile();
                        }
                    }
                    writtenTargetPaths.add(targetOut.getAbsolutePath());
                } else {
                    failCount++;
                    if (!pending.isTelegramSuppressed()) {
                        autoFailCount++;
                    }
                    failedFiles.add(pending.getAudioFile());
                    failedFileNames.add(pending.getAudioFile().getName());
                }
                
            } catch (Exception e) {
                log.error("批量处理文件失败: {}", pending.getAudioFile().getName(), e);
                failCount++;
                if (!pending.isTelegramSuppressed()) {
                    autoFailCount++;
                }
                failedFiles.add(pending.getAudioFile());
                failedFileNames.add(pending.getAudioFile().getName());
                // 对于失败的文件，也记录到数据库，避免数据缺失
                try {
                    MusicMetadata metadata = (MusicMetadata) pending.getMetadata();
                    processedLogger.markFileAsProcessed(
                        pending.getAudioFile(),
                        // 失败行必须写哨兵值：即使已识别出真实 recordingId，也不能让它冒充成功记录
                        "EXCEPTION",
                        metadata.getArtist() != null ? metadata.getArtist() : "Unknown Artist",
                        metadata.getTitle() != null ? metadata.getTitle() : pending.getAudioFile().getName(),
                        albumInfo.getAlbumTitle(),
                        metadata.getReleaseGroupId()
                    );
                    log.info("已记录失败文件到数据库: {}", pending.getAudioFile().getName());
                } catch (Exception recordError) {
                    log.error("记录失败文件到数据库失败: {}", pending.getAudioFile().getName(), recordError);
                }
            } finally {
                cleanupPendingTemp(pending);
            }
        }
        } catch (Exception ignoredClose) {
            log.debug("关闭同批次防覆盖守卫异常: {}", ignoredClose.getMessage());
        }
        
        log.info("========================================");
        log.info("批量处理完成: 成功 {} 个, 失败 {} 个", successCount, failCount);
        if (!failedFiles.isEmpty()) {
            log.warn("失败文件列表:");
            for (File file : failedFiles) {
                log.warn("  - {}", file.getName());
            }
        }
        log.info("========================================");
        
        // 清除待处理列表
        folderAlbumCache.clearPendingFiles(folderPath);

        if (telegramNotificationService != null && !tagWriter.isOutputRootOverridden()
                && (autoSuccessCount > 0 || autoFailCount > 0)) {
            boolean notifySuccessActive = telegramNotificationService.isSuccessCategoryEnabled();
            FolderCompletionState folderState = (notifySuccessActive || autoFailCount > 0)
                ? inspectFolderCompletion(folderPath)
                : new FolderCompletionState(false, pendingFiles.size());
            TelegramNotificationService.ArchiveSource source = unresolvedAlbum
                ? TelegramNotificationService.ArchiveSource.SYNTHESIZED
                : TelegramNotificationService.ArchiveSource.MUSICBRAINZ;

            if (notifySuccessActive
                    && autoSuccessCount == 1
                    && autoFailCount == 0
                    && folderState.allDone()
                    && folderState.totalAudioFiles() == 1
                    && !telegramNotificationService.hasPendingAlbum(folderPath)) {
                String trackTitle = singleAutoMeta != null && singleAutoMeta.getTitle() != null && !singleAutoMeta.getTitle().isBlank()
                    ? singleAutoMeta.getTitle()
                    : (singleAutoFile != null ? singleAutoFile.getName() : albumInfo.getAlbumTitle());
                String trackArtist = singleAutoMeta != null && singleAutoMeta.getArtist() != null && !singleAutoMeta.getArtist().isBlank()
                    ? singleAutoMeta.getArtist() : albumInfo.getAlbumArtist();
                telegramNotificationService.notifyLooseTrackSuccess(
                    trackTitle, trackArtist, albumInfo.getAlbumTitle(), source, false);
            } else {
                if (notifySuccessActive) {
                    telegramNotificationService.recordAlbumTrackOutcome(
                        folderPath,
                        albumInfo.getAlbumTitle(),
                        albumInfo.getAlbumArtist(),
                        source,
                        autoSuccessCount,
                        autoFailCount,
                        folderState.allDone(),
                        false
                    );
                }
                if (autoSuccessCount == 0 && autoFailCount > 0 && folderState.allDone()) {
                    String folderName = folderPath != null ? new File(folderPath).getName() : "Unknown";
                    telegramNotificationService.notifyProcessingException(
                        folderName,
                        folderPath,
                        new java.io.IOException("Failed to archive " + autoFailCount + " track(s)")
                    );
                }
            }
        }

        return new BatchProcessResult(successCount, failedFileNames, writtenTargetPaths);
    }
    
    /**
     * 当专辑无法确定时的处理
     *
     * 关键修复：以前这里会拿「某一首歌识别出的专辑」当作整张专辑强行写入，
     * 导致一张 MusicBrainz 未收录的精选集被整个归到第一首歌所属的旧专辑下。
     * 现在改为：不猜。保留每首歌已经查准的曲目级信息，专辑信息用文件夹名/原标签合成。
     */
    @Deprecated
    public void forceProcessPendingFiles(String folderPath, FolderAlbumCache.AlbumIdentificationInfo bestGuess) {
        // bestGuess 已不再使用：以前拿它当「最佳猜测专辑」正是错误归档的根源。
        processPendingFilesAsUnresolvedAlbum(folderPath);
    }

    /** 入队失败时的占位结果：文件仍然留在 pending 里，什么都没写 */
    private static final BatchProcessResult QUEUED_FOR_REVIEW = BatchProcessResult.empty();

    /**
     * 按「专辑未确定」处理待处理文件
     *
     * 适用场景：MusicBrainz 里根本没有这张专辑（典型例子：新发行的精选集）。
     * 此时：
     *   - 每首歌的歌名/歌手/作曲/作词 都是指纹识别出来的，是准确的 → 保留
     *   - 缺的只是「专辑名」→ 用原文件标签或文件夹名合成
     *   - 专辑艺术家如果不一致 → 写 Various Artists（否则 Plex/Emby 会把一张精选集拆成一堆单曲专辑）
     */
    public BatchProcessResult processPendingFilesAsUnresolvedAlbum(String folderPath) {
        return processPendingFilesAsUnresolvedAlbum(folderPath, true);
    }

    /**
     * @param allowReviewQueue 是否允许进入「待人工确认」队列。
     *        人工已经在面板上选择了「按 MB 未收录归档」时必须传 false，
     *        否则会把刚刚取出的条目又塞回队列，形成死循环。
     */
    public BatchProcessResult processPendingFilesAsUnresolvedAlbum(String folderPath, boolean allowReviewQueue) {
        List<FolderAlbumCache.PendingFile> pendingFiles = folderAlbumCache.getPendingFiles(folderPath);

        if (pendingFiles == null || pendingFiles.isEmpty()) {
            log.warn("文件夹没有待处理文件: {}", folderPath);
            return BatchProcessResult.empty();
        }

        // 专辑已锁定但因缺少封面暂缓自动写入：收齐后统一按锁定专辑入「缺少封面」队列
        if (allowReviewQueue && folderAlbumCache.isFolderCoverMissing(folderPath)) {
            FolderAlbumCache.CachedAlbumInfo locked = folderAlbumCache.peekFolderAlbum(folderPath);
            if (locked != null) {
                return processPendingFilesWithAlbum(folderPath, locked, false, null, true);
            }
            folderAlbumCache.clearFolderCoverMissing(folderPath);
        }

        // 锁定专辑缺曲：单独处理。
        // allowReviewQueue=false 表示人工已在面板上选择「按未收录归档」，此时走原来的合成信息归档。
        FolderAlbumCache.MissingTracksInfo missing = folderAlbumCache.getMissingTracksInfo(folderPath);
        if (missing != null && allowReviewQueue) {
            return processPendingFilesWithMissingTracks(folderPath, pendingFiles, missing);
        }

        FolderAlbumCache.CachedAlbumInfo synthesized = buildUnresolvedAlbumInfo(folderPath, pendingFiles);

        // 阶段六 #18：开启人工确认时，不再直接落盘，而是进入可跨重启的待确认队列。
        // 关键：此时文件仍未被写标签 / 改名 / 移动，人工选定后才真正执行。
        if (allowReviewQueue && reviewQueueService != null && config.isReviewEnabled()) {
            int filesWithTrackMetadata = 0;
            for (FolderAlbumCache.PendingFile pending : pendingFiles) {
                MusicMetadata md = (MusicMetadata) pending.getMetadata();
                if (md != null && md.getTitle() != null && !md.getTitle().trim().isEmpty()) {
                    filesWithTrackMetadata++;
                }
            }
            double unified = com.lux032.musicautotagger.util.ConfidenceModel
                .unresolvedAlbumConfidence(filesWithTrackMetadata, pendingFiles.size());

            com.lux032.musicautotagger.util.ConfidenceModel.Decision decision =
                com.lux032.musicautotagger.util.ConfidenceModel.decide(unified);

            if (decision == com.lux032.musicautotagger.util.ConfidenceModel.Decision.PENDING_REVIEW) {
                // 关键（审查 #3）：入队必须**确认落盘成功**才能清空内存 pending。
                // 否则会出现：JSON 里没有这个条目 + 内存队列也清了 = 任务直接丢失。
                ReviewItem queued = reviewQueueService.enqueue(
                    folderPath,
                    pendingFiles,
                    synthesized,
                    folderAlbumCache.getFolderCandidates(folderPath),
                    folderAlbumCache.getFolderDurationSequence(folderPath),
                    "专辑无法在 MusicBrainz 中确定（候选覆盖率不足 / 时长序列不匹配）",
                    unified,
                    folderAlbumCache.getFolderDiagnosis(folderPath)
                );

                if (queued != null) {
                    // 标记 unresolved：同目录后续文件不得再去匹配旧专辑
                    folderAlbumCache.markFolderUnresolved(folderPath);
                    // pending 已转移到待确认队列（含转码暂存文件的接管），不能再留在内存队列里，
                    // 否则关机 flush 会把它们又写一遍
                    folderAlbumCache.clearPendingFiles(folderPath);
                    return QUEUED_FOR_REVIEW;
                }

                log.error("待确认队列落盘失败，为避免任务丢失，改为按「专辑未确定」直接归档（pending 保留）");
                LogCollector.addLog("ERROR", "待确认队列落盘失败，已回退为直接归档");
            } else if (decision == com.lux032.musicautotagger.util.ConfidenceModel.Decision.REJECT) {
                // Decision.REJECT（几乎无有效元数据）：绝不直接落盘污染输出库，转交失败处置管线
                log.warn("曲目级元数据覆盖率过低（统一置信度 {}，决策 REJECT），拒绝直接归档，转交失败处置: {}",
                    String.format("%.2f", unified), new File(folderPath).getName());
                LogCollector.addLog("WARN", "元数据覆盖率过低，已转交失败处置而非直接归档: " + new File(folderPath).getName());
                folderAlbumCache.markFailureHandoff(folderPath);
                File albumRootDir = new File(folderPath);
                if (failedFileHandler != null) {
                    failedFileHandler.handleAlbumFileFailed(pendingFiles.get(0).getAudioFile(), albumRootDir);
                } else if (processedLogger != null) {
                    for (FolderAlbumCache.PendingFile pf : pendingFiles) {
                        try {
                            processedLogger.markFileAsProcessed(
                                pf.getAudioFile(),
                                "FAILED",
                                "元数据覆盖率过低 (REJECT)",
                                pf.getAudioFile().getName(),
                                synthesized.getAlbumTitle() != null ? synthesized.getAlbumTitle() : "Unknown Album"
                            );
                        } catch (Exception ignored) {
                        }
                    }
                }
                discardPendingFiles(folderPath);
                return BatchProcessResult.empty();
            }
        }

        log.warn("========================================");
        log.warn("⚠ 专辑无法在 MusicBrainz 中确定，按「专辑未确定」处理");
        log.warn("  文件夹: {}", new File(folderPath).getName());
        log.warn("  合成专辑名: {}", synthesized.getAlbumTitle());
        log.warn("  合成专辑艺术家: {}", synthesized.getAlbumArtist());
        log.warn("  曲目级信息（歌名/歌手/作曲/作词）仍使用指纹识别结果，是准确的");
        log.warn("========================================");
        LogCollector.addLog("WARN", "专辑未确定，已用文件夹名合成专辑信息: " + synthesized.getAlbumTitle());

        // 关键：只标记 unresolved，**不把合成结果写入普通专辑缓存**。
        //
        // 合成的专辑信息是未经验证的，一旦写入 folderAlbumCache，
        // 同目录后续新增的文件会把它当成「已锁定的专辑」走普通分支，导致：
        //   1) 不再设置 clearReleaseDate → 旧专辑年份在增量文件上重新残留
        //   2) 不再重算专辑艺术家 → 新增其他艺术家的曲目时仍沿用旧值，不会降为 Various Artists
        //
        // 不写缓存后，后续文件会重新进入 pending 并由 isFolderUnresolved() 拦住专辑匹配，
        // 收齐后重新合成（年份再次被清除、艺术家基于当前批次重算）。
        folderAlbumCache.markFolderUnresolved(folderPath);

        return processPendingFilesWithAlbum(folderPath, synthesized, true);
    }

    /**
     * 锁定专辑缺曲的文件夹。
     *
     * <ul>
     *   <li>开启人工确认：整个文件夹进入待确认（「锁定专辑缺曲」Tab），不走置信度分流——
     *       缺曲必须由人决定；</li>
     *   <li>关闭人工确认（或入队失败）：按最接近的版本归档，对上的用该版本的曲目位置，
     *       对不上的作为附加曲目放进同一专辑目录。</li>
     * </ul>
     */
    private BatchProcessResult processPendingFilesWithMissingTracks(String folderPath,
                                                                    List<FolderAlbumCache.PendingFile> pendingFiles,
                                                                    FolderAlbumCache.MissingTracksInfo missing) {
        if (reviewQueueService != null && config.isReviewEnabled()) {
            FolderAlbumCache.CachedAlbumInfo synthesized = buildUnresolvedAlbumInfo(folderPath, pendingFiles);
            ReviewItem queued = reviewQueueService.enqueueMissingTracks(
                folderPath,
                pendingFiles,
                synthesized,
                folderAlbumCache.getFolderCandidates(folderPath),
                folderAlbumCache.getFolderDurationSequence(folderPath),
                missing);
            if (queued != null) {
                folderAlbumCache.markFolderUnresolved(folderPath);
                folderAlbumCache.clearPendingFiles(folderPath);
                log.warn("锁定专辑缺曲，整个文件夹已进入待确认: {} ({} 个文件)",
                    new File(folderPath).getName(), pendingFiles.size());
                return QUEUED_FOR_REVIEW;
            }
            log.error("缺曲条目入队失败，为避免任务丢失，改为按最接近的版本自动归档");
            LogCollector.addLog("ERROR", "缺曲条目入队失败，已按最接近的版本自动归档: " + new File(folderPath).getName());
        }
        return processPendingFilesWithClosestRelease(folderPath, pendingFiles, missing);
    }

    /** 按最接近的版本归档：对上的用版本曲目位置，对不上的作为附加曲目 */
    private BatchProcessResult processPendingFilesWithClosestRelease(String folderPath,
                                                                     List<FolderAlbumCache.PendingFile> pendingFiles,
                                                                     FolderAlbumCache.MissingTracksInfo missing) {
        log.warn("未启用人工确认：按最接近的版本「{}」归档，不在该版本中的曲目作为附加曲目",
            missing.getAlbumTitle());
        LogCollector.addLog("WARN", "锁定专辑缺曲，已按最接近的版本归档（缺失曲目作为附加曲目）: "
            + missing.getAlbumTitle());

        LockedReleaseTrackResolver resolver = new LockedReleaseTrackResolver(musicBrainzClient);
        for (FolderAlbumCache.PendingFile pending : pendingFiles) {
            MusicMetadata metadata = (MusicMetadata) pending.getMetadata();
            if (metadata == null) continue;
            LockedReleaseTrackResolver.Resolution resolution = resolver.resolve(
                metadata, metadata.getDuration(), missing.getReleaseId(), missing.getReleaseGroupId(),
                missing.getAlbumTitle(), missing.getAlbumArtist(), missing.getReleaseType(), missing.isCompilation());
            pending.setMetadata(resolution.getMetadata());
        }

        FolderAlbumCache.CachedAlbumInfo albumInfo = new FolderAlbumCache.CachedAlbumInfo(
            missing.getReleaseGroupId(),
            missing.getReleaseId(),
            missing.getAlbumTitle(),
            missing.getAlbumArtist(),
            missing.getReleaseTrackCount(),
            missing.getReleaseDate() != null ? missing.getReleaseDate() : "",
            missing.getReleaseType(),
            missing.isCompilation(),
            0.0,
            FolderAlbumCache.CacheSource.UNKNOWN
        );
        return processPendingFilesWithAlbum(folderPath, albumInfo, false);
    }

    /**
     * 合成「专辑未确定」时的专辑信息
     */
    private FolderAlbumCache.CachedAlbumInfo buildUnresolvedAlbumInfo(
            String folderPath, List<FolderAlbumCache.PendingFile> pendingFiles) {

        // 1. 专辑名：优先用「原文件标签」里的专辑名，否则用清洗后的文件夹名。
        //    注意：这里必须重新读取原文件标签，不能用 pending.getMetadata()。
        //    因为 pending 里是识别后的 detailedMetadata，而 mergeMetadata() 只会保留
        //    composer / lyricist / lyrics / genres，并不会保留源文件的 album，
        //    在 allowAlbumGuess=false 时 md.getAlbum() 几乎恒为 null。
        Map<String, Integer> albumVotes = new HashMap<>();
        Set<String> individualArtists = new LinkedHashSet<>();
        Set<String> displayArtists = new LinkedHashSet<>();
        int filesWithRecognizedArtist = 0;

        for (FolderAlbumCache.PendingFile pending : pendingFiles) {
            // 专辑名：从原文件标签读
            try {
                MusicMetadata originalTags = tagWriter.readTags(pending.getAudioFile());
                if (originalTags != null) {
                    String album = originalTags.getAlbum();
                    if (isMeaningfulAlbumName(album)) {
                        albumVotes.merge(album.trim(), 1, Integer::sum);
                    }
                }
            } catch (Exception e) {
                log.debug("读取原文件标签失败: {} - {}", pending.getAudioFile().getName(), e.getMessage());
            }

            // 艺术家：用识别后的元数据（指纹识别结果比原标签准）
            MusicMetadata md = (MusicMetadata) pending.getMetadata();
            if (md != null) {
                ensureTrackStructuredArtists(md);
                String artist = md.getAlbumArtist() != null ? md.getAlbumArtist() : md.getArtist();
                if (artist != null && !artist.trim().isEmpty()) {
                    String trimmed = artist.trim();
                    displayArtists.add(trimmed);
                    if (md.getAlbumArtists() != null && !md.getAlbumArtists().isEmpty()) {
                        individualArtists.addAll(ArtistCreditSupport.cleanNames(md.getAlbumArtists()));
                    } else if (md.getAlbumArtist() == null && md.getArtists() != null && !md.getArtists().isEmpty()) {
                        individualArtists.addAll(ArtistCreditSupport.cleanNames(md.getArtists()));
                    } else if (!ArtistCreditSupport.looksComposite(trimmed)) {
                        individualArtists.add(trimmed);
                    } else if (artistSplitter != null) {
                        LlmArtistSplitter.SplitResult split = artistSplitter.split(trimmed);
                        if (split.hasStructuredArtists()) {
                            individualArtists.addAll(split.artists());
                        } else {
                            individualArtists.add(trimmed);
                        }
                    } else {
                        individualArtists.add(trimmed);
                    }
                    filesWithRecognizedArtist++;
                }
            }
        }

        // 避免「一票原标签」压过文件夹名：
        // 分母用**全部待处理文件数**而非「能读出标签的文件数」，
        // 否则 10 个文件中只有 2 个能读出标签时，2/2 = 100% 会让两个文件决定整张专辑的名字。
        String albumTitle = null;
        String mostVotedAlbum = pickMostVoted(albumVotes);
        if (mostVotedAlbum != null) {
            int votes = albumVotes.get(mostVotedAlbum);
            int denominator = Math.max(1, pendingFiles.size());
            int requiredVotes = (int) Math.ceil(denominator * 0.6);
            // 多文件发行至少需要 2 票，避免单个文件的脏标签决定整张专辑
            if (denominator >= 2) {
                requiredVotes = Math.max(2, requiredVotes);
            }
            if (votes >= requiredVotes) {
                albumTitle = mostVotedAlbum;
                log.info("使用原文件标签中的专辑名: {} ({}/{} 个文件一致)",
                    albumTitle, votes, denominator);
            } else {
                log.info("原标签专辑名「{}」仅 {}/{} 个文件一致（需 {}），改用文件夹名",
                    mostVotedAlbum, votes, denominator, requiredVotes);
            }
        }

        if (albumTitle == null) {
            albumTitle = cleanFolderName(new File(folderPath).getName());
            log.info("使用清洗后的文件夹名作为专辑名: {}", albumTitle);
        }
        if (albumTitle == null || albumTitle.trim().isEmpty()) {
            albumTitle = "Unknown Album";
        }

        // 2. 专辑艺术家：只有当所有文件的艺术家一致时才用它，否则 Various Artists
        //    这一步很关键：精选集里每首歌艺术家都不同，
        //    如果不写 Various Artists，Plex/Emby 会把一张专辑拆成 N 个单曲专辑。
        //    注意：不能只看「不同艺术家的个数是否为 1」——
        //    如果 10 个文件里只有 1 个识别出了艺术家，其余 9 个缺失，
        //    artistVotes.size() 也是 1，会被误判为「全专辑艺术家一致」。
        boolean allFilesHaveArtist = (filesWithRecognizedArtist == pendingFiles.size());
        String albumArtist;
        List<String> albumArtists = null;
        if (allFilesHaveArtist && displayArtists.size() == 1 && !albumArtistPolicy.shouldCollapse()) {
            albumArtist = displayArtists.iterator().next();
            if (!individualArtists.isEmpty()
                && !(individualArtists.size() == 1 && ArtistCreditSupport.looksComposite(albumArtist))) {
                albumArtists = List.copyOf(individualArtists);
            }
        } else {
            albumArtist = albumArtistPolicy.collapseOrJoin(
                new ArrayList<>(individualArtists), allFilesHaveArtist);
            if (!albumArtistPolicy.shouldCollapse() && allFilesHaveArtist && !individualArtists.isEmpty()
                && !(individualArtists.size() == 1 && ArtistCreditSupport.looksComposite(albumArtist))) {
                albumArtists = List.copyOf(individualArtists);
            }
        }
        log.info("合成未收录专辑艺术家: {}（识别 {}/{}，独立艺术家 {}）",
            albumArtist, filesWithRecognizedArtist, pendingFiles.size(), individualArtists.size());

        FolderAlbumCache.CachedAlbumInfo synthesized = new FolderAlbumCache.CachedAlbumInfo(
            null,   // releaseGroupId - MusicBrainz 没有这张专辑
            null,   // releaseId
            albumTitle,
            albumArtist,
            pendingFiles.size(),
            "",     // releaseDate - 宁可留空，也不用旧专辑的年份
            0.0,    // 置信度 0：表示未经验证
            FolderAlbumCache.CacheSource.UNKNOWN
        );
        synthesized.setAlbumArtists(albumArtists);
        return synthesized;
    }

    private void ensureTrackStructuredArtists(MusicMetadata md) {
        if (md == null || md.getArtist() == null || md.getArtist().isBlank()) {
            return;
        }
        if (md.getArtists() != null && !md.getArtists().isEmpty()) {
            return;
        }
        if (artistSplitter != null) {
            LlmArtistSplitter.SplitResult split = artistSplitter.split(md.getArtist());
            if (split.hasStructuredArtists()) {
                ArtistCreditSupport.applyTrackArtistCredit(md, md.getArtist(), split.artists());
            }
        }
    }

    /**
     * 专辑名是否有意义（过滤常见占位值）
     */
    private boolean isMeaningfulAlbumName(String album) {
        if (album == null || album.trim().isEmpty()) {
            return false;
        }
        String normalized = album.trim().toLowerCase();
        if (normalized.equals("unknown album") || normalized.equals("unknown")
            || normalized.equals("various") || normalized.equals("various artists")
            || normalized.equals("untitled") || normalized.equals("no album")
            || normalized.equals("未知专辑") || normalized.equals("未命名专辑")) {
            return false;
        }
        // "Track 01" / "CD1" / 纯数字 等占位值
        if (normalized.matches("^(track|cd|disc)\\s*\\d+$") || normalized.matches("^\\d+$")) {
            return false;
        }
        return true;
    }

    private String pickMostVoted(Map<String, Integer> votes) {
        String best = null;
        int bestCount = 0;
        for (Map.Entry<String, Integer> e : votes.entrySet()) {
            if (e.getValue() > bestCount) {
                bestCount = e.getValue();
                best = e.getKey();
            }
        }
        return best;
    }

    /**
     * 清洗文件夹名，得到一个像样的专辑名
     * 例："[2024.01.01] Best of XXX [FLAC][VIZL-1777]" -> "Best of XXX"
     */
    private String cleanFolderName(String folderName) {
        if (folderName == null || folderName.trim().isEmpty()) {
            return "Unknown Album";
        }

        String cleaned = folderName;
        // 去掉方括号/圆括号包裹的发行编号、格式标记、日期等
        cleaned = cleaned.replaceAll("\\[[^\\]]*\\]", " ");
        cleaned = cleaned.replaceAll("\\([^\\)]*\\)", " ");
        cleaned = cleaned.replaceAll("\\{[^\\}]*\\}", " ");
        // 去掉常见的格式/采集标记
        cleaned = cleaned.replaceAll("(?i)\\b(FLAC|ALAC|WAV|MP3|APE|DSD|SACD|Hi-?Res|24bit|16bit|\\d{2,3}kHz|WEB|CD\\d*|Disc\\s*\\d+)\\b", " ");
        // 去掉首尾的分隔符和多余空白
        cleaned = cleaned.replaceAll("[\\s_\\-~\u2013\u2014]+$", "");
        cleaned = cleaned.replaceAll("^[\\s_\\-~\u2013\u2014]+", "");
        cleaned = cleaned.replaceAll("\\s+", " ").trim();

        if (cleaned.isEmpty()) {
            // 全被清洗掉了，退回原始文件夹名
            return folderName.trim();
        }
        return cleaned;
    }
    
    /**
     * 关闭前处理所有待处理文件
     * 避免程序关闭时待处理队列中的文件丢失
     */
    public void processAllPendingFilesBeforeShutdown() {
        Set<String> foldersWithPending = folderAlbumCache.getFoldersWithPendingFiles();

        if (foldersWithPending.isEmpty()) {
            log.info(I18nUtil.getMessage("app.no.pending.files"));
            return;
        }

        log.info("========================================");
        log.info(I18nUtil.getMessage("app.process.pending.files"), foldersWithPending.size());
        log.info("========================================");

        for (String folderPath : foldersWithPending) {
            List<FolderAlbumCache.PendingFile> pendingFiles = folderAlbumCache.getPendingFiles(folderPath);
            if (pendingFiles == null || pendingFiles.isEmpty()) {
                continue;
            }

            log.info("处理文件夹: {} ({} 个待处理文件)", new File(folderPath).getName(), pendingFiles.size());

            boolean allCollected = hasCollectedAllUnprocessedInFolder(folderPath, pendingFiles);

            // 检查是否已有缓存的专辑信息
            FolderAlbumCache.CachedAlbumInfo cachedAlbum = folderAlbumCache.getFolderAlbum(folderPath, pendingFiles.size());

            if (cachedAlbum != null) {
                // 有缓存的专辑信息，使用它处理
                log.info("使用缓存的专辑信息: {}", cachedAlbum.getAlbumTitle());
                BatchProcessResult res = processPendingFilesWithAlbum(
                    folderPath, cachedAlbum, false, null, true, allCollected);
                if (res != null && res.isDeferringForMissingCover()) {
                    log.info("关闭前文件夹「{}」尚未收齐且缺少封面，保留监控目录原文件留待下次启动完整处理",
                        new File(folderPath).getName());
                    discardPendingFiles(folderPath);
                    folderAlbumCache.clearFolderCoverMissing(folderPath);
                }
            } else {
                // 关键修复：以前这里会「拿第一个文件的专辑当整张专辑」，
                // 导致精选集被整个归到第一首歌所属的旧专辑下。现在改为不猜。
                FolderAlbumCache.PendingFile firstPending = pendingFiles.get(0);
                MusicMetadata metadata = (MusicMetadata) firstPending.getMetadata();

                if (metadata != null) {
                    if (!allCollected && reviewQueueService != null && config != null
                        && (config.isReviewEnabled() || config.isCoverMissingRequireReview())) {
                        log.info("关闭前文件夹「{}」尚未收齐 ({} 首已缓存)，保留监控目录原文件留待下次启动完整识别",
                            new File(folderPath).getName(), pendingFiles.size());
                        discardPendingFiles(folderPath);
                    } else {
                        processPendingFilesAsUnresolvedAlbum(folderPath);
                    }
                } else {
                    // 元数据也没有，直接写入每个文件自己的元数据
                    log.warn("无法确定专辑信息，直接写入每个文件自己的元数据");
                    for (FolderAlbumCache.PendingFile pending : pendingFiles) {
                        try {
                            MusicMetadata fileMetadata = (MusicMetadata) pending.getMetadata();
                            File processingFile = pending.getProcessingFile() != null ? pending.getProcessingFile() : pending.getAudioFile();
                            processAndWriteFile(processingFile, pending.getAudioFile(), fileMetadata, pending.getCoverArtData(), false);
                        } catch (Exception e) {
                            log.error("关闭前处理文件失败: {}", pending.getAudioFile().getName(), e);
                            // 关键修复：记录失败文件到数据库，避免文件"静默丢失"
                            try {
                                processedLogger.markFileAsProcessed(
                                    pending.getAudioFile(),
                                    "FAILED",
                                    "关闭前处理失败: " + e.getClass().getSimpleName(),
                                    pending.getAudioFile().getName(),
                                    "Unknown Album"
                                );
                                log.info("已将关闭前失败文件记录到数据库: {}", pending.getAudioFile().getName());
                            } catch (Exception recordError) {
                                log.error("记录关闭前失败文件到数据库失败: {} - {}", pending.getAudioFile().getName(), recordError.getMessage());
                            }
                        } finally {
                            cleanupPendingTemp(pending);
                        }
                    }
                    folderAlbumCache.clearPendingFiles(folderPath);
                }
            }
        }

        log.info("========================================");
        log.info("关闭前待处理文件处理完成");
        log.info("========================================");
    }
    
    /**
     * 添加待处理文件到专辑缓存
     */
    /**
     * 加入待处理文件。文件夹已整体交给失败管线时拒绝加入并返回 false，
     * 避免与失败 / 部分识别管线重复处理同一批文件。
     */
    public boolean addPendingFile(String folderPath, File audioFile, File processingFile, java.nio.file.Path tempDirectory,
                               MusicMetadata metadata, byte[] coverArtData) {
        synchronized (folderAlbumCache.folderLock(folderPath)) {
            if (folderAlbumCache.isFailureHandoff(folderPath)) {
                log.warn("文件夹已交给失败管线，不再加入待处理: {}", audioFile.getName());
                return false;
            }
            folderAlbumCache.addPendingFileIfAbsent(folderPath, audioFile, processingFile, tempDirectory, metadata, coverArtData);
            return true;
        }
    }
    
    /**
     * 尝试确定专辑并返回结果
     */
    public FolderAlbumCache.CachedAlbumInfo tryDetermineAlbum(String folderPath, String fileName, 
                                                              int musicFilesInFolder, 
                                                              FolderAlbumCache.AlbumIdentificationInfo albumInfo) {
        return folderAlbumCache.addSample(folderPath, fileName, musicFilesInFolder, albumInfo);
    }

    /**
     * 尝试确定专辑（携带剩余未处理文件数）
     *
     * @param remainingUnprocessedCount 文件夹内尚未处理的音乐文件总数，
     *        用于正确计算本次运行能收集到多少样本（不能用 pending 队列长度代替）
     */
    public FolderAlbumCache.CachedAlbumInfo tryDetermineAlbum(String folderPath, String fileName,
                                                              int musicFilesInFolder,
                                                              FolderAlbumCache.AlbumIdentificationInfo albumInfo,
                                                              int remainingUnprocessedCount) {
        return folderAlbumCache.addSample(folderPath, fileName, musicFilesInFolder, albumInfo, remainingUnprocessedCount);
    }

    public FolderAlbumCache.CachedAlbumInfo tryDetermineAlbum(String folderPath, String fileName,
                                                              int musicFilesInFolder,
                                                              FolderAlbumCache.AlbumIdentificationInfo albumInfo,
                                                              int remainingUnprocessedCount,
                                                              boolean musicFilesCountReliable) {
        return folderAlbumCache.addSample(folderPath, fileName, musicFilesInFolder, albumInfo,
            remainingUnprocessedCount, musicFilesCountReliable);
    }
    
    /**
     * 获取待处理文件数量
     */
    public int getPendingFileCount(String folderPath) {
        return folderAlbumCache.getPendingFileCount(folderPath);
    }
    
    /**
     * 获取已缓存的专辑信息
     */
    public FolderAlbumCache.CachedAlbumInfo getCachedAlbum(String folderPath, int musicFilesInFolder) {
        return folderAlbumCache.getFolderAlbum(folderPath, musicFilesInFolder);
    }

    public FolderAlbumCache.CachedAlbumInfo getCachedAlbum(String folderPath, int musicFilesInFolder,
                                                            boolean musicFilesCountReliable) {
        return folderAlbumCache.getFolderAlbum(folderPath, musicFilesInFolder, musicFilesCountReliable);
    }
    
    /**
     * 设置文件夹专辑缓存
     */
    public void setFolderAlbum(String folderPath, FolderAlbumCache.CachedAlbumInfo albumInfo) {
        folderAlbumCache.setFolderAlbum(folderPath, albumInfo);
    }

    /**
     * 按文件夹当前锁定的专辑写入一个文件：授权检查与写入在同一把文件夹锁内完成。
     * 锁定可能发生在收集中途（后来的文件快速锁定 / 其他来源锁定），
     * 此时先按同一专辑写出已积压的待处理文件，否则它们会一直挂到关机。
     *
     * @return -1 表示文件夹已被判为未确定 / 缺曲、未写入；否则为一并写出的积压文件数
     */
    public int writeWithFolderLock(String folderPath, File processingFile, File originalFile,
                                   MusicMetadata metadata, byte[] coverArtData, boolean isQuickScanMode) {
        synchronized (folderAlbumCache.folderLock(folderPath)) {
            if (!folderAlbumCache.isAutomaticWriteAllowed(folderPath)) {
                return -1;
            }
            int flushed = 0;
            FolderAlbumCache.CachedAlbumInfo lockedInfo = folderAlbumCache.peekFolderAlbum(folderPath);
            int pendingCount = getPendingFileCount(folderPath);
            if (lockedInfo != null && pendingCount > 0) {
                log.info("专辑在收集中途锁定，先写出已积压的 {} 个待处理文件: {}",
                    pendingCount, lockedInfo.getAlbumTitle());
                // 绝不把单曲可能带有的旧封面当作 explicitCoverArt 传入，避免跳过 CAA 并污染全专辑封面缓存
                BatchProcessResult batchResult = processPendingFilesWithAlbum(
                    folderPath, lockedInfo, false, null, CoverPolicy.AUTO, true, false);
                if (batchResult != null
                    && (batchResult.isDeferringForMissingCover() || batchResult.isQueuedForMissingCover())) {
                    return -1;
                }
                flushed = pendingCount;
            }
            applyLockedReleaseTags(lockedInfo, metadata);
            boolean written = processAndWriteFile(processingFile, originalFile, metadata, coverArtData, isQuickScanMode);
            if (telegramNotificationService != null && !tagWriter.isOutputRootOverridden()
                    && telegramNotificationService.isSuccessNotificationActive()) {
                String albumTitle = lockedInfo != null && lockedInfo.getAlbumTitle() != null && !lockedInfo.getAlbumTitle().isBlank()
                    ? lockedInfo.getAlbumTitle()
                    : (metadata != null ? metadata.getAlbum() : null);
                String albumArtist = lockedInfo != null && lockedInfo.getAlbumArtist() != null && !lockedInfo.getAlbumArtist().isBlank()
                    ? lockedInfo.getAlbumArtist()
                    : (metadata != null ? metadata.getAlbumArtist() : null);
                boolean hasMbProvenance = lockedInfo != null
                    && lockedInfo.getReleaseGroupId() != null && !lockedInfo.getReleaseGroupId().isBlank();
                TelegramNotificationService.ArchiveSource lockedSource = hasMbProvenance
                    ? TelegramNotificationService.ArchiveSource.MUSICBRAINZ : null;
                FolderCompletionState state = inspectFolderCompletion(folderPath);
                telegramNotificationService.recordAlbumTrackOutcome(
                    folderPath,
                    albumTitle,
                    albumArtist,
                    lockedSource,
                    written ? 1 : 0,
                    written ? 0 : 1,
                    state.allDone()
                );
            }
            return flushed;
        }
    }

    private record FolderCompletionState(boolean allDone, int totalAudioFiles) { }

    private FolderCompletionState inspectFolderCompletion(String folderPath) {
        if (folderPath == null || config == null) {
            return new FolderCompletionState(true, 0);
        }
        File folder = new File(folderPath);
        if (!folder.isDirectory()) {
            return new FolderCompletionState(true, 0);
        }
        FileSystemUtils fsUtils = new FileSystemUtils(config);
        List<File> albumFiles = new ArrayList<>();
        fsUtils.collectAudioFilesForMarking(folder, albumFiles);
        if (albumFiles.isEmpty()) {
            return new FolderCompletionState(true, 0);
        }
        for (File f : albumFiles) {
            if (processedLogger == null || !processedLogger.isFileProcessed(f)) {
                return new FolderCompletionState(false, albumFiles.size());
            }
        }
        return new FolderCompletionState(true, albumFiles.size());
    }

    private boolean hasCollectedAllUnprocessedInFolder(String folderPath, List<FolderAlbumCache.PendingFile> pendingFiles) {
        if (folderPath == null || pendingFiles == null || pendingFiles.isEmpty() || config == null) {
            return true;
        }
        File folder = new File(folderPath);
        if (!folder.isDirectory()) {
            return true;
        }
        FileSystemUtils fsUtils = new FileSystemUtils(config);
        File sampleAudio = pendingFiles.get(0).getAudioFile();
        if (sampleAudio != null && fsUtils.isLooseFileInMonitorRoot(sampleAudio)) {
            return true;
        }
        List<File> albumFiles = new ArrayList<>();
        fsUtils.collectAudioFilesForMarking(folder, albumFiles);
        if (albumFiles.isEmpty()) {
            return true;
        }
        int unprocessed = 0;
        for (File f : albumFiles) {
            if (processedLogger == null || !processedLogger.isFileProcessed(f)) {
                unprocessed++;
            }
        }
        return pendingFiles.size() >= unprocessed;
    }

    private void applyLockedReleaseTags(FolderAlbumCache.CachedAlbumInfo lockedInfo, MusicMetadata metadata) {
        if (lockedInfo == null || metadata == null || musicBrainzClient == null) {
            return;
        }
        if (lockedInfo.getReleaseGroupId() == null || lockedInfo.getReleaseGroupId().isEmpty()) {
            return;
        }
        String releaseId = lockedInfo.getReleaseId();
        if (releaseId == null || releaseId.isEmpty()) {
            releaseId = metadata.getReleaseId();
        }
        if (releaseId == null || releaseId.isEmpty()) {
            return;
        }
        if (lockedInfo.getAlbumArtist() != null && !lockedInfo.getAlbumArtist().isEmpty()) {
            metadata.setAlbumArtist(lockedInfo.getAlbumArtist());
        }
        metadata.setReleaseId(releaseId);
        boolean hasAuthoritativeDate = false;
        try {
            MusicBrainzClient.ReleaseTagBundle releaseTags = musicBrainzClient.fetchReleaseTagBundle(releaseId);
            if (releaseTags != null) {
                metadata.setClearAlbumLevelTags(true);
                releaseTags.applyTo(metadata);
                hasAuthoritativeDate = releaseTags.getReleaseDate() != null && !releaseTags.getReleaseDate().isBlank();
            }
        } catch (Exception e) {
            log.warn("获取锁定 Release 的专辑级标签失败，将保留当前元数据: {}", e.getMessage());
        }
        if (!hasAuthoritativeDate
            && lockedInfo.getReleaseDate() != null && !lockedInfo.getReleaseDate().isBlank()) {
            metadata.setReleaseDate(lockedInfo.getReleaseDate());
            metadata.setClearReleaseDate(false);
        }
    }

    /**
     * 判断待处理文件是否已经完整绑定到当前锁定的 Release（避免已解析条目重复反查，
     * 同时确保锁定前入队、仅带 recordingId 的曲目级元数据或旧版本附加曲目被正确补齐）。
     */
    private static boolean isBoundToLockedRelease(MusicMetadata md, String lockedReleaseId) {
        if (md == null || lockedReleaseId == null || lockedReleaseId.isBlank()) {
            return false;
        }
        if (!lockedReleaseId.equals(md.getReleaseId())) {
            return false;
        }
        if (md.isExtraTrack()) {
            return true;
        }
        return md.getDiscNo() != null && !md.getDiscNo().isBlank()
            && md.getTrackNo() != null && !md.getTrackNo().isBlank()
            && md.getReleaseTrackId() != null && !md.getReleaseTrackId().isBlank();
    }

    private static void resolvePendingAgainstLockedRelease(FolderAlbumCache.PendingFile pending,
                                                           MusicMetadata md,
                                                           LockedReleaseTrackResolver resolver,
                                                           FolderAlbumCache.CachedAlbumInfo albumInfo,
                                                           String lockedReleaseId,
                                                           java.util.Set<String> claimedPositions) {
        Integer duration = md.getDuration();
        if ((duration == null || duration <= 0)
            && md.getLocalPreciseDuration() != null && md.getLocalPreciseDuration() > 0) {
            duration = (int) Math.round(md.getLocalPreciseDuration());
        }
        LockedReleaseTrackResolver.Resolution resolution = resolver.resolve(md, duration,
            lockedReleaseId, albumInfo.getReleaseGroupId(),
            albumInfo.getAlbumTitle(), albumInfo.getAlbumArtist(),
            albumInfo.getReleaseType(), albumInfo.isCompilation(),
            claimedPositions);
        MusicMetadata resolved = resolution.getMetadata();
        if (resolved != null && !resolved.isExtraTrack()
            && resolved.getTrackNo() != null && !resolved.getTrackNo().isBlank()
            && (resolution.getMatchType() != MusicBrainzClient.TrackMatchType.UNAVAILABLE
                || lockedReleaseId.equals(resolved.getReleaseId()))) {
            recordClaimedPosition(claimedPositions, resolved);
        }
        pending.setMetadata(resolved);
    }

    private static void recordClaimedPosition(java.util.Set<String> claimedPositions, MusicMetadata md) {
        String disc = normalizeSlotNumber(md.getDiscNo(), "1");
        String track = normalizeSlotNumber(md.getTrackNo(), null);
        if (track != null && !track.isEmpty()) {
            claimedPositions.add(disc + ":" + track);
        }
    }

    private static String normalizeSlotNumber(String raw, String fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        String value = raw.trim();
        int slash = value.indexOf('/');
        if (slash >= 0) {
            value = value.substring(0, slash).trim();
        }
        if (value.isEmpty()) {
            return fallback;
        }
        try {
            return String.valueOf(Integer.parseInt(value));
        } catch (NumberFormatException ignored) {
            return value;
        }
    }

    /** 丢弃文件夹的待处理文件（整个文件夹已被失败管线接管或缓存重置时使用），并清理转码临时文件 */
    public void discardPendingFiles(String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            return;
        }
        List<FolderAlbumCache.PendingFile> snapshot;
        synchronized (folderAlbumCache.folderLock(folderPath)) {
            List<FolderAlbumCache.PendingFile> pending = folderAlbumCache.getPendingFiles(folderPath);
            if (pending == null || pending.isEmpty()) {
                return;
            }
            synchronized (pending) {
                snapshot = new ArrayList<>(pending);
            }
            folderAlbumCache.clearPendingFiles(folderPath);
        }
        log.warn("文件夹已交给失败管线或缓存重置，丢弃 {} 个待处理文件以避免重复处理: {}",
            snapshot.size(), new File(folderPath).getName());
        for (FolderAlbumCache.PendingFile p : snapshot) {
            cleanupPendingTemp(p);
        }
    }

    private void cleanupPendingTemp(FolderAlbumCache.PendingFile pending) {
        java.nio.file.Path tempDir = pending.getProcessingTempDir();
        if (tempDir == null) {
            return;
        }
        try {
            java.nio.file.Files.deleteIfExists(pending.getProcessingFile().toPath());
        } catch (java.io.IOException e) {
            log.debug("Failed to delete normalized temp file: {} - {}", pending.getProcessingFile().getAbsolutePath(), e.getMessage());
        }
        try {
            java.nio.file.Files.deleteIfExists(tempDir);
        } catch (java.io.IOException e) {
            log.debug("Failed to delete normalized temp dir: {} - {}", tempDir, e.getMessage());
        }
    }
}

