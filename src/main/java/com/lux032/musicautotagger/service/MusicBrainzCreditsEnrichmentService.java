package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ProcessedRecord;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.service.llm.WebSearchClient;
import com.lux032.musicautotagger.util.MbMissingCreditsEvaluator;
import com.lux032.musicautotagger.util.MetadataUtils;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 针对已有 MusicBrainz Release 的幕后人员（作曲/作词/编曲）联网补全与人物级 Artist MBID 解析编排器。
 *
 * <p>核心流程：
 * <ol>
 *   <li>实时拉取 MusicBrainz Release 最新关系（单次 API 请求），将 MB 已有关系作为跳过基线，同时按血缘条件同步修正 {@code processed_files}；</li>
 *   <li>严格按一对一无歧义绑定并经输出目录真实路径校验，读取已归档本地音频既有词曲编作为未核验线索（{@code localCreditHints}）；</li>
 *   <li>通过当前激活联网模式（Tavily / Native）执行幕后人员补全与五态证据核验；</li>
 *   <li>对联网结果、冲突候选与本地线索涉及的全部创作者统一执行三层 Artist MBID 解析与 LLM 同名消歧；</li>
 *   <li>在存储锁内原子合并持久化至 {@link MbContributionStore} 中该 Release 对应的活跃 {@code CREDITS_ENRICHMENT} 卡片。</li>
 * </ol>
 */
@Slf4j
public class MusicBrainzCreditsEnrichmentService {

    private final MusicConfig config;
    private final MusicBrainzClient mbClient;
    private final TagWriterService tagWriter;
    private final ProcessedFileLogger processedLogger;
    private final OnlineIdentificationService onlineIdentificationService;
    private final MbContributionStore contributionStore;

    public MusicBrainzCreditsEnrichmentService(MusicConfig config,
                                               MusicBrainzClient mbClient,
                                               TagWriterService tagWriter,
                                               ProcessedFileLogger processedLogger,
                                               OnlineIdentificationService onlineIdentificationService,
                                               MbContributionStore contributionStore) {
        this.config = config;
        this.mbClient = mbClient;
        this.tagWriter = tagWriter;
        this.processedLogger = processedLogger;
        this.onlineIdentificationService = onlineIdentificationService;
        this.contributionStore = contributionStore;
    }

    public record TargetTrackSpec(
        String sourceRecordPath,
        String archivedFilePath,
        String recordingId,
        String title,
        String mbMissingCredits
    ) { }

    public record EnrichmentRequest(
        String releaseId,
        String folderPath,
        String displayLabel,
        List<TargetTrackSpec> tracks,
        boolean singleTrackMode
    ) { }

    public record EnrichmentResult(
        MbContributionItem item,
        boolean alreadyCompleteInMb,
        int enrichedTrackCount,
        int resolvedCreatorCount
    ) { }

    /** 当任务在已持久化部分阶段成果后被取消时抛出，用于向队列回传可直达的工作台卡片 ID。 */
    public static final class PartialSavedInterruptedException extends InterruptedException {
        private final String contributionId;

        public PartialSavedInterruptedException(String message, String contributionId) {
            super(message);
            this.contributionId = contributionId;
        }

        public String getContributionId() {
            return contributionId;
        }
    }

