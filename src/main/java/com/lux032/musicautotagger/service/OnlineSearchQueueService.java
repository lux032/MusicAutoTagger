package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.util.I18nUtil;
import com.lux032.musicautotagger.web.SystemSuggestionCalculator;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 统一的 LLM 联网搜索后台队列。
 *
 * 收口三条原本割裂的搜索链路：
 *   1. 「重新识别」页触发的联网辅助识别（RECOVERY_MANUAL）
 *   2. 「待确认」页触发的联网增强搜索（REVIEW_MANUAL）
 *   3. 「锁定专辑缺曲」入队后的后台自动联网搜索（MISSING_TRACKS_AUTO）
 *
 * 调度特性：
 *   - 支持动态并发上限（1..3，读取 {@code config.getLlmWebSearchMaxConcurrency()}，默认 1 串行）
 *   - 手动任务（priority=1）优先于后台自动搜索（priority=2）；同优先级按入队顺序 FIFO
 *   - 显式区分 QUEUED / RUNNING / SUCCEEDED / FAILED / CANCELLED，并实时上报阶段进度
 *   - 支持置顶优先、移出等待队列、中止运行中任务（若第 1 轮已落盘则保留第 1 轮结果）、一键重试
 *   - 已完成/失败/中止的历史任务仅内存保留最近 50 条
 */
@Slf4j
public class OnlineSearchQueueService implements AutoCloseable {

    public static final int MAX_HISTORY = 50;
    public static final int PRIORITY_MANUAL = 1;
    public static final int PRIORITY_AUTO = 2;

    public enum Origin {
        REVIEW_MANUAL,
        RECOVERY_MANUAL,
        MISSING_TRACKS_AUTO,
        MISSING_COVER_MANUAL,
        MISSING_COVER_AUTO,
        MB_CREDITS_ENRICH
    }

    public enum Status {
        QUEUED,
        RUNNING,
        SUCCEEDED,
        FAILED,
        CANCELLED
    }

    private final MusicConfig config;
    private final ReviewQueueService reviewQueue;
    private final OnlineIdentificationService onlineIdentificationService;
    private volatile CoverSearchService coverSearchService;
    private volatile MusicBrainzCreditsEnrichmentService mbCreditsEnrichmentService;
    private final ExecutorService workers;
    private final Object lock = new Object();
    private final AtomicLong orderGenerator = new AtomicLong(1);
    private final AtomicInteger threadSeq = new AtomicInteger(1);

    private final List<SearchTask> queued = new ArrayList<>();
    private final List<SearchTask> running = new ArrayList<>();
    private final List<SearchTask> finished = new ArrayList<>();
    private final Map<String, SearchTask> tasksById = new LinkedHashMap<>();

    private volatile Supplier<List<Map<String, Object>>> recoveryOtherJobsSupplier;
    private volatile boolean closed;

