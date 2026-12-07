package com.lux032.musicautotagger.service;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ProcessedRecord;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.util.AudioFileOrdering;
import com.lux032.musicautotagger.util.FileNameSanitizer;
import com.lux032.musicautotagger.util.FileSystemUtils;
import com.lux032.musicautotagger.util.MbMissingCreditsEvaluator;
import com.lux032.musicautotagger.util.MetadataUtils;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MusicBrainz 缺失专辑/版本回馈闭环核心编排服务。
 */
@Slf4j
public class MusicBrainzContributionService implements AutoCloseable {

    private static final String COVER_DOWNLOAD_API = "/api/mb-contributions/cover";
    private static final ObjectMapper DRAFT_CLONER = new ObjectMapper()
        .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);
    private static final double MIN_TRACK_MATCH_CONFIDENCE = 0.6;
    private static final double MIN_RECORDING_SEED_CONFIDENCE = 0.8;
    private static final Pattern MB_ARTIST_URL_PATTERN = Pattern.compile(
        "(?i)^https?://(?:[a-z0-9-]+\\.)?musicbrainz\\.org/artist/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:[/?#].*)?$");
    private static final Pattern MB_LABEL_URL_PATTERN = Pattern.compile(
        "(?i)^https?://(?:[a-z0-9-]+\\.)?musicbrainz\\.org/label/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:[/?#].*)?$");
    private static final Pattern MB_RECORDING_URL_PATTERN = Pattern.compile(
        "(?i)^https?://(?:[a-z0-9-]+\\.)?musicbrainz\\.org/recording/([0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})(?:[/?#].*)?$");
    private static final Set<String> ALLOWED_CREDIT_SOURCES = Set.of(
        "MANUAL", "LOCAL", "ONLINE_VERIFIED", "ONLINE_PROBABLE", "MUSICBRAINZ", "NONE");

    private final MusicConfig config;
    private final MbContributionStore store;
    private final MusicBrainzClient mbClient;
    private final ProcessedFileLogger processedLogger;
    private final MusicBrainzExistenceChecker checker;
    private final MusicBrainzReleaseBackfillService backfillService;
    private final AudioFingerprintService fingerprintService;
    private final ReviewQueueService reviewQueueService;
    private final TagWriterService tagWriter;
    private final FileSystemUtils fileSystemUtils;
    private final ExecutorService executor;
    private final Set<String> acoustIdInFlight = ConcurrentHashMap.newKeySet();

    public MusicBrainzContributionService(MusicConfig config,
                                          MbContributionStore store,
                                          MusicBrainzClient mbClient,
                                          TagWriterService tagWriter,
                                          ProcessedFileLogger processedLogger,
                                          AudioFingerprintService fingerprintService,
                                          ReviewQueueService reviewQueueService,
                                          FileSystemUtils fileSystemUtils) {
        this(config, store, mbClient, processedLogger, new MusicBrainzExistenceChecker(mbClient),
            new MusicBrainzReleaseBackfillService(config, mbClient, tagWriter, processedLogger, fileSystemUtils),
            fingerprintService, reviewQueueService, tagWriter, fileSystemUtils);
    }

    MusicBrainzContributionService(MusicConfig config,
                                   MbContributionStore store,
                                   MusicBrainzExistenceChecker checker,
                                   MusicBrainzReleaseBackfillService backfillService,
                                   AudioFingerprintService fingerprintService,
                                   ReviewQueueService reviewQueueService,
                                   TagWriterService tagWriter,
                                   FileSystemUtils fileSystemUtils) {
        this(config, store, null, null, checker, backfillService,
            fingerprintService, reviewQueueService, tagWriter, fileSystemUtils);
    }

    MusicBrainzContributionService(MusicConfig config,
                                   MbContributionStore store,
                                   MusicBrainzClient mbClient,
                                   ProcessedFileLogger processedLogger,
                                   MusicBrainzExistenceChecker checker,
                                   MusicBrainzReleaseBackfillService backfillService,
                                   AudioFingerprintService fingerprintService,
                                   ReviewQueueService reviewQueueService,
                                   TagWriterService tagWriter,
                                   FileSystemUtils fileSystemUtils) {
        this.config = config;
        this.store = store;
        this.mbClient = mbClient;
        this.processedLogger = processedLogger;
        this.checker = checker;
        this.backfillService = backfillService;
        this.fingerprintService = fingerprintService;
        this.reviewQueueService = reviewQueueService;
        this.tagWriter = tagWriter;
        this.fileSystemUtils = fileSystemUtils;
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "mb-contribution-checker");
            t.setDaemon(true);
            t.setPriority(Thread.MIN_PRIORITY);
            return t;
        });
        recoverInterruptedCheckingItems();
    }

    /** 联网归档完成时由 RecoveryService 传递的轻量上下文快照。 */
    public record ArchiveSnapshot(
        String reviewItemId,
        ReviewItem.OnlineCandidate candidate,
        String finalAlbum,
        String finalArtist,
        List<String> finalAlbumArtists,
        String finalDate,
        String editionComment,
        Path archivedOutputDir,
        List<Path> archivedFiles,
        Map<String, MetadataUtils.EffectiveEntityMbid> effectiveEntityMbids,
        Map<String, ResolvedTrackSnapshot> resolvedTracksByOriginalPath,
        CoverCapture coverCapture
    ) { }

    public record ResolvedTrackSnapshot(
        String archivedFilePath,
        double preciseDurationSec,
        String existingRecordingId,
        List<String> composers,
        List<String> lyricists,
        List<String> arrangers,
        String composerSource,
        String lyricistSource,
        String arrangerSource
    ) { }

    public record CoverCapture(
        String origin,
        String publicUrl,
        String originPageUrl,
        byte[] rawUncompressedBytes
    ) { }

    /** 详情视图，包含原始条目及动态构造的 Seeding / CAA / Works 引导对象。 */
    public record DetailView(
        MbContributionItem item,
        MusicBrainzSeedBuilder.SeedPayload seedPayload,
        MusicBrainzCreditSanitizer.CoverArtGuide coverGuide,
        MusicBrainzCreditSanitizer.WorksGuide worksGuide,
        boolean acoustIdReady,
        boolean acoustIdUserKeySet
    ) { }

    /** 草稿编辑补丁。 */
    public record DraftPatch(
        String title,
        String comment,
        Boolean useExistingReleaseGroup,
        String releaseType,
        String releaseDate,
        String country,
        String mediaFormat,
        String label,
        String catalogNumber,
        String barcode,
        String language,
        String script,
        List<String> includedSourceUrls,
        Map<String, String> labelMbidOverrides,
        Map<String, String> trackRecordingOverrides
    ) {
        public DraftPatch(String title, String comment, Boolean useExistingReleaseGroup,
                          String releaseType, String releaseDate, String country,
                          String mediaFormat, String label, String catalogNumber,
                          String barcode, String language, String script,
                          List<String> includedSourceUrls) {
            this(title, comment, useExistingReleaseGroup, releaseType, releaseDate, country,
                mediaFormat, label, catalogNumber, barcode, language, script,
                includedSourceUrls, null, null);
        }
    }

    /** 启动恢复：重新调度崩溃前停留在 CHECKING 状态的条目，避免重启后永久卡在预检中。 */
    private void recoverInterruptedCheckingItems() {
        if (store == null) return;
        List<MbContributionItem> stuck = store.list(MbContributionItem.Status.CHECKING, false);
        for (MbContributionItem item : stuck) {
            if (item == null || item.getId() == null) continue;
            final String itemId = item.getId();
            if (!executor.isShutdown()) {
                executor.submit(() -> runExistenceCheckInternal(itemId, false));
            } else {
                try {
                    store.update(itemId, it -> {
                        if (it.getStatus() == MbContributionItem.Status.CHECKING) {
                            it.setCheckCase(MbContributionItem.CheckCase.ERROR);
                            it.setCheckCode("CHECK_INTERRUPTED");
                            it.setCheckMessage("上次预检因服务重启中断，可点击重新预检");
                            it.setStatus(MbContributionItem.Status.CHECK_FAILED);
                        }
                    });
                } catch (Exception ignored) {
                }
            }
        }
    }

    /**
     * 联网确认归档完成后非阻塞触发存在性预检并按四类分流入队：
     * 在请求线程上仅做开关判断与任务投递，将文件探测、草稿落盘、封面备份与 MB 查询全部移至后台线程执行。
     */
    public Future<?> enqueueAfterOnlineArchive(ArchiveSnapshot snapshot) {
        if (snapshot == null || snapshot.candidate() == null) {
            return null;
        }
        MusicConfig.MbContributionSettings settings = config == null
            ? new MusicConfig.MbContributionSettings(true, true)
            : config.getMbContributionSettings();
        if (!settings.enabled() || !settings.autoCheckAfterArchive()) {
            return null;
        }
        if (executor.isShutdown()) {
            return null;
        }
        return executor.submit(() -> {
            try {
                MbContributionItem.ReleaseDraft draft = buildDraftFromSnapshot(snapshot);
                String caseDReason = MusicBrainzExistenceChecker.evaluateCaseDIneligibility(draft);
                if (caseDReason != null) {
                    log.debug("联网归档专辑不满足自动回馈 MusicBrainz 条件（Case D），已跳过: {} ({})",
                        draft.getTitle(), caseDReason);
                    return;
                }
                MbContributionItem initial = buildInitialItem(snapshot, draft);
                MbContributionItem saved = store.upsert(initial);
                saveCapturedCoverIfNeeded(saved.getId(), snapshot.coverCapture());
                runExistenceCheckInternal(saved.getId(), true);
            } catch (Exception e) {
                log.warn("后台处理 MusicBrainz 回馈入队失败: {}", e.getMessage());
            }
        });
    }

    /**
     * 从已确认的联网 {@link ReviewItem} 手动发起存在性预检并创建/刷新待回馈条目。
     */
    public DetailView createFromReviewItem(String reviewItemId) throws IOException, InterruptedException {
        if (reviewItemId == null || reviewItemId.isBlank()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "review.item.id.required", "缺少待确认条目 ID");
        }
        if (reviewQueueService == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(503, "review.queue.unavailable", "待确认队列不可用");
        }
        ReviewItem reviewItem = reviewQueueService.get(reviewItemId.trim());
        if (reviewItem == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "item.not.found", "未找到对应的待确认条目");
        }
        if (reviewItem.getStatus() != ReviewItem.Status.CONFIRMED
                || reviewItem.getVerificationSource() != ReviewItem.VerificationSource.ONLINE_SEARCH) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.contribution.review.not.online.confirmed",
                "仅支持从已确认的联网归档条目发起 MusicBrainz 回馈");
        }

        // 若已存在活跃条目，直接重检并返回
        Optional<MbContributionItem> existing = store.findByReviewItemId(reviewItem.getId());
        if (existing.isPresent() && !existing.get().isTerminal()) {
            return recheck(existing.get().getId());
        }

        ReviewItem.OnlineCandidate chosen = findChosenCandidate(reviewItem);
        if (chosen == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "online.candidate.not.found",
                "该历史条目缺少联网候选明细，无法构造回馈草稿");
        }

        List<Path> archivedFiles = resolveArchivedFilesFromReviewItem(reviewItem);
        Path archivedDir = resolveCommonDir(archivedFiles, reviewItem);
        MbContributionItem.ReleaseDraft draft = buildDraftFromConfirmedReview(reviewItem, chosen, archivedFiles);
        MbContributionItem item = new MbContributionItem();
        item.setReviewItemId(reviewItem.getId());
        item.setArchivedOutputDir(archivedDir == null ? null : archivedDir.toAbsolutePath().normalize().toString());
        item.setArchivedFilePaths(archivedFiles.stream().map(p -> p.toAbsolutePath().normalize().toString()).toList());
        item.setStatus(MbContributionItem.Status.CHECKING);
        item.setDraft(draft);

        CoverCapture coverCapture = captureCoverFromConfirmedReview(reviewItem, chosen, archivedFiles);
        MbContributionItem saved = store.upsert(item);
        saveCapturedCoverIfNeeded(saved.getId(), coverCapture);

        runExistenceCheckInternal(saved.getId(), false);
        return getDetailView(saved.getId()).orElseThrow(() ->
            new MusicBrainzReleaseBackfillService.BackfillException(500, "mb.contribution.create.failed", "创建回馈条目失败"));
    }

    public List<MbContributionItem> list(MbContributionItem.Status statusFilter, boolean actionableOnly) {
        return store.list(statusFilter, null, actionableOnly);
    }

    public List<MbContributionItem> list(MbContributionItem.Status statusFilter,
                                         MbContributionItem.Kind kindFilter,
                                         boolean actionableOnly) {
        return store.list(statusFilter, kindFilter, actionableOnly);
    }

    public Map<String, Object> stats() {
        Map<String, Object> stats = store.stats();
        MusicConfig.MbContributionSettings settings = config == null
            ? new MusicConfig.MbContributionSettings(true, true)
            : config.getMbContributionSettings();
        stats.put("enabled", settings.enabled());
        stats.put("autoCheckAfterArchive", settings.autoCheckAfterArchive());
        stats.put("acoustIdUserKeySet", isAcoustIdUserKeySet());
        stats.put("acoustIdReady", isAcoustIdSubmitReady());
        return stats;
    }

    public Optional<DetailView> getDetailView(String id) {
        MbContributionItem item = store.get(id);
        if (item == null) {
            return Optional.empty();
        }
        return Optional.of(toDetailView(item));
    }

    public DetailView recheck(String id) throws IOException, InterruptedException {
        MbContributionItem existing = store.get(id);
        if (existing == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        runExistenceCheckInternal(existing.getId(), false);
        return getDetailView(existing.getId()).orElseThrow();
    }

    /** 解析并严格校验用户提交的 MusicBrainz Label URL 或纯 UUID。 */
    public static String extractLabelMbid(String rawUrlOrMbid) {
        if (rawUrlOrMbid == null || rawUrlOrMbid.isBlank()) return null;
        String trimmed = rawUrlOrMbid.trim();
        String direct = MusicBrainzArtistCache.normalizeValidMbid(trimmed);
        if (direct != null) return direct;
        Matcher m = MB_LABEL_URL_PATTERN.matcher(trimmed);
        return m.matches() ? MusicBrainzArtistCache.normalizeValidMbid(m.group(1)) : null;
    }

    /** 解析并严格校验用户提交的 MusicBrainz Recording URL 或纯 UUID。 */
    public static String extractRecordingMbid(String rawUrlOrMbid) {
        if (rawUrlOrMbid == null || rawUrlOrMbid.isBlank()) return null;
        String trimmed = rawUrlOrMbid.trim();
        String direct = MusicBrainzArtistCache.normalizeValidMbid(trimmed);
        if (direct != null) return direct;
        Matcher m = MB_RECORDING_URL_PATTERN.matcher(trimmed);
        return m.matches() ? MusicBrainzArtistCache.normalizeValidMbid(m.group(1)) : null;
    }

    public DetailView updateDraft(String id, DraftPatch patch) throws IOException {
        if (patch == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "invalid.request", "缺少草稿更新参数");
        }
        // 严格预校验 Label 与 Recording MBID 覆盖参数
        Map<String, String> normalizedLabelOverrides = new LinkedHashMap<>();
        if (patch.labelMbidOverrides() != null) {
            for (Map.Entry<String, String> e : patch.labelMbidOverrides().entrySet()) {
                String rawName = trimToNull(e.getKey());
                if (rawName == null) {
                    throw new MusicBrainzReleaseBackfillService.BackfillException(400, "invalid.request", "厂牌名不能为空");
                }
                String rawVal = e.getValue();
                if (rawVal == null || rawVal.isBlank()) {
                    normalizedLabelOverrides.put(rawName, "");
                } else {
                    String valid = extractLabelMbid(rawVal);
                    if (valid == null) {
                        throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                            "mb.contribution.label.mbid.invalid",
                            "非法的 MusicBrainz Label MBID 或链接: " + rawVal.trim());
                    }
                    normalizedLabelOverrides.put(rawName, valid);
                }
            }
        }
        Map<String, String> normalizedRecOverrides = new LinkedHashMap<>();
        if (patch.trackRecordingOverrides() != null) {
            for (Map.Entry<String, String> e : patch.trackRecordingOverrides().entrySet()) {
                String posKey = trimToNull(e.getKey());
                if (posKey == null || !posKey.matches("^\\d+:\\d+$")) {
                    throw new MusicBrainzReleaseBackfillService.BackfillException(400, "invalid.request",
                        "曲目定位键格式无效（应为 discNo:trackNo）");
                }
                String rawVal = e.getValue();
                if (rawVal == null || rawVal.isBlank()) {
                    normalizedRecOverrides.put(posKey, "");
                } else {
                    String valid = extractRecordingMbid(rawVal);
                    if (valid == null) {
                        throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                            "mb.contribution.recording.mbid.invalid",
                            "非法的 MusicBrainz Recording MBID 或链接: " + rawVal.trim());
                    }
                    normalizedRecOverrides.put(posKey, valid);
                }
            }
        }

        MbContributionItem snapshot = store.get(id);
        if (snapshot == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        MbContributionItem.ReleaseDraft snapDraft = snapshot.getDraft();

        // P2-30: 校验每个 Recording 覆盖键是否唯一匹配当前草稿中的曲目
        if (!normalizedRecOverrides.isEmpty()) {
            validateTrackOverrideKeysMatch(snapDraft, normalizedRecOverrides.keySet());
        }

        // P2-29: 若手工输入的 Label / Recording MBID 不在已有候选列表中，向 MusicBrainz 核验实体存在性与类型
        Map<String, MusicBrainzClient.LabelMatch> verifiedLabels = verifyCustomLabelOverrides(snapDraft, normalizedLabelOverrides);
        verifyCustomRecordingOverrides(snapDraft, normalizedRecOverrides);

        java.util.concurrent.atomic.AtomicReference<MusicBrainzReleaseBackfillService.BackfillException> validationError =
            new java.util.concurrent.atomic.AtomicReference<>();
        Optional<MbContributionItem> updated = store.update(id, item -> {
            MbContributionItem.ReleaseDraft d = item.getDraft();
            if (!normalizedRecOverrides.isEmpty()) {
                try {
                    validateTrackOverrideKeysMatch(d, normalizedRecOverrides.keySet());
                } catch (MusicBrainzReleaseBackfillService.BackfillException ex) {
                    validationError.set(ex);
                    return;
                }
            }
            if (patch.useExistingReleaseGroup() != null) {
                item.setUseExistingReleaseGroup(patch.useExistingReleaseGroup());
            }
            if (patch.title() != null) d.setTitle(trimToNull(patch.title()));
            if (patch.comment() != null) d.setComment(trimToNull(patch.comment()));
            if (patch.releaseType() != null) d.setReleaseType(trimToNull(patch.releaseType()));
            if (patch.releaseDate() != null) {
                String rawDate = trimToNull(patch.releaseDate());
                String normDate = MusicBrainzSeedBuilder.normalizeReleaseDate(rawDate);
                d.setReleaseDate(normDate != null ? normDate : rawDate);
            }
            if (patch.country() != null) {
                String c = trimToNull(patch.country());
                d.setCountry(c == null ? null : c.toUpperCase(Locale.ROOT));
            }
            if (patch.mediaFormat() != null) d.setMediaFormat(trimToNull(patch.mediaFormat()));
            if (patch.label() != null) d.setLabel(trimToNull(patch.label()));
            if (patch.catalogNumber() != null) d.setCatalogNumber(trimToNull(patch.catalogNumber()));
            if (patch.barcode() != null) d.setBarcode(trimToNull(patch.barcode()));
            if (patch.language() != null) d.setLanguage(trimToNull(patch.language()));
            if (patch.script() != null) d.setScript(trimToNull(patch.script()));
            if (patch.includedSourceUrls() != null && d.getSourceUrls() != null) {
                Set<String> wanted = new LinkedHashSet<>();
                for (String u : patch.includedSourceUrls()) {
                    if (u != null && !u.isBlank()) {
                        wanted.add(u.trim());
                        String canon = MusicBrainzSeedBuilder.canonicalSafePublicHttpUrl(u);
                        if (canon != null) wanted.add(canon);
                    }
                }
                for (MbContributionItem.SourceUrlEntry src : d.getSourceUrls()) {
                    if (src != null && src.getUrl() != null) {
                        String raw = src.getUrl().trim();
                        String canon = MusicBrainzSeedBuilder.canonicalSafePublicHttpUrl(raw);
                        src.setIncluded(wanted.contains(raw) || (canon != null && wanted.contains(canon)));
                    }
                }
            }
            if (!normalizedLabelOverrides.isEmpty()) {
                applyLabelMbidOverrides(d, normalizedLabelOverrides, verifiedLabels);
            }
            if (!normalizedRecOverrides.isEmpty()) {
                applyTrackRecordingOverrides(d, normalizedRecOverrides);
            }
            d.setDraftReviewedByUser(true);
        });
        if (validationError.get() != null) {
            throw validationError.get();
        }
        if (updated.isEmpty()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        return toDetailView(updated.get());
    }

    private static void validateTrackOverrideKeysMatch(MbContributionItem.ReleaseDraft draft, Set<String> keys)
            throws MusicBrainzReleaseBackfillService.BackfillException {
        Map<String, Integer> counts = new LinkedHashMap<>();
        if (draft != null && draft.getTracks() != null) {
            for (MbContributionItem.ContributionTrack ct : draft.getTracks()) {
                if (ct == null) continue;
                int disc = ct.getDiscNo() > 0 ? ct.getDiscNo() : 1;
                String key = disc + ":" + ct.getTrackNo();
                counts.merge(key, 1, Integer::sum);
            }
        }
        for (String key : keys) {
            int matched = counts.getOrDefault(key, 0);
            if (matched != 1) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                    "mb.contribution.track.not.found",
                    "曲目定位键未唯一匹配当前草稿曲目: " + key);
            }
        }
    }

    private Map<String, MusicBrainzClient.LabelMatch> verifyCustomLabelOverrides(
            MbContributionItem.ReleaseDraft draft,
            Map<String, String> overrides) throws MusicBrainzReleaseBackfillService.BackfillException {
        Map<String, MusicBrainzClient.LabelMatch> verified = new LinkedHashMap<>();
        if (overrides.isEmpty() || mbClient == null) {
            return verified;
        }
        Map<String, MbContributionItem.LabelResolution> existingByNorm = new LinkedHashMap<>();
        if (draft != null && draft.getLabelResolutions() != null) {
            for (MbContributionItem.LabelResolution lr : draft.getLabelResolutions()) {
                if (lr != null && meaningful(lr.getRawName())) {
                    existingByNorm.put(MusicBrainzLabelResolver.normalizeForComparison(lr.getRawName()), lr);
                }
            }
        }
        for (Map.Entry<String, String> e : overrides.entrySet()) {
            String targetMbid = e.getValue();
            if (targetMbid == null || targetMbid.isEmpty() || verified.containsKey(targetMbid)) continue;
            MbContributionItem.LabelResolution existing = existingByNorm.get(
                MusicBrainzLabelResolver.normalizeForComparison(e.getKey()));
            boolean inCandidates = false;
            if (existing != null) {
                if (targetMbid.equalsIgnoreCase(existing.getSelectedMbid()) && meaningful(existing.getCanonicalName())) {
                    inCandidates = true;
                } else if (existing.getCandidates() != null) {
                    for (MbContributionItem.LabelCandidate c : existing.getCandidates()) {
                        if (c != null && targetMbid.equalsIgnoreCase(c.getMbid())) {
                            inCandidates = true;
                            break;
                        }
                    }
                }
            }
            if (inCandidates) continue;
            Optional<MusicBrainzClient.LabelMatch> hit;
            try {
                hit = mbClient.getLabelById(targetMbid);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new MusicBrainzReleaseBackfillService.BackfillException(503,
                    "mb.contribution.verify.interrupted", "核验 Label MBID 被中断");
            } catch (IOException ioe) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(502,
                    "mb.contribution.label.verify.failed", "核验 Label MBID 失败: " + ioe.getMessage());
            }
            if (hit == null || hit.isEmpty()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                    "mb.contribution.label.mbid.invalid",
                    "MusicBrainz 中未找到对应的 Label 实体: " + targetMbid);
            }
            verified.put(targetMbid, hit.get());
        }
        return verified;
    }

    private void verifyCustomRecordingOverrides(MbContributionItem.ReleaseDraft draft,
                                                Map<String, String> overrides)
            throws MusicBrainzReleaseBackfillService.BackfillException {
        if (overrides.isEmpty() || mbClient == null) {
            return;
        }
        Map<String, MbContributionItem.ContributionTrack> byPos = new LinkedHashMap<>();
        if (draft != null && draft.getTracks() != null) {
            for (MbContributionItem.ContributionTrack ct : draft.getTracks()) {
                if (ct == null) continue;
                int disc = ct.getDiscNo() > 0 ? ct.getDiscNo() : 1;
                byPos.put(disc + ":" + ct.getTrackNo(), ct);
            }
        }
        Set<String> alreadyVerified = new LinkedHashSet<>();
        for (Map.Entry<String, String> e : overrides.entrySet()) {
            String targetMbid = e.getValue();
            if (targetMbid == null || targetMbid.isEmpty() || alreadyVerified.contains(targetMbid)) continue;
            MbContributionItem.ContributionTrack track = byPos.get(e.getKey());
            boolean inCandidates = false;
            if (track != null) {
                if (targetMbid.equalsIgnoreCase(track.getExistingRecordingId())
                        && (track.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED
                            || track.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED)) {
                    inCandidates = true;
                } else if (track.getRecordingCandidates() != null) {
                    for (MbContributionItem.RecordingCandidate c : track.getRecordingCandidates()) {
                        if (c != null && targetMbid.equalsIgnoreCase(c.getRecordingId())) {
                            inCandidates = true;
                            break;
                        }
                    }
                }
            }
            if (inCandidates) continue;
            Optional<MusicBrainzClient.RecordingSearchHit> hit;
            try {
                hit = mbClient.getRecordingSummaryById(targetMbid);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw new MusicBrainzReleaseBackfillService.BackfillException(503,
                    "mb.contribution.verify.interrupted", "核验 Recording MBID 被中断");
            } catch (IOException ioe) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(502,
                    "mb.contribution.recording.verify.failed", "核验 Recording MBID 失败: " + ioe.getMessage());
            }
            if (hit == null || hit.isEmpty()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                    "mb.contribution.recording.mbid.invalid",
                    "MusicBrainz 中未找到对应的 Recording 实体: " + targetMbid);
            }
            alreadyVerified.add(targetMbid);
        }
    }

    private static void applyLabelMbidOverrides(MbContributionItem.ReleaseDraft draft,
                                                Map<String, String> overrides,
                                                Map<String, MusicBrainzClient.LabelMatch> verifiedLabels) {
        List<MbContributionItem.LabelResolution> existing = new ArrayList<>(draft.getLabelResolutions());
        Map<String, MbContributionItem.LabelResolution> byNorm = new LinkedHashMap<>();
        for (MbContributionItem.LabelResolution lr : existing) {
            if (lr != null && meaningful(lr.getRawName())) {
                byNorm.put(MusicBrainzLabelResolver.normalizeForComparison(lr.getRawName()), lr);
            }
        }
        for (Map.Entry<String, String> e : overrides.entrySet()) {
            String rawName = e.getKey();
            String normKey = MusicBrainzLabelResolver.normalizeForComparison(rawName);
            String targetMbid = e.getValue();
            MbContributionItem.LabelResolution lr = byNorm.get(normKey);
            if (lr == null) {
                lr = new MbContributionItem.LabelResolution();
                lr.setRawName(rawName);
                byNorm.put(normKey, lr);
            }
            lr.setManualOverride(true);
            if (targetMbid.isEmpty()) {
                lr.setStatus(MbContributionItem.LabelResolutionStatus.NOT_FOUND);
                lr.setSelectedMbid(null);
                lr.setCanonicalName(null);
                lr.setType(null);
                lr.setCountry(null);
                lr.setDisambiguation(null);
                lr.setRoleWarning(MusicBrainzLabelResolver.buildRoleWarning(
                    rawName, MusicBrainzLabelResolver.hasCopyrightPrefix(rawName), null));
                lr.setReason("用户手工取消绑定 Label MBID");
            } else {
                MbContributionItem.LabelCandidate matched = null;
                if (lr.getCandidates() != null) {
                    for (MbContributionItem.LabelCandidate c : lr.getCandidates()) {
                        if (c != null && targetMbid.equalsIgnoreCase(c.getMbid())) {
                            matched = c;
                            break;
                        }
                    }
                }
                MusicBrainzClient.LabelMatch verified = verifiedLabels == null ? null : verifiedLabels.get(targetMbid);
                lr.setStatus(MbContributionItem.LabelResolutionStatus.RESOLVED);
                lr.setSelectedMbid(targetMbid);
                if (matched != null) {
                    lr.setCanonicalName(meaningful(matched.getName()) ? matched.getName() : null);
                    lr.setType(matched.getType());
                    lr.setCountry(matched.getCountry());
                    lr.setDisambiguation(matched.getDisambiguation());
                    lr.setRoleWarning(MusicBrainzLabelResolver.buildRoleWarning(
                        rawName, MusicBrainzLabelResolver.hasCopyrightPrefix(rawName), matched.getType()));
                } else if (verified != null) {
                    lr.setCanonicalName(meaningful(verified.name()) ? verified.name() : null);
                    lr.setType(verified.type());
                    lr.setCountry(verified.country());
                    lr.setDisambiguation(verified.disambiguation());
                    lr.setRoleWarning(MusicBrainzLabelResolver.buildRoleWarning(
                        rawName, MusicBrainzLabelResolver.hasCopyrightPrefix(rawName), verified.type()));
                } else {
                    lr.setCanonicalName(null);
                    lr.setType(null);
                    lr.setCountry(null);
                    lr.setDisambiguation(null);
                    lr.setRoleWarning(MusicBrainzLabelResolver.buildRoleWarning(
                        rawName, MusicBrainzLabelResolver.hasCopyrightPrefix(rawName), null));
                }
                lr.setReason("用户手工确认 Label MBID");
            }
        }
        draft.setLabelResolutions(new ArrayList<>(byNorm.values()));
    }

    private static void applyTrackRecordingOverrides(MbContributionItem.ReleaseDraft draft,
                                                     Map<String, String> overrides) {
        if (draft.getTracks() == null) return;
        for (MbContributionItem.ContributionTrack ct : draft.getTracks()) {
            if (ct == null) continue;
            int disc = ct.getDiscNo() > 0 ? ct.getDiscNo() : 1;
            String key = disc + ":" + ct.getTrackNo();
            if (!overrides.containsKey(key)) continue;
            String val = overrides.get(key);
            if (val == null || val.isEmpty()) {
                ct.setExistingRecordingId(null);
                ct.setExistingRecordingSource("MANUAL_NEW");
                ct.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.MANUAL_NEW);
            } else {
                ct.setExistingRecordingId(val);
                ct.setExistingRecordingSource("MANUAL");
                ct.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED);
            }
        }
    }

    /** 逐轨幕后人员人工核对补丁。 */
    public record TrackCreditsPatch(
        Integer discNo,
        Integer trackNo,
        String recordingId,
        List<String> composers,
        List<String> lyricists,
        List<String> arrangers,
        Boolean clearComposer,
        Boolean clearLyricist,
        Boolean clearArranger,
        String composerSource,
        String lyricistSource,
        String arrangerSource,
        Integer composerConflictIndex,
        Integer lyricistConflictIndex,
        Integer arrangerConflictIndex
    ) {
        public TrackCreditsPatch(Integer discNo, Integer trackNo, String recordingId,
                                 List<String> composers, List<String> lyricists, List<String> arrangers,
                                 Boolean clearComposer, Boolean clearLyricist, Boolean clearArranger,
                                 String composerSource, String lyricistSource, String arrangerSource) {
            this(discNo, trackNo, recordingId, composers, lyricists, arrangers,
                clearComposer, clearLyricist, clearArranger,
                composerSource, lyricistSource, arrangerSource,
                null, null, null);
        }
    }

    /** 幕后人员核对保存请求（含逐轨词曲编与人物级 Artist MBID 覆盖）。 */
    public record CreditsPatch(
        List<TrackCreditsPatch> tracks,
        Map<String, String> entityMbidOverrides
    ) { }

    public record ApplyLocalCreditsResponse(
        DetailView detail,
        int updatedFiles,
        int skippedTracks
    ) { }

    public record RecheckRemoteCreditsResponse(
        DetailView detail,
        int syncedRecordCount,
        int remainingMissingTrackCount,
        boolean allComplete
    ) { }

    /** 解析并严格校验用户提交的 MusicBrainz Artist URL 或纯 UUID。 */
    public static String extractArtistMbid(String rawUrlOrMbid) {
        if (rawUrlOrMbid == null || rawUrlOrMbid.isBlank()) {
            return null;
        }
        String trimmed = rawUrlOrMbid.trim();
        String direct = MusicBrainzArtistCache.normalizeValidMbid(trimmed);
        if (direct != null) {
            return direct;
        }
        Matcher m = MB_ARTIST_URL_PATTERN.matcher(trimmed);
        if (m.matches()) {
            return MusicBrainzArtistCache.normalizeValidMbid(m.group(1));
        }
        return null;
    }

    /** 保存用户在工作台核对后的逐轨幕后人员与人物级 Artist MBID 覆盖。 */
    public DetailView updateCredits(String id, CreditsPatch patch) throws IOException {
        if (patch == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "invalid.request", "缺少幕后人员更新参数");
        }
        MbContributionItem existing = store.get(id);
        if (existing == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        if (!existing.isCreditsEnrichment()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.contribution.kind.unsupported",
                "仅幕后人员补录条目支持此操作");
        }
        if (existing.isTerminal()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(409, "item.already.resolved",
                "该条目已完结或忽略，无法继续修改");
        }

        // 先严格预校验全部 entityMbidOverrides，避免非法 UUID 或空人物名绕过校验或部分落盘
        Map<String, String> normalizedOverrides = new LinkedHashMap<>();
        Map<String, String> rawKeyByNormKey = new LinkedHashMap<>();
        if (patch.entityMbidOverrides() != null) {
            for (Map.Entry<String, String> e : patch.entityMbidOverrides().entrySet()) {
                String rawKey = e.getKey();
                String rawVal = e.getValue();
                String normKey = rawKey == null ? "" : MusicBrainzArtistCache.normalizePersonKey(rawKey);
                if (rawKey == null || rawKey.isBlank() || normKey.isEmpty()) {
                    if (rawVal != null && !rawVal.isBlank()) {
                        throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                            "mb.contribution.artist.mbid.invalid",
                            "entityMbidOverrides 存在空人物名键值");
                    }
                    throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                        "invalid.request",
                        "entityMbidOverrides 人物名不能为空");
                }
                if (rawVal == null || rawVal.isBlank()) {
                    normalizedOverrides.put(normKey, "");
                    rawKeyByNormKey.put(normKey, rawKey.trim());
                } else {
                    String valid = extractArtistMbid(rawVal);
                    if (valid == null) {
                        throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                            "mb.contribution.artist.mbid.invalid",
                            "非法的 MusicBrainz Artist MBID 或链接: " + rawVal.trim());
                    }
                    normalizedOverrides.put(normKey, valid);
                    rawKeyByNormKey.put(normKey, rawKey.trim());
                }
            }
        }

        // 预校验所有轨道选择器与冲突候选索引，避免静默忽略未知轨道或越界索引
        List<MbContributionItem.ContributionTrack> preTracks = existing.getDraft() == null
            ? List.of() : existing.getDraft().getTracks();
        if (patch.tracks() != null) {
            for (TrackCreditsPatch tp : patch.tracks()) {
                if (tp == null) continue;
                MbContributionItem.ContributionTrack ct = findMatchingContributionTrack(preTracks, tp);
                if (ct == null) {
                    throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                        "mb.contribution.track.not.found",
                        "提交的曲目定位参数在当前补录卡片中无唯一匹配");
                }
                ReviewItem.TrackCreditDetail detail = ct.getOnlineCreditDetail();
                validateConflictIndex(tp.composerConflictIndex(), detail == null ? null : detail.getComposers());
                validateConflictIndex(tp.lyricistConflictIndex(), detail == null ? null : detail.getLyricists());
                validateConflictIndex(tp.arrangerConflictIndex(), detail == null ? null : detail.getArrangers());
            }
        }

        Optional<MbContributionItem> updated = store.update(id, item -> {
            if (!item.isCreditsEnrichment()) {
                throw new IllegalStateException("mb.contribution.kind.unsupported");
            }
            MbContributionItem.ReleaseDraft draft = item.getDraft();
            if (draft == null) {
                draft = new MbContributionItem.ReleaseDraft();
                item.setDraft(draft);
            }
            if (patch.tracks() != null && draft.getTracks() != null) {
                for (TrackCreditsPatch tp : patch.tracks()) {
                    if (tp == null) continue;
                    MbContributionItem.ContributionTrack ct = findMatchingContributionTrack(draft.getTracks(), tp);
                    if (ct == null) continue;
                    ReviewItem.TrackCreditDetail detail = ct.getOnlineCreditDetail();
                    applyRolePatch(ct, "composers", tp.composers(), tp.clearComposer(), tp.composerSource(),
                        tp.composerConflictIndex(), ct.getMbExistingComposers(), ct.getLocalHintComposers(),
                        detail == null ? null : detail.getComposers());
                    applyRolePatch(ct, "lyricists", tp.lyricists(), tp.clearLyricist(), tp.lyricistSource(),
                        tp.lyricistConflictIndex(), ct.getMbExistingLyricists(), ct.getLocalHintLyricists(),
                        detail == null ? null : detail.getLyricists());
                    applyRolePatch(ct, "arrangers", tp.arrangers(), tp.clearArranger(), tp.arrangerSource(),
                        tp.arrangerConflictIndex(), ct.getMbExistingArrangers(), ct.getLocalHintArrangers(),
                        detail == null ? null : detail.getArrangers());
                    rebuildAggregatedTrackEvidence(ct);
                }
            }

            if (!normalizedOverrides.isEmpty()) {
                Map<String, MbContributionItem.EntityMbidRef> mbids = new LinkedHashMap<>(draft.getEntityMbids());
                Map<String, ReviewItem.EntityMbidResolution> resolutions = new LinkedHashMap<>(draft.getEntityMbidResolutions());
                for (Map.Entry<String, String> e : normalizedOverrides.entrySet()) {
                    String normKey = e.getKey();
                    String targetMbid = e.getValue();
                    ReviewItem.EntityMbidResolution res = resolutions.get(normKey);
                    if (targetMbid.isEmpty()) {
                        mbids.remove(normKey);
                        if (res == null) {
                            res = new ReviewItem.EntityMbidResolution();
                            res.setNormalizedKey(normKey);
                            res.setDisplayName(rawKeyByNormKey.getOrDefault(normKey, normKey));
                        }
                        res.setStatus(ReviewItem.EntityMbidStatus.NOT_FOUND);
                        res.setSelectedMbid(null);
                        res.setSelectedName(null);
                        res.setSelectedSortName(null);
                        res.setSelectedDisambiguation(null);
                        res.setSource(ReviewItem.EntityMbidSource.MANUAL);
                        res.setReason("manual_unbind");
                        resolutions.put(normKey, res);
                    } else {
                        ReviewItem.EntityMbidCandidate matchedCand = findCandidateByMbid(res, targetMbid);
                        String displayName = res != null && meaningful(res.getDisplayName())
                            ? res.getDisplayName() : rawKeyByNormKey.getOrDefault(normKey, normKey);
                        String canonicalName = matchedCand != null && meaningful(matchedCand.getName())
                            ? matchedCand.getName() : displayName;
                        String sortName = matchedCand != null ? matchedCand.getSortName() : null;
                        String disambig = matchedCand != null ? matchedCand.getDisambiguation() : null;

                        MbContributionItem.EntityMbidRef ref = new MbContributionItem.EntityMbidRef();
                        ref.setMbid(targetMbid);
                        ref.setDisplayName(displayName);
                        ref.setCanonicalName(canonicalName);
                        ref.setSortName(sortName);
                        ref.setDisambiguation(disambig);
                        ref.setSource("MANUAL");
                        mbids.put(normKey, ref);

                        if (res == null) {
                            res = new ReviewItem.EntityMbidResolution();
                            res.setNormalizedKey(normKey);
                            res.setDisplayName(displayName);
                        }
                        res.setStatus(ReviewItem.EntityMbidStatus.RESOLVED);
                        res.setSelectedMbid(targetMbid);
                        res.setSelectedName(canonicalName);
                        res.setSelectedSortName(sortName);
                        res.setSelectedDisambiguation(disambig);
                        res.setSource(ReviewItem.EntityMbidSource.MANUAL);
                        res.setReason("manual_override");
                        resolutions.put(normKey, res);
                    }
                }
                draft.setEntityMbids(mbids);
                draft.setEntityMbidResolutions(resolutions);
            }
        });
        if (updated.isEmpty()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        return toDetailView(updated.get());
    }

    /**
     * 解耦的原位安全写回：在 {@link LibraryWriteGuard} 内读取最新草稿并与当前音频文件实况比对，
     * 将核对后的词曲编标签及全员对齐的 Artist MBID 写回本地已归档音频；
     * 绝不修改原有 Release/Recording/Artist MBID、封面、歌词或处理记录血缘；任一文件写盘或状态持久化失败整体回滚。
     */
    public ApplyLocalCreditsResponse applyLocalCredits(String id) throws IOException, InterruptedException {
        if (tagWriter == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(503, "tag.writer.unavailable", "标签写入服务不可用");
        }

        record CreditWritePlan(Path realFile, MbContributionItem.ContributionTrack track, MusicMetadata patch) { }

        try (var guard = LibraryWriteGuard.acquireInterruptibly()) {
            // 在写锁内读取最新卡片快照，彻底杜绝写前竞态
            MbContributionItem item = store.get(id);
            if (item == null) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
            }
            if (!item.isCreditsEnrichment()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.contribution.kind.unsupported",
                    "仅幕后人员补录条目支持原位写回");
            }
            if (item.isTerminal()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(409, "item.already.resolved",
                    "该条目已完结或忽略，无法写回本地音频");
            }
            MbContributionItem.ReleaseDraft draft = item.getDraft();
            List<MbContributionItem.ContributionTrack> tracks = draft == null ? List.of() : draft.getTracks();
            Map<String, MbContributionItem.EntityMbidRef> entityMbids = draft == null ? Map.of() : draft.getEntityMbids();

            List<CreditWritePlan> plans = new ArrayList<>();
            Set<Path> seenRealFiles = new LinkedHashSet<>();
            int tracksWithLocalPath = 0;
            int skippedTracks = 0;

            for (MbContributionItem.ContributionTrack ct : tracks) {
                if (ct == null || !meaningful(ct.getLocalFilePath())) {
                    skippedTracks++;
                    continue;
                }
                tracksWithLocalPath++;
                Optional<Path> verified = MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(
                    config, ct.getLocalFilePath());
                if (verified.isEmpty()) {
                    throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                        "mb.credits.local.files.missing",
                        "已归档音频文件不存在或已越出输出目录，已中止写回: " + ct.getTitle());
                }
                Path realFile = verified.get();
                if (!seenRealFiles.add(realFile)) {
                    throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                        "mb.credits.duplicate.target",
                        "检测到多首曲目指向同一本地音频文件，已中止写回以防互相覆盖: " + realFile.getFileName());
                }
                MusicMetadata liveTags = tagWriter.readTags(realFile.toFile());
                MusicMetadata creditPatch = buildLocalCreditPatch(ct, entityMbids, liveTags);
                if (creditPatch == null) {
                    skippedTracks++;
                    continue;
                }
                plans.add(new CreditWritePlan(realFile, ct, creditPatch));
            }

            if (tracksWithLocalPath == 0) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                    "mb.credits.local.files.missing",
                    "该补录条目未绑定任何可写回的本地已归档音频文件");
            }
            if (plans.isEmpty()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                    "mb.credits.nothing.to.write",
                    "尚无已核对且与当前文件存在差异的幕后人员需要写回");
            }

            Map<Path, Path> backups = new LinkedHashMap<>();
            List<Path> attemptedFiles = new ArrayList<>();
            Set<Path> failedRestores = new LinkedHashSet<>();
            MbContributionItem saved;
            int writtenCount = 0;
            try {
                for (CreditWritePlan plan : plans) {
                    Path target = plan.realFile();
                    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) {
                        throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                            "mb.credits.local.files.missing",
                            "目标音频不再是常规文件，已中止写回: " + target.getFileName());
                    }
                    if (!backups.containsKey(target)) {
                        Path backup = Files.createTempFile(target.getParent(), ".mb-credits-bak-", ".tmp");
                        try (var in = Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS)) {
                            Files.copy(in, backup, StandardCopyOption.REPLACE_EXISTING);
                        }
                        backups.put(target, backup);
                    }
                }
                for (CreditWritePlan plan : plans) {
                    Path target = plan.realFile();
                    if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                            || !target.toRealPath().equals(target)) {
                        throw new MusicBrainzReleaseBackfillService.BackfillException(400,
                            "mb.credits.local.files.missing",
                            "写回前目标文件路径发生变更，已中止并回滚: " + target.getFileName());
                    }
                    // 先登记尝试写盘目标，再调用写入器：即便当前文件写入中途返回 false 也能一并从备份恢复
                    attemptedFiles.add(target);
                    boolean ok = tagWriter.updateTagsOnExistingFile(target.toFile(), plan.patch(), null);
                    if (!ok) {
                        throw new MusicBrainzReleaseBackfillService.BackfillException(500,
                            "mb.credits.write.failed",
                            "写回本地音频幕后人员标签失败: " + target.getFileName());
                    }
                    writtenCount++;
                }

                // 在备份清理前完成卡片写回状态落盘，若持久化异常则触发完整音频回滚
                long now = System.currentTimeMillis();
                final int finalWritten = writtenCount;
                saved = store.update(item.getId(), it -> {
                    it.setLocalCreditsWrittenAt(now);
                    it.setLocalCreditsWrittenCount(finalWritten);
                }).orElseThrow(() -> new MusicBrainzReleaseBackfillService.BackfillException(
                    404, "mb.contribution.not.found", "回馈条目不存在"));
            } catch (Exception e) {
                failedRestores.addAll(rollbackCreditFiles(attemptedFiles, backups));
                if (!failedRestores.isEmpty()) {
                    List<String> retainedBackups = new ArrayList<>();
                    for (Path failedTarget : failedRestores) {
                        Path bak = backups.get(failedTarget);
                        if (bak != null) retainedBackups.add(bak.toString());
                    }
                    log.error("幕后人员写回失败且部分文件自动回滚失败，已保留备份文件供人工恢复: {}", retainedBackups);
                    throw new MusicBrainzReleaseBackfillService.BackfillException(500,
                        "mb.credits.rollback.partial",
                        "写回失败且部分文件回滚未完成，已保留临时备份文件: " + String.join(", ", retainedBackups));
                }
                if (e instanceof MusicBrainzReleaseBackfillService.BackfillException be) {
                    throw be;
                }
                throw new MusicBrainzReleaseBackfillService.BackfillException(500,
                    "mb.credits.write.failed",
                    "写回本地音频幕后人员标签异常并已回滚: " + e.getMessage());
            } finally {
                for (Map.Entry<Path, Path> entry : backups.entrySet()) {
                    // 仅删除已成功提交或已成功恢复的备份；回滚失败的文件保留备份避免数据丢失
                    if (failedRestores.contains(entry.getKey())) {
                        continue;
                    }
                    try {
                        Files.deleteIfExists(entry.getValue());
                    } catch (IOException ignored) {
                    }
                }
            }

            LogCollector.addLog("SUCCESS", String.format("已将核对后的幕后人员安全写回 %d 首本地音频: %s",
                writtenCount, saved.getDraft() != null && meaningful(saved.getDraft().getTitle())
                    ? saved.getDraft().getTitle() : saved.getId()));
            return new ApplyLocalCreditsResponse(toDetailView(saved), writtenCount, skippedTracks);
        }
    }

    /**
     * 绕过缓存实时重拉 MusicBrainz 远端 Release 关系，刷新卡片基线并按血缘条件严格同步回写 {@code processed_files.mb_missing_credits}。
     */
    public RecheckRemoteCreditsResponse recheckRemoteCredits(String id) throws IOException, InterruptedException {
        MbContributionItem item = store.get(id);
        if (item == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        if (!item.isCreditsEnrichment()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.contribution.kind.unsupported",
                "仅幕后人员补录条目支持复检远端幕后人员");
        }
        if (mbClient == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(503, "musicbrainz.unavailable", "MusicBrainz 客户端不可用");
        }
        String releaseId = MusicBrainzArtistCache.normalizeValidMbid(item.getLinkedReleaseId());
        if (releaseId == null) {
            releaseId = MusicBrainzArtistCache.normalizeValidMbid(item.getMatchedReleaseId());
        }
        if (releaseId == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.credits.release.missing",
                "该条目尚未关联有效的 MusicBrainz Release MBID，无法复检远端幕后人员");
        }

        Optional<MusicBrainzClient.ReleaseDetail> detailOpt = mbClient.getFullReleaseWithTracklist(releaseId);
        if (detailOpt.isEmpty()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.release.not.found",
                "MusicBrainz 上未找到对应的 Release: " + releaseId);
        }
        MusicBrainzClient.ReleaseDetail detail = detailOpt.get();
        List<MusicBrainzClient.ReleaseTrackDetail> officialTracks = detail.allTracks();
        Map<String, List<MusicBrainzClient.ReleaseTrackDetail>> officialByRec = new LinkedHashMap<>();
        Map<String, MusicBrainzClient.ReleaseTrackDetail> officialByPos = new LinkedHashMap<>();
        for (MusicBrainzClient.ReleaseTrackDetail ot : officialTracks) {
            if (ot == null) continue;
            String rec = MusicBrainzArtistCache.normalizeValidMbid(ot.recordingId());
            if (rec != null) {
                officialByRec.computeIfAbsent(rec, k -> new ArrayList<>()).add(ot);
            }
            officialByPos.putIfAbsent((ot.discNo() > 0 ? ot.discNo() : 1) + ":" + ot.trackNo(), ot);
        }

        record TargetSyncInfo(String missing, String expectedRecId) { }
        Map<String, String> missingBySourceRecordPath = new LinkedHashMap<>();
        Map<String, String> expectedRecBySourcePath = new LinkedHashMap<>();
        Map<String, TargetSyncInfo> syncByTargetPath = new LinkedHashMap<>();
        final int[] counters = new int[4]; // [0]=remaining, [1]=totalTracks, [2]=matchedTracks, [3]=unevaluatedTracks
        long now = System.currentTimeMillis();

        MbContributionItem saved = store.update(item.getId(), it -> {
            it.setRemoteCreditsCheckedAt(now);
            MbContributionItem.ReleaseDraft d = it.getDraft();
            if (d == null) return;
            Map<String, MbContributionItem.EntityMbidRef> mbids = new LinkedHashMap<>(d.getEntityMbids());
            Map<String, ReviewItem.EntityMbidResolution> resolutions = d.getEntityMbidResolutions();
            for (MusicBrainzClient.ReleaseTrackDetail ot : officialTracks) {
                registerAlignedMbCreatorsIfAbsent(mbids, resolutions, ot.composers(), ot.composerIds());
                registerAlignedMbCreatorsIfAbsent(mbids, resolutions, ot.lyricists(), ot.lyricistIds());
                registerAlignedMbCreatorsIfAbsent(mbids, resolutions, ot.arrangers(), ot.arrangerIds());
            }
            d.setEntityMbids(mbids);

            int remaining = 0;
            int totalTracks = 0;
            int matchedTracks = 0;
            int unevaluatedTracks = 0;
            for (MbContributionItem.ContributionTrack ct : d.getTracks()) {
                if (ct == null) continue;
                totalTracks++;
                MusicBrainzClient.ReleaseTrackDetail ot = matchOfficialTrackForRecheck(ct, officialByPos, officialByRec);
                if (ot == null) {
                    if (MbMissingCreditsEvaluator.isMissing(ct.getMbMissingRoles())) {
                        remaining++;
                    }
                    continue;
                }
                matchedTracks++;
                String miss = MusicBrainzCreditsEnrichmentService.evaluateRemoteMissingStrict(ot);
                if (miss == null) {
                    // 远端关系数组缺失时绝不误标为齐全，保留此前已知状态并计为未评估
                    unevaluatedTracks++;
                    if (MbMissingCreditsEvaluator.isMissing(ct.getMbMissingRoles())) {
                        remaining++;
                    }
                    continue;
                }
                ct.setMbExistingComposers(ot.composers());
                ct.setMbExistingLyricists(ot.lyricists());
                ct.setMbExistingArrangers(ot.arrangers());
                ct.setMbHasWorkLink(ot.hasWorkLink());
                ct.setMbMissingRoles(miss);
                if (MbMissingCreditsEvaluator.isMissing(miss)) {
                    remaining++;
                }
                String expectedRec = MusicBrainzArtistCache.normalizeValidMbid(ot.recordingId());
                if (meaningful(ct.getSourceRecordPath())) {
                    missingBySourceRecordPath.put(ct.getSourceRecordPath(), miss);
                    if (expectedRec != null) {
                        expectedRecBySourcePath.put(ct.getSourceRecordPath(), expectedRec);
                    }
                }
                if (meaningful(ct.getLocalFilePath())) {
                    syncByTargetPath.put(normalizeFilePath(ct.getLocalFilePath()), new TargetSyncInfo(miss, expectedRec));
                }
            }
            it.setRemainingMissingTrackCount(remaining);
            counters[0] = remaining;
            counters[1] = totalTracks;
            counters[2] = matchedTracks;
            counters[3] = unevaluatedTracks;
        }).orElseThrow();

        int synced = 0;
        if (processedLogger != null) {
            if (!syncByTargetPath.isEmpty()) {
                List<String> targets = new ArrayList<>(syncByTargetPath.keySet());
                for (ProcessedRecord rec : processedLogger.findRecordsByTargetPaths(targets)) {
                    if (rec == null || rec.status != ProcessedRecord.Status.SUCCESS
                            || !meaningful(rec.filePath) || !meaningful(rec.targetFilePath)) {
                        continue;
                    }
                    TargetSyncInfo info = syncByTargetPath.get(normalizeFilePath(rec.targetFilePath));
                    if (info != null && matchesRecordLineage(rec, releaseId, info.expectedRecId())) {
                        missingBySourceRecordPath.putIfAbsent(rec.filePath, info.missing());
                        if (info.expectedRecId() != null) {
                            expectedRecBySourcePath.putIfAbsent(rec.filePath, info.expectedRecId());
                        }
                    }
                }
                for (ProcessedRecord rec : processedLogger.findRecordsByPaths(targets)) {
                    if (rec == null || rec.status != ProcessedRecord.Status.SUCCESS || !meaningful(rec.filePath)) {
                        continue;
                    }
                    TargetSyncInfo info = syncByTargetPath.get(normalizeFilePath(rec.filePath));
                    if (info != null && matchesRecordLineage(rec, releaseId, info.expectedRecId())) {
                        missingBySourceRecordPath.putIfAbsent(rec.filePath, info.missing());
                        if (info.expectedRecId() != null) {
                            expectedRecBySourcePath.putIfAbsent(rec.filePath, info.expectedRecId());
                        }
                    }
                }
            }
            if (!missingBySourceRecordPath.isEmpty()) {
                try {
                    synced = processedLogger.updateMbMissingCreditsStrict(
                        missingBySourceRecordPath, releaseId, expectedRecBySourcePath);
                } catch (IOException syncEx) {
                    log.error("复检远端幕后人员后同步处理记录失败 (releaseId={}): {}", releaseId, syncEx.getMessage());
                    throw new MusicBrainzReleaseBackfillService.BackfillException(500,
                        "mb.credits.sync.failed",
                        "已刷新远端幕后人员，但同步处理记录状态失败，请重试: " + syncEx.getMessage());
                }
            }
        }

        int remaining = counters[0];
        int totalTracks = counters[1];
        int matchedTracks = counters[2];
        int unevaluatedTracks = counters[3];
        boolean allComplete = totalTracks > 0 && matchedTracks == totalTracks && unevaluatedTracks == 0 && remaining == 0;
        log.info("复检 MusicBrainz 远端幕后人员完成: releaseId={}, matched={}/{}, unevaluated={}, remainingMissing={}, syncedRecords={}",
            releaseId, matchedTracks, totalTracks, unevaluatedTracks, remaining, synced);
        return new RecheckRemoteCreditsResponse(toDetailView(saved), synced, remaining, allComplete);
    }

    private static MusicBrainzClient.ReleaseTrackDetail matchOfficialTrackForRecheck(
            MbContributionItem.ContributionTrack ct,
            Map<String, MusicBrainzClient.ReleaseTrackDetail> officialByPos,
            Map<String, List<MusicBrainzClient.ReleaseTrackDetail>> officialByRec) {
        String rec = MusicBrainzArtistCache.normalizeValidMbid(ct.getExistingRecordingId());
        String posKey = (ct.getDiscNo() > 0 ? ct.getDiscNo() : 1) + ":" + ct.getTrackNo();
        MusicBrainzClient.ReleaseTrackDetail atPos = officialByPos.get(posKey);
        if (atPos != null) {
            if (rec == null || rec.equals(MusicBrainzArtistCache.normalizeValidMbid(atPos.recordingId()))) {
                return atPos;
            }
        }
        if (rec != null) {
            List<MusicBrainzClient.ReleaseTrackDetail> byRec = officialByRec.get(rec);
            if (byRec != null && byRec.size() == 1) {
                return byRec.get(0);
            }
            if (byRec != null && !byRec.isEmpty()) {
                for (MusicBrainzClient.ReleaseTrackDetail cand : byRec) {
                    if ((cand.discNo() > 0 ? cand.discNo() : 1) == (ct.getDiscNo() > 0 ? ct.getDiscNo() : 1)
                            && cand.trackNo() == ct.getTrackNo()) {
                        return cand;
                    }
                }
            }
            return null;
        }
        return atPos;
    }

    private static boolean matchesRecordLineage(ProcessedRecord rec, String expectedReleaseId, String expectedRecordingId) {
        String curRel = MusicBrainzArtistCache.normalizeValidMbid(rec.mbReleaseId);
        if (expectedReleaseId != null && curRel != null && !expectedReleaseId.equals(curRel)) {
            return false;
        }
        String curRec = MusicBrainzArtistCache.normalizeValidMbid(rec.recordingId);
        if (expectedRecordingId != null) {
            if (curRec == null || !expectedRecordingId.equals(curRec)) {
                return false;
            }
        }
        return true;
    }

    private static void validateConflictIndex(Integer conflictIndex, ReviewItem.CreditFieldResult field)
            throws MusicBrainzReleaseBackfillService.BackfillException {
        if (conflictIndex == null) return;
        int size = (field == null || field.getCandidates() == null) ? 0 : field.getCandidates().size();
        if (conflictIndex < 0 || conflictIndex >= size) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "invalid.request",
                "冲突候选索引越界: " + conflictIndex);
        }
    }

    private static MbContributionItem.ContributionTrack findMatchingContributionTrack(
            List<MbContributionItem.ContributionTrack> tracks, TrackCreditsPatch tp) {
        if (tracks == null || tracks.isEmpty() || tp == null) return null;
        String recId = MusicBrainzArtistCache.normalizeValidMbid(tp.recordingId());
        if (tp.recordingId() != null && !tp.recordingId().isBlank() && recId == null) {
            return null;
        }
        if (recId != null && tp.trackNo() != null) {
            int wantDisc = tp.discNo() != null && tp.discNo() > 0 ? tp.discNo() : 1;
            for (MbContributionItem.ContributionTrack ct : tracks) {
                if (ct == null) continue;
                int ctDisc = ct.getDiscNo() > 0 ? ct.getDiscNo() : 1;
                boolean discMatches = tp.discNo() == null || ctDisc == wantDisc;
                if (discMatches && ct.getTrackNo() == tp.trackNo()
                        && recId.equals(MusicBrainzArtistCache.normalizeValidMbid(ct.getExistingRecordingId()))) {
                    return ct;
                }
            }
            // 同时给了 recordingId 和 trackNo 时严格要求匹配，绝不回落到另一碟位
            return null;
        }
        if (recId != null) {
            MbContributionItem.ContributionTrack unique = null;
            for (MbContributionItem.ContributionTrack ct : tracks) {
                if (ct != null && recId.equals(MusicBrainzArtistCache.normalizeValidMbid(ct.getExistingRecordingId()))) {
                    if (unique != null) return null; // 同录音跨碟歧义，要求调用方显式给出 discNo/trackNo
                    unique = ct;
                }
            }
            return unique;
        }
        if (tp.trackNo() != null) {
            int wantDisc = tp.discNo() != null && tp.discNo() > 0 ? tp.discNo() : 1;
            for (MbContributionItem.ContributionTrack ct : tracks) {
                if (ct != null && (ct.getDiscNo() > 0 ? ct.getDiscNo() : 1) == wantDisc && ct.getTrackNo() == tp.trackNo()) {
                    return ct;
                }
            }
        }
        return null;
    }

    private static void applyRolePatch(MbContributionItem.ContributionTrack ct,
                                       String role,
                                       List<String> incomingNames,
                                       Boolean clearFlag,
                                       String requestedSource,
                                       Integer conflictIndex,
                                       List<String> mbExisting,
                                       List<String> localHints,
                                       ReviewItem.CreditFieldResult onlineField) {
        if (clearFlag == null && incomingNames == null && requestedSource == null && conflictIndex == null) {
            return;
        }
        if (Boolean.TRUE.equals(clearFlag)) {
            setTrackRole(ct, role, List.of(), "MANUAL", true, List.of(), List.of());
            return;
        }
        if (incomingNames == null) {
            return;
        }
        List<String> cleaned = MetadataUtils.cleanDistinctCreditNames(incomingNames);
        if (cleaned.isEmpty()) {
            setTrackRole(ct, role, List.of(), "NONE", false, List.of(), List.of());
            return;
        }
        String src = normalizeCreditSource(requestedSource);

        // 1. 显式指定的冲突候选索引：精准绑定该候选的公网出处与引文，来源归类为人工裁决 MANUAL
        if (conflictIndex != null && onlineField != null && onlineField.getCandidates() != null
                && conflictIndex >= 0 && conflictIndex < onlineField.getCandidates().size()) {
            ReviewItem.CreditConflictCandidate chosen = onlineField.getCandidates().get(conflictIndex);
            List<String> safeUrls = sanitizePublicUrls(chosen == null ? null : chosen.getUrls());
            List<String> safeQuotes = chosen == null || chosen.getQuotes() == null ? List.of() : List.copyOf(chosen.getQuotes());
            setTrackRole(ct, role, cleaned, "MANUAL", false, safeUrls, safeQuotes);
            return;
        }

        // 2. 与 MB 远端已有完全一致
        if (sameNameList(cleaned, mbExisting) && (src == null || "MUSICBRAINZ".equals(src))) {
            setTrackRole(ct, role, cleaned, "MUSICBRAINZ", false, List.of(), List.of());
            return;
        }

        // 3. 采纳本地线索：仅当本地线索为空（兼容手工指定）或与本地线索一致时保留 LOCAL，否则视为 MANUAL
        if ("LOCAL".equals(src)) {
            boolean matchesLocal = localHints == null || localHints.isEmpty() || sameNameList(cleaned, localHints);
            setTrackRole(ct, role, cleaned, matchesLocal ? "LOCAL" : "MANUAL", false, List.of(), List.of());
            return;
        }

        // 4. 服务端按已持久化联网证据派生来源，绝不轻信前端伪造的 ONLINE_VERIFIED / ONLINE_PROBABLE
        if (onlineField != null && sameNameList(cleaned, onlineField.getNames())) {
            RoleEvidence ev = extractAnyRoleEvidence(onlineField);
            String derivedSource = derivePersistedOnlineSource(onlineField, src);
            setTrackRole(ct, role, cleaned, derivedSource, false, ev.urls(), ev.quotes());
            return;
        }

        // 5. 兜底匹配冲突候选（向后兼容未传 conflictIndex 的客户端）
        ReviewItem.CreditConflictCandidate matchedConflict = findMatchingConflictCandidate(onlineField, cleaned);
        if (matchedConflict != null) {
            List<String> safeUrls = sanitizePublicUrls(matchedConflict.getUrls());
            List<String> safeQuotes = matchedConflict.getQuotes() == null ? List.of() : List.copyOf(matchedConflict.getQuotes());
            setTrackRole(ct, role, cleaned, "MANUAL", false, safeUrls, safeQuotes);
            return;
        }

        // 6. 其他任何提交一律由服务端定性为 MANUAL（不信任调用方传入的 ONLINE_VERIFIED / ONLINE_PROBABLE / MUSICBRAINZ）
        setTrackRole(ct, role, cleaned, "MANUAL", false, List.of(), List.of());
    }

    private static String derivePersistedOnlineSource(ReviewItem.CreditFieldResult field, String requestedSource) {
        if ("MANUAL".equals(requestedSource)) {
            return "MANUAL";
        }
        if (field == null || field.getStatus() == null) {
            return "MANUAL";
        }
        return switch (field.getStatus()) {
            case VERIFIED -> "ONLINE_VERIFIED";
            case PROBABLE -> "ONLINE_PROBABLE";
            default -> "MANUAL";
        };
    }

    private static List<String> sanitizePublicUrls(List<String> rawUrls) {
        if (rawUrls == null || rawUrls.isEmpty()) return List.of();
        Set<String> out = new LinkedHashSet<>();
        for (String u : rawUrls) {
            if (!meaningful(u)) continue;
            String canon = MusicBrainzSeedBuilder.canonicalSafePublicHttpUrl(u);
            if (canon != null) out.add(canon);
        }
        return new ArrayList<>(out);
    }

    private static void setTrackRole(MbContributionItem.ContributionTrack ct, String role,
                                     List<String> names, String source, boolean clear,
                                     List<String> urls, List<String> quotes) {
        switch (role) {
            case "composers" -> {
                ct.setComposers(names);
                ct.setComposerSource(source);
                ct.setClearComposer(clear);
                ct.setComposerEvidenceUrls(urls);
                ct.setComposerEvidenceQuotes(quotes);
            }
            case "lyricists" -> {
                ct.setLyricists(names);
                ct.setLyricistSource(source);
                ct.setClearLyricist(clear);
                ct.setLyricistEvidenceUrls(urls);
                ct.setLyricistEvidenceQuotes(quotes);
            }
            case "arrangers" -> {
                ct.setArrangers(names);
                ct.setArrangerSource(source);
                ct.setClearArranger(clear);
                ct.setArrangerEvidenceUrls(urls);
                ct.setArrangerEvidenceQuotes(quotes);
            }
            default -> { }
        }
    }

    private static void rebuildAggregatedTrackEvidence(MbContributionItem.ContributionTrack ct) {
        Set<String> allUrls = new LinkedHashSet<>();
        Set<String> allQuotes = new LinkedHashSet<>();
        allUrls.addAll(ct.getComposerEvidenceUrls());
        allUrls.addAll(ct.getLyricistEvidenceUrls());
        allUrls.addAll(ct.getArrangerEvidenceUrls());
        allQuotes.addAll(ct.getComposerEvidenceQuotes());
        allQuotes.addAll(ct.getLyricistEvidenceQuotes());
        allQuotes.addAll(ct.getArrangerEvidenceQuotes());
        ct.setCreditEvidenceUrls(new ArrayList<>(allUrls));
        ct.setCreditEvidenceQuotes(new ArrayList<>(allQuotes));
    }

    private static String normalizeCreditSource(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String u = raw.trim().toUpperCase(Locale.ROOT);
        return ALLOWED_CREDIT_SOURCES.contains(u) ? u : null;
    }

    private static boolean sameNameList(List<String> a, List<String> b) {
        if (a == null || b == null || a.size() != b.size()) return false;
        for (int i = 0; i < a.size(); i++) {
            if (!MusicBrainzArtistCache.normalizePersonKey(a.get(i))
                    .equals(MusicBrainzArtistCache.normalizePersonKey(b.get(i)))) {
                return false;
            }
        }
        return true;
    }

    private static ReviewItem.CreditConflictCandidate findMatchingConflictCandidate(
            ReviewItem.CreditFieldResult field, List<String> cleaned) {
        if (field == null || field.getCandidates() == null || cleaned == null || cleaned.isEmpty()) {
            return null;
        }
        for (ReviewItem.CreditConflictCandidate cand : field.getCandidates()) {
            if (cand != null && sameNameList(cleaned, cand.getNames())) {
                return cand;
            }
        }
        return null;
    }

    private static RoleEvidence extractAnyRoleEvidence(ReviewItem.CreditFieldResult field) {
        if (field == null || field.getEvidence() == null) {
            return new RoleEvidence(List.of(), List.of());
        }
        Set<String> urls = new LinkedHashSet<>();
        Set<String> quotes = new LinkedHashSet<>();
        for (ReviewItem.CreditEvidenceItem ev : field.getEvidence()) {
            if (ev == null) continue;
            if (meaningful(ev.getUrl())) {
                String canon = MusicBrainzSeedBuilder.canonicalSafePublicHttpUrl(ev.getUrl());
                if (canon != null) urls.add(canon);
            }
            if (meaningful(ev.getQuote()) && quotes.size() < 3) {
                quotes.add(ev.getQuote().trim());
            }
        }
        return new RoleEvidence(new ArrayList<>(urls), new ArrayList<>(quotes));
    }

    private static ReviewItem.EntityMbidCandidate findCandidateByMbid(ReviewItem.EntityMbidResolution res, String mbid) {
        if (res == null || res.getCandidates() == null || mbid == null) return null;
        for (ReviewItem.EntityMbidCandidate c : res.getCandidates()) {
            if (c != null && mbid.equalsIgnoreCase(c.getMbid())) {
                return c;
            }
        }
        return null;
    }

    private static MusicMetadata buildLocalCreditPatch(MbContributionItem.ContributionTrack ct,
                                                       Map<String, MbContributionItem.EntityMbidRef> entityMbids,
                                                       MusicMetadata liveTags) {
        MusicMetadata patch = new MusicMetadata();
        boolean hasAnyAction = false;

        if (ct.isClearComposer()) {
            patch.setClearComposer(true);
            hasAnyAction = true;
        } else if (!ct.getComposers().isEmpty() && MusicBrainzCreditSanitizer.isAdmissibleCreditSource(ct.getComposerSource())) {
            List<String> names = MetadataUtils.cleanDistinctCreditNames(ct.getComposers());
            List<String> alignedIds = resolveAlignedCreatorMbids(names, entityMbids);
            if (shouldWriteRoleToLiveFile(names, alignedIds, ct.getComposerSource(),
                    extractLiveRoleNames(liveTags == null ? null : liveTags.getComposers(),
                        liveTags == null ? null : liveTags.getComposer()),
                    liveTags == null ? null : liveTags.getComposerIds())) {
                patch.setComposer(String.join(", ", names));
                patch.setComposers(names);
                patch.setComposerIds(alignedIds);
                hasAnyAction = true;
            }
        }

        if (ct.isClearLyricist()) {
            patch.setClearLyricist(true);
            hasAnyAction = true;
        } else if (!ct.getLyricists().isEmpty() && MusicBrainzCreditSanitizer.isAdmissibleCreditSource(ct.getLyricistSource())) {
            List<String> names = MetadataUtils.cleanDistinctCreditNames(ct.getLyricists());
            List<String> alignedIds = resolveAlignedCreatorMbids(names, entityMbids);
            if (shouldWriteRoleToLiveFile(names, alignedIds, ct.getLyricistSource(),
                    extractLiveRoleNames(liveTags == null ? null : liveTags.getLyricists(),
                        liveTags == null ? null : liveTags.getLyricist()),
                    liveTags == null ? null : liveTags.getLyricistIds())) {
                patch.setLyricist(String.join(", ", names));
                patch.setLyricists(names);
                patch.setLyricistIds(alignedIds);
                hasAnyAction = true;
            }
        }

        if (ct.isClearArranger()) {
            patch.setClearArranger(true);
            hasAnyAction = true;
        } else if (!ct.getArrangers().isEmpty() && MusicBrainzCreditSanitizer.isAdmissibleCreditSource(ct.getArrangerSource())) {
            List<String> names = MetadataUtils.cleanDistinctCreditNames(ct.getArrangers());
            List<String> alignedIds = resolveAlignedCreatorMbids(names, entityMbids);
            if (shouldWriteRoleToLiveFile(names, alignedIds, ct.getArrangerSource(),
                    extractLiveRoleNames(liveTags == null ? null : liveTags.getArrangers(),
                        liveTags == null ? null : liveTags.getArranger()),
                    liveTags == null ? null : liveTags.getArrangerIds())) {
                patch.setArranger(String.join(", ", names));
                patch.setArrangers(names);
                patch.setArrangerIds(alignedIds);
                hasAnyAction = true;
            }
        }

        return hasAnyAction ? patch : null;
    }

    private static List<String> extractLiveRoleNames(List<String> list, String single) {
        List<String> cleaned = MetadataUtils.cleanDistinctCreditNames(list);
        if (!cleaned.isEmpty()) return cleaned;
        if (meaningful(single)) return List.of(single.trim());
        return List.of();
    }

    private static boolean shouldWriteRoleToLiveFile(List<String> targetNames,
                                                     List<String> targetIds,
                                                     String source,
                                                     List<String> liveNames,
                                                     List<String> liveIds) {
        if (targetNames == null || targetNames.isEmpty()) return false;
        List<String> normTargetIds = targetIds == null ? List.of() : targetIds;
        List<String> normLiveIds = liveIds == null ? List.of() : liveIds;
        boolean namesIdentical = targetNames.equals(liveNames);
        boolean idsIdentical = normTargetIds.equals(normLiveIds);
        if (namesIdentical && idsIdentical) {
            return false;
        }
        // 未经用户手工确认的 MUSICBRAINZ 基线预填：仅在本地音频该字段为空或仅补齐缺失 MBID 时写入，绝不静默覆盖不同的本地创作者
        if ("MUSICBRAINZ".equalsIgnoreCase(source) && !liveNames.isEmpty() && !sameNameList(targetNames, liveNames)) {
            return false;
        }
        return true;
    }

    /** 全有或全无的位置对齐 Artist MBID 查找（任一人物未绑定合法 MBID 时返回 null）。 */
    static List<String> resolveAlignedCreatorMbids(List<String> names,
                                                   Map<String, MbContributionItem.EntityMbidRef> entityMbids) {
        if (names == null || names.isEmpty() || entityMbids == null || entityMbids.isEmpty()) {
            return null;
        }
        List<String> ids = new ArrayList<>(names.size());
        Set<String> seen = new LinkedHashSet<>();
        for (String name : names) {
            if (name == null || name.isBlank()) return null;
            String key = MusicBrainzArtistCache.normalizePersonKey(name);
            MbContributionItem.EntityMbidRef ref = entityMbids.get(key);
            if (ref == null) {
                MusicBrainzCreditSanitizer.SanitizedCreditPerson sanitized =
                    MusicBrainzCreditSanitizer.sanitizeCreatorCredit(name, null, null);
                if (meaningful(sanitized.cleanName())) {
                    ref = entityMbids.get(MusicBrainzArtistCache.normalizePersonKey(sanitized.cleanName()));
                }
            }
            String valid = ref == null ? null : MusicBrainzArtistCache.normalizeValidMbid(ref.getMbid());
            if (valid == null || !seen.add(valid)) {
                return null;
            }
            ids.add(valid);
        }
        return List.copyOf(ids);
    }

    private static void registerAlignedMbCreatorsIfAbsent(Map<String, MbContributionItem.EntityMbidRef> target,
                                                          Map<String, ReviewItem.EntityMbidResolution> resolutions,
                                                          List<String> names, List<String> ids) {
        if (names == null || ids == null || names.size() != ids.size()) return;
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            String mbid = MusicBrainzArtistCache.normalizeValidMbid(ids.get(i));
            if (name == null || name.isBlank() || mbid == null) continue;
            String key = MusicBrainzArtistCache.normalizePersonKey(name);
            if (key.isEmpty() || target.containsKey(key)) continue;
            // 尊重用户显式手工解绑决定，复检时绝不复活已解绑的 Artist MBID
            ReviewItem.EntityMbidResolution existingRes = resolutions == null ? null : resolutions.get(key);
            if (existingRes != null && existingRes.getSource() == ReviewItem.EntityMbidSource.MANUAL
                    && existingRes.getStatus() == ReviewItem.EntityMbidStatus.NOT_FOUND) {
                continue;
            }
            MbContributionItem.EntityMbidRef ref = new MbContributionItem.EntityMbidRef();
            ref.setMbid(mbid);
            ref.setDisplayName(name.trim());
            ref.setCanonicalName(name.trim());
            ref.setSource("MUSICBRAINZ");
            target.put(key, ref);
        }
    }

    private static Set<Path> rollbackCreditFiles(List<Path> attemptedFiles, Map<Path, Path> backups) {
        Set<Path> failedRestores = new LinkedHashSet<>();
        Set<Path> seen = new LinkedHashSet<>(attemptedFiles);
        for (Path target : seen) {
            Path bak = backups.get(target);
            if (bak == null || !Files.isRegularFile(bak, LinkOption.NOFOLLOW_LINKS)) {
                failedRestores.add(target);
                continue;
            }
            if (Files.isSymbolicLink(target)) {
                log.error("回滚目标路径变为符号链接，拒绝覆盖并保留备份 ({} <- {})", target, bak);
                failedRestores.add(target);
                continue;
            }
            try {
                Files.copy(bak, target, StandardCopyOption.REPLACE_EXISTING);
            } catch (IOException ex) {
                log.error("幕后人员写回失败后回滚音频文件失败 ({}): {}", target, ex.getMessage());
                failedRestores.add(target);
            }
        }
        return failedRestores;
    }

    private static String normalizeFilePath(String raw) {
        try {
            return Path.of(raw).toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return raw;
        }
    }

    public record LinkReleaseResponse(DetailView detail, MusicBrainzReleaseBackfillService.BackfillResult backfill) { }

    public LinkReleaseResponse linkRelease(String id, String rawReleaseUrlOrMbid)
            throws IOException, InterruptedException {
        MbContributionItem item = store.get(id);
        if (item == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        // Case A 支持不传参数时默认使用预检命中的 Release MBID
        String effectiveInput = (rawReleaseUrlOrMbid == null || rawReleaseUrlOrMbid.isBlank())
            ? item.getMatchedReleaseId()
            : rawReleaseUrlOrMbid;
        MusicBrainzReleaseBackfillService.BackfillResult result = backfillService.linkAndBackfill(item, effectiveInput);
        long linkedNow = System.currentTimeMillis();
        MbContributionItem saved = store.update(item.getId(), it -> {
            it.setLinkedReleaseId(result.releaseId());
            it.setLinkedReleaseGroupId(result.releaseGroupId());
            it.setLinkedReleaseTitle(result.releaseTitle());
            it.setLinkedAt(linkedNow);
            it.setBackfilledFileCount(result.updatedFiles());
            it.setBackfilledTracks(result.trackMappings());
            // 重新关联 Release 时重置声纹提交状态，使新映射生效
            it.setAcoustIdMappingVersion(linkedNow);
            it.setAcoustIdSubmittedRecordingIds(List.of());
            it.setAcoustIdSubmittedAt(0L);
            it.setAcoustIdSubmittedCount(0);
            it.setAcoustIdLastError(null);
            if (!it.isTerminal()) {
                it.setStatus(MbContributionItem.Status.LINKED);
            }
        }).orElseThrow();
        return new LinkReleaseResponse(toDetailView(saved), result);
    }

    public record AcoustIdSubmitResponse(DetailView detail, AudioFingerprintService.AcoustIdSubmitResult result) { }

    public AcoustIdSubmitResponse submitAcoustId(String id) throws IOException, InterruptedException {
        MbContributionItem item = store.get(id);
        if (item == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        if (!acoustIdInFlight.add(item.getId())) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(409, "acoustid.submit.already.running",
                "该专辑的 AcoustID 声纹正在提交中，请勿重复操作");
        }
        try {
            if (!isAcoustIdClientKeySet()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400, "acoustid.client.key.missing",
                    "尚未配置 AcoustID API Key（acoustid.apiKey）");
            }
            if (!isAcoustIdUserKeySet()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400, "acoustid.user.key.missing",
                    "尚未配置个人 AcoustID User API Key（acoustid.userApiKey），请前往设置页填写");
            }
            if (fingerprintService == null) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(503, "acoustid.unavailable", "音频指纹服务不可用");
            }
            // 重新读取最新状态
            item = store.get(item.getId());
            if (item == null || item.getLinkedReleaseId() == null
                    || item.getBackfilledTracks() == null || item.getBackfilledTracks().isEmpty()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.contribution.not.linked",
                    "请先关联 MusicBrainz Release 并完成本地 Recording MBID 回填，再提交声纹");
            }

            long mappingVersion = item.getLinkedAt();
            Set<String> alreadySubmitted = new LinkedHashSet<>();
            if (item.getAcoustIdMappingVersion() == mappingVersion && item.getAcoustIdSubmittedRecordingIds() != null) {
                alreadySubmitted.addAll(item.getAcoustIdSubmittedRecordingIds());
            }

            List<AudioFingerprintService.AcoustIdSubmissionItem> batch = new ArrayList<>();
            int validMappedTracks = 0;
            for (MbContributionItem.LinkedTrackMapping track : item.getBackfilledTracks()) {
                if (track == null || !meaningful(track.getLocalFilePath())) continue;
                String recMbid = MusicBrainzArtistCache.normalizeValidMbid(track.getRecordingId());
                if (recMbid == null) continue;
                Optional<Path> verifiedFile = MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(
                    config, track.getLocalFilePath());
                if (verifiedFile.isEmpty()) continue;
                // 校验当前落盘音频标签仍绑定同一 Recording MBID，避免文件被替换后错提声纹
                if (tagWriter != null) {
                    MusicMetadata currentTags = tagWriter.readTags(verifiedFile.get().toFile());
                    String diskRecId = currentTags == null ? null : MusicBrainzArtistCache.normalizeValidMbid(currentTags.getRecordingId());
                    if (diskRecId != null && !recMbid.equals(diskRecId)) {
                        log.warn("跳过提交 AcoustID（本地文件 Recording MBID 已变更）: {}", verifiedFile.get().getFileName());
                        continue;
                    }
                }
                validMappedTracks++;
                if (alreadySubmitted.contains(recMbid)) {
                    continue;
                }
                AudioFingerprintService.AudioFingerprint fp = fingerprintService.generateFingerprint(verifiedFile.get().toFile());
                if (fp != null && fp.getDuration() > 0 && meaningful(fp.getFingerprint())) {
                    batch.add(new AudioFingerprintService.AcoustIdSubmissionItem(fp.getDuration(), fp.getFingerprint(), recMbid));
                }
            }
            if (validMappedTracks > 0 && batch.isEmpty() && !alreadySubmitted.isEmpty()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(409, "acoustid.already.submitted",
                    "该专辑全部曲目声纹已提交至 AcoustID，无需重复提交");
            }
            if (batch.isEmpty()) {
                throw new MusicBrainzReleaseBackfillService.BackfillException(400, "acoustid.submit.no.valid.tracks",
                    "没有可提取指纹且已绑定 Recording MBID 的本地音频文件");
            }

            final String itemId = item.getId();
            try {
                AudioFingerprintService.AcoustIdSubmitResult res = fingerprintService.submitFingerprints(batch, confirmedMbids -> {
                    if (confirmedMbids == null || confirmedMbids.isEmpty()) return;
                    store.update(itemId, it -> {
                        if (it.getLinkedAt() != mappingVersion) return;
                        Set<String> merged = new LinkedHashSet<>(it.getAcoustIdSubmittedRecordingIds());
                        merged.addAll(confirmedMbids);
                        it.setAcoustIdMappingVersion(mappingVersion);
                        it.setAcoustIdSubmittedRecordingIds(new ArrayList<>(merged));
                        it.setAcoustIdSubmittedCount(merged.size());
                        it.setAcoustIdSubmittedAt(System.currentTimeMillis());
                        it.setAcoustIdLastError(null);
                    });
                });
                MbContributionItem saved = store.update(itemId, it -> {
                    Set<String> merged = new LinkedHashSet<>(it.getAcoustIdSubmittedRecordingIds());
                    for (AudioFingerprintService.AcoustIdSubmissionItem sub : batch) {
                        merged.add(sub.recordingMbid());
                    }
                    it.setAcoustIdMappingVersion(mappingVersion);
                    it.setAcoustIdSubmittedRecordingIds(new ArrayList<>(merged));
                    it.setAcoustIdSubmittedAt(System.currentTimeMillis());
                    it.setAcoustIdSubmittedCount(merged.size());
                    it.setAcoustIdLastError(null);
                }).orElseThrow();
                LogCollector.addLog("SUCCESS", String.format("已向 AcoustID 提交 %d 首曲目声纹: %s",
                    res.submittedCount(), saved.getDraft().getTitle()));
                return new AcoustIdSubmitResponse(toDetailView(saved), res);
            } catch (AudioFingerprintService.AcoustIdSubmitException e) {
                store.update(itemId, it -> it.setAcoustIdLastError(e.getErrorCode()));
                throw new MusicBrainzReleaseBackfillService.BackfillException(
                    e.getHttpStatus(), e.getErrorCode(), e.getErrorCode());
            } catch (IOException e) {
                store.update(itemId, it -> it.setAcoustIdLastError("acoustid.submit.failed"));
                throw new MusicBrainzReleaseBackfillService.BackfillException(
                    502, "acoustid.submit.failed", "acoustid.submit.failed");
            }
        } finally {
            acoustIdInFlight.remove(id);
        }
    }

    public DetailView complete(String id) throws IOException {
        Optional<MbContributionItem> updated = store.update(id, it -> it.setStatus(MbContributionItem.Status.COMPLETED));
        if (updated.isEmpty()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        return toDetailView(updated.get());
    }

    public DetailView dismiss(String id) throws IOException {
        Optional<MbContributionItem> updated = store.update(id, it -> it.setStatus(MbContributionItem.Status.DISMISSED));
        if (updated.isEmpty()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.not.found", "回馈条目不存在");
        }
        return toDetailView(updated.get());
    }

    public Optional<CoverDownload> resolveCoverBackupFile(String id) {
        MbContributionItem item = store.get(id);
        if (item == null) {
            return Optional.empty();
        }
        Optional<Path> backup = store.findExistingCoverBackup(item);
        if (backup.isEmpty()) {
            return Optional.empty();
        }
        String mime = (item.getCover() != null && meaningful(item.getCover().getMime()))
            ? item.getCover().getMime()
            : "image/jpeg";
        String downloadName = (item.getDraft() != null && meaningful(item.getDraft().getTitle())
            ? FileNameSanitizer.sanitize(item.getDraft().getTitle(), "cover")
            : "cover") + "-" + backup.get().getFileName();
        return Optional.of(new CoverDownload(backup.get(), mime, downloadName));
    }

    public record CoverDownload(Path file, String mime, String downloadFileName) { }

    private void runExistenceCheckInternal(String itemId, boolean enforceCaseD) {
        MbContributionItem current = store.get(itemId);
        if (current == null || current.isTerminal()) {
            return;
        }
        final long startedAt = System.currentTimeMillis();
        final long expectedRevision = current.getRevision();
        final String previousRgId = current.getMatchedReleaseGroupId();
        try {
            MbContributionItem.ReleaseDraft detachedDraft = deepCopyDraft(current.getDraft());
            MusicBrainzExistenceChecker.CheckResult result = checker.check(detachedDraft, enforceCaseD);
            MbContributionItem.ReleaseDraft enrichedDraft = null;
            if ((result.checkCase() == MbContributionItem.CheckCase.MISSING_EDITION
                    || result.checkCase() == MbContributionItem.CheckCase.MISSING_RELEASE_GROUP)
                    && detachedDraft != null) {
                enrichedDraft = detachedDraft;
                try {
                    checker.enrichDraftEntityResolutions(enrichedDraft);
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (Exception enrichEx) {
                    log.debug("预检阶段解析 Label/Recording 候选失败（不影响主预检结论）: {}", enrichEx.getMessage());
                }
            }
            final MbContributionItem.ReleaseDraft finalEnriched = enrichedDraft;
            store.update(itemId, it -> {
                // 防止并发检查重新打开已忽略/已完成的终态条目，或用过期结果覆盖更新的检查
                if (it.isTerminal()) {
                    return;
                }
                if (it.getCheckedAt() > startedAt && it.getRevision() != expectedRevision) {
                    return;
                }
                it.setCheckCase(result.checkCase());
                it.setCheckCode(result.checkCode());
                it.setCheckMessage(result.message());
                it.setCheckedAt(System.currentTimeMillis());
                it.setMatchedReleaseId(result.matchedReleaseId());
                it.setMatchedReleaseGroupId(result.matchedReleaseGroupId());
                it.setMatchedReleaseTitle(result.matchedReleaseTitle());
                it.setMatchedReleaseArtist(result.matchedReleaseArtist());
                it.setMatchedReleaseDate(result.matchedReleaseDate());
                it.setMatchedReleaseCountry(result.matchedReleaseCountry());
                it.setMatchedTrackCount(result.matchedTrackCount());
                it.setExistingGroupReleases(result.existingGroupReleases());
                if (finalEnriched != null && it.getDraft() != null) {
                    mergeEnrichedEntityResolutions(it.getDraft(), finalEnriched);
                }
                if (it.getLinkedReleaseId() != null && !it.getLinkedReleaseId().isBlank()) {
                    it.setStatus(MbContributionItem.Status.LINKED);
                    return;
                }
                switch (result.checkCase()) {
                    case EXISTING_RELEASE -> it.setStatus(MbContributionItem.Status.EXISTING_MATCH);
                    case MISSING_EDITION -> {
                        // 若命中的仍是同一个 Release Group，保留用户此前手工切换的挂入/新建选择
                        if (previousRgId == null || !previousRgId.equals(result.matchedReleaseGroupId())) {
                            it.setUseExistingReleaseGroup(true);
                        }
                        it.setStatus(MbContributionItem.Status.READY_TO_SEED);
                    }
                    case MISSING_RELEASE_GROUP -> {
                        it.setUseExistingReleaseGroup(false);
                        it.setStatus(MbContributionItem.Status.READY_TO_SEED);
                    }
                    case NOT_ELIGIBLE -> it.setStatus(MbContributionItem.Status.DISMISSED);
                    case ERROR -> it.setStatus(MbContributionItem.Status.CHECK_FAILED);
                }
            });
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            try {
                store.update(itemId, it -> {
                    if (it.isTerminal() || (it.getCheckedAt() > startedAt && it.getRevision() != expectedRevision)) return;
                    it.setCheckCase(MbContributionItem.CheckCase.ERROR);
                    it.setCheckCode("CHECK_INTERRUPTED");
                    it.setCheckMessage("存在性预检被中断，可手动点击重新预检");
                    it.setStatus(MbContributionItem.Status.CHECK_FAILED);
                });
            } catch (Exception ignored) {
            }
        } catch (Exception e) {
            log.warn("MusicBrainz 存在性预检失败 ({}): {}", itemId, e.getMessage());
            try {
                store.update(itemId, it -> {
                    if (it.isTerminal() || (it.getCheckedAt() > startedAt && it.getRevision() != expectedRevision)) return;
                    it.setCheckCase(MbContributionItem.CheckCase.ERROR);
                    it.setCheckCode("CHECK_ERROR");
                    it.setCheckMessage("预检失败: " + e.getMessage());
                    it.setStatus(MbContributionItem.Status.CHECK_FAILED);
                });
            } catch (Exception ignored) {
            }
        }
    }

    private MbContributionItem buildInitialItem(ArchiveSnapshot snapshot, MbContributionItem.ReleaseDraft draft) {
        MbContributionItem item = new MbContributionItem();
        item.setId(UUID.randomUUID().toString());
        item.setReviewItemId(snapshot.reviewItemId());
        item.setArchivedOutputDir(snapshot.archivedOutputDir() == null
            ? null : snapshot.archivedOutputDir().toAbsolutePath().normalize().toString());
        List<String> filePaths = new ArrayList<>();
        if (snapshot.archivedFiles() != null) {
            for (Path p : snapshot.archivedFiles()) {
                if (p != null) filePaths.add(p.toAbsolutePath().normalize().toString());
            }
        }
        item.setArchivedFilePaths(filePaths);
        item.setStatus(MbContributionItem.Status.CHECKING);
        item.setDraft(draft);
        return item;
    }

    private void saveCapturedCoverIfNeeded(String itemId, CoverCapture capture) {
        if (capture == null) return;
        MbContributionItem.CoverInfo info = new MbContributionItem.CoverInfo();
        info.setOrigin(capture.origin());
        info.setOriginPageUrl(MusicBrainzSeedBuilder.canonicalSafePublicHttpUrl(capture.originPageUrl()));
        String safePublic = MusicBrainzSeedBuilder.canonicalSafePublicHttpUrl(capture.publicUrl());
        if (safePublic != null) {
            info.setPublicUrl(safePublic);
        } else if (capture.rawUncompressedBytes() != null && capture.rawUncompressedBytes().length > 0) {
            store.saveCoverBackup(itemId, capture.rawUncompressedBytes()).ifPresent(saved -> {
                info.setLocalBackupFileName(saved.fileName());
                info.setMime(saved.mime());
                info.setWidth(saved.width());
                info.setHeight(saved.height());
                info.setBytes(saved.bytes());
            });
        }
        if (meaningful(info.getPublicUrl()) || meaningful(info.getLocalBackupFileName())) {
            store.update(itemId, it -> it.setCover(info));
        }
    }

    private MbContributionItem.ReleaseDraft buildDraftFromSnapshot(ArchiveSnapshot snapshot) {
        ReviewItem.OnlineCandidate cand = snapshot.candidate();
        MbContributionItem.ReleaseDraft draft = new MbContributionItem.ReleaseDraft();
        draft.setTitle(meaningful(snapshot.finalAlbum()) ? snapshot.finalAlbum().trim() : cand.getTitle());
        draft.setComment(trimToNull(snapshot.editionComment() != null ? snapshot.editionComment() : cand.getEdition()));
        draft.setAlbumArtist(meaningful(snapshot.finalArtist()) ? snapshot.finalArtist().trim()
            : (meaningful(cand.getAlbumArtist()) ? cand.getAlbumArtist().trim() : cand.getArtist()));
        List<String> albumArtists = (snapshot.finalAlbumArtists() != null && !snapshot.finalAlbumArtists().isEmpty())
            ? snapshot.finalAlbumArtists()
            : (cand.getAlbumArtists() != null && !cand.getAlbumArtists().isEmpty() ? cand.getAlbumArtists() : cand.getArtists());
        draft.setAlbumArtists(albumArtists);
        String rawDate = meaningful(snapshot.finalDate()) ? snapshot.finalDate().trim() : cand.getReleaseDate();
        String normDate = MusicBrainzSeedBuilder.normalizeReleaseDate(rawDate);
        draft.setReleaseDate(normDate != null ? normDate : trimToNull(rawDate));
        String rawCountry = trimToNull(cand.getCountry());
        draft.setCountry(rawCountry == null ? null : rawCountry.toUpperCase(Locale.ROOT));
        draft.setReleaseType(trimToNull(cand.getReleaseType()));
        draft.setMediaFormat(inferMediaFormat(cand.getMediaFormat(), cand.getEdition(), cand.getSources(), snapshot.archivedFiles()));
        draft.setLabel(trimToNull(cand.getLabel()));
        draft.setCatalogNumber(trimToNull(cand.getCatalogNumber()));
        draft.setBarcode(trimToNull(cand.getBarcode()));
        draft.setOfficialCandidate(cand.isOfficialCandidate());
        draft.setTrackCoverage(cand.getTrackCoverage());

        // 若联网候选缺 barcode/label/catno，尝试从已归档音频原有标签保守补全
        fillMissingReleaseFieldsFromArchivedFiles(draft, snapshot.archivedFiles());

        draft.setSourceUrls(buildSourceEntries(cand.getSources(), draft.getAlbumArtist()));
        draft.setEntityMbids(buildEntityMbidRefs(cand.getEntityMbids(), snapshot.effectiveEntityMbids()));
        if (cand.getEntityMbids() != null && !cand.getEntityMbids().isEmpty()) {
            draft.setEntityMbidResolutions(cand.getEntityMbids());
        }

        List<MbContributionItem.ContributionTrack> tracks = new ArrayList<>();
        Map<String, ResolvedTrackSnapshot> resolvedMap = snapshot.resolvedTracksByOriginalPath() == null
            ? Map.of() : snapshot.resolvedTracksByOriginalPath();
        if (cand.getTracks() != null) {
            int fallbackTrackNo = 1;
            for (ReviewItem.OnlineTrack ot : cand.getTracks()) {
                if (ot == null) continue;
                MbContributionItem.ContributionTrack ct = new MbContributionItem.ContributionTrack();
                ct.setDiscNo(ot.getDiscNo() > 0 ? ot.getDiscNo() : 1);
                ct.setTrackNo(ot.getTrackNo() > 0 ? ot.getTrackNo() : fallbackTrackNo);
                fallbackTrackNo = ct.getTrackNo() + 1;
                ct.setTitle(ot.getTitle());

                // 优先保留单曲特异署名（避免客串/合作曲目被专辑艺人列表覆盖）
                String trackDisplayArtist = meaningful(ot.getArtist()) ? ot.getArtist().trim() : draft.getAlbumArtist();
                ct.setArtist(trackDisplayArtist);
                if (ot.getArtists() != null && !ot.getArtists().isEmpty()) {
                    ct.setArtists(ot.getArtists());
                } else if (meaningful(ot.getArtist())
                        && !ot.getArtist().trim().equalsIgnoreCase(draft.getAlbumArtist() == null ? "" : draft.getAlbumArtist().trim())) {
                    ct.setArtists(List.of(ot.getArtist().trim()));
                } else {
                    ct.setArtists(draft.getAlbumArtists());
                }
                ct.setMatchedConfidence(ot.getMatchConfidence());

                long platformDurationMs = (ot.getDuration() != null && ot.getDuration() > 0) ? ot.getDuration() * 1000L : 0L;
                ct.setPlatformDurationMs(platformDurationMs);

                ResolvedTrackSnapshot resolved = ot.getMatchedFilePath() == null ? null : resolvedMap.get(ot.getMatchedFilePath());
                if (resolved != null) {
                    ct.setLocalFilePath(resolved.archivedFilePath());
                    Optional<Path> verifiedLocal = meaningful(resolved.archivedFilePath())
                        ? MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, resolved.archivedFilePath())
                        : Optional.empty();
                    // 仅对高置信匹配曲目采信本地精准时长；ISRC 与前置指纹仅在高置信（>= MIN_RECORDING_SEED_CONFIDENCE）时采信
                    if (ot.getMatchConfidence() >= MIN_TRACK_MATCH_CONFIDENCE) {
                        double durSec = resolved.preciseDurationSec();
                        if (durSec <= 0 && verifiedLocal.isPresent()) {
                            Double probed = TagWriterService.readPreciseDuration(verifiedLocal.get().toFile());
                            if (probed != null && probed > 0) durSec = probed;
                        }
                        if (durSec > 0) {
                            ct.setDurationMs(Math.round(durSec * 1000.0));
                            ct.setDurationSource("LOCAL_PRECISE");
                        }
                    }
                    if (ot.getMatchConfidence() >= MIN_RECORDING_SEED_CONFIDENCE) {
                        if (verifiedLocal.isPresent() && tagWriter != null) {
                            MusicMetadata localMd = tagWriter.readTags(verifiedLocal.get().toFile());
                            if (localMd != null && meaningful(localMd.getIsrc())) {
                                ct.setIsrc(MusicBrainzClient.normalizeIsrcCode(localMd.getIsrc()));
                            }
                        }
                        String validRec = MusicBrainzArtistCache.normalizeValidMbid(resolved.existingRecordingId());
                        if (validRec != null) {
                            // 仅暂存为未核验指纹候选，须经 MusicBrainzRecordingMatcher 核验通过后方可升为 AUTO_MATCHED
                            ct.setExistingRecordingId(validRec);
                            ct.setExistingRecordingSource("FINGERPRINT");
                            ct.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.UNCHECKED);
                        }
                    }
                    ct.setComposers(resolved.composers());
                    ct.setLyricists(resolved.lyricists());
                    ct.setArrangers(resolved.arrangers());
                    ct.setComposerSource(resolved.composerSource());
                    ct.setLyricistSource(resolved.lyricistSource());
                    ct.setArrangerSource(resolved.arrangerSource());
                } else {
                    copyCreditsFromOnlineTrack(ct, ot);
                }
                if (ct.getDurationMs() <= 0 && platformDurationMs > 0) {
                    ct.setDurationMs(platformDurationMs);
                    ct.setDurationSource("ONLINE");
                } else if (ct.getDurationMs() <= 0) {
                    ct.setDurationSource("UNKNOWN");
                }
                populateCreditEvidence(ct, ot.getCreditDetail());
                tracks.add(ct);
            }
        }
        draft.setTracks(tracks);
        return draft;
    }

    private MbContributionItem.ReleaseDraft buildDraftFromConfirmedReview(ReviewItem reviewItem,
                                                                          ReviewItem.OnlineCandidate cand,
                                                                          List<Path> archivedFiles) {
        Map<String, MetadataUtils.EffectiveEntityMbid> effectiveMbids =
            MetadataUtils.buildEffectiveEntityMbids(cand.getEntityMbids(), Map.of());
        Map<String, ResolvedTrackSnapshot> resolvedMap = new LinkedHashMap<>();
        Map<String, String> outputByIsolated = new LinkedHashMap<>();
        if (reviewItem.getCommittedTrackRecords() != null) {
            for (ReviewItem.CommittedTrackRecord tr : reviewItem.getCommittedTrackRecords()) {
                if (tr != null && meaningful(tr.getIsolatedPath()) && meaningful(tr.getOutputPath())) {
                    outputByIsolated.put(tr.getIsolatedPath(), tr.getOutputPath());
                }
            }
        }
        if (cand.getTracks() != null) {
            for (ReviewItem.OnlineTrack ot : cand.getTracks()) {
                if (ot == null || !meaningful(ot.getMatchedFilePath())) continue;
                String outPath = outputByIsolated.get(ot.getMatchedFilePath());
                if (outPath == null) continue;
                // 严格使用真实路径校验器，拒绝越出 outputDirectory 的路径或符号链接
                Optional<Path> verified = MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, outPath);
                if (verified.isEmpty()) continue;
                File archivedFile = verified.get().toFile();
                Double dur = TagWriterService.readPreciseDuration(archivedFile);
                MusicMetadata md = tagWriter == null ? null : tagWriter.readTags(archivedFile);
                resolvedMap.put(ot.getMatchedFilePath(), new ResolvedTrackSnapshot(
                    archivedFile.getAbsolutePath(),
                    dur != null && dur > 0 ? dur : (md != null ? md.getDuration() : 0.0),
                    null, // 历史联网归档不盲目采信未核验的本地 Recording 标签
                    md != null && md.getComposers() != null && !md.getComposers().isEmpty() ? md.getComposers() : ot.getComposers(),
                    md != null && md.getLyricists() != null && !md.getLyricists().isEmpty() ? md.getLyricists() : ot.getLyricists(),
                    md != null && md.getArrangers() != null && !md.getArrangers().isEmpty() ? md.getArrangers() : ot.getArrangers(),
                    creditSourceLabel(ot.getCreditDetail() == null ? null : ot.getCreditDetail().getComposers()),
                    creditSourceLabel(ot.getCreditDetail() == null ? null : ot.getCreditDetail().getLyricists()),
                    creditSourceLabel(ot.getCreditDetail() == null ? null : ot.getCreditDetail().getArrangers())
                ));
            }
        }
        ArchiveSnapshot snapshot = new ArchiveSnapshot(
            reviewItem.getId(), cand,
            meaningful(reviewItem.getResolvedAlbumTitle()) ? reviewItem.getResolvedAlbumTitle() : cand.getTitle(),
            meaningful(reviewItem.getResolvedAlbumArtist()) ? reviewItem.getResolvedAlbumArtist() : cand.getAlbumArtist(),
            cand.getAlbumArtists(),
            meaningful(reviewItem.getResolvedReleaseDate()) ? reviewItem.getResolvedReleaseDate() : cand.getReleaseDate(),
            cand.getEdition(),
            resolveCommonDir(archivedFiles, reviewItem),
            archivedFiles,
            effectiveMbids,
            resolvedMap,
            null);
        return buildDraftFromSnapshot(snapshot);
    }

    private CoverCapture captureCoverFromConfirmedReview(ReviewItem reviewItem,
                                                         ReviewItem.OnlineCandidate cand,
                                                         List<Path> archivedFiles) {
        ReviewItem.MissingCover mc = reviewItem.getMissingCover();
        if (mc != null && mc.isConfirmedNoCover()) {
            return null;
        }
        // 优先匹配缺封面队列中最终选定的封面候选
        if (mc != null && meaningful(mc.getSelectedCoverSha256()) && mc.getCoverCandidates() != null) {
            for (CoverCandidateView v : mc.getCoverCandidates()) {
                if (v != null && mc.getSelectedCoverSha256().equalsIgnoreCase(v.getSha256())) {
                    if (meaningful(v.getSourceUrl())) {
                        return new CoverCapture(v.getOrigin() == null ? "URL" : v.getOrigin().name(),
                            v.getSourceUrl(), cand.getCoverSourceUrl(), null);
                    }
                    return extractEmbeddedFallbackCover(archivedFiles, v.getOrigin() == null ? "EMBEDDED" : v.getOrigin().name());
                }
            }
        }
        // 其次匹配联网确认时显式选定的封面 SHA
        if (meaningful(cand.getSelectedCoverSha256())) {
            if (cand.getCoverCandidates() != null) {
                for (CoverCandidateView v : cand.getCoverCandidates()) {
                    if (v != null && cand.getSelectedCoverSha256().equalsIgnoreCase(v.getSha256())) {
                        if (meaningful(v.getSourceUrl())) {
                            return new CoverCapture(v.getOrigin() == null ? "URL" : v.getOrigin().name(),
                                v.getSourceUrl(), cand.getCoverSourceUrl(), null);
                        }
                        return extractEmbeddedFallbackCover(archivedFiles, v.getOrigin() == null ? "EMBEDDED" : v.getOrigin().name());
                    }
                }
            }
            return extractEmbeddedFallbackCover(archivedFiles, "EMBEDDED");
        }
        // 仅当无显式选图记录且确实已嵌图时，优先采用归档后实际内嵌封面或候选公网 URL
        CoverCapture embedded = extractEmbeddedFallbackCover(archivedFiles, "EMBEDDED");
        if (embedded != null) {
            return embedded;
        }
        if (meaningful(cand.getCoverUrl())) {
            return new CoverCapture("LLM_URL", cand.getCoverUrl(), cand.getCoverSourceUrl(), null);
        }
        return null;
    }

    private static CoverCapture extractEmbeddedFallbackCover(List<Path> archivedFiles, String origin) {
        if (archivedFiles == null) return null;
        for (Path p : archivedFiles) {
            if (p == null || !Files.isRegularFile(p)) continue;
            byte[] emb = extractRawEmbeddedCover(p.toFile());
            if (emb != null && emb.length > 0) {
                return new CoverCapture(origin, null, null, emb);
            }
        }
        return null;
    }

    private static byte[] extractRawEmbeddedCover(File audioFile) {
        try {
            org.jaudiotagger.audio.AudioFile af = org.jaudiotagger.audio.AudioFileIO.read(audioFile);
            org.jaudiotagger.tag.Tag tag = af == null ? null : af.getTag();
            org.jaudiotagger.tag.images.Artwork art = tag == null ? null : tag.getFirstArtwork();
            return art == null ? null : art.getBinaryData();
        } catch (Exception e) {
            log.debug("读取音频未压缩内嵌封面失败 ({}): {}", audioFile, e.getMessage());
            return null;
        }
    }

    private void fillMissingReleaseFieldsFromArchivedFiles(MbContributionItem.ReleaseDraft draft, List<Path> archivedFiles) {
        if (tagWriter == null || archivedFiles == null || archivedFiles.isEmpty()) return;
        for (Path p : archivedFiles) {
            if (p == null) continue;
            Optional<Path> verified = MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, p.toString());
            if (verified.isEmpty()) continue;
            MusicMetadata md = tagWriter.readTags(verified.get().toFile());
            if (md == null) continue;
            if (!meaningful(draft.getBarcode()) && MusicBrainzClient.normalizeBarcodeDigits(md.getBarcode()) != null) {
                draft.setBarcode(MusicBrainzClient.normalizeBarcodeDigits(md.getBarcode()));
            }
            if (!meaningful(draft.getCatalogNumber()) && meaningful(md.getCatalogNumber())) {
                draft.setCatalogNumber(md.getCatalogNumber().trim());
            }
            if (!meaningful(draft.getLabel()) && meaningful(md.getRecordLabel())) {
                draft.setLabel(md.getRecordLabel().trim());
            }
            break;
        }
    }

    private static MbContributionItem.ReleaseDraft deepCopyDraft(MbContributionItem.ReleaseDraft draft) {
        if (draft == null) return null;
        try {
            return DRAFT_CLONER.readValue(DRAFT_CLONER.writeValueAsBytes(draft), MbContributionItem.ReleaseDraft.class);
        } catch (IOException e) {
            return draft;
        }
    }

    static void mergeEnrichedEntityResolutions(MbContributionItem.ReleaseDraft target,
                                               MbContributionItem.ReleaseDraft enriched) {
        if (target == null || enriched == null) return;

        // 1. Label 合并：按当前草稿真实厂牌列表对齐，并始终保留并发期间的手工覆写（manualOverride=true）
        if (enriched.getLabelResolutions() != null) {
            Map<String, MbContributionItem.LabelResolution> targetByNorm = new LinkedHashMap<>();
            if (target.getLabelResolutions() != null) {
                for (MbContributionItem.LabelResolution lr : target.getLabelResolutions()) {
                    if (lr != null && meaningful(lr.getRawName())) {
                        targetByNorm.putIfAbsent(MusicBrainzLabelResolver.normalizeForComparison(lr.getRawName()), lr);
                    }
                }
            }
            Map<String, MbContributionItem.LabelResolution> enrichedByNorm = new LinkedHashMap<>();
            for (MbContributionItem.LabelResolution lr : enriched.getLabelResolutions()) {
                if (lr != null && meaningful(lr.getRawName())) {
                    enrichedByNorm.putIfAbsent(MusicBrainzLabelResolver.normalizeForComparison(lr.getRawName()), lr);
                }
            }
            List<String> currentLabels = MusicBrainzSeedBuilder.splitCompositeLabels(target.getLabel());
            List<MbContributionItem.LabelResolution> mergedLabels = new ArrayList<>();
            Set<String> emittedKeys = new LinkedHashSet<>();
            for (String labelName : currentLabels) {
                String key = MusicBrainzLabelResolver.normalizeForComparison(labelName);
                if (!emittedKeys.add(key)) continue;
                MbContributionItem.LabelResolution existing = targetByNorm.get(key);
                if (existing != null && existing.isManualOverride()) {
                    mergedLabels.add(existing);
                } else if (enrichedByNorm.containsKey(key)) {
                    MbContributionItem.LabelResolution fresh = enrichedByNorm.get(key);
                    fresh.setRawName(labelName);
                    mergedLabels.add(fresh);
                } else if (existing != null) {
                    mergedLabels.add(existing);
                }
            }
            // 保留已手工覆写但用户尚未改名到一致的既有条目，避免丢失人工选择
            for (Map.Entry<String, MbContributionItem.LabelResolution> e : targetByNorm.entrySet()) {
                if (e.getValue().isManualOverride() && emittedKeys.add(e.getKey())) {
                    mergedLabels.add(e.getValue());
                }
            }
            target.setLabelResolutions(mergedLabels);
        }

        // 2. Recording 合并：始终保留 MANUAL_CONFIRMED 与 MANUAL_NEW；完成重检时同步传播自动绑定的清除
        if (target.getTracks() != null && enriched.getTracks() != null) {
            Map<String, MbContributionItem.ContributionTrack> byPos = new LinkedHashMap<>();
            for (MbContributionItem.ContributionTrack et : enriched.getTracks()) {
                if (et == null) continue;
                int disc = et.getDiscNo() > 0 ? et.getDiscNo() : 1;
                byPos.put(disc + ":" + et.getTrackNo(), et);
            }
            for (MbContributionItem.ContributionTrack tt : target.getTracks()) {
                if (tt == null) continue;
                if (tt.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED
                        || tt.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_NEW) {
                    continue;
                }
                int disc = tt.getDiscNo() > 0 ? tt.getDiscNo() : 1;
                MbContributionItem.ContributionTrack et = byPos.get(disc + ":" + tt.getTrackNo());
                if (et == null) continue;
                if (et.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.SKIPPED) {
                    // 跳过查询时不破坏已有非指纹绑定；仅更新跳过状态（未核验指纹已清除）
                    if ("FINGERPRINT".equalsIgnoreCase(tt.getExistingRecordingSource())
                            && !meaningful(et.getExistingRecordingId())) {
                        tt.setExistingRecordingId(null);
                        tt.setExistingRecordingSource(null);
                    }
                    tt.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                    continue;
                }
                // 已完成重检（AUTO_MATCHED / NEEDS_REVIEW / NOT_FOUND）：完整同步结果，含清除过时自动绑定
                tt.setExistingRecordingId(et.getExistingRecordingId());
                tt.setExistingRecordingSource(et.getExistingRecordingSource());
                tt.setRecordingResolutionStatus(et.getRecordingResolutionStatus());
                tt.setRecordingCandidates(et.getRecordingCandidates());
            }
        }
    }

    private static int reliabilityRank(String reliability) {
        if ("HIGH".equalsIgnoreCase(reliability)) return 3;
        if ("MEDIUM".equalsIgnoreCase(reliability)) return 2;
        if ("LOW".equalsIgnoreCase(reliability)) return 1;
        return 0;
    }

    static List<MbContributionItem.SourceUrlEntry> buildSourceEntries(List<ReviewItem.OnlineEvidence> sources,
                                                                      String artistHint) {
        record RankedSource(MbContributionItem.SourceUrlEntry entry, int priority, int index) { }
        Map<String, RankedSource> byCanon = new LinkedHashMap<>();
        if (sources == null) return List.of();
        int idx = 0;
        for (ReviewItem.OnlineEvidence ev : sources) {
            if (ev == null || !meaningful(ev.getUrl())) continue;
            MusicBrainzUrlNormalizer.NormalizedUrl nu = MusicBrainzUrlNormalizer.normalize(ev.getUrl(), artistHint);
            if (!nu.isUsableSourceReference()) {
                // 自动移除无效或纯中间跳转链接
                continue;
            }
            String canon = nu.canonicalUrl();
            String incomingRel = ev.getReliability();
            String domain = ev.getDomain();
            try {
                String h = java.net.URI.create(canon).getHost();
                if (h != null && !h.isBlank()) domain = h.toLowerCase(Locale.ROOT);
            } catch (Exception ignored) {
            }
            // 解包后域名可信度若高于原始跳转域名（例如短链/跳转被误标为 LOW），一并按真实目标域名升格
            String hostRel = com.lux032.musicautotagger.service.llm.WebSearchClient.SourceReliability.of(domain);
            if (reliabilityRank(hostRel) > reliabilityRank(incomingRel)) {
                incomingRel = hostRel;
            }

            RankedSource existing = byCanon.get(canon);
            if (existing != null) {
                MbContributionItem.SourceUrlEntry entry = existing.entry();
                if (reliabilityRank(incomingRel) > reliabilityRank(entry.getReliability())) {
                    entry.setReliability(incomingRel);
                    if ("HIGH".equalsIgnoreCase(incomingRel) || "MEDIUM".equalsIgnoreCase(incomingRel)) {
                        entry.setIncluded(true);
                    }
                    if (meaningful(ev.getTitle())) {
                        entry.setTitle(ev.getTitle());
                    }
                } else if (!meaningful(entry.getTitle()) && meaningful(ev.getTitle())) {
                    entry.setTitle(ev.getTitle());
                }
                continue;
            }
            MbContributionItem.SourceUrlEntry e = new MbContributionItem.SourceUrlEntry();
            e.setUrl(canon);
            e.setDomain(domain);
            e.setTitle(ev.getTitle());
            e.setReliability(incomingRel);
            e.setIncluded("HIGH".equalsIgnoreCase(incomingRel) || "MEDIUM".equalsIgnoreCase(incomingRel));
            byCanon.put(canon, new RankedSource(e, nu.sourcePriority(), idx++));
        }
        List<RankedSource> ranked = new ArrayList<>(byCanon.values());
        ranked.sort(java.util.Comparator.comparingInt(RankedSource::priority)
            .thenComparingInt(RankedSource::index));
        List<MbContributionItem.SourceUrlEntry> entries = new ArrayList<>(ranked.size());
        for (RankedSource rs : ranked) {
            entries.add(rs.entry());
        }
        return entries;
    }

    private static Map<String, MbContributionItem.EntityMbidRef> buildEntityMbidRefs(
            Map<String, ReviewItem.EntityMbidResolution> resolutions,
            Map<String, MetadataUtils.EffectiveEntityMbid> effective) {
        Map<String, MbContributionItem.EntityMbidRef> map = new LinkedHashMap<>();
        if (effective != null) {
            for (Map.Entry<String, MetadataUtils.EffectiveEntityMbid> entry : effective.entrySet()) {
                MetadataUtils.EffectiveEntityMbid eff = entry.getValue();
                if (eff == null) continue;
                String valid = MusicBrainzArtistCache.normalizeValidMbid(eff.mbid());
                if (valid == null) continue;
                ReviewItem.EntityMbidResolution res = resolutions == null ? null : resolutions.get(entry.getKey());
                MbContributionItem.EntityMbidRef ref = new MbContributionItem.EntityMbidRef();
                ref.setMbid(valid);
                ref.setDisplayName(res != null ? res.getDisplayName() : null);
                ref.setCanonicalName(res != null ? res.getSelectedName() : null);
                ref.setSortName(meaningful(eff.sortName()) ? eff.sortName() : (res == null ? null : res.getSelectedSortName()));
                ref.setDisambiguation(res == null ? null : res.getSelectedDisambiguation());
                ref.setSource(res != null && res.getSource() != null ? res.getSource().name() : "MANUAL");
                map.put(entry.getKey(), ref);
            }
        }
        return map;
    }

    private static void copyCreditsFromOnlineTrack(MbContributionItem.ContributionTrack ct, ReviewItem.OnlineTrack ot) {
        ReviewItem.TrackCreditDetail detail = ot.getCreditDetail();
        if (detail != null) {
            applyFieldToTrack(detail.getComposers(), ot.getComposers(), ct::setComposers, ct::setComposerSource);
            applyFieldToTrack(detail.getLyricists(), ot.getLyricists(), ct::setLyricists, ct::setLyricistSource);
            applyFieldToTrack(detail.getArrangers(), ot.getArrangers(), ct::setArrangers, ct::setArrangerSource);
        } else {
            ct.setComposers(ot.getComposers());
            ct.setLyricists(ot.getLyricists());
            ct.setArrangers(ot.getArrangers());
            ct.setComposerSource(ot.getComposers() == null || ot.getComposers().isEmpty() ? "NONE" : "ONLINE_PROBABLE");
            ct.setLyricistSource(ot.getLyricists() == null || ot.getLyricists().isEmpty() ? "NONE" : "ONLINE_PROBABLE");
            ct.setArrangerSource(ot.getArrangers() == null || ot.getArrangers().isEmpty() ? "NONE" : "ONLINE_PROBABLE");
        }
    }

    private static void applyFieldToTrack(ReviewItem.CreditFieldResult field,
                                          List<String> fallbackNames,
                                          java.util.function.Consumer<List<String>> namesSetter,
                                          java.util.function.Consumer<String> sourceSetter) {
        if (field == null) {
            namesSetter.accept(fallbackNames == null ? List.of() : fallbackNames);
            sourceSetter.accept(fallbackNames == null || fallbackNames.isEmpty() ? "NONE" : "ONLINE_PROBABLE");
            return;
        }
        String label = creditSourceLabel(field);
        sourceSetter.accept(label);
        if ("ONLINE_VERIFIED".equals(label) || "ONLINE_PROBABLE".equals(label)) {
            namesSetter.accept(field.getNames() != null && !field.getNames().isEmpty()
                ? field.getNames() : (fallbackNames == null ? List.of() : fallbackNames));
        } else {
            namesSetter.accept(List.of());
        }
    }

    public static String creditSourceLabel(ReviewItem.CreditFieldResult field) {
        if (field == null || field.getStatus() == null) return "NONE";
        return switch (field.getStatus()) {
            case VERIFIED -> "ONLINE_VERIFIED";
            case PROBABLE -> "ONLINE_PROBABLE";
            case CONFLICT -> "CONFLICT";
            case NOT_FOUND -> "NOT_FOUND";
            case NOT_SEARCHED -> "NOT_SEARCHED";
        };
    }

    /** 仅收集通过核验（VERIFIED/PROBABLE）角色的证据并按角色隔离存储，严禁混入冲突或未核验字段引文。 */
    private static void populateCreditEvidence(MbContributionItem.ContributionTrack ct, ReviewItem.TrackCreditDetail detail) {
        if (detail == null) return;
        RoleEvidence comp = extractRoleEvidence(detail.getComposers());
        RoleEvidence lyr = extractRoleEvidence(detail.getLyricists());
        RoleEvidence arr = extractRoleEvidence(detail.getArrangers());
        ct.setComposerEvidenceUrls(comp.urls());
        ct.setComposerEvidenceQuotes(comp.quotes());
        ct.setLyricistEvidenceUrls(lyr.urls());
        ct.setLyricistEvidenceQuotes(lyr.quotes());
        ct.setArrangerEvidenceUrls(arr.urls());
        ct.setArrangerEvidenceQuotes(arr.quotes());

        Set<String> allUrls = new LinkedHashSet<>();
        Set<String> allQuotes = new LinkedHashSet<>();
        allUrls.addAll(comp.urls());
        allUrls.addAll(lyr.urls());
        allUrls.addAll(arr.urls());
        allQuotes.addAll(comp.quotes());
        allQuotes.addAll(lyr.quotes());
        allQuotes.addAll(arr.quotes());
        ct.setCreditEvidenceUrls(new ArrayList<>(allUrls));
        ct.setCreditEvidenceQuotes(new ArrayList<>(allQuotes));
    }

    private record RoleEvidence(List<String> urls, List<String> quotes) { }

    private static RoleEvidence extractRoleEvidence(ReviewItem.CreditFieldResult field) {
        if (field == null || field.getEvidence() == null) {
            return new RoleEvidence(List.of(), List.of());
        }
        String label = creditSourceLabel(field);
        if (!"ONLINE_VERIFIED".equals(label) && !"ONLINE_PROBABLE".equals(label)) {
            return new RoleEvidence(List.of(), List.of());
        }
        Set<String> urls = new LinkedHashSet<>();
        Set<String> quotes = new LinkedHashSet<>();
        for (ReviewItem.CreditEvidenceItem ev : field.getEvidence()) {
            if (ev == null) continue;
            if (meaningful(ev.getUrl())) {
                String canon = MusicBrainzSeedBuilder.canonicalSafePublicHttpUrl(ev.getUrl());
                if (canon != null) urls.add(canon);
            }
            if (meaningful(ev.getQuote()) && quotes.size() < 3) {
                quotes.add(ev.getQuote().trim());
            }
        }
        return new RoleEvidence(new ArrayList<>(urls), new ArrayList<>(quotes));
    }

    private ReviewItem.OnlineCandidate findChosenCandidate(ReviewItem item) {
        if (item.getOnlineCandidates() == null || item.getOnlineCandidates().isEmpty()) {
            return null;
        }
        if (item.getMissingCover() != null && meaningful(item.getMissingCover().getOnlineCandidateId())) {
            for (ReviewItem.OnlineCandidate c : item.getOnlineCandidates()) {
                if (c != null && item.getMissingCover().getOnlineCandidateId().equals(c.getId())) {
                    return c;
                }
            }
        }
        if (meaningful(item.getResolvedAlbumTitle())) {
            for (ReviewItem.OnlineCandidate c : item.getOnlineCandidates()) {
                if (c != null && item.getResolvedAlbumTitle().equalsIgnoreCase(c.getTitle())) {
                    return c;
                }
            }
        }
        return item.getOnlineCandidates().get(0);
    }

    private List<Path> resolveArchivedFilesFromReviewItem(ReviewItem item) {
        Set<Path> found = new LinkedHashSet<>();
        if (item.getCommittedTrackRecords() != null) {
            for (ReviewItem.CommittedTrackRecord tr : item.getCommittedTrackRecords()) {
                if (tr != null && meaningful(tr.getOutputPath())) {
                    MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, tr.getOutputPath())
                        .ifPresent(found::add);
                }
            }
        }
        if (found.isEmpty() && item.getCommittedOutputPaths() != null) {
            for (String raw : item.getCommittedOutputPaths()) {
                if (!meaningful(raw)) continue;
                Optional<Path> asFile = MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, raw);
                if (asFile.isPresent()) {
                    found.add(asFile.get());
                    continue;
                }
                Optional<Path> asDir = MusicBrainzReleaseBackfillService.resolveRealDirUnderOutputRoot(config, raw);
                if (asDir.isPresent()) {
                    List<File> audio = new ArrayList<>();
                    if (fileSystemUtils != null) fileSystemUtils.collectAudioFilesForMarking(asDir.get().toFile(), audio);
                    for (File f : audio) {
                        MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, f.getAbsolutePath())
                            .ifPresent(found::add);
                    }
                }
            }
        }
        List<Path> sorted = new ArrayList<>(found);
        sorted.sort((a, b) -> AudioFileOrdering.comparator().compare(a.toFile(), b.toFile()));
        return sorted;
    }

    private Path resolveCommonDir(List<Path> files, ReviewItem item) {
        if (files != null && !files.isEmpty()) {
            Path p = files.get(0).getParent();
            if (p != null) return p;
        }
        if (item != null && item.getCommittedOutputPaths() != null && !item.getCommittedOutputPaths().isEmpty()) {
            String firstRaw = item.getCommittedOutputPaths().get(0);
            Optional<Path> asDir = MusicBrainzReleaseBackfillService.resolveRealDirUnderOutputRoot(config, firstRaw);
            if (asDir.isPresent()) return asDir.get();
            Optional<Path> asFile = MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, firstRaw);
            if (asFile.isPresent()) return asFile.get().getParent();
        }
        return null;
    }

    private static String inferMediaFormat(String explicitFormat,
                                           String edition,
                                           List<ReviewItem.OnlineEvidence> sources,
                                           List<Path> files) {
        if (meaningful(explicitFormat)) return explicitFormat.trim();
        String combined = (edition == null ? "" : edition.toLowerCase(Locale.ROOT));
        if (combined.contains("digital") || combined.contains("web") || combined.contains("stream") || combined.contains("配信")) {
            return "Digital Media";
        }
        if (combined.contains("cd") || combined.contains("初回") || combined.contains("通常盤")) {
            return "CD";
        }
        boolean hasDigitalStore = false;
        boolean hasPhysicalStore = false;
        if (sources != null) {
            for (ReviewItem.OnlineEvidence ev : sources) {
                if (ev == null || !meaningful(ev.getUrl())) continue;
                // 仅采信 HIGH / MEDIUM 可信来源进行媒介格式推断
                if (!"HIGH".equalsIgnoreCase(ev.getReliability()) && !"MEDIUM".equalsIgnoreCase(ev.getReliability())) {
                    continue;
                }
                MusicBrainzUrlNormalizer.NormalizedUrl nu = MusicBrainzUrlNormalizer.normalize(ev.getUrl(), null);
                if (nu.linkTypeId() != null) {
                    int lt = nu.linkTypeId();
                    if (lt == MusicBrainzUrlNormalizer.LINK_TYPE_PURCHASE_FOR_DOWNLOAD
                            || lt == MusicBrainzUrlNormalizer.LINK_TYPE_DOWNLOAD_FOR_FREE
                            || lt == MusicBrainzUrlNormalizer.LINK_TYPE_STREAMING
                            || lt == MusicBrainzUrlNormalizer.LINK_TYPE_FREE_STREAMING) {
                        hasDigitalStore = true;
                    } else if (lt == MusicBrainzUrlNormalizer.LINK_TYPE_PURCHASE_FOR_MAIL_ORDER) {
                        // 邮购链接仅证明存在实体发行，不能仅凭此断定就是 CD（可能是黑胶/磁带/BD）
                        hasPhysicalStore = true;
                    }
                }
            }
        }
        if (hasDigitalStore && !hasPhysicalStore) {
            return "Digital Media";
        }
        if (files != null) {
            for (Path p : files) {
                String s = p == null ? "" : p.toString().toLowerCase(Locale.ROOT);
                if (s.contains("web") || s.contains("digital") || s.contains("hires") || s.contains("hi-res")) {
                    return "Digital Media";
                }
                if (s.contains("[cd]") || s.contains("(cd)") || s.contains("cdrip")) {
                    return "CD";
                }
            }
        }
        // 缺少可靠证据时宁可留空交由人工确认，不强行编造 Digital Media 或 CD
        return null;
    }

    private DetailView toDetailView(MbContributionItem item) {
        MusicBrainzSeedBuilder.SeedPayload seed = MusicBrainzSeedBuilder.build(item);
        boolean hasBackup = store.findExistingCoverBackup(item).isPresent();
        MusicBrainzCreditSanitizer.CoverArtGuide coverGuide =
            MusicBrainzCreditSanitizer.buildCoverGuidance(item, hasBackup, COVER_DOWNLOAD_API);
        MusicBrainzCreditSanitizer.WorksGuide worksGuide = MusicBrainzCreditSanitizer.buildWorksGuide(item);
        return new DetailView(item, seed, coverGuide, worksGuide, isAcoustIdSubmitReady(), isAcoustIdUserKeySet());
    }

    private boolean isAcoustIdClientKeySet() {
        return config != null && meaningful(config.getAcoustIdSettings().apiKey());
    }

    private boolean isAcoustIdUserKeySet() {
        return config != null && meaningful(config.getAcoustIdSettings().userApiKey());
    }

    private boolean isAcoustIdSubmitReady() {
        return isAcoustIdClientKeySet() && isAcoustIdUserKeySet();
    }

    private static boolean meaningful(String s) {
        return s != null && !s.isBlank();
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }
}