    /** 从处理记录列表解析合法的 Release MBID（优先取记录的 mbReleaseId，缺失时从已归档音频标签兜底读取）。 */
    public String resolveReleaseIdForRecords(List<ProcessedRecord> records) {
        if (records == null || records.isEmpty()) {
            return null;
        }
        Map<String, Integer> freq = new LinkedHashMap<>();
        for (ProcessedRecord r : records) {
            if (r == null || r.status != ProcessedRecord.Status.SUCCESS) continue;
            String valid = MusicBrainzArtistCache.normalizeValidMbid(r.mbReleaseId);
            if (valid != null) {
                freq.merge(valid, 1, Integer::sum);
            }
        }
        if (!freq.isEmpty()) {
            return freq.entrySet().stream()
                .max(Map.Entry.comparingByValue())
                .map(Map.Entry::getKey)
                .orElse(null);
        }
        // 兜底：经真实输出目录防逃逸校验后从归档音频标签读取 MUSICBRAINZ_ALBUMID（兼容 targetFilePath 与遗留 filePath）
        if (tagWriter != null && config != null) {
            for (ProcessedRecord r : records) {
                if (r == null || r.status != ProcessedRecord.Status.SUCCESS) continue;
                String found = readReleaseIdFromAudioCandidate(r.targetFilePath);
                if (found == null) {
                    found = readReleaseIdFromAudioCandidate(r.filePath);
                }
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private String readReleaseIdFromAudioCandidate(String rawPath) {
        Optional<Path> live = resolveArchivedAudioPath(rawPath);
        if (live.isEmpty()) {
            return null;
        }
        try {
            MusicMetadata tags = tagWriter.readTags(live.get().toFile());
            return tags == null ? null : MusicBrainzArtistCache.normalizeValidMbid(tags.getReleaseId());
        } catch (Exception e) {
            log.debug("读取归档音频 Release MBID 兜底失败 ({}): {}", live.get().getFileName(), e.getMessage());
            return null;
        }
    }

    public EnrichmentResult enrich(EnrichmentRequest request,
                                   OnlineIdentificationService.SearchProgressListener progress) throws Exception {
        if (request == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "invalid.request", "缺少幕后人员补全请求");
        }
        if (mbClient == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(503, "musicbrainz.unavailable", "MusicBrainz 客户端不可用");
        }
        if (onlineIdentificationService == null || !onlineIdentificationService.isAvailable()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(503, "llm.web.search.unavailable", "尚未配置可用的联网搜索服务");
        }
        if (contributionStore == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(503, "mb.contribution.unavailable", "回馈存储不可用");
        }

        String releaseId = resolveEffectiveReleaseId(request);
        if (releaseId == null) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.credits.release.missing",
                "无法确定该记录对应的 MusicBrainz Release MBID，请先确认音频文件包含合法的 MUSICBRAINZ_ALBUMID");
        }

        List<TargetTrackSpec> requestedSpecs = request.tracks() == null ? List.of() : request.tracks();
        int trackCountHint = Math.max(1, requestedSpecs.size());
        emitProgress(progress, 0, "MB_CREDITS_FETCH_MB", 1, 0, trackCountHint, 0, 10, request.displayLabel(), trackCountHint);
        checkInterrupted();

        Optional<MusicBrainzClient.ReleaseDetail> detailOpt = mbClient.getFullReleaseWithTracklist(releaseId);
        if (detailOpt.isEmpty()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(404, "mb.contribution.release.not.found",
                "MusicBrainz 上未找到对应的 Release: " + releaseId);
        }
        MusicBrainzClient.ReleaseDetail detail = detailOpt.get();
        List<MusicBrainzClient.ReleaseTrackDetail> officialTracks = detail.allTracks();
        if (officialTracks.isEmpty()) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.contribution.release.empty.tracks",
                "目标 MusicBrainz Release 不包含任何曲目信息");
        }

        // 严格一对一无歧义地将本地记录绑定到官方曲目（每条本地记录至多绑定一轨，有合法 Recording MBID 时绝不误回退标题匹配其他录音）
        Map<String, TargetTrackSpec> matchedSpecByKey = assignSpecsToOfficialTracks(officialTracks, requestedSpecs);

        Map<String, String> latestMissingByRecordPath = new LinkedHashMap<>();
        Map<String, String> expectedRecIdByRecordPath = new LinkedHashMap<>();
        Map<String, MusicMetadata> mbExistingByKey = new LinkedHashMap<>();
        Map<String, MusicMetadata> localHintsByKey = new LinkedHashMap<>();
        Set<String> targetKeys = new LinkedHashSet<>();

        Map<Integer, String> mediumTitleByDisc = new LinkedHashMap<>();
        if (detail.media() != null) {
            for (MusicBrainzClient.ReleaseMediumDetail m : detail.media()) {
                if (m != null && m.title() != null && !m.title().isBlank()) {
                    mediumTitleByDisc.putIfAbsent(m.position(), m.title().trim());
                }
            }
        }

        List<ReviewItem.OnlineTrack> candidateTracks = new ArrayList<>();
        String archivedOutputDir = null;
        int inScopeCount = 0;
        int evaluatedInScopeCount = 0;

        for (MusicBrainzClient.ReleaseTrackDetail ot : officialTracks) {
            if (ot == null) continue;
            String trackKey = trackKey(ot.discNo(), ot.trackNo(), ot.recordingId());
            TargetTrackSpec spec = matchedSpecByKey.get(trackKey);
            if (spec != null && archivedOutputDir == null && spec.archivedFilePath() != null && !spec.archivedFilePath().isBlank()) {
                Path p = Path.of(spec.archivedFilePath()).toAbsolutePath().normalize().getParent();
                if (p != null) archivedOutputDir = p.toString();
            }

            String effectiveMissing = evaluateRemoteMissingStrict(ot);
            if (spec != null && spec.sourceRecordPath() != null && !spec.sourceRecordPath().isBlank() && effectiveMissing != null) {
                latestMissingByRecordPath.put(spec.sourceRecordPath(), effectiveMissing);
                String rec = MusicBrainzArtistCache.normalizeValidMbid(ot.recordingId());
                if (rec != null) {
                    expectedRecIdByRecordPath.put(spec.sourceRecordPath(), rec);
                }
            }

            boolean inScope = requestedSpecs.isEmpty() || spec != null;
            if (!inScope) {
                continue;
            }
            inScopeCount++;
            if (effectiveMissing == null) {
                // 远端未返回 relations 数组（未知状态），不得伪造全缺触发误搜或误写记录
                continue;
            }
            evaluatedInScopeCount++;
            if (!MbMissingCreditsEvaluator.isMissing(effectiveMissing)) {
                continue;
            }

            targetKeys.add(trackKey);

            // MB 远端已有基线（仅这部分用于跳过检索）
            MusicMetadata mbBase = new MusicMetadata();
            if (!ot.composers().isEmpty()) {
                mbBase.setComposer(String.join(", ", ot.composers()));
                mbBase.setComposers(ot.composers());
            }
            if (!ot.lyricists().isEmpty()) {
                mbBase.setLyricist(String.join(", ", ot.lyricists()));
                mbBase.setLyricists(ot.lyricists());
            }
            if (!ot.arrangers().isEmpty()) {
                mbBase.setArranger(String.join(", ", ot.arrangers()));
                mbBase.setArrangers(ot.arrangers());
            }
            mbExistingByKey.put(trackKey, mbBase);

            // 读取本地归档音频已有词曲编作为未核验检索线索（localCreditHints）
            MusicMetadata localHint = readLocalHintCredits(spec);
            if (localHint != null) {
                localHintsByKey.put(trackKey, localHint);
            }

            ReviewItem.OnlineTrack track = new ReviewItem.OnlineTrack();
            track.setDiscNo(ot.discNo());
            track.setTrackNo(ot.trackNo());
            track.setMediumTitle(mediumTitleByDisc.get(ot.discNo()));
            track.setTitle(ot.title());
            track.setArtist(ot.artistDisplay());
            track.setArtists(new ArrayList<>(ot.artists()));
            track.setDuration(ot.lengthMs() > 0 ? (int) Math.round(ot.lengthMs() / 1000.0) : null);
            track.setMatchedFilePath(trackKey);
            track.setMatchConfidence(1.0);
            candidateTracks.add(track);
        }

        // 先按血缘条件将最新 MB 远端状态同步回写 processed_files（防过期任务污染重新识别后的记录）
        if (processedLogger != null && !latestMissingByRecordPath.isEmpty()) {
            try {
                processedLogger.updateMbMissingCreditsStrict(latestMissingByRecordPath, releaseId, expectedRecIdByRecordPath);
            } catch (IOException syncErr) {
                log.warn("补全前同步 processed_files 最新 MB 幕后状态失败: {}", syncErr.getMessage());
            }
        }

        if (!requestedSpecs.isEmpty() && inScopeCount == 0) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(400, "mb.credits.tracks.unmatched",
                "所选记录均无法无歧义匹配到目标 MusicBrainz Release 的曲目");
        }
        if (inScopeCount > 0 && evaluatedInScopeCount == 0) {
            throw new MusicBrainzReleaseBackfillService.BackfillException(502, "mb.credits.relations.unavailable",
                "MusicBrainz 远端响应未包含曲目关系数据，无法判定缺失幕后人员");
        }
        if (candidateTracks.isEmpty()) {
            // 全部在范围且已评估的曲目在 MB 远端均已齐全，不浪费 LLM 额度；若已有活跃卡片顺便刷新其基线
            MbContributionItem refreshed = refreshExistingCardIfPresent(releaseId, archivedOutputDir, detail);
            emitProgress(progress, 4, "DONE", 1, 1, 1, 0, 100, detail.title(), trackCountHint);
            return new EnrichmentResult(refreshed, true, 0, 0);
        }

        ReviewItem.OnlineCandidate syntheticCandidate = new ReviewItem.OnlineCandidate();
        syntheticCandidate.setTitle(detail.title());
        syntheticCandidate.setAlbumArtist(detail.albumArtistDisplay());
        syntheticCandidate.setArtist(detail.albumArtistDisplay());
        syntheticCandidate.setAlbumArtists(new ArrayList<>(detail.albumArtists()));
        syntheticCandidate.setReleaseDate(detail.date());
        syntheticCandidate.setEdition(detail.disambiguation());
        syntheticCandidate.setCountry(detail.country());
        syntheticCandidate.setLabel(detail.recordLabel());
        syntheticCandidate.setCatalogNumber(detail.catalogNumber());
        syntheticCandidate.setBarcode(detail.barcode());
        syntheticCandidate.setReleaseType(detail.primaryType());
        syntheticCandidate.setOfficialCandidate(true);
        syntheticCandidate.setTracks(candidateTracks);

        // Stage 2: 联网检索与确定性五态核验（本地标签仅作线索）
        checkInterrupted();
        emitProgress(progress, 1, "CREDITS_ALBUM_SEARCH", 1, 0, candidateTracks.size(), 0, 25,
            detail.title(), candidateTracks.size());
        WebSearchClient.ProgressListener enrichProgress = (stage, cur, tot, cit, det) -> {
            int pct = switch (stage) {
                case "CREDITS_ALBUM_SEARCH" -> 30;
                case "CREDITS_NATIVE_SEARCH" -> 45;
                case "CREDITS_NATIVE_RETRY" -> 50;
                case "CREDITS_FETCHING" -> 48;
                case "CREDITS_GAP_FILL" -> 62;
                case "CREDITS_VERIFYING" -> 74;
                default -> 45;
            };
            emitProgress(progress, 2, stage, 1, cur, tot, cit, pct, det, candidateTracks.size());
        };
        OnlineIdentificationService.KnownReleaseCreditsResult webRes = onlineIdentificationService.enrichCreditsForKnownRelease(
            syntheticCandidate, mbExistingByKey, localHintsByKey, enrichProgress);
        if (webRes.interrupted() || Thread.currentThread().isInterrupted()) {
            // 若第 2 阶段已有有效核验/冲突成果，保留已完成的阶段成果后再向上抛出中断
            String savedId = null;
            if (hasAnyOnlineCreditOutput(candidateTracks)) {
                MbContributionItem partial = upsertCreditsEnrichmentCardAtomic(
                    releaseId, archivedOutputDir, detail, officialTracks, matchedSpecByKey,
                    targetKeys, candidateTracks, localHintsByKey, Map.of());
                savedId = partial == null ? null : partial.getId();
            }
            Thread.currentThread().interrupt();
            if (savedId != null) {
                throw new PartialSavedInterruptedException("cancelled", savedId);
            }
            throw new InterruptedException("cancelled");
        }

        // Stage 3: 收集全部创作者（联网核验/推测/冲突候选 + 本地线索）并解析人物级 Artist MBID
        Map<String, Set<String>> creatorRolesByName = collectAllCreatorsForMbidResolution(
            candidateTracks, localHintsByKey);
        OnlineEntityMbidResolver.ResolutionSummary mbidSummary = new OnlineEntityMbidResolver.ResolutionSummary(Map.of(), 0, false);
        if (!creatorRolesByName.isEmpty()) {
            if (Thread.currentThread().isInterrupted()) {
                String savedId = null;
                if (hasAnyOnlineCreditOutput(candidateTracks)) {
                    MbContributionItem partial = upsertCreditsEnrichmentCardAtomic(
                        releaseId, archivedOutputDir, detail, officialTracks, matchedSpecByKey,
                        targetKeys, candidateTracks, localHintsByKey, Map.of());
                    savedId = partial == null ? null : partial.getId();
                }
                Thread.currentThread().interrupt();
                if (savedId != null) {
                    throw new PartialSavedInterruptedException("cancelled", savedId);
                }
                throw new InterruptedException("cancelled");
            }
            emitProgress(progress, 3, "RESOLVING_MBIDS", 2, 0, creatorRolesByName.size(),
                webRes.citationPool().size(), 80, detail.title(), candidateTracks.size());
            mbidSummary = onlineIdentificationService.resolveCreatorsForRelease(
                syntheticCandidate, creatorRolesByName, webRes.fetchedPages(), webRes.citationPool(),
                (cur, tot, person) -> emitProgress(progress, 3, "RESOLVING_MBIDS", 2, cur, tot,
                    webRes.citationPool().size(), 80 + (tot > 0 ? Math.min(16, (cur * 16) / tot) : 0),
                    person, candidateTracks.size()));
            if (mbidSummary.interrupted() || Thread.currentThread().isInterrupted()) {
                // 第 2 阶段已圆满完成：即使 MBID 阶段被取消，也原子持久化已拿到的词曲编与部分 MBID 成果不丢弃
                MbContributionItem partial = upsertCreditsEnrichmentCardAtomic(
                    releaseId, archivedOutputDir, detail, officialTracks, matchedSpecByKey,
                    targetKeys, candidateTracks, localHintsByKey, mbidSummary.resolutions());
                Thread.currentThread().interrupt();
                if (partial != null && partial.getId() != null) {
                    throw new PartialSavedInterruptedException("cancelled", partial.getId());
                }
                throw new InterruptedException("cancelled");
            }
        }

        // Stage 4: 在存储同步锁内原子合并或创建活跃 CREDITS_ENRICHMENT 卡片
        MbContributionItem saved = upsertCreditsEnrichmentCardAtomic(
            releaseId, archivedOutputDir, detail, officialTracks, matchedSpecByKey,
            targetKeys, candidateTracks, localHintsByKey, mbidSummary.resolutions());

        emitProgress(progress, 4, "DONE", 2, candidateTracks.size(), candidateTracks.size(),
            webRes.citationPool().size(), 100, detail.title(), candidateTracks.size());
        int resolvedCount = 0;
        for (ReviewItem.EntityMbidResolution r : mbidSummary.resolutions().values()) {
            if (r != null && r.getStatus() == ReviewItem.EntityMbidStatus.RESOLVED) {
                resolvedCount++;
            }
        }
        int foundTracks = countTracksWithOnlineOutput(candidateTracks);
        return new EnrichmentResult(saved, false, foundTracks, resolvedCount);
    }

    /** 严格评估单轨 MB 远端缺失角色：若 relations 未返回且所有列表均空，返回 null 表示未知而非误判全缺。 */
    static String evaluateRemoteMissingStrict(MusicBrainzClient.ReleaseTrackDetail ot) {
        if (ot == null) return null;
        if (ot.mbMissingCredits() != null) {
            return MbMissingCreditsEvaluator.normalizeEncoded(ot.mbMissingCredits());
        }
        boolean hasAnyRelationList = !ot.composers().isEmpty() || !ot.lyricists().isEmpty() || !ot.arrangers().isEmpty();
        if (!ot.relationsEvaluated() && !hasAnyRelationList) {
            return null;
        }
        return MbMissingCreditsEvaluator.evaluate(
            ot.recordingId(), ot.title(), ot.composers(), ot.lyricists(), ot.arrangers());
    }

    /**
     * 严格 1-to-1 无歧义绑定本地记录到官方 Release 曲目：
     * <ul>
     *   <li>每条 {@link TargetTrackSpec} 至多绑定 1 首官方曲目；</li>
     *   <li>带有合法 Recording MBID 的记录仅匹配相同 Recording MBID 的官方曲目（同录音跨碟复用时按本地音频 discNo/trackNo 消歧），绝不误通过标题绑定到另一 Recording；</li>
     *   <li>仅对不含合法 Recording MBID 的记录尝试规范化标题的唯一匹配。</li>
     * </ul>
     */
    private Map<String, TargetTrackSpec> assignSpecsToOfficialTracks(
            List<MusicBrainzClient.ReleaseTrackDetail> officialTracks,
            List<TargetTrackSpec> requestedSpecs) {
        Map<String, TargetTrackSpec> result = new LinkedHashMap<>();
        if (officialTracks == null || officialTracks.isEmpty() || requestedSpecs == null || requestedSpecs.isEmpty()) {
            return result;
        }
        Set<Integer> usedSpecs = new HashSet<>();
        Set<String> usedTrackKeys = new HashSet<>();

        // 按 Recording MBID 分组官方曲目
        Map<String, List<MusicBrainzClient.ReleaseTrackDetail>> officialByRec = new LinkedHashMap<>();
        for (MusicBrainzClient.ReleaseTrackDetail ot : officialTracks) {
            if (ot == null) continue;
            String rec = MusicBrainzArtistCache.normalizeValidMbid(ot.recordingId());
            if (rec != null) {
                officialByRec.computeIfAbsent(rec, k -> new ArrayList<>()).add(ot);
            }
        }

        // Pass 1: 按 Recording MBID 精确一对一绑定
        for (int i = 0; i < requestedSpecs.size(); i++) {
            TargetTrackSpec spec = requestedSpecs.get(i);
            if (spec == null) continue;
            String rec = MusicBrainzArtistCache.normalizeValidMbid(spec.recordingId());
            if (rec == null) continue;
            List<MusicBrainzClient.ReleaseTrackDetail> candidates = officialByRec.get(rec);
            if (candidates == null || candidates.isEmpty()) continue;

            MusicBrainzClient.ReleaseTrackDetail chosen = null;
            if (candidates.size() == 1) {
                String key = trackKey(candidates.get(0).discNo(), candidates.get(0).trackNo(), candidates.get(0).recordingId());
                if (!usedTrackKeys.contains(key)) {
                    chosen = candidates.get(0);
                }
            } else {
                // 同一 Recording 在 Release 中出现多次（如双碟复用）：读取本地音频的 discNo/trackNo 精确消歧
                int[] pos = probeLocalDiscAndTrack(spec.archivedFilePath());
                if (pos != null) {
                    for (MusicBrainzClient.ReleaseTrackDetail c : candidates) {
                        String key = trackKey(c.discNo(), c.trackNo(), c.recordingId());
                        if (!usedTrackKeys.contains(key) && c.discNo() == pos[0] && c.trackNo() == pos[1]) {
                            chosen = c;
                            break;
                        }
                    }
                }
                if (chosen == null) {
                    for (MusicBrainzClient.ReleaseTrackDetail c : candidates) {
                        String key = trackKey(c.discNo(), c.trackNo(), c.recordingId());
                        if (!usedTrackKeys.contains(key)) {
                            chosen = c;
                            break;
                        }
                    }
                }
            }
            if (chosen != null) {
                String key = trackKey(chosen.discNo(), chosen.trackNo(), chosen.recordingId());
                result.put(key, spec);
                usedTrackKeys.add(key);
                usedSpecs.add(i);
            }
        }

        // Pass 2: 仅对无合法 Recording MBID 的遗留记录尝试唯一标题匹配
        Map<String, List<MusicBrainzClient.ReleaseTrackDetail>> remainingByTitle = new LinkedHashMap<>();
        for (MusicBrainzClient.ReleaseTrackDetail ot : officialTracks) {
            if (ot == null) continue;
            String key = trackKey(ot.discNo(), ot.trackNo(), ot.recordingId());
            if (usedTrackKeys.contains(key)) continue;
            String nt = normalizeTitleKey(ot.title());
            if (!nt.isEmpty()) {
                remainingByTitle.computeIfAbsent(nt, k -> new ArrayList<>()).add(ot);
            }
        }
        for (int i = 0; i < requestedSpecs.size(); i++) {
            if (usedSpecs.contains(i)) continue;
            TargetTrackSpec spec = requestedSpecs.get(i);
            if (spec == null) continue;
            if (MusicBrainzArtistCache.normalizeValidMbid(spec.recordingId()) != null) {
                // 拥有明确 Recording MBID 却不在本 Release 中，禁止通过标题误绑到其他录音
                continue;
            }
            String nt = normalizeTitleKey(spec.title());
            if (nt.isEmpty()) continue;
            List<MusicBrainzClient.ReleaseTrackDetail> matches = remainingByTitle.get(nt);
            if (matches == null || matches.size() != 1) continue;
            MusicBrainzClient.ReleaseTrackDetail chosen = matches.get(0);
            String key = trackKey(chosen.discNo(), chosen.trackNo(), chosen.recordingId());
            if (!usedTrackKeys.contains(key)) {
                result.put(key, spec);
                usedTrackKeys.add(key);
                usedSpecs.add(i);
            }
        }
        return result;
    }

    private int[] probeLocalDiscAndTrack(String archivedFilePath) {
        if (tagWriter == null || archivedFilePath == null || archivedFilePath.isBlank()) return null;
        Optional<Path> live = resolveArchivedAudioPath(archivedFilePath);
        if (live.isEmpty()) return null;
        try {
            MusicMetadata md = tagWriter.readTags(live.get().toFile());
            if (md == null) return null;
            int disc = parsePosInt(md.getDiscNo(), 1);
            int trk = parsePosInt(md.getTrackNo(), 0);
            return trk > 0 ? new int[] { disc, trk } : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static int parsePosInt(String raw, int fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String head = raw.trim();
        int slash = head.indexOf('/');
        if (slash > 0) head = head.substring(0, slash).trim();
        try {
            int v = Integer.parseInt(head);
            return v > 0 ? v : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static boolean hasAnyOnlineCreditOutput(List<ReviewItem.OnlineTrack> tracks) {
        return countTracksWithOnlineOutput(tracks) > 0;
    }

    private static int countTracksWithOnlineOutput(List<ReviewItem.OnlineTrack> tracks) {
        if (tracks == null) return 0;
        int cnt = 0;
        for (ReviewItem.OnlineTrack t : tracks) {
            if (t == null) continue;
            ReviewItem.TrackCreditDetail d = t.getCreditDetail();
            if (d != null && (hasFieldOutput(d.getComposers()) || hasFieldOutput(d.getLyricists()) || hasFieldOutput(d.getArrangers()))) {
                cnt++;
            } else if ((t.getComposers() != null && !t.getComposers().isEmpty())
                    || (t.getLyricists() != null && !t.getLyricists().isEmpty())
                    || (t.getArrangers() != null && !t.getArrangers().isEmpty())) {
                cnt++;
            }
        }
        return cnt;
    }

    private static boolean hasFieldOutput(ReviewItem.CreditFieldResult f) {
        if (f == null || f.getStatus() == null) return false;
        return switch (f.getStatus()) {
            case VERIFIED, PROBABLE -> f.getNames() != null && !f.getNames().isEmpty();
            case CONFLICT -> f.getCandidates() != null && !f.getCandidates().isEmpty();
            default -> false;
        };
    }

    private MbContributionItem refreshExistingCardIfPresent(String releaseId,
                                                            String archivedOutputDir,
                                                            MusicBrainzClient.ReleaseDetail detail) {
        Optional<MbContributionItem> existingOpt = contributionStore.findActiveCreditsEnrichmentByReleaseId(
            releaseId, archivedOutputDir);
        if (existingOpt.isEmpty()) {
            return null;
        }
        long now = System.currentTimeMillis();
        Map<String, MusicBrainzClient.ReleaseTrackDetail> byKey = new LinkedHashMap<>();
        for (MusicBrainzClient.ReleaseTrackDetail ot : detail.allTracks()) {
            byKey.put(trackKey(ot.discNo(), ot.trackNo(), ot.recordingId()), ot);
        }
        return contributionStore.update(existingOpt.get().getId(), item -> {
            if (item.isTerminal()) return;
            item.setRemoteCreditsCheckedAt(now);
            int remaining = 0;
            for (MbContributionItem.ContributionTrack ct : item.getDraft().getTracks()) {
                MusicBrainzClient.ReleaseTrackDetail ot = byKey.get(trackKey(ct.getDiscNo(), ct.getTrackNo(), ct.getExistingRecordingId()));
                if (ot == null) continue;
                String miss = evaluateRemoteMissingStrict(ot);
                if (miss == null) {
                    if (MbMissingCreditsEvaluator.isMissing(ct.getMbMissingRoles())) remaining++;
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
            }
            item.setRemainingMissingTrackCount(remaining);
        }).orElse(existingOpt.get());
    }

    private MbContributionItem upsertCreditsEnrichmentCardAtomic(
            String releaseId,
            String archivedOutputDir,
            MusicBrainzClient.ReleaseDetail detail,
            List<MusicBrainzClient.ReleaseTrackDetail> officialTracks,
            Map<String, TargetTrackSpec> matchedSpecByKey,
            Set<String> newlyEnrichedKeys,
            List<ReviewItem.OnlineTrack> enrichedTracks,
            Map<String, MusicMetadata> localHintsByKey,
            Map<String, ReviewItem.EntityMbidResolution> newResolutions) {

        boolean applyProbable = config == null || config.isOnlineCreditsApplyProbable();
        long now = System.currentTimeMillis();

        Map<String, ReviewItem.OnlineTrack> enrichedByKey = new LinkedHashMap<>();
        for (ReviewItem.OnlineTrack t : enrichedTracks) {
            if (t != null && t.getMatchedFilePath() != null) {
                enrichedByKey.put(t.getMatchedFilePath(), t);
            }
        }

        return contributionStore.upsertActiveCreditsEnrichment(
            releaseId,
            archivedOutputDir,
            () -> {
                MbContributionItem fresh = new MbContributionItem();
                fresh.setKind(MbContributionItem.Kind.CREDITS_ENRICHMENT);
                fresh.setStatus(MbContributionItem.Status.LINKED);
                fresh.setCheckCase(MbContributionItem.CheckCase.EXISTING_RELEASE);
                fresh.setCheckCode("EXISTING_RELEASE_CREDITS");
                fresh.setCheckMessage("MusicBrainz 已有该 Release，可核对并补录缺失的幕后人员关系");
                return fresh;
            },
            item -> {
                Map<String, MbContributionItem.ContributionTrack> existingTrackByKey = new LinkedHashMap<>();
                if (item.getDraft() != null && item.getDraft().getTracks() != null) {
                    for (MbContributionItem.ContributionTrack old : item.getDraft().getTracks()) {
                        if (old != null) {
                            existingTrackByKey.put(trackKey(old.getDiscNo(), old.getTrackNo(), old.getExistingRecordingId()), old);
                        }
                    }
                }

                item.setKind(MbContributionItem.Kind.CREDITS_ENRICHMENT);
                if (!item.isTerminal()) {
                    item.setStatus(MbContributionItem.Status.LINKED);
                }
                item.setLinkedReleaseId(releaseId);
                item.setLinkedReleaseGroupId(detail.releaseGroupId());
                item.setLinkedReleaseTitle(detail.title());
                item.setMatchedReleaseId(releaseId);
                item.setMatchedReleaseGroupId(detail.releaseGroupId());
                item.setMatchedReleaseTitle(detail.title());
                item.setMatchedReleaseArtist(detail.albumArtistDisplay());
                item.setMatchedReleaseDate(detail.date());
                item.setMatchedReleaseCountry(detail.country());
                item.setMatchedTrackCount(officialTracks.size());
                if (item.getLinkedAt() <= 0L) {
                    item.setLinkedAt(now);
                }
                item.setRemoteCreditsCheckedAt(now);
                if (archivedOutputDir != null && (item.getArchivedOutputDir() == null || item.getArchivedOutputDir().isBlank())) {
                    item.setArchivedOutputDir(archivedOutputDir);
                }

                MbContributionItem.ReleaseDraft draft = item.getDraft() == null
                    ? new MbContributionItem.ReleaseDraft() : item.getDraft();
                draft.setTitle(detail.title());
                draft.setAlbumArtist(detail.albumArtistDisplay());
                draft.setAlbumArtists(new ArrayList<>(detail.albumArtists()));
                draft.setReleaseDate(detail.date());
                draft.setCountry(detail.country());
                draft.setReleaseType(detail.primaryType());
                draft.setLabel(detail.recordLabel());
                draft.setCatalogNumber(detail.catalogNumber());
                draft.setBarcode(detail.barcode());
                draft.setScript(detail.script());
                draft.setOfficialCandidate(true);

                // 合并人物级 MBID 解析与生效映射：严格尊重已有 MANUAL 绑定与 MANUAL 取消绑定（绝不复活已取消绑定）
                Map<String, MbContributionItem.EntityMbidRef> mergedMbids = new LinkedHashMap<>();
                if (draft.getEntityMbids() != null) {
                    mergedMbids.putAll(draft.getEntityMbids());
                }
                Map<String, ReviewItem.EntityMbidResolution> mergedResolutions = new LinkedHashMap<>();
                if (draft.getEntityMbidResolutions() != null) {
                    mergedResolutions.putAll(draft.getEntityMbidResolutions());
                }

                // 先登记 MB Release 里已有创作者的权威 Artist MBID（跳过人工显式取消绑定的键）
                for (MusicBrainzClient.ReleaseTrackDetail ot : officialTracks) {
                    registerAlignedMbCreators(mergedMbids, mergedResolutions, ot.composers(), ot.composerIds());
                    registerAlignedMbCreators(mergedMbids, mergedResolutions, ot.lyricists(), ot.lyricistIds());
                    registerAlignedMbCreators(mergedMbids, mergedResolutions, ot.arrangers(), ot.arrangerIds());
                }

                if (newResolutions != null) {
                    for (Map.Entry<String, ReviewItem.EntityMbidResolution> e : newResolutions.entrySet()) {
                        String key = e.getKey();
                        ReviewItem.EntityMbidResolution res = e.getValue();
                        if (key == null || res == null) continue;
                        ReviewItem.EntityMbidResolution prev = mergedResolutions.get(key);
                        if (prev != null && prev.getSource() == ReviewItem.EntityMbidSource.MANUAL) {
                            continue;
                        }
                        mergedResolutions.put(key, res);
                        if (res.getStatus() == ReviewItem.EntityMbidStatus.RESOLVED
                                && MusicBrainzArtistCache.normalizeValidMbid(res.getSelectedMbid()) != null) {
                            MbContributionItem.EntityMbidRef ref = new MbContributionItem.EntityMbidRef();
                            ref.setMbid(MusicBrainzArtistCache.normalizeValidMbid(res.getSelectedMbid()));
                            ref.setDisplayName(res.getDisplayName());
                            ref.setCanonicalName(res.getSelectedName());
                            ref.setSortName(res.getSelectedSortName());
                            ref.setDisambiguation(res.getSelectedDisambiguation());
                            ref.setSource(res.getSource() == null ? null : res.getSource().name());
                            mergedMbids.put(key, ref);
                        } else {
                            // 若自动解析从 RESOLVED 退化为 AMBIGUOUS / NOT_FOUND，清理旧的自动绑定（保留 MUSICBRAINZ 权威绑定）
                            MbContributionItem.EntityMbidRef oldRef = mergedMbids.get(key);
                            if (oldRef != null && !"MANUAL".equalsIgnoreCase(oldRef.getSource())
                                    && !"MUSICBRAINZ".equalsIgnoreCase(oldRef.getSource())) {
                                mergedMbids.remove(key);
                            }
                        }
                    }
                }
                draft.setEntityMbids(mergedMbids);
                draft.setEntityMbidResolutions(mergedResolutions);

                Set<String> archivedPaths = new LinkedHashSet<>(item.getArchivedFilePaths());
                Set<String> recordPaths = new LinkedHashSet<>(item.getSourceRecordPaths());
                List<MbContributionItem.ContributionTrack> mergedTracks = new ArrayList<>(officialTracks.size());
                List<MbContributionItem.LinkedTrackMapping> mappings = new ArrayList<>();
                int remainingMissing = 0;

                for (MusicBrainzClient.ReleaseTrackDetail ot : officialTracks) {
                    String key = trackKey(ot.discNo(), ot.trackNo(), ot.recordingId());
                    MbContributionItem.ContributionTrack prev = existingTrackByKey.get(key);
                    MbContributionItem.ContributionTrack ct = prev != null ? prev : new MbContributionItem.ContributionTrack();

                    ct.setDiscNo(ot.discNo());
                    ct.setTrackNo(ot.trackNo());
                    ct.setTitle(ot.title());
                    ct.setArtist(ot.artistDisplay());
                    ct.setArtists(new ArrayList<>(ot.artists()));
                    ct.setDurationMs(ot.lengthMs());
                    ct.setDurationSource(ot.lengthMs() > 0 ? "ONLINE" : "UNKNOWN");
                    ct.setExistingRecordingId(ot.recordingId());

                    String miss = evaluateRemoteMissingStrict(ot);
                    if (miss != null) {
                        ct.setMbExistingComposers(ot.composers());
                        ct.setMbExistingLyricists(ot.lyricists());
                        ct.setMbExistingArrangers(ot.arrangers());
                        ct.setMbHasWorkLink(ot.hasWorkLink());
                        ct.setMbMissingRoles(miss);
                    }
                    if (MbMissingCreditsEvaluator.isMissing(ct.getMbMissingRoles())) {
                        remainingMissing++;
                    }

                    TargetTrackSpec spec = matchedSpecByKey.get(key);
                    if (spec != null) {
                        if (spec.archivedFilePath() != null && !spec.archivedFilePath().isBlank()) {
                            ct.setLocalFilePath(spec.archivedFilePath());
                            archivedPaths.add(spec.archivedFilePath());
                        }
                        if (spec.sourceRecordPath() != null && !spec.sourceRecordPath().isBlank()) {
                            ct.setSourceRecordPath(spec.sourceRecordPath());
                            recordPaths.add(spec.sourceRecordPath());
                        }
                    }
                    if (ct.getLocalFilePath() != null && !ct.getLocalFilePath().isBlank()) {
                        MbContributionItem.LinkedTrackMapping lm = new MbContributionItem.LinkedTrackMapping();
                        lm.setLocalFilePath(ct.getLocalFilePath());
                        lm.setTrackId(ot.trackId());
                        lm.setRecordingId(ot.recordingId());
                        lm.setDiscNo(ot.discNo());
                        lm.setTrackNo(ot.trackNo());
                        lm.setTitle(ot.title());
                        lm.setDurationMs(ot.lengthMs());
                        mappings.add(lm);
                    }

                    if (newlyEnrichedKeys.contains(key)) {
                        ct.setEnriched(true);
                        MusicMetadata hint = localHintsByKey.get(key);
                        if (hint != null) {
                            ct.setLocalHintComposers(extractNames(hint.getComposers(), hint.getComposer()));
                            ct.setLocalHintLyricists(extractNames(hint.getLyricists(), hint.getLyricist()));
                            ct.setLocalHintArrangers(extractNames(hint.getArrangers(), hint.getArranger()));
                        }
                        ReviewItem.OnlineTrack online = enrichedByKey.get(key);
                        ReviewItem.TrackCreditDetail detailObj = online == null ? null : online.getCreditDetail();
                        ct.setOnlineCreditDetail(detailObj);

                        applyDefaultRoleValue(ct, "composers", ot.composers(), detailObj == null ? null : detailObj.getComposers(), applyProbable);
                        applyDefaultRoleValue(ct, "lyricists", ot.lyricists(), detailObj == null ? null : detailObj.getLyricists(), applyProbable);
                        applyDefaultRoleValue(ct, "arrangers", ot.arrangers(), detailObj == null ? null : detailObj.getArrangers(), applyProbable);
                    } else if (prev == null) {
                        if (!ot.composers().isEmpty()) {
                            ct.setComposers(ot.composers());
                            ct.setComposerSource("MUSICBRAINZ");
                        }
                        if (!ot.lyricists().isEmpty()) {
                            ct.setLyricists(ot.lyricists());
                            ct.setLyricistSource("MUSICBRAINZ");
                        }
                        if (!ot.arrangers().isEmpty()) {
                            ct.setArrangers(ot.arrangers());
                            ct.setArrangerSource("MUSICBRAINZ");
                        }
                    }

                    mergedTracks.add(ct);
                }

                draft.setTracks(mergedTracks);
                item.setDraft(draft);
                item.setArchivedFilePaths(new ArrayList<>(archivedPaths));
                item.setSourceRecordPaths(new ArrayList<>(recordPaths));
                item.setBackfilledTracks(mappings);
                item.setRemainingMissingTrackCount(remainingMissing);
            });
    }

    private static void applyDefaultRoleValue(MbContributionItem.ContributionTrack ct,
                                              String role,
                                              List<String> mbExisting,
                                              ReviewItem.CreditFieldResult onlineField,
                                              boolean applyProbable) {
        String existingSource = switch (role) {
            case "composers" -> ct.getComposerSource();
            case "lyricists" -> ct.getLyricistSource();
            case "arrangers" -> ct.getArrangerSource();
            default -> null;
        };
        // 严格保留用户此前手工编辑或显式采纳本地线索的决策，绝不因重新联网检索而被覆盖或清零
        if ("MANUAL".equalsIgnoreCase(existingSource) || "LOCAL".equalsIgnoreCase(existingSource)) {
            return;
        }
        if (mbExisting != null && !mbExisting.isEmpty()) {
            setRole(ct, role, mbExisting, "MUSICBRAINZ", List.of(), List.of());
            return;
        }
        if (onlineField != null && onlineField.getStatus() != null) {
            ReviewItem.CreditStatus st = onlineField.getStatus();
            List<String> names = onlineField.getNames() == null ? List.of() : onlineField.getNames();
            List<String> urls = extractEvidenceUrls(onlineField);
            List<String> quotes = extractEvidenceQuotes(onlineField);
            if (st == ReviewItem.CreditStatus.VERIFIED && !names.isEmpty()) {
                setRole(ct, role, names, "ONLINE_VERIFIED", urls, quotes);
                return;
            }
            if (st == ReviewItem.CreditStatus.PROBABLE && applyProbable && !names.isEmpty()) {
                setRole(ct, role, names, "ONLINE_PROBABLE", urls, quotes);
                return;
            }
            if (st == ReviewItem.CreditStatus.CONFLICT) {
                setRole(ct, role, List.of(), "CONFLICT", List.of(), List.of());
                return;
            }
            if (st == ReviewItem.CreditStatus.NOT_FOUND) {
                setRole(ct, role, List.of(), "NOT_FOUND", List.of(), List.of());
                return;
            }
        }
        setRole(ct, role, List.of(), "NONE", List.of(), List.of());
    }

    private static void setRole(MbContributionItem.ContributionTrack ct, String role,
                                List<String> names, String source,
                                List<String> urls, List<String> quotes) {
        switch (role) {
            case "composers" -> {
                ct.setComposers(names);
                ct.setComposerSource(source);
                ct.setComposerEvidenceUrls(urls);
                ct.setComposerEvidenceQuotes(quotes);
                ct.setClearComposer(false);
            }
            case "lyricists" -> {
                ct.setLyricists(names);
                ct.setLyricistSource(source);
                ct.setLyricistEvidenceUrls(urls);
                ct.setLyricistEvidenceQuotes(quotes);
                ct.setClearLyricist(false);
            }
            case "arrangers" -> {
                ct.setArrangers(names);
                ct.setArrangerSource(source);
                ct.setArrangerEvidenceUrls(urls);
                ct.setArrangerEvidenceQuotes(quotes);
                ct.setClearArranger(false);
            }
            default -> { }
        }
    }

    private static List<String> extractEvidenceUrls(ReviewItem.CreditFieldResult field) {
        if (field == null || field.getEvidence() == null) return List.of();
        Set<String> urls = new LinkedHashSet<>();
        for (ReviewItem.CreditEvidenceItem ev : field.getEvidence()) {
            if (ev != null && ev.getUrl() != null && !ev.getUrl().isBlank()) {
                urls.add(ev.getUrl().trim());
            }
        }
        return List.copyOf(urls);
    }

    private static List<String> extractEvidenceQuotes(ReviewItem.CreditFieldResult field) {
        if (field == null || field.getEvidence() == null) return List.of();
        Set<String> quotes = new LinkedHashSet<>();
        for (ReviewItem.CreditEvidenceItem ev : field.getEvidence()) {
            if (ev != null && ev.getQuote() != null && !ev.getQuote().isBlank()) {
                quotes.add(ev.getQuote().trim());
            }
        }
        return List.copyOf(quotes);
    }

    private static void registerAlignedMbCreators(Map<String, MbContributionItem.EntityMbidRef> target,
                                                  Map<String, ReviewItem.EntityMbidResolution> resolutions,
                                                  List<String> names, List<String> ids) {
        if (names == null || ids == null || names.size() != ids.size()) return;
        for (int i = 0; i < names.size(); i++) {
            String name = names.get(i);
            String mbid = MusicBrainzArtistCache.normalizeValidMbid(ids.get(i));
            if (name == null || name.isBlank() || mbid == null) continue;
            String key = MusicBrainzArtistCache.normalizePersonKey(name);
            if (key.isEmpty()) continue;
            // 若用户已显式手动覆盖或取消绑定，绝不复活
            ReviewItem.EntityMbidResolution prev = resolutions == null ? null : resolutions.get(key);
            if (prev != null && prev.getSource() == ReviewItem.EntityMbidSource.MANUAL) {
                continue;
            }
            if (!target.containsKey(key)) {
                MbContributionItem.EntityMbidRef ref = new MbContributionItem.EntityMbidRef();
                ref.setMbid(mbid);
                ref.setDisplayName(name.trim());
                ref.setCanonicalName(name.trim());
                ref.setSource("MUSICBRAINZ");
                target.put(key, ref);
            }
        }
    }

    static Map<String, Set<String>> collectAllCreatorsForMbidResolution(
            List<ReviewItem.OnlineTrack> tracks,
            Map<String, MusicMetadata> localHintsByKey) {
        Map<String, Set<String>> rolesByName = new LinkedHashMap<>();
        if (tracks != null) {
            for (ReviewItem.OnlineTrack t : tracks) {
                if (t == null) continue;
                ReviewItem.TrackCreditDetail d = t.getCreditDetail();
                if (d != null) {
                    addFieldCreators(rolesByName, d.getComposers(), "composer");
                    addFieldCreators(rolesByName, d.getLyricists(), "lyricist");
                    addFieldCreators(rolesByName, d.getArrangers(), "arranger");
                } else {
                    addNames(rolesByName, t.getComposers(), "composer");
                    addNames(rolesByName, t.getLyricists(), "lyricist");
                    addNames(rolesByName, t.getArrangers(), "arranger");
                }
                MusicMetadata hint = (localHintsByKey != null && t.getMatchedFilePath() != null)
                    ? localHintsByKey.get(t.getMatchedFilePath()) : null;
                if (hint != null) {
                    addNames(rolesByName, extractNames(hint.getComposers(), hint.getComposer()), "composer");
                    addNames(rolesByName, extractNames(hint.getLyricists(), hint.getLyricist()), "lyricist");
                    addNames(rolesByName, extractNames(hint.getArrangers(), hint.getArranger()), "arranger");
                }
            }
        }
        return rolesByName;
    }

    private static void addFieldCreators(Map<String, Set<String>> target, ReviewItem.CreditFieldResult field, String role) {
        if (field == null) return;
        addNames(target, field.getNames(), role);
        if (field.getCandidates() != null) {
            for (ReviewItem.CreditConflictCandidate cand : field.getCandidates()) {
                if (cand != null) {
                    addNames(target, cand.getNames(), role);
                }
            }
        }
    }

    private static void addNames(Map<String, Set<String>> target, List<String> names, String role) {
        if (names == null) return;
        for (String raw : names) {
            if (raw == null || raw.isBlank()) continue;
            String trimmed = raw.trim();
            target.computeIfAbsent(trimmed, k -> new LinkedHashSet<>()).add(role);
        }
    }

    private String resolveEffectiveReleaseId(EnrichmentRequest request) {
        String valid = MusicBrainzArtistCache.normalizeValidMbid(request.releaseId());
        if (valid != null) {
            return valid;
        }
        if (request.tracks() != null && tagWriter != null && config != null) {
            for (TargetTrackSpec spec : request.tracks()) {
                if (spec == null) continue;
                String fromTag = readReleaseIdFromAudioCandidate(spec.archivedFilePath());
                if (fromTag == null) {
                    fromTag = readReleaseIdFromAudioCandidate(spec.sourceRecordPath());
                }
                if (fromTag != null) {
                    return fromTag;
                }
            }
        }
        return null;
    }

    private MusicMetadata readLocalHintCredits(TargetTrackSpec spec) {
        if (spec == null || tagWriter == null || spec.archivedFilePath() == null || spec.archivedFilePath().isBlank()) {
            return null;
        }
        Optional<Path> live = resolveArchivedAudioPath(spec.archivedFilePath());
        if (live.isEmpty()) {
            return null;
        }
        try {
            MusicMetadata tags = tagWriter.readTags(live.get().toFile());
            if (tags == null) return null;
            List<String> c = extractNames(tags.getComposers(), tags.getComposer());
            List<String> l = extractNames(tags.getLyricists(), tags.getLyricist());
            List<String> a = extractNames(tags.getArrangers(), tags.getArranger());
            if (c.isEmpty() && l.isEmpty() && a.isEmpty()) {
                return null;
            }
            MusicMetadata hint = new MusicMetadata();
            if (!c.isEmpty()) {
                hint.setComposer(String.join(", ", c));
                hint.setComposers(c);
            }
            if (!l.isEmpty()) {
                hint.setLyricist(String.join(", ", l));
                hint.setLyricists(l);
            }
            if (!a.isEmpty()) {
                hint.setArranger(String.join(", ", a));
                hint.setArrangers(a);
            }
            return hint;
        } catch (Exception e) {
            log.debug("读取本地幕后人员线索失败 ({}): {}", live.get().getFileName(), e.getMessage());
            return null;
        }
    }

    /** 严格 fail-closed：仅允许读取位于配置输出目录真实根内的常规音频文件，绝不放行未配置根目录或符号链接逃逸路径。 */
    private Optional<Path> resolveArchivedAudioPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank() || config == null) {
            return Optional.empty();
        }
        return MusicBrainzReleaseBackfillService.resolveRealFileUnderOutputRoot(config, rawPath);
    }

    static String trackKey(int discNo, int trackNo, String recordingId) {
        String rec = MusicBrainzArtistCache.normalizeValidMbid(recordingId);
        return (discNo > 0 ? discNo : 1) + ":" + trackNo + ":" + (rec == null ? "" : rec);
    }

    private static List<String> extractNames(List<String> list, String single) {
        List<String> cleaned = MetadataUtils.cleanDistinctCreditNames(list);
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        if (single == null || single.isBlank()) {
            return List.of();
        }
        List<String> split = new ArrayList<>();
        for (String part : single.split("[,;、；]")) {
            if (part != null && !part.isBlank()) {
                split.add(part.trim());
            }
        }
        return MetadataUtils.cleanDistinctCreditNames(split);
    }

    private static String normalizeTitleKey(String title) {
        if (title == null || title.isBlank()) return "";
        return java.text.Normalizer.normalize(title, java.text.Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replaceAll("[\\s\\u3000\\p{Punct}]+", "");
    }

    private static void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("cancelled");
        }
    }

    private static void emitProgress(OnlineIdentificationService.SearchProgressListener progress,
                                     int stepIndex, String stageCode, int round,
                                     int current, int total, int citations, int percent,
                                     String detail, int fileCount) {
        if (progress != null) {
            try {
                progress.onProgress(new OnlineIdentificationService.SearchProgress(
                    stepIndex, stageCode, round, current, total, citations, percent, detail, null, fileCount, false));
            } catch (Exception ignored) {
            }
        }
    }
}