    public OnlineSearchQueueService(MusicConfig config,
                                    ReviewQueueService reviewQueue,
                                    OnlineIdentificationService onlineIdentificationService) {
        this.config = config;
        this.reviewQueue = reviewQueue;
        this.onlineIdentificationService = onlineIdentificationService;
        this.workers = Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "llm-search-worker-" + threadSeq.getAndIncrement());
            t.setDaemon(true);
            return t;
        });
    }

    public void setRecoveryOtherJobsSupplier(Supplier<List<Map<String, Object>>> supplier) {
        this.recoveryOtherJobsSupplier = supplier;
    }

    public void setCoverSearchService(CoverSearchService coverSearchService) {
        this.coverSearchService = coverSearchService;
    }

    public void setMbCreditsEnrichmentService(MusicBrainzCreditsEnrichmentService service) {
        this.mbCreditsEnrichmentService = service;
    }

    public boolean isMbCreditsEnrichAvailable() {
        return mbCreditsEnrichmentService != null && isAvailable();
    }

    public boolean isCoverSearchAvailable() {
        return coverSearchService != null;
    }

    public boolean isAvailable() {
        return onlineIdentificationService != null && onlineIdentificationService.isAvailable();
    }

    public int getMaxConcurrency() {
        if (config == null) {
            return 1;
        }
        int configured = config.getLlmWebSearchMaxConcurrency();
        return Math.max(1, Math.min(3, configured));
    }

    /** 检查指定规范化路径当前是否正在排队或运行联网搜索 */
    public boolean isFolderActive(String canonicalPath) {
        if (canonicalPath == null) {
            return false;
        }
        synchronized (lock) {
            for (SearchTask task : running) {
                if (canonicalPath.equals(task.folderPath)) {
                    return true;
                }
            }
            for (SearchTask task : queued) {
                if (canonicalPath.equals(task.folderPath)) {
                    return true;
                }
            }
            return false;
        }
    }

    /** 检查指定待确认条目是否正在排队或运行联网搜索 */
    public boolean isReviewItemActive(String reviewItemId) {
        if (reviewItemId == null) {
            return false;
        }
        synchronized (lock) {
            for (SearchTask task : running) {
                if (reviewItemId.equals(task.reviewItemId)) {
                    return true;
                }
            }
            for (SearchTask task : queued) {
                if (reviewItemId.equals(task.reviewItemId)) {
                    return true;
                }
            }
            return false;
        }
    }

    // ==================== 入队入口 ====================

    public EnqueueResult enqueueReviewItem(String reviewItemId, boolean analyzeCover) throws IOException {
        if (closed) {
            throw new IOException("search.queue.closed");
        }
        if (!isAvailable()) {
            throw new IOException("llm.web.search.unavailable");
        }
        if (reviewQueue == null || reviewItemId == null || reviewItemId.isBlank()) {
            throw new IOException("item.not.found");
        }
        ReviewItem item = reviewQueue.get(reviewItemId);
        if (item == null) {
            throw new IOException("item.not.found");
        }
        if (item.getStatus() != ReviewItem.Status.PENDING_REVIEW) {
            throw new IOException("item.already.resolved");
        }
        String canonicalPath = canonicalPath(new File(item.getFolderPath()));
        int fileCount = item.getFiles() == null ? 0 : item.getFiles().size();
        String folderName = item.getFolderName() != null && !item.getFolderName().isBlank()
            ? item.getFolderName() : new File(item.getFolderPath()).getName();

        return enqueueInternal(
            Origin.REVIEW_MANUAL,
            PRIORITY_MANUAL,
            null,
            null,
            canonicalPath,
            item.getFolderPath(),
            folderName,
            item.getId(),
            fileCount,
            analyzeCover
        );
    }

    public EnqueueResult enqueueRecoveryTarget(String sourceType, String relativePath, File target,
                                               int fileCount, boolean analyzeCover) throws IOException {
        if (closed) {
            throw new IOException("search.queue.closed");
        }
        if (!isAvailable()) {
            throw new IOException("llm.web.search.unavailable");
        }
        if (target == null || !target.exists()) {
            throw new IOException("recovery.item.not.found");
        }
        String canonicalPath = canonicalPath(target);
        String folderName = relativePath != null && !relativePath.isBlank() ? relativePath : target.getName();
        return enqueueInternal(
            Origin.RECOVERY_MANUAL,
            PRIORITY_MANUAL,
            sourceType,
            relativePath,
            canonicalPath,
            target.getAbsolutePath(),
            folderName,
            null,
            fileCount,
            analyzeCover
        );
    }

    /**
     * 缺曲条目入队后的后台自动联网搜索。
     * 注意：不在这里标记 autoOnlineSearchTriggered，而是在任务真正开始执行时才认领，
     * 这样关机时还在排队的任务重启后依然会被补跑。
     */
    public EnqueueResult enqueueMissingTracksAuto(ReviewItem queuedItem) {
        if (closed || queuedItem == null || !isAvailable()) {
            return null;
        }
        if (config != null && !config.isReviewMissingTracksAutoOnlineSearch()) {
            return null;
        }
        if (queuedItem.getStatus() != ReviewItem.Status.PENDING_REVIEW
            || queuedItem.isAutoOnlineSearchTriggered()
            || queuedItem.getOnlineSearchedAt() > 0L) {
            return null;
        }
        String canonicalPath = canonicalPath(new File(queuedItem.getFolderPath()));
        int fileCount = queuedItem.getFiles() == null ? 0 : queuedItem.getFiles().size();
        String folderName = queuedItem.getFolderName() != null && !queuedItem.getFolderName().isBlank()
            ? queuedItem.getFolderName() : new File(queuedItem.getFolderPath()).getName();
        return enqueueInternal(
            Origin.MISSING_TRACKS_AUTO,
            PRIORITY_AUTO,
            null,
            null,
            canonicalPath,
            queuedItem.getFolderPath(),
            folderName,
            queuedItem.getId(),
            fileCount,
            false,
            null
        );
    }

    /** 「缺少封面」页面手动触发搜封面（本地/CAA + iTunes + AI 联网，高优先级）。 */
    public EnqueueResult enqueueMissingCover(String itemId, String customQuery) throws IOException {
        if (closed) {
            throw new IOException("search.queue.closed");
        }
        if (coverSearchService == null) {
            throw new IOException("cover.search.unavailable");
        }
        if (reviewQueue == null || itemId == null || itemId.isBlank()) {
            throw new IOException("item.not.found");
        }
        ReviewItem item = reviewQueue.get(itemId);
        if (item == null || item.effectiveKind() != ReviewItem.Kind.COVER_MISSING) {
            throw new IOException("item.not.found");
        }
        if (item.getStatus() != ReviewItem.Status.PENDING_REVIEW) {
            throw new IOException("item.already.resolved");
        }
        String canonicalPath = canonicalPath(new File(item.getFolderPath()));
        int fileCount = item.getFiles() == null ? 0 : item.getFiles().size();
        String label = item.getMissingCover() != null && item.getMissingCover().getAlbumTitle() != null
            && !item.getMissingCover().getAlbumTitle().isBlank()
            ? item.getMissingCover().getAlbumTitle()
            : (item.getFolderName() != null && !item.getFolderName().isBlank()
                ? item.getFolderName() : new File(item.getFolderPath()).getName());
        return enqueueInternal(
            Origin.MISSING_COVER_MANUAL,
            PRIORITY_MANUAL,
            null,
            null,
            canonicalPath,
            item.getFolderPath(),
            label,
            item.getId(),
            fileCount,
            false,
            customQuery
        );
    }

    /** 「缺少封面」新入库拦截条目自动入队搜封面（低优先级，不抢占手动触发）。 */
    public EnqueueResult enqueueMissingCoverAuto(ReviewItem queuedItem) {
        if (closed || queuedItem == null || coverSearchService == null) {
            return null;
        }
        if (config != null && !config.isCoverMissingAutoOnlineSearch()) {
            return null;
        }
        if (queuedItem.getStatus() != ReviewItem.Status.PENDING_REVIEW
            || queuedItem.effectiveKind() != ReviewItem.Kind.COVER_MISSING
            || queuedItem.getMissingCover() == null
            || queuedItem.getMissingCover().isCoverAutoSearchTriggered()
            || queuedItem.getMissingCover().getCoverSearchedAt() > 0L) {
            return null;
        }
        String canonicalPath = canonicalPath(new File(queuedItem.getFolderPath()));
        int fileCount = queuedItem.getFiles() == null ? 0 : queuedItem.getFiles().size();
        String label = queuedItem.getMissingCover().getAlbumTitle() != null
            && !queuedItem.getMissingCover().getAlbumTitle().isBlank()
            ? queuedItem.getMissingCover().getAlbumTitle() : queuedItem.getFolderName();
        return enqueueInternal(
            Origin.MISSING_COVER_AUTO,
            PRIORITY_AUTO,
            null,
            null,
            canonicalPath,
            queuedItem.getFolderPath(),
            label,
            queuedItem.getId(),
            fileCount,
            false,
            null
        );
    }

    /** 为「缺少封面」中未搜索过的待处理条目批量入队搜封面。 */
    public Map<String, Object> enqueueBatchForMissingCovers(List<String> itemIds) throws IOException {
        if (closed) {
            throw new IOException("search.queue.closed");
        }
        if (coverSearchService == null) {
            throw new IOException("cover.search.unavailable");
        }
        if (reviewQueue == null) {
            return Map.of("enqueued", 0, "skipped", 0);
        }
        List<ReviewItem> targets = new ArrayList<>();
        if (itemIds != null && !itemIds.isEmpty()) {
            for (String id : itemIds) {
                ReviewItem item = reviewQueue.get(id);
                if (item != null && item.getStatus() == ReviewItem.Status.PENDING_REVIEW
                    && item.effectiveKind() == ReviewItem.Kind.COVER_MISSING) {
                    targets.add(item);
                }
            }
        } else {
            for (ReviewItem item : reviewQueue.listByKinds(
                    ReviewItem.Status.PENDING_REVIEW, java.util.Set.of(ReviewItem.Kind.COVER_MISSING))) {
                if (item.getMissingCover() == null || item.getMissingCover().getCoverSearchedAt() <= 0L) {
                    targets.add(item);
                }
            }
        }
        int enqueued = 0;
        int skipped = 0;
        for (ReviewItem item : targets) {
            try {
                EnqueueResult res = enqueueMissingCover(item.getId(), null);
                if (res != null && !res.alreadyActive()) enqueued++;
                else skipped++;
            } catch (IOException e) {
                skipped++;
            }
        }
        return Map.of("enqueued", enqueued, "skipped", skipped);
    }

    /**
     * 为已有 MusicBrainz Release 的缺幕后人员专辑/单曲入队 LLM 幕后人员补全任务（手动高优先级）。
     */
    public EnqueueResult enqueueMbCreditsEnrich(MusicBrainzCreditsEnrichmentService.EnrichmentRequest request)
            throws IOException {
        if (closed) {
            throw new IOException("search.queue.closed");
        }
        if (mbCreditsEnrichmentService == null || !isAvailable()) {
            throw new IOException("llm.web.search.unavailable");
        }
        if (request == null) {
            throw new IOException("invalid.request");
        }
        String releaseId = MusicBrainzArtistCache.normalizeValidMbid(request.releaseId());
        if (releaseId == null) {
            throw new IOException("mb.credits.release.missing");
        }
        // 严格按 Release 维度统一去重，杜绝同专辑整张任务与单曲任务并发修改同一张补录卡片
        String dedupKey = "mb-credits:" + releaseId;
        String label = (request.displayLabel() != null && !request.displayLabel().isBlank())
            ? request.displayLabel().trim()
            : ("Release " + releaseId.substring(0, 8));
        int trackCount = request.tracks() == null || request.tracks().isEmpty() ? 1 : request.tracks().size();

        synchronized (lock) {
            if (closed) {
                return new EnqueueResult(null, false, false);
            }
            SearchTask existing = findActiveLocked(Origin.MB_CREDITS_ENRICH, dedupKey, null);
            if (existing != null) {
                return new EnqueueResult(taskToView(existing, queuePositionLocked(existing.id)), true, false);
            }
            SearchTask task = new SearchTask();
            task.id = UUID.randomUUID().toString();
            task.origin = Origin.MB_CREDITS_ENRICH;
            task.priority = PRIORITY_MANUAL;
            task.orderSeq = orderGenerator.getAndIncrement();
            task.folderPath = dedupKey;
            task.rawFolderPath = request.folderPath();
            task.folderName = label;
            task.fileCount = trackCount;
            task.mbCreditsRequest = request;
            task.engine = onlineIdentificationService != null ? onlineIdentificationService.activeProviderName() : "native";
            task.status = Status.QUEUED;
            task.stageCode = "QUEUED";
            task.stepIndex = 0;
            task.round = 1;
            task.percent = 0;
            task.createdAt = System.currentTimeMillis();
            task.updatedAt = task.createdAt;

            queued.add(task);
            tasksById.put(task.id, task);
            sortQueuedLocked();
            dispatchNextLocked();
            return new EnqueueResult(taskToView(task, queuePositionLocked(task.id)), false, false);
        }
    }

    private EnqueueResult enqueueInternal(Origin origin, int priority, String sourceType, String relativePath,
                                          String canonicalPath, String rawPath, String folderName,
                                          String reviewItemId, int fileCount, boolean analyzeCover) {
        return enqueueInternal(origin, priority, sourceType, relativePath, canonicalPath, rawPath,
            folderName, reviewItemId, fileCount, analyzeCover, null);
    }

    private EnqueueResult enqueueInternal(Origin origin, int priority, String sourceType, String relativePath,
                                          String canonicalPath, String rawPath, String folderName,
                                          String reviewItemId, int fileCount, boolean analyzeCover,
                                          String customQuery) {
        synchronized (lock) {
            if (closed) {
                return new EnqueueResult(null, false, false);
            }

            // 按任务类别（封面搜索 vs 专辑识别）隔离去重，防止跨类型互相覆盖或错误升格
            SearchTask existing = findActiveLocked(origin, canonicalPath, reviewItemId);
            if (existing != null) {
                if (existing.status == Status.QUEUED) {
                    existing.analyzeCover = existing.analyzeCover || analyzeCover;
                    if (customQuery != null && !customQuery.isBlank()) {
                        existing.customQuery = customQuery.trim();
                    }
                    // 若已有的是排队中的后台自动任务，而用户现在手动点了搜索 → 升格为手动高优先级并同步目标字段
                    if (existing.priority > priority) {
                        existing.priority = priority;
                        existing.origin = origin;
                        if (sourceType != null) existing.sourceType = sourceType;
                        if (relativePath != null) existing.relativePath = relativePath;
                        if (rawPath != null) existing.rawFolderPath = rawPath;
                        if (folderName != null && !folderName.isBlank()) existing.folderName = folderName;
                        if (reviewItemId != null) existing.reviewItemId = reviewItemId;
                        if (fileCount > 0) existing.fileCount = fileCount;
                        existing.engine = isCoverOrigin(origin)
                            ? (coverSearchService != null && coverSearchService.isAiSearchAvailable()
                                ? coverSearchService.activeProviderName() : "itunes")
                            : (onlineIdentificationService != null ? onlineIdentificationService.activeProviderName() : "native");
                        existing.orderSeq = orderGenerator.getAndIncrement();
                        existing.updatedAt = System.currentTimeMillis();
                        sortQueuedLocked();
                        dispatchNextLocked();
                        return new EnqueueResult(taskToView(existing, queuePositionLocked(existing.id)), false, true);
                    }
                }
                return new EnqueueResult(taskToView(existing, queuePositionLocked(existing.id)), true, false);
            }

            SearchTask task = new SearchTask();
            task.id = UUID.randomUUID().toString();
            task.origin = origin;
            task.priority = priority;
            task.orderSeq = orderGenerator.getAndIncrement();
            task.sourceType = sourceType;
            task.relativePath = relativePath;
            task.folderPath = canonicalPath;
            task.rawFolderPath = rawPath;
            task.folderName = folderName;
            task.reviewItemId = reviewItemId;
            task.fileCount = fileCount;
            task.analyzeCover = analyzeCover;
            task.customQuery = customQuery;
            task.engine = (origin == Origin.MISSING_COVER_AUTO || origin == Origin.MISSING_COVER_MANUAL)
                ? (coverSearchService != null && coverSearchService.isAiSearchAvailable()
                    ? coverSearchService.activeProviderName() : "itunes")
                : (onlineIdentificationService != null ? onlineIdentificationService.activeProviderName() : "native");
            task.status = Status.QUEUED;
            task.stageCode = "QUEUED";
            task.stepIndex = 0;
            task.round = 1;
            task.percent = 0;
            task.createdAt = System.currentTimeMillis();
            task.updatedAt = task.createdAt;

            queued.add(task);
            tasksById.put(task.id, task);
            sortQueuedLocked();
            dispatchNextLocked();
            return new EnqueueResult(taskToView(task, queuePositionLocked(task.id)), false, false);
        }
    }

    // ==================== 队列控制 ====================

    /** 将等待中的任务置顶到队列首位（并提升为手动优先级） */
    public Map<String, Object> prioritize(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return null;
        }
        synchronized (lock) {
            SearchTask target = findInList(queued, taskId);
            if (target == null) {
                return null;
            }
            long minOrder = queued.stream().mapToLong(t -> t.orderSeq).min().orElse(0L);
            target.priority = PRIORITY_MANUAL;
            target.orderSeq = minOrder - 1;
            target.updatedAt = System.currentTimeMillis();
            sortQueuedLocked();
            return taskToView(target, queuePositionLocked(target.id));
        }
    }

    /** 取消任务：等待中则直接移出队列；运行中则中断执行线程（若第 1 轮已保存则保留第 1 轮结果） */
    public boolean cancel(String taskId) {
        if (taskId == null || taskId.isBlank()) {
            return false;
        }
        Future<?> futureToCancel = null;
        synchronized (lock) {
            SearchTask qTask = findInList(queued, taskId);
            if (qTask != null) {
                queued.remove(qTask);
                tasksById.remove(qTask.id);
                qTask.status = Status.CANCELLED;
                qTask.finishedAt = System.currentTimeMillis();
                qTask.updatedAt = qTask.finishedAt;
                LogCollector.addLog("INFO", "已移出 LLM 搜索等待队列: " + qTask.folderName);
                return true;
            }

            SearchTask rTask = findInList(running, taskId);
            if (rTask != null) {
                rTask.cancelRequested = true;
                rTask.updatedAt = System.currentTimeMillis();
                futureToCancel = rTask.future;
                LogCollector.addLog("WARN", "已请求中止正在进行的 LLM 搜索: " + rTask.folderName);
            } else {
                return false;
            }
            if (futureToCancel != null) {
                futureToCancel.cancel(true);
            }
            // 若在工作线程进入 executeTask 之前就取消了 Future，FutureTask 不会执行 executeTask，
            // 这里通过 CAS 接管收尾，彻底防止并发槽永久泄漏导致整条队列死锁。
            boolean preemptedBeforeStart = rTask.started.compareAndSet(false, true);
            if (preemptedBeforeStart) {
                running.remove(rTask);
                rTask.status = Status.CANCELLED;
                rTask.stageCode = "CANCELLED";
                rTask.finishedAt = System.currentTimeMillis();
                rTask.updatedAt = rTask.finishedAt;
                recordFinishedLocked(rTask);
                dispatchNextLocked();
            }
            if (preemptedBeforeStart) {
                final SearchTask cancelledTask = rTask;
                // 避免持 queue lock 调 reviewQueue，移出锁外重置
                workers.submit(() -> resetStuckCoverSearchStatus(cancelledTask, "IDLE", null));
            }
            return true;
        }
    }

    /** 重试已失败或已中止的任务（以手动高优先级重新入队） */
    public EnqueueResult retry(String taskId) throws IOException {
        if (closed) {
            throw new IOException("search.queue.closed");
        }
        SearchTask old;
        synchronized (lock) {
            old = findInList(finished, taskId);
            if (old == null || (old.status != Status.FAILED && old.status != Status.CANCELLED)) {
                throw new IOException("search.task.not.retryable");
            }
            boolean isCoverTask = old.origin == Origin.MISSING_COVER_AUTO || old.origin == Origin.MISSING_COVER_MANUAL;
            if (!isCoverTask && !isAvailable()) {
                throw new IOException("llm.web.search.unavailable");
            }
            if (isCoverTask && coverSearchService == null) {
                throw new IOException("cover.search.unavailable");
            }
        }

        EnqueueResult result;
        if (old.origin == Origin.MB_CREDITS_ENRICH) {
            if (old.mbCreditsRequest == null) {
                throw new IOException("item.not.found");
            }
            result = enqueueMbCreditsEnrich(old.mbCreditsRequest);
        } else if (old.origin == Origin.MISSING_COVER_AUTO || old.origin == Origin.MISSING_COVER_MANUAL) {
            if (old.reviewItemId == null) {
                throw new IOException("item.not.found");
            }
            result = enqueueMissingCover(old.reviewItemId, old.customQuery);
        } else if (old.sourceType != null && old.relativePath != null) {
            File target = new File(old.rawFolderPath != null ? old.rawFolderPath : old.folderPath);
            if (!target.exists()) {
                throw new IOException("recovery.item.not.found");
            }
            result = enqueueRecoveryTarget(old.sourceType, old.relativePath, target, old.fileCount, old.analyzeCover);
        } else if (old.reviewItemId != null) {
            result = enqueueReviewItem(old.reviewItemId, old.analyzeCover);
        } else {
            throw new IOException("item.not.found");
        }

        synchronized (lock) {
            if (finished.remove(old)) {
                tasksById.remove(old.id);
            }
        }
        return result;
    }

    /** 清空所有排队等待中的任务（不影响正在运行中的任务） */
    public int clearQueued() {
        synchronized (lock) {
            int count = queued.size();
            for (SearchTask t : queued) {
                tasksById.remove(t.id);
            }
            queued.clear();
            if (count > 0) {
                LogCollector.addLog("INFO", "已清空 LLM 搜索等待队列（" + count + " 项）");
            }
            return count;
        }
    }

    /** 清空近期已完成 / 失败 / 中止记录 */
    public int clearFinished() {
        synchronized (lock) {
            int count = finished.size();
            for (SearchTask t : finished) {
                tasksById.remove(t.id);
            }
            finished.clear();
            return count;
        }
    }

    /** 配置并发上限变动后可显式触发一次补位调度 */
    public void nudgeScheduler() {
        synchronized (lock) {
            dispatchNextLocked();
        }
    }

    // ==================== 调度与执行 ====================

    private void dispatchNextLocked() {
        if (closed) {
            return;
        }
        int limit = getMaxConcurrency();
        sortQueuedLocked();
        while (running.size() < limit && !queued.isEmpty()) {
            SearchTask next = queued.remove(0);
            next.status = Status.RUNNING;
            if (next.origin == Origin.MISSING_COVER_AUTO || next.origin == Origin.MISSING_COVER_MANUAL) {
                next.engine = (coverSearchService != null && coverSearchService.isAiSearchAvailable())
                    ? coverSearchService.activeProviderName() : "itunes";
                next.stageCode = "COVER_LOCAL_CHECK";
            } else if (next.origin == Origin.MB_CREDITS_ENRICH) {
                next.engine = onlineIdentificationService != null ? onlineIdentificationService.activeProviderName() : next.engine;
                next.stageCode = "MB_CREDITS_FETCH_MB";
            } else {
                next.engine = onlineIdentificationService != null ? onlineIdentificationService.activeProviderName() : next.engine;
                next.stageCode = "COLLECTING";
            }
            next.startedAt = System.currentTimeMillis();
            next.updatedAt = next.startedAt;
            next.stepIndex = 0;
            next.round = 1;
            next.percent = 6;
            running.add(next);
            next.future = workers.submit(() -> executeTask(next));
        }
    }

    private void executeTask(SearchTask task) {
        if (!task.started.compareAndSet(false, true)) {
            return;
        }
        try {
            executeTaskBody(task);
        } catch (Throwable t) {
            log.error("LLM 搜索任务出现未预期致命异常: {}", task.folderName, t);
            finishFailed(task, t instanceof Exception e ? e : new RuntimeException(t));
            if (t instanceof Error err) {
                throw err;
            }
        } finally {
            ensureExitedRunning(task);
        }
    }

    private void ensureExitedRunning(SearchTask task) {
        synchronized (lock) {
            if (running.remove(task)) {
                if (task.status == Status.RUNNING) {
                    task.status = task.cancelRequested ? Status.CANCELLED : Status.FAILED;
                    task.finishedAt = System.currentTimeMillis();
                    task.updatedAt = task.finishedAt;
                    recordFinishedLocked(task);
                }
                dispatchNextLocked();
            }
        }
    }

    private void executeTaskBody(SearchTask task) {
        try {
            // 后台自动搜索：在真正开始执行时才在队列锁内认领，确保关机时排队的任务重启还能补跑
            if (task.origin == Origin.MISSING_TRACKS_AUTO && task.reviewItemId != null && reviewQueue != null) {
                boolean claimed = reviewQueue.updatePending(task.reviewItemId, item -> {
                    if (item.isAutoOnlineSearchTriggered() || item.getOnlineSearchedAt() > 0L) {
                        return false;
                    }
                    item.setAutoOnlineSearchTriggered(true);
                    return true;
                });
                if (!claimed) {
                    finishSkipped(task);
                    return;
                }
                log.info("缺曲条目自动联网搜索: {}", task.rawFolderPath);
            }

            if (task.origin == Origin.MISSING_COVER_AUTO && task.reviewItemId != null && reviewQueue != null) {
                boolean claimed = reviewQueue.updatePending(task.reviewItemId, item -> {
                    if (item.getMissingCover() == null
                        || item.getMissingCover().isCoverAutoSearchTriggered()
                        || item.getMissingCover().getCoverSearchedAt() > 0L) {
                        return false;
                    }
                    item.getMissingCover().setCoverAutoSearchTriggered(true);
                    return true;
                });
                if (!claimed) {
                    finishSkipped(task);
                    return;
                }
                log.info("缺少封面条目自动搜索封面: {}", task.folderName);
            }

            if (task.cancelRequested || Thread.currentThread().isInterrupted()) {
                finishCancelled(task);
                return;
            }

            OnlineIdentificationService.SearchProgressListener listener = progress -> applyProgress(task, progress);
            if (task.origin == Origin.MB_CREDITS_ENRICH) {
                MusicBrainzCreditsEnrichmentService.EnrichmentResult enrichRes =
                    mbCreditsEnrichmentService.enrich(task.mbCreditsRequest, listener);
                if (task.cancelRequested || Thread.currentThread().isInterrupted()) {
                    if (enrichRes != null && enrichRes.item() != null && enrichRes.item().getId() != null) {
                        synchronized (lock) {
                            task.contributionId = enrichRes.item().getId();
                            task.round1Saved = true;
                        }
                    }
                    finishCancelled(task);
                    return;
                }
                finishMbCreditsSucceeded(task, enrichRes);
                return;
            }

            File folder = new File(task.rawFolderPath != null ? task.rawFolderPath : task.folderPath);
            ReviewItem result;
            if (task.origin == Origin.MISSING_COVER_AUTO || task.origin == Origin.MISSING_COVER_MANUAL) {
                result = coverSearchService.searchCoversForItem(task.reviewItemId, task.customQuery, listener);
            } else if (task.origin == Origin.RECOVERY_MANUAL) {
                result = onlineIdentificationService.search(folder, task.sourceType, task.analyzeCover, listener);
            } else {
                result = onlineIdentificationService.searchForExistingItem(task.reviewItemId, folder, task.analyzeCover, listener);
            }

            if (task.cancelRequested || Thread.currentThread().isInterrupted()) {
                finishCancelled(task);
                return;
            }

            if (result == null) {
                finishSkipped(task);
                return;
            }

            finishSucceeded(task, result);
        } catch (InterruptedException interrupted) {
            attachPartialContributionIfPresent(task, interrupted);
            Thread.currentThread().interrupt();
            finishCancelled(task);
        } catch (Exception e) {
            if (task.cancelRequested || Thread.currentThread().isInterrupted() || isInterruptedCause(e)) {
                attachPartialContributionIfPresent(task, e);
                finishCancelled(task);
            } else {
                finishFailed(task, e);
            }
        }
    }

    private void applyProgress(SearchTask task, OnlineIdentificationService.SearchProgress progress) {
        if (progress == null) {
            return;
        }
        synchronized (lock) {
            task.stepIndex = progress.stepIndex();
            task.stageCode = progress.stageCode();
            task.round = progress.round();
            task.stageCurrent = progress.current();
            task.stageTotal = progress.total();
            task.citationsCount = progress.citations();
            task.percent = progress.percent();
            task.stageDetail = progress.detail();
            if (progress.reviewItemId() != null && !progress.reviewItemId().isBlank()) {
                task.reviewItemId = progress.reviewItemId();
            }
            if (progress.fileCount() > 0) {
                task.fileCount = progress.fileCount();
            }
            if (progress.round1Saved()) {
                task.round1Saved = true;
            }
            task.updatedAt = System.currentTimeMillis();
        }
    }

    private void finishSucceeded(SearchTask task, ReviewItem result) {
        boolean isCoverTask = task.origin == Origin.MISSING_COVER_AUTO || task.origin == Origin.MISSING_COVER_MANUAL;
        int candCount;
        int clueCount;
        double bestCov = 0;
        if (isCoverTask) {
            candCount = (result.getMissingCover() != null && result.getMissingCover().getCoverCandidates() != null)
                ? result.getMissingCover().getCoverCandidates().size() : 0;
            clueCount = 0;
        } else {
            candCount = result.getOnlineCandidates() == null ? 0 : result.getOnlineCandidates().size();
            clueCount = result.getOnlineClues() == null ? 0 : result.getOnlineClues().size();
            if (result.getOnlineCandidates() != null) {
                for (ReviewItem.OnlineCandidate c : result.getOnlineCandidates()) {
                    bestCov = Math.max(bestCov, SystemSuggestionCalculator.reliableCoverage(result, c));
                }
            }
        }
        synchronized (lock) {
            running.remove(task);
            task.reviewItemId = result.getId();
            task.status = Status.SUCCEEDED;
            task.stageCode = "DONE";
            task.stepIndex = 4;
            task.percent = 100;
            task.candidateCount = candCount;
            task.clueCount = clueCount;
            task.bestCoverage = bestCov;
            task.finishedAt = System.currentTimeMillis();
            task.updatedAt = task.finishedAt;
            recordFinishedLocked(task);
            dispatchNextLocked();
        }
        if (isCoverTask) {
            LogCollector.addLog("SUCCESS", "封面搜索完成: " + task.folderName + "（候选封面 " + candCount + " 张）");
        } else {
            LogCollector.addLog("SUCCESS", "LLM 联网搜索完成: " + task.folderName
                + "（候选 " + candCount + "，线索 " + clueCount + "）");
        }
    }

    private void finishMbCreditsSucceeded(SearchTask task, MusicBrainzCreditsEnrichmentService.EnrichmentResult res) {
        String contribId = (res != null && res.item() != null) ? res.item().getId() : null;
        boolean alreadyComplete = res != null && res.alreadyCompleteInMb();
        int enrichedTracks = res == null ? 0 : res.enrichedTrackCount();
        int resolvedCreators = res == null ? 0 : res.resolvedCreatorCount();
        synchronized (lock) {
            running.remove(task);
            task.contributionId = contribId;
            task.alreadyCompleteInMb = alreadyComplete;
            task.status = Status.SUCCEEDED;
            task.stageCode = "DONE";
            task.stepIndex = 4;
            task.percent = 100;
            task.candidateCount = enrichedTracks;
            task.clueCount = resolvedCreators;
            task.finishedAt = System.currentTimeMillis();
            task.updatedAt = task.finishedAt;
            recordFinishedLocked(task);
            dispatchNextLocked();
        }
        if (alreadyComplete) {
            LogCollector.addLog("SUCCESS", "MusicBrainz 远端幕后人员已完整，已同步更新记录标识: " + task.folderName);
        } else {
            LogCollector.addLog("SUCCESS", "幕后人员联网补全完成: " + task.folderName
                + "（补全曲目 " + enrichedTracks + " 首，解析创作者 MBID " + resolvedCreators + " 位）");
        }
    }

    private void finishFailed(SearchTask task, Exception e) {
        String err = e.getMessage() == null || e.getMessage().isBlank()
            ? e.getClass().getSimpleName() : e.getMessage();
        log.warn("LLM 联网搜索任务失败: {} - {}", task.folderName, err);
        resetStuckCoverSearchStatus(task, "FAILED", err);
        synchronized (lock) {
            running.remove(task);
            task.status = Status.FAILED;
            task.stageCode = "FAILED";
            task.errorMessage = err;
            task.finishedAt = System.currentTimeMillis();
            task.updatedAt = task.finishedAt;
            recordFinishedLocked(task);
            dispatchNextLocked();
        }
        LogCollector.addLog("ERROR", "LLM 联网搜索失败 (" + task.folderName + "): " + err);
    }

    private void finishCancelled(SearchTask task) {
        resetStuckCoverSearchStatus(task, "IDLE", null);
        synchronized (lock) {
            running.remove(task);
            task.status = Status.CANCELLED;
            task.stageCode = "CANCELLED";
            task.finishedAt = System.currentTimeMillis();
            task.updatedAt = task.finishedAt;
            recordFinishedLocked(task);
            dispatchNextLocked();
        }
        LogCollector.addLog("WARN", "已中止 LLM 联网搜索: " + task.folderName
            + (task.round1Saved ? "（已保留第 1 轮结果）" : ""));
    }

    private void resetStuckCoverSearchStatus(SearchTask task, String fallbackStatus, String errorNote) {
        if ((task.origin != Origin.MISSING_COVER_AUTO && task.origin != Origin.MISSING_COVER_MANUAL)
            || task.reviewItemId == null || reviewQueue == null) {
            return;
        }
        reviewQueue.updatePending(task.reviewItemId, target -> {
            ReviewItem.MissingCover mc = target.getMissingCover();
            if (mc == null || !"SEARCHING".equals(mc.getCoverSearchStatus())) {
                return false;
            }
            if ("IDLE".equals(fallbackStatus) && mc.getCoverSearchedAt() > 0L) {
                mc.setCoverSearchStatus("DONE");
            } else {
                mc.setCoverSearchStatus(fallbackStatus);
            }
            if (errorNote != null && !errorNote.isBlank()) {
                mc.setCoverSearchNote("搜索失败: " + errorNote);
            }
            return true;
        });
    }

    /** 条目在排队期间已被人工确认/忽略，静默结束不进失败记录 */
    private void finishSkipped(SearchTask task) {
        synchronized (lock) {
            running.remove(task);
            tasksById.remove(task.id);
            dispatchNextLocked();
        }
    }

    private void recordFinishedLocked(SearchTask task) {
        finished.add(0, task);
        while (finished.size() > MAX_HISTORY) {
            SearchTask evicted = finished.remove(finished.size() - 1);
            tasksById.remove(evicted.id);
        }
    }

    // ==================== 查询视图 ====================

    public Map<String, Object> getSnapshot() {
        List<Map<String, Object>> runningViews = new ArrayList<>();
        List<Map<String, Object>> queuedViews = new ArrayList<>();
        List<Map<String, Object>> finishedViews = new ArrayList<>();
        int succeededCount = 0;
        int failedCount = 0;
        int cancelledCount = 0;

        synchronized (lock) {
            // 如果用户在设置里调高了并发上限，顺便补位
            dispatchNextLocked();
            for (SearchTask t : running) {
                runningViews.add(taskToView(t, null));
            }
            for (int i = 0; i < queued.size(); i++) {
                queuedViews.add(taskToView(queued.get(i), i + 1));
            }
            for (SearchTask t : finished) {
                finishedViews.add(taskToView(t, null));
                if (t.status == Status.SUCCEEDED) succeededCount++;
                else if (t.status == Status.FAILED) failedCount++;
                else if (t.status == Status.CANCELLED) cancelledCount++;
            }
        }

        List<Map<String, Object>> otherRecovery = List.of();
        Supplier<List<Map<String, Object>>> supplier = recoveryOtherJobsSupplier;
        if (supplier != null) {
            try {
                List<Map<String, Object>> raw = supplier.get();
                if (raw != null) otherRecovery = raw;
            } catch (Exception ignored) {
                // ignore
            }
        }

        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("running", runningViews.size());
        counts.put("queued", queuedViews.size());
        counts.put("succeeded", succeededCount);
        counts.put("failed", failedCount);
        counts.put("cancelled", cancelledCount);
        counts.put("totalActive", runningViews.size() + queuedViews.size());

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("available", isAvailable());
        snapshot.put("provider", onlineIdentificationService != null ? onlineIdentificationService.activeProviderName() : "native");
        snapshot.put("maxConcurrency", getMaxConcurrency());
        snapshot.put("serverTime", System.currentTimeMillis());
        snapshot.put("running", runningViews);
        snapshot.put("queued", queuedViews);
        snapshot.put("finished", finishedViews);
        snapshot.put("counts", counts);
        snapshot.put("recoveryOtherJobs", otherRecovery);
        return snapshot;
    }

    private record RecoveryJobSnapshot(
        String id, String sourceType, String relativePath, String folderPath,
        boolean analyzeCover, String reviewItemId, Integer queuePosition,
        String stageCode, int percent, long createdAt, long updatedAt,
        Status status, String errorMessage, boolean round1Saved, int candidateCount) { }

    /**
     * 兼容 {@code RecoveryService.listJobs()}：返回来源为「重新识别」页的联网搜索任务视图，
     * 并在任务完成后随对应 ReviewItem 状态动态映射为 WAITING_REVIEW / SUCCEEDED / FAILED。
     * 所有可变字段在锁内一次性拍摄不可变快照，杜绝锁外并发读取非同步字段。
     */
    public List<Map<String, Object>> listRecoveryJobViews() {
        List<RecoveryJobSnapshot> snapshots = new ArrayList<>();
        synchronized (lock) {
            for (SearchTask t : running) {
                if (t.origin == Origin.RECOVERY_MANUAL) snapshots.add(snapshotForRecovery(t, null));
            }
            for (int i = 0; i < queued.size(); i++) {
                SearchTask t = queued.get(i);
                if (t.origin == Origin.RECOVERY_MANUAL) {
                    snapshots.add(snapshotForRecovery(t, i + 1));
                }
            }
            for (SearchTask t : finished) {
                if (t.origin == Origin.RECOVERY_MANUAL) snapshots.add(snapshotForRecovery(t, null));
            }
        }
        List<Map<String, Object>> out = new ArrayList<>(snapshots.size());
        for (RecoveryJobSnapshot t : snapshots) {
            Map<String, Object> view = new LinkedHashMap<>();
            view.put("id", t.id());
            view.put("sourceType", t.sourceType());
            view.put("relativePath", t.relativePath());
            view.put("path", t.folderPath());
            view.put("useLlm", true);
            view.put("mode", RecoveryService.RecoveryMode.ONLINE_SEARCH.name());
            view.put("analyzeCover", t.analyzeCover());
            view.put("reviewItemId", t.reviewItemId());
            view.put("queuePosition", t.queuePosition());
            view.put("stageCode", t.stageCode());
            view.put("percent", t.percent());
            view.put("createdAt", t.createdAt());
            view.put("updatedAt", t.updatedAt());

            String status;
            String message;
            if (t.status() == Status.QUEUED) {
                status = "QUEUED";
                message = I18nUtil.getMessage("recovery.job.queued", t.queuePosition() != null ? t.queuePosition() : 1);
            } else if (t.status() == Status.RUNNING) {
                status = RecoveryService.JobStatus.RUNNING.name();
                message = I18nUtil.getMessage("recovery.job.running");
            } else if (t.status() == Status.FAILED) {
                status = RecoveryService.JobStatus.FAILED.name();
                message = t.errorMessage();
            } else if (t.status() == Status.CANCELLED) {
                status = RecoveryService.JobStatus.FAILED.name();
                message = I18nUtil.getMessage(t.round1Saved() ? "recovery.job.cancelled.kept" : "recovery.job.cancelled");
            } else {
                // SUCCEEDED -> 与旧 RecoveryService.listJobs 语义保持 100% 一致
                status = RecoveryService.JobStatus.WAITING_REVIEW.name();
                message = I18nUtil.getMessage("recovery.job.waiting");
                if (t.reviewItemId() != null && reviewQueue != null) {
                    ReviewItem item = reviewQueue.get(t.reviewItemId());
                    if (item != null) {
                        view.put("reviewKind", item.effectiveKind().name());
                        boolean isCoverMissing = item.effectiveKind() == ReviewItem.Kind.COVER_MISSING;
                        if (item.getStatus() == ReviewItem.Status.CONFIRMED
                                || item.getStatus() == ReviewItem.Status.ARCHIVED_UNVERIFIED) {
                            status = RecoveryService.JobStatus.SUCCEEDED.name();
                            message = I18nUtil.getMessage(isCoverMissing ? "recovery.job.done.cover" : "recovery.job.done.review");
                        } else if (item.getStatus() == ReviewItem.Status.REJECTED) {
                            status = RecoveryService.JobStatus.FAILED.name();
                            message = I18nUtil.getMessage(isCoverMissing ? "recovery.job.rejected.cover" : "recovery.job.rejected.review");
                        } else if (isCoverMissing) {
                            message = I18nUtil.getMessage("recovery.job.waiting.cover");
                        }
                    } else {
                        status = RecoveryService.JobStatus.FAILED.name();
                        message = I18nUtil.getMessage("recovery.job.removed");
                    }
                }
            }
            view.put("status", status);
            view.put("message", message);
            view.put("successCount", t.candidateCount());
            view.put("failedCount", 0);
            out.add(view);
        }
        return out;
    }

    private static RecoveryJobSnapshot snapshotForRecovery(SearchTask t, Integer queuePosition) {
        return new RecoveryJobSnapshot(
            t.id, t.sourceType, t.relativePath, t.folderPath,
            t.analyzeCover, t.reviewItemId, queuePosition,
            t.stageCode, t.percent, t.createdAt, t.updatedAt,
            t.status, t.errorMessage, t.round1Saved, t.candidateCount);
    }

    @Override
    public void close() {
        closed = true;
        synchronized (lock) {
            queued.clear();
            for (SearchTask t : running) {
                t.cancelRequested = true;
                if (t.future != null) {
                    t.future.cancel(true);
                }
            }
        }
        workers.shutdownNow();
    }

    // ==================== 内部工具 ====================

    private static boolean isCoverOrigin(Origin origin) {
        return origin == Origin.MISSING_COVER_AUTO || origin == Origin.MISSING_COVER_MANUAL;
    }

    private static boolean isMbCreditsOrigin(Origin origin) {
        return origin == Origin.MB_CREDITS_ENRICH;
    }

    private SearchTask findActiveLocked(Origin origin, String canonicalPath, String reviewItemId) {
        for (SearchTask t : running) {
            if (sameTarget(t, origin, canonicalPath, reviewItemId)) return t;
        }
        for (SearchTask t : queued) {
            if (sameTarget(t, origin, canonicalPath, reviewItemId)) return t;
        }
        return null;
    }

    private boolean sameTarget(SearchTask t, Origin origin, String canonicalPath, String reviewItemId) {
        if (isCoverOrigin(t.origin) != isCoverOrigin(origin)) {
            return false;
        }
        if (isMbCreditsOrigin(t.origin) != isMbCreditsOrigin(origin)) {
            return false;
        }
        if (reviewItemId != null && reviewItemId.equals(t.reviewItemId)) {
            return true;
        }
        return canonicalPath != null && canonicalPath.equals(t.folderPath);
    }

    private SearchTask findInList(List<SearchTask> list, String id) {
        for (SearchTask t : list) {
            if (id.equals(t.id)) return t;
        }
        return null;
    }

    private Integer queuePositionLocked(String id) {
        for (int i = 0; i < queued.size(); i++) {
            if (id.equals(queued.get(i).id)) return i + 1;
        }
        return null;
    }

    private void sortQueuedLocked() {
        queued.sort(Comparator.comparingInt((SearchTask t) -> t.priority)
            .thenComparingLong(t -> t.orderSeq));
    }

    private void attachPartialContributionIfPresent(SearchTask task, Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof MusicBrainzCreditsEnrichmentService.PartialSavedInterruptedException pe
                    && pe.getContributionId() != null && !pe.getContributionId().isBlank()) {
                synchronized (lock) {
                    task.contributionId = pe.getContributionId();
                    task.round1Saved = true;
                }
                return;
            }
            cur = cur.getCause();
        }
    }

    private boolean isInterruptedCause(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof InterruptedException || "interrupted".equals(cur.getMessage())) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    private Map<String, Object> taskToView(SearchTask task, Integer queuePosition) {
        Map<String, Object> view = task.toView(queuePosition);
        String reviewKind = null;
        if (task.reviewItemId != null && reviewQueue != null) {
            ReviewItem item = reviewQueue.get(task.reviewItemId);
            if (item != null) {
                reviewKind = item.effectiveKind().name();
            }
        }
        if (reviewKind == null
            && (task.origin == Origin.MISSING_COVER_AUTO || task.origin == Origin.MISSING_COVER_MANUAL)) {
            reviewKind = ReviewItem.Kind.COVER_MISSING.name();
        }
        if (reviewKind != null) {
            view.put("reviewKind", reviewKind);
        }
        return view;
    }

    private String canonicalPath(File file) {
        try {
            return file.getCanonicalPath();
        } catch (IOException e) {
            return file.getAbsolutePath();
        }
    }

    // ==================== 数据结构 ====================

    public record EnqueueResult(Map<String, Object> task, boolean alreadyActive, boolean promoted) {}

    private static class SearchTask {
        private String id;
        private volatile Origin origin;
        private volatile int priority;
        private volatile long orderSeq;
        private volatile String sourceType;
        private volatile String relativePath;
        private volatile String folderPath;
        private volatile String rawFolderPath;
        private volatile String folderName;
        private volatile String reviewItemId;
        private volatile String contributionId;
        private volatile boolean alreadyCompleteInMb;
        private volatile MusicBrainzCreditsEnrichmentService.EnrichmentRequest mbCreditsRequest;
        private volatile int fileCount;
        private volatile boolean analyzeCover;
        private volatile String customQuery;
        private volatile String engine;

        private volatile Status status;
        private volatile int stepIndex;
        private volatile String stageCode;
        private volatile int round;
        private volatile int stageCurrent;
        private volatile int stageTotal;
        private volatile int citationsCount;
        private volatile int percent;
        private volatile String stageDetail;
        private volatile boolean round1Saved;

        private volatile int candidateCount;
        private volatile int clueCount;
        private volatile double bestCoverage;
        private volatile String errorMessage;

        private volatile long createdAt;
        private volatile long startedAt;
        private volatile long updatedAt;
        private volatile long finishedAt;

        private volatile boolean cancelRequested;
        private final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(false);
        private volatile Future<?> future;

        Map<String, Object> toView(Integer queuePosition) {
            long now = System.currentTimeMillis();
            long elapsedMs = 0;
            if (startedAt > 0) {
                elapsedMs = Math.max(0, (finishedAt > 0 ? finishedAt : now) - startedAt);
            }
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("origin", origin.name());
            m.put("priority", priority);
            m.put("sourceType", sourceType);
            m.put("relativePath", relativePath);
            m.put("folderPath", folderPath);
            m.put("folderName", folderName);
            m.put("reviewItemId", reviewItemId);
            m.put("contributionId", contributionId);
            m.put("alreadyCompleteInMb", alreadyCompleteInMb);
            m.put("fileCount", fileCount);
            m.put("engine", engine);
            m.put("status", status.name());
            m.put("queuePosition", queuePosition);
            m.put("stepIndex", stepIndex);
            m.put("stageCode", stageCode);
            m.put("round", round);
            m.put("stageCurrent", stageCurrent);
            m.put("stageTotal", stageTotal);
            m.put("citationsCount", citationsCount);
            m.put("percent", percent);
            m.put("stageDetail", stageDetail);
            m.put("round1Saved", round1Saved);
            m.put("candidateCount", candidateCount);
            m.put("clueCount", clueCount);
            m.put("bestCoverage", bestCoverage);
            m.put("errorMessage", errorMessage);
            m.put("createdAt", createdAt);
            m.put("startedAt", startedAt);
            m.put("updatedAt", updatedAt);
            m.put("finishedAt", finishedAt);
            m.put("elapsedMs", elapsedMs);
            m.put("cancelRequested", cancelRequested);
            return m;
        }
    }
}
