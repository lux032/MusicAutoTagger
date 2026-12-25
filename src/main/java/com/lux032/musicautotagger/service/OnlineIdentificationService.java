package com.lux032.musicautotagger.service;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.service.llm.CreditEvidenceVerifier;
import com.lux032.musicautotagger.service.llm.LlmAlbumJudge;
import com.lux032.musicautotagger.service.llm.LlmArtistDisambiguator;
import com.lux032.musicautotagger.service.llm.LlmArtistSplitter;
import com.lux032.musicautotagger.service.llm.LlmClient;
import com.lux032.musicautotagger.service.llm.NativeWebSearchClient;
import com.lux032.musicautotagger.service.llm.TavilyWebSearchClient;
import com.lux032.musicautotagger.service.llm.TrackCreditEnrichmentService;
import com.lux032.musicautotagger.service.llm.WebPageFetcher;
import com.lux032.musicautotagger.service.llm.WebSearchClient;
import com.lux032.musicautotagger.util.ArtistCreditSupport;
import com.lux032.musicautotagger.util.MetadataUtils;
import com.lux032.musicautotagger.util.TagQualityEvaluator;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** 实时联网识别：搜索只生成候选，绝不自动归档。 */
@Slf4j
public class OnlineIdentificationService implements AutoCloseable {
    private static final String SYSTEM = "You are a music release research assistant with web search. "
        + "Use current web sources. Return ONLY one JSON object. Never invent MusicBrainz IDs or unsupported fields. "
        + "A formal candidate needs one HIGH reliability source (e.g. MusicBrainz, Discogs, VGMdb, VocaDB, Apple Music, Spotify, Bandcamp, OTOTOY, Mora, Recochoku, LinkCore, Qobuz, Tidal, Deezer, or official record label sites such as Sony Music/Avex/Lantis/Universal Music/Hololive), "
        + "or two independent MEDIUM sources (e.g. Wikipedia, Amazon, Tower/HMV/CDJapan, Oricon, Natalie, PR TIMES, Real Sound, Skream!, USEN encore, LisAni!, Billboard Japan, Uta-Net, UtaTen, Genius). "
        + "LOW sources are clues only. Always copy verbatim URLs of actually searched/opened HIGH or MEDIUM pages into candidate.source_urls. "
        + "Include at most five candidates and provide track-level credit evidence when available.";

    private static final String NATIVE_CREDITS_SYSTEM =
        "You are a forensic music credits researcher with web search. "
        + "Your ONLY task is to find verified track-level lyricists, composers, and arrangers for the given confirmed release and tracks. "
        + "Return ONLY one JSON object matching the requested schema. Never invent MusicBrainz IDs, URLs, quotes, or credits from memory.\n"
        + "STRICT RULES:\n"
        + "1. NEVER infer or assume the performing vocalist/artist/album_artist wrote the track unless explicitly credited in a retrieved source.\n"
        + "2. NEVER apply album-level staff/producers to individual tracks unless explicitly credited per track (otherwise mark album_level_only or leave empty).\n"
        + "3. For Instrumental / Off Vocal / Karaoke tracks, lyricists MUST be [] with status='not_found'.\n"
        + "4. LIVE / ACOUSTIC / UNPLUGGED / COVER / BONUS-DISC tracks (including bonus discs titled Live / Acoustic / Unplugged): "
        + "composers and lyricists belong to the underlying song Work — you MUST search each song individually using the track's own artist + title and populate composers.names and lyricists.names from authoritative original-song sources with version_match='original_only' and status='probable' "
        + "(NEVER leave names=[] while attaching valid original-song evidence!). "
        + "For arrangers ONLY on Live/Acoustic/Remix/Alternate versions, NEVER inherit the original studio arranger; populate arrangers ONLY if that exact version explicitly credits an arranger (version_match='exact_version').\n"
        + "5. NEVER put Remixer, Producer, Mixing, or Mastering engineer into arrangers; mention them in notes instead.\n"
        + "6. LANGUAGE & QUOTE ALIGNMENT: Prefer primary sources in the preferred naming region's language (e.g., official JP artist/label sites, YouTube JP descriptions, Uta-Net, UtaTen, Wikipedia JP, Natalie, OTOTOY) so names and verbatim quotes use the same script. "
        + "Every name in names[] MUST literally appear in evidence[].quote; if only an English/romanized source is available, keep that exact attested spelling in names[] so deterministic verification succeeds.\n"
        + "7. Copy every evidence[].url verbatim from pages actually searched/opened in this call, with a concise verbatim excerpt (<=200 chars) containing the credited name(s).";

    private static final int MAX_NATIVE_DIRECT_VERIFY_PAGES = 6;
    private static final int NATIVE_CREDITS_BATCH_SIZE = 4;

    private final MusicConfig config;
    // 两个实现都在启动时建好（构造开销只是持有 config 与一个 HttpClient），
    // 运行时按配置切换，避免「改了 provider 却要重启才生效」这种半生效状态
    private final WebSearchClient nativeSearchClient;
    private final TavilyWebSearchClient tavilySearchClient;
    private final WebSearchClient searchClientOverride;
    private final WebPageFetcher webPageFetcher;
    private final TrackCreditEnrichmentService creditEnrichmentService;
    private final OnlineEntityMbidResolver entityMbidResolver;
    private final ReviewQueueService reviewQueue;
    private final TagWriterService tagWriter;
    private final AudioFingerprintService fingerprintService;
    private final OnlineTrackMatcher trackMatcher;
    private final LlmArtistSplitter artistSplitter;
    private final Gson gson = new Gson();

    public OnlineIdentificationService(MusicConfig config, ReviewQueueService reviewQueue,
                                       TagWriterService tagWriter, AudioFingerprintService fingerprintService) {
        this(config, reviewQueue, tagWriter, fingerprintService, new LlmArtistSplitter(config), null, null, null, null, null, null);
    }

    OnlineIdentificationService(MusicConfig config, ReviewQueueService reviewQueue,
                                TagWriterService tagWriter, AudioFingerprintService fingerprintService,
                                LlmArtistSplitter artistSplitter) {
        this(config, reviewQueue, tagWriter, fingerprintService, artistSplitter, null, null, null, null, null, null);
    }

    OnlineIdentificationService(MusicConfig config, ReviewQueueService reviewQueue,
                                TagWriterService tagWriter, AudioFingerprintService fingerprintService,
                                LlmArtistSplitter artistSplitter,
                                MusicBrainzClient musicBrainzClient,
                                MusicBrainzArtistCache artistCache) {
        this(config, reviewQueue, tagWriter, fingerprintService, artistSplitter, null, null, null,
            musicBrainzClient, artistCache, null);
    }

    OnlineIdentificationService(MusicConfig config, ReviewQueueService reviewQueue,
                                TagWriterService tagWriter, AudioFingerprintService fingerprintService,
                                LlmArtistSplitter artistSplitter, WebSearchClient searchClientOverride) {
        this(config, reviewQueue, tagWriter, fingerprintService, artistSplitter, searchClientOverride, null, null, null, null, null);
    }

    OnlineIdentificationService(MusicConfig config, ReviewQueueService reviewQueue,
                                TagWriterService tagWriter, AudioFingerprintService fingerprintService,
                                LlmArtistSplitter artistSplitter, WebSearchClient searchClientOverride,
                                WebPageFetcher webPageFetcherOverride,
                                TrackCreditEnrichmentService creditEnrichmentOverride) {
        this(config, reviewQueue, tagWriter, fingerprintService, artistSplitter, searchClientOverride,
            webPageFetcherOverride, creditEnrichmentOverride, null, null, null);
    }

    OnlineIdentificationService(MusicConfig config, ReviewQueueService reviewQueue,
                                TagWriterService tagWriter, AudioFingerprintService fingerprintService,
                                LlmArtistSplitter artistSplitter, WebSearchClient searchClientOverride,
                                WebPageFetcher webPageFetcherOverride,
                                TrackCreditEnrichmentService creditEnrichmentOverride,
                                MusicBrainzClient musicBrainzClient,
                                MusicBrainzArtistCache artistCache,
                                OnlineEntityMbidResolver entityMbidResolverOverride) {
        this.config = config;
        LlmClient sharedLlm = new LlmClient(config);
        this.nativeSearchClient = new NativeWebSearchClient(config);
        this.tavilySearchClient = new TavilyWebSearchClient(config, sharedLlm);
        this.searchClientOverride = searchClientOverride;
        this.webPageFetcher = webPageFetcherOverride != null
            ? webPageFetcherOverride
            : new WebPageFetcher(config, this.tavilySearchClient);
        this.creditEnrichmentService = creditEnrichmentOverride != null
            ? creditEnrichmentOverride
            : new TrackCreditEnrichmentService(config, this.tavilySearchClient, sharedLlm, this.webPageFetcher);
        MusicBrainzArtistCache effectiveCache = artistCache != null
            ? artistCache
            : (musicBrainzClient != null ? musicBrainzClient.getArtistCache() : null);
        this.entityMbidResolver = entityMbidResolverOverride != null
            ? entityMbidResolverOverride
            : (musicBrainzClient != null || effectiveCache != null
                ? new OnlineEntityMbidResolver(config, musicBrainzClient, effectiveCache, new LlmArtistDisambiguator(sharedLlm))
                : null);
        this.reviewQueue = reviewQueue;
        this.tagWriter = tagWriter;
        this.fingerprintService = fingerprintService;
        this.trackMatcher = new OnlineTrackMatcher(tagWriter);
        this.artistSplitter = artistSplitter;
    }

    @Override
    public void close() {
        if (webPageFetcher != null) {
            webPageFetcher.close();
        }
    }

    /**
     * 按 llm.webSearch.provider 选择联网搜索实现。每次调用都重新读配置，
     * 因此在 Web 面板上切换搜索来源无需重启。
     *
     * 模型原生 web search 在第三方端点上普遍不可用（不实现 /responses、不支持 tools、
     * 或声称支持但从不真正检索），因此提供 tavily 这条「外部检索器 + 普通 chat 归纳」的路径。
     */
    private WebSearchClient searchClient() {
        if (searchClientOverride != null) return searchClientOverride;
        return "tavily".equalsIgnoreCase(config.getWebSearchProvider())
            ? tavilySearchClient : nativeSearchClient;
    }

    public boolean isAvailable() { return searchClient().hasEnabledEndpoint(); }

    public String activeProviderName() { return searchClient().name(); }

    public record KnownReleaseCreditsResult(
        Map<String, WebPageFetcher.FetchedPage> fetchedPages,
        Map<String, WebSearchClient.Citation> citationPool,
        boolean interrupted,
        String providerName
    ) { }

    /**
     * 针对已确定 MusicBrainz Release 的曲目执行幕后人员联网补全（兼容 Tavily 与 Native 两种模式）。
     * {@code mbExistingByPath} 仅包含 MB 远端已有角色（用于跳过检索）；
     * {@code localHintsByPath} 包含本地音频既有词曲编作为未核验线索提供给 LLM 查证公网出处。
     */
    public KnownReleaseCreditsResult enrichCreditsForKnownRelease(
            ReviewItem.OnlineCandidate candidate,
            Map<String, MusicMetadata> mbExistingByPath,
            Map<String, MusicMetadata> localHintsByPath,
            WebSearchClient.ProgressListener progress) throws Exception {
        if (candidate == null || candidate.getTracks() == null || candidate.getTracks().isEmpty()) {
            return new KnownReleaseCreditsResult(Map.of(), Map.of(), false, activeProviderName());
        }
        WebSearchClient client = searchClient();
        if (!client.hasEnabledEndpoint()) {
            throw new java.io.IOException("llm.web.search.unavailable");
        }
        boolean isTavily = "tavily".equalsIgnoreCase(client.name());
        Map<String, WebSearchClient.Citation> citationPool = new LinkedHashMap<>();
        Map<String, WebPageFetcher.FetchedPage> fetchedPages = new LinkedHashMap<>();
        boolean interrupted = false;

        if (isTavily) {
            TrackCreditEnrichmentService.EnrichmentSummary summary = creditEnrichmentService.enrich(
                candidate,
                mbExistingByPath == null ? Map.of() : mbExistingByPath,
                localHintsByPath == null ? Map.of() : localHintsByPath,
                progress);
            if (summary.fetchedPages() != null) {
                fetchedPages.putAll(summary.fetchedPages());
            }
            if (summary.collectedCitations() != null) {
                addCitationsToPool(citationPool, summary.collectedCitations());
            }
            interrupted = summary.interrupted();
        } else {
            interrupted = runNativeCreditsEnrichmentLoop(
                client, candidate, mbExistingByPath, localHintsByPath,
                citationPool, fetchedPages, progress, null);
        }
        // 确定性缺失角色掩码：剥离 MB 远端已有角色及伴奏曲目的作词角色，防止任何路径将跳过角色混入工作台或 MBID 解析
        applyAllowedRoleMask(candidate, mbExistingByPath);
        return new KnownReleaseCreditsResult(fetchedPages, citationPool, interrupted, client.name());
    }

    /**
     * Native 模式幕后人员补全编排：
     * <ul>
     *   <li>首轮：使用专用 {@link #NATIVE_CREDITS_SYSTEM} 与动态输出 token 上限执行整专定向检索；</li>
     *   <li>补漏轮：若仍有曲目缺失适用角色（排除 MB 已有、伴奏作词、特殊版本编曲），
     *       在 {@code maxFollowUpRounds} 与 {@code maxSearchCalls} 双上限内按每批最多 4 首切分，
     *       针对缺失曲目按「单曲艺人 + 曲名」执行聚焦补搜，按只增不降策略合并结果；</li>
     *   <li>满足即早停、零进展轮早停，且每批前严格响应 {@link Thread#isInterrupted()} 并保留已完成轮次的成果。</li>
     * </ul>
     */
    private boolean runNativeCreditsEnrichmentLoop(
            WebSearchClient client,
            ReviewItem.OnlineCandidate candidate,
            Map<String, MusicMetadata> mbExistingByPath,
            Map<String, MusicMetadata> localHintsByPath,
            Map<String, WebSearchClient.Citation> citationPool,
            Map<String, WebPageFetcher.FetchedPage> fetchedPages,
            WebSearchClient.ProgressListener progress,
            java.util.function.Consumer<WebSearchClient.SearchResponse> responseObserver) throws Exception {
        boolean applyProbable = config == null || config.isOnlineCreditsApplyProbable();
        List<ReviewItem.OnlineTrack> initialTargets = selectNativeCreditTargetTracks(candidate);
        if (initialTargets.isEmpty()) {
            return false;
        }
        Map<String, MusicMetadata> safeMbBase = mbExistingByPath == null ? Map.of() : mbExistingByPath;
        Map<String, MusicMetadata> safeHints = localHintsByPath == null ? Map.of() : localHintsByPath;
        Set<String> attemptedDirectFetchCanon = new HashSet<>();
        if (fetchedPages != null) {
            attemptedDirectFetchCanon.addAll(fetchedPages.keySet());
        }

        int maxFollowUpRounds = config == null ? 2 : Math.max(0, config.getOnlineCreditsMaxFollowUpRounds());
        int maxSearchCalls = config == null ? 6 : Math.max(2, config.getOnlineCreditsMaxSearchCalls());
        int searchCalls = 0;

        // Round 0: 整专首轮（与后续补漏轮共享同一取消契约，仅在完整核验通过后才原子提交并触发 observer）
        try {
            checkInterrupted();
            if (progress != null) {
                progress.onProgress("CREDITS_ALBUM_SEARCH", 1, 1, citationPool.size(), candidate.getTitle());
            }
            String round0Prompt = buildNativeCreditsFollowUpPrompt(
                candidate, initialTargets, safeMbBase, safeHints, false);
            searchCalls++;
            WebSearchClient.SearchResponse round0Resp = client.search(
                NATIVE_CREDITS_SYSTEM, round0Prompt,
                bridgeNativeCreditsProgress(progress),
                computeNativeCreditsMaxTokens(initialTargets.size()));
            checkInterrupted();
            addCitationsToPool(citationPool, round0Resp.getCitations());
            if (progress != null) {
                progress.onProgress("CREDITS_VERIFYING", 1, 1 + maxFollowUpRounds, citationPool.size(), candidate.getTitle());
            }
            applyNativeCreditsFollowUp(
                candidate, initialTargets, round0Resp, citationPool, fetchedPages, attemptedDirectFetchCanon);
            checkInterrupted();
            if (responseObserver != null) {
                responseObserver.accept(round0Resp);
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return true;
        } catch (LlmClient.LlmException e) {
            if (Thread.currentThread().isInterrupted() || "interrupted".equals(e.getMessage())) {
                Thread.currentThread().interrupt();
                return true;
            }
            throw e;
        }

        // Round 1..maxFollowUpRounds: 剩余缺失曲目按批聚焦补漏
        for (int round = 1; round <= maxFollowUpRounds && searchCalls < maxSearchCalls; round++) {
            List<ReviewItem.OnlineTrack> remaining = collectRemainingNativeCreditTracks(
                initialTargets, safeMbBase, applyProbable);
            if (remaining.isEmpty()) {
                log.debug("Native 幕后人员补全已满足全部适用角色，第 {} 轮前提前早停: {}", round, candidate.getTitle());
                break;
            }
            if (Thread.currentThread().isInterrupted()) {
                return true;
            }
            NativeProgressSnapshot beforeSnap = snapshotApplicableProgress(initialTargets, safeMbBase, applyProbable);
            int totalBatches = (remaining.size() + NATIVE_CREDITS_BATCH_SIZE - 1) / NATIVE_CREDITS_BATCH_SIZE;
            boolean roundInterrupted = false;
            boolean hadBatchFailure = false;
            for (int b = 0; b < totalBatches && searchCalls < maxSearchCalls; b++) {
                if (Thread.currentThread().isInterrupted()) {
                    roundInterrupted = true;
                    break;
                }
                int from = b * NATIVE_CREDITS_BATCH_SIZE;
                int to = Math.min(remaining.size(), from + NATIVE_CREDITS_BATCH_SIZE);
                List<ReviewItem.OnlineTrack> batch = remaining.subList(from, to);
                String batchDetail = formatBatchDetail(batch);
                if (progress != null) {
                    progress.onProgress("CREDITS_GAP_FILL", b + 1, totalBatches, citationPool.size(), batchDetail);
                }
                String batchPrompt = buildNativeCreditsFollowUpPrompt(
                    candidate, batch, safeMbBase, safeHints, true);
                searchCalls++;
                try {
                    WebSearchClient.SearchResponse batchResp = client.search(
                        NATIVE_CREDITS_SYSTEM, batchPrompt,
                        bridgeNativeCreditsProgress(progress),
                        computeNativeCreditsMaxTokens(batch.size()));
                    if (Thread.currentThread().isInterrupted()) {
                        roundInterrupted = true;
                        break;
                    }
                    addCitationsToPool(citationPool, batchResp.getCitations());
                    if (progress != null) {
                        progress.onProgress("CREDITS_VERIFYING", round + 1, 1 + maxFollowUpRounds,
                            citationPool.size(), batchDetail);
                    }
                    applyNativeCreditsFollowUp(
                        candidate, batch, batchResp, citationPool, fetchedPages, attemptedDirectFetchCanon);
                    if (Thread.currentThread().isInterrupted()) {
                        roundInterrupted = true;
                        break;
                    }
                    if (responseObserver != null) {
                        responseObserver.accept(batchResp);
                    }
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return true;
                } catch (LlmClient.LlmException e) {
                    if (Thread.currentThread().isInterrupted() || "interrupted".equals(e.getMessage())) {
                        Thread.currentThread().interrupt();
                        return true;
                    }
                    hadBatchFailure = true;
                    log.warn("Native 幕后人员补漏批次失败（保留已完成结果，round={}, batch={}/{}）: {}",
                        round, b + 1, totalBatches, e.getMessage());
                }
            }
            if (roundInterrupted || Thread.currentThread().isInterrupted()) {
                return true;
            }
            NativeProgressSnapshot afterSnap = snapshotApplicableProgress(initialTargets, safeMbBase, applyProbable);
            boolean madeProgress = afterSnap.missingRoles() < beforeSnap.missingRoles()
                || afterSnap.populatedRoles() > beforeSnap.populatedRoles();
            if (!madeProgress && !hadBatchFailure) {
                log.debug("Native 幕后人员补漏第 {} 轮无新增适用核验角色，提前结束: {}", round, candidate.getTitle());
                break;
            }
        }
        return Thread.currentThread().isInterrupted();
    }

    private record NativeProgressSnapshot(int missingRoles, int populatedRoles) {}

    private static NativeProgressSnapshot snapshotApplicableProgress(
            List<ReviewItem.OnlineTrack> tracks,
            Map<String, MusicMetadata> mbExistingByPath,
            boolean applyProbable) {
        int missingTotal = 0;
        int populatedTotal = 0;
        for (ReviewItem.OnlineTrack t : tracks) {
            if (t == null) continue;
            MusicMetadata base = (mbExistingByPath != null && t.getMatchedFilePath() != null)
                ? mbExistingByPath.get(t.getMatchedFilePath()) : null;
            ReviewItem.TrackCreditDetail d = t.getCreditDetail();
            String vt = d != null && d.getVersionType() != null ? d.getVersionType() : "original";
            boolean inst = CreditEvidenceVerifier.isInstrumentalTrack(t.getTitle(), vt, t.getMediumTitle());
            boolean alt = CreditEvidenceVerifier.isAltVersionTrack(t.getTitle(), vt)
                || CreditEvidenceVerifier.isAltVersionTrack(t.getMediumTitle(), null);

            missingTotal += missingRequiredRolesForTrack(t, mbExistingByPath, applyProbable).size();
            if (!hasMetadataRole(base, "composers") && hasPopulatedRole(d == null ? null : d.getComposers(), applyProbable)) {
                populatedTotal++;
            }
            if (!inst && !hasMetadataRole(base, "lyricists") && hasPopulatedRole(d == null ? null : d.getLyricists(), applyProbable)) {
                populatedTotal++;
            }
            if (!alt && !hasMetadataRole(base, "arrangers") && hasPopulatedRole(d == null ? null : d.getArrangers(), applyProbable)) {
                populatedTotal++;
            }
        }
        return new NativeProgressSnapshot(missingTotal, populatedTotal);
    }

    private static boolean hasPopulatedRole(ReviewItem.CreditFieldResult field, boolean applyProbable) {
        if (field == null || field.getStatus() == null) return false;
        return switch (field.getStatus()) {
            case VERIFIED -> field.getNames() != null && !field.getNames().isEmpty();
            case PROBABLE -> applyProbable && field.getNames() != null && !field.getNames().isEmpty();
            case CONFLICT -> field.getCandidates() != null && !field.getCandidates().isEmpty();
            default -> false;
        };
    }

    private static List<ReviewItem.OnlineTrack> selectNativeCreditTargetTracks(ReviewItem.OnlineCandidate candidate) {
        if (candidate == null || candidate.getTracks() == null) return List.of();
        List<ReviewItem.OnlineTrack> matched = candidate.getTracks().stream()
            .filter(t -> t != null && t.getMatchedFilePath() != null
                && t.getMatchConfidence() >= OnlineTrackMatcher.MIN_CONFIDENCE)
            .toList();
        if (!matched.isEmpty()) {
            return matched;
        }
        return candidate.getTracks().stream().filter(t -> t != null).toList();
    }

    private static List<ReviewItem.OnlineTrack> collectRemainingNativeCreditTracks(
            List<ReviewItem.OnlineTrack> tracks,
            Map<String, MusicMetadata> mbExistingByPath,
            boolean applyProbable) {
        List<ReviewItem.OnlineTrack> remaining = new ArrayList<>();
        for (ReviewItem.OnlineTrack t : tracks) {
            if (t == null) continue;
            if (!missingRequiredRolesForTrack(t, mbExistingByPath, applyProbable).isEmpty()) {
                remaining.add(t);
            }
        }
        return remaining;
    }

    private static List<String> missingRequiredRolesForTrack(
            ReviewItem.OnlineTrack t,
            Map<String, MusicMetadata> mbExistingByPath,
            boolean applyProbable) {
        MusicMetadata base = (mbExistingByPath != null && t.getMatchedFilePath() != null)
            ? mbExistingByPath.get(t.getMatchedFilePath()) : null;
        ReviewItem.TrackCreditDetail d = t.getCreditDetail();
        String vt = d != null && d.getVersionType() != null ? d.getVersionType() : "original";
        boolean inst = CreditEvidenceVerifier.isInstrumentalTrack(t.getTitle(), vt, t.getMediumTitle());
        boolean alt = CreditEvidenceVerifier.isAltVersionTrack(t.getTitle(), vt)
            || CreditEvidenceVerifier.isAltVersionTrack(t.getMediumTitle(), null);

        // 与 Tavily TrackCreditEnrichmentService.allApplicableSatisfied 保持同一角色/版本满意标准：
        // 特殊版本词曲接受 PROBABLE（在 applyProbable 开启时），普通原版则期望 VERIFIED/CONFLICT（允许补漏升级）
        boolean allowProbableForWork = alt && applyProbable;
        List<String> missing = new ArrayList<>(3);
        if (!hasMetadataRole(base, "composers")
                && !isNativeFieldSatisfied(d == null ? null : d.getComposers(), allowProbableForWork)) {
            missing.add("composers");
        }
        if (!inst && !hasMetadataRole(base, "lyricists")
                && !isNativeFieldSatisfied(d == null ? null : d.getLyricists(), allowProbableForWork)) {
            missing.add("lyricists");
        }
        if (!alt && !hasMetadataRole(base, "arrangers")
                && !isNativeFieldSatisfied(d == null ? null : d.getArrangers(), false)) {
            missing.add("arrangers");
        }
        return missing;
    }

    private static boolean isNativeFieldSatisfied(ReviewItem.CreditFieldResult field, boolean allowProbable) {
        if (field == null || field.getStatus() == null) return false;
        return switch (field.getStatus()) {
            case VERIFIED -> field.getNames() != null && !field.getNames().isEmpty();
            case PROBABLE -> allowProbable && field.getNames() != null && !field.getNames().isEmpty();
            case CONFLICT -> field.getCandidates() != null && !field.getCandidates().isEmpty();
            default -> false;
        };
    }

    private static boolean hasMetadataRole(MusicMetadata base, String role) {
        if (base == null) return false;
        return switch (role) {
            case "composers" -> hasRole(base.getComposers(), base.getComposer());
            case "lyricists" -> hasRole(base.getLyricists(), base.getLyricist());
            case "arrangers" -> hasRole(base.getArrangers(), base.getArranger());
            default -> false;
        };
    }

    private static String formatBatchDetail(List<ReviewItem.OnlineTrack> batch) {
        if (batch == null || batch.isEmpty()) return "";
        List<String> titles = new ArrayList<>();
        for (ReviewItem.OnlineTrack t : batch) {
            if (t != null && t.getTitle() != null && !t.getTitle().isBlank()) {
                titles.add(t.getTitle().trim());
                if (titles.size() >= 3) break;
            }
        }
        String joined = String.join(" / ", titles);
        return batch.size() > 3 ? joined + "…" : joined;
    }

    private static void applyAllowedRoleMask(ReviewItem.OnlineCandidate candidate,
                                             Map<String, MusicMetadata> mbExistingByPath) {
        if (candidate == null || candidate.getTracks() == null) return;
        for (ReviewItem.OnlineTrack tr : candidate.getTracks()) {
            if (tr == null) continue;
            MusicMetadata base = (mbExistingByPath != null && tr.getMatchedFilePath() != null)
                ? mbExistingByPath.get(tr.getMatchedFilePath()) : null;
            boolean hasMbComp = base != null && ((base.getComposers() != null && !base.getComposers().isEmpty())
                || (base.getComposer() != null && !base.getComposer().isBlank()));
            boolean hasMbLyr = base != null && ((base.getLyricists() != null && !base.getLyricists().isEmpty())
                || (base.getLyricist() != null && !base.getLyricist().isBlank()));
            boolean hasMbArr = base != null && ((base.getArrangers() != null && !base.getArrangers().isEmpty())
                || (base.getArranger() != null && !base.getArranger().isBlank()));
            ReviewItem.TrackCreditDetail cd = tr.getCreditDetail();
            String vt = cd != null ? cd.getVersionType() : null;
            boolean instrumental = CreditEvidenceVerifier.isInstrumentalTrack(tr.getTitle(), vt, tr.getMediumTitle());
            if (hasMbComp) {
                tr.setComposers(List.of());
                if (cd != null) cd.setComposers(notSearchedField());
            }
            if (hasMbLyr || instrumental) {
                tr.setLyricists(List.of());
                if (cd != null) cd.setLyricists(notSearchedField());
            }
            if (hasMbArr) {
                tr.setArrangers(List.of());
                if (cd != null) cd.setArrangers(notSearchedField());
            }
        }
    }

    private static ReviewItem.CreditFieldResult notSearchedField() {
        ReviewItem.CreditFieldResult f = new ReviewItem.CreditFieldResult();
        f.setStatus(ReviewItem.CreditStatus.NOT_SEARCHED);
        f.setNames(List.of());
        f.setEvidence(List.of());
        f.setCandidates(List.of());
        return f;
    }

    /** 复用统一人物级 Artist MBID 三层解析器为已有 Release 补录的创作者解析与消歧 Artist MBID。 */
    public OnlineEntityMbidResolver.ResolutionSummary resolveCreatorsForRelease(
            ReviewItem.OnlineCandidate contextCandidate,
            Map<String, Set<String>> creatorRolesByDisplayName,
            Map<String, WebPageFetcher.FetchedPage> fetchedPages,
            Map<String, WebSearchClient.Citation> citationPool,
            OnlineEntityMbidResolver.ProgressCallback progress) {
        if (entityMbidResolver == null) {
            return new OnlineEntityMbidResolver.ResolutionSummary(Map.of(), 0, false);
        }
        MusicConfig.OnlineMbidSettings snapshot = config != null
            ? config.getOnlineMbidSettings()
            : MusicConfig.OnlineMbidSettings.defaults();
        return entityMbidResolver.resolveCreatorsForRelease(
            contextCandidate, creatorRolesByDisplayName, fetchedPages, citationPool, snapshot, progress);
    }

    public record SearchProgress(
        int stepIndex,
        String stageCode,
        int round,
        int current,
        int total,
        int citations,
        int percent,
        String detail,
        String reviewItemId,
        int fileCount,
        boolean round1Saved
    ) {}

    @FunctionalInterface
    public interface SearchProgressListener {
        void onProgress(SearchProgress progress);
    }

    public ReviewItem search(File albumRoot, String sourceType, boolean analyzeCover) throws Exception {
        return search(albumRoot, sourceType, analyzeCover, null, null, null, null);
    }

    public ReviewItem search(File albumRoot, String sourceType, boolean analyzeCover,
                             SearchProgressListener progress) throws Exception {
        return search(albumRoot, sourceType, analyzeCover, null, null, null, progress);
    }

    public ReviewItem search(File albumRoot, String sourceType, boolean analyzeCover,
                             String displayName, File stagingDir) throws Exception {
        return search(albumRoot, sourceType, analyzeCover, null, displayName, stagingDir, null);
    }

    /**
     * 只为指定的已有条目搜索（后台自动搜索 / 待确认页队列用）。条目已不在待确认时返回 null，绝不新建条目。
     */
    public ReviewItem searchForExistingItem(String itemId, File albumRoot) throws Exception {
        return search(albumRoot, null, false, itemId, null, null, null);
    }

    public ReviewItem searchForExistingItem(String itemId, File albumRoot, boolean analyzeCover,
                                            SearchProgressListener progress) throws Exception {
        return search(albumRoot, null, analyzeCover, itemId, null, null, progress);
    }

    private ReviewItem search(File albumRoot, String sourceType, boolean analyzeCover,
                              String targetItemId, String displayName, File stagingDir,
                              SearchProgressListener progress) throws Exception {
        checkInterrupted();
        List<File> files = collect(albumRoot);
        if (files.isEmpty()) throw new IllegalArgumentException("recovery.no.audio.files");
        emitProgress(progress, 0, "COLLECTING", 1, 0, files.size(), 0, 8, null, targetItemId, files.size(), false);
        String evidenceHash = evidenceHash(files);
        ReviewItem item = targetItemId != null
            ? reviewQueue.prepareOnlineSearchForItem(targetItemId, albumRoot.getAbsolutePath(), evidenceHash)
            : reviewQueue.enqueueRecoveryFolder(albumRoot.getAbsolutePath(), sourceType,
                files, tagWriter, evidenceHash);
        if (item == null) {
            log.info("条目已不在待确认状态，取消联网搜索: {}", albumRoot.getName());
            return null;
        }

        final String itemId = item.getId();
        emitProgress(progress, 0, "COLLECTING", 1, files.size(), files.size(), 0, 14, null, itemId, files.size(), false);
        checkInterrupted();
        List<Integer> durations = fingerprintService != null
            ? fingerprintService.extractDurationSequence(files)
            : List.of();
        // 共享条目的所有修改都在队列锁内完成，且只在条目仍待确认时生效
        if (!reviewQueue.updatePending(itemId, target -> {
            if (durations != null) {
                target.setDurationSequence(new ArrayList<>(durations));
            }
            if (displayName != null && !displayName.isBlank()) {
                target.setFolderName(displayName);
            }
            if (stagingDir != null) {
                target.setStagingDir(stagingDir.getAbsolutePath());
            }
            if (analyzeCover) {
                appendResolutionNote(target, "已申请封面视觉分析；当前原生搜索适配器未检测到可移植的图片+搜索联合协议，已明确降级为文本联网搜索");
            }
            return true;
        })) {
            log.info("条目已不在待确认状态，取消联网搜索: {}", albumRoot.getName());
            return item;
        }
        String prompt = item.effectiveKind() == ReviewItem.Kind.TRACKS_MISSING && item.getMissingTracks() != null
            ? buildMissingTracksPrompt(item, albumRoot, files, durations)
            : buildPrompt(albumRoot, files, durations, analyzeCover);

        // 第一轮结果立即持久化；只有证据不足才执行第二轮。
        // 同一次识别的两轮搜索必须用同一个实现：中途配置变更不应让第二轮换一套证据来源
        WebSearchClient client = searchClient();
        MusicConfig.OnlineMbidSettings mbidSettings = config != null
            ? config.getOnlineMbidSettings() : MusicConfig.OnlineMbidSettings.defaults();
        boolean isNative = "native".equalsIgnoreCase(client.name());
        boolean isTavily = "tavily".equalsIgnoreCase(client.name());
        Map<String, WebSearchClient.Citation> citationPoolByCanon = new LinkedHashMap<>();
        Map<String, WebPageFetcher.FetchedPage> sessionFetchedPages = new LinkedHashMap<>();

        checkInterrupted();
        int nativeAlbumMaxTokens = isNative ? computeNativeAlbumSearchMaxTokens(files.size()) : 0;
        WebSearchClient.ProgressListener r1Progress = bridgeClientProgress(progress, 1, itemId, files.size(), false);
        emitProgress(progress, 1, isTavily ? "ROUND1_QUERIES" : "ROUND1_NATIVE_SEARCH",
            1, 0, 0, 0, 22, null, itemId, files.size(), false);
        WebSearchClient.SearchResponse first = client.search(SYSTEM, prompt, r1Progress, nativeAlbumMaxTokens);
        checkInterrupted();
        addCitationsToPool(citationPoolByCanon, first.getCitations());
        Parsed parsed = parse(first, List.of(), citationPoolByCanon, Map.of(), isNative);
        if (isNative && config.isOnlineCreditsEnrichEnabled() && hasAnyCreditDetail(parsed)) {
            verifyNativeCandidatesWithDirectFetch(parsed, citationPoolByCanon, sessionFetchedPages);
        }
        emitProgress(progress, 2, "ROUND1_MATCHING", 1, 0, files.size(),
            first.getCitations() == null ? 0 : first.getCitations().size(), 72, null, itemId, files.size(), false);
        matchAll(parsed, files, durations);
        if (!save(item, first, parsed, evidenceHash)) {
            return item;
        }
        emitProgress(progress, 2, "ROUND1_SAVED", 1, files.size(), files.size(),
            first.getCitations() == null ? 0 : first.getCitations().size(), 78, null, itemId, files.size(), true);

        WebSearchClient.SearchResponse lastResponse = first;
        boolean ranSecondRound = false;

        if (parsed.candidates.isEmpty() || parsed.needsSecondRound) {
            // 如果在第一轮完成后用户请求中止，直接保留已落盘的第一轮结果并退出
            checkInterrupted();
            ranSecondRound = true;
            StringBuilder secondPromptBuilder = new StringBuilder(prompt)
                .append("\nFIRST ROUND FINDINGS:\n").append(first.getText());
            if (!parsed.rejectionSummaries.isEmpty()) {
                secondPromptBuilder.append("\nFIRST ROUND CANDIDATE REJECTION REASONS (you MUST fix these in round 2):\n");
                for (String rej : parsed.rejectionSummaries) {
                    secondPromptBuilder.append("- ").append(rej).append('\n');
                }
                secondPromptBuilder.append("Ensure candidate.source_urls copies verbatim URLs from searched HIGH sources ")
                    .append("(MusicBrainz, Discogs, VGMdb, Apple Music, Spotify, OTOTOY, Mora, or official label discography pages) ")
                    .append("or at least two independent MEDIUM domains.\n");
            }
            secondPromptBuilder.append("\nRun a second, narrower search using aliases, original-language names, catalog numbers, ")
                .append("official label discography pages, Apple Music, OTOTOY, Mora, MusicBrainz, Discogs or VGMdb.")
                .append(" Return the same JSON schema.");
            String secondPrompt = secondPromptBuilder.toString();
            try {
                WebSearchClient.ProgressListener r2Progress = bridgeClientProgress(progress, 2, itemId, files.size(), true);
                emitProgress(progress, 3, isTavily ? "ROUND2_QUERIES" : "ROUND2_NATIVE_SEARCH",
                    2, 0, 0, parsed.clues.size(), 82, null, itemId, files.size(), true);
                WebSearchClient.SearchResponse second = client.search(SYSTEM, secondPrompt, r2Progress, nativeAlbumMaxTokens);
                checkInterrupted();
                lastResponse = second;
                addCitationsToPool(citationPoolByCanon, second.getCitations());
                // 第二轮候选经常引用第一轮已经检索到的高可信 URL，解析时必须合并一二轮引用池
                Parsed secondParsed = parse(second, parsed.clues, citationPoolByCanon, Map.of(), isNative);
                if (isNative && config.isOnlineCreditsEnrichEnabled() && hasAnyCreditDetail(secondParsed)) {
                    verifyNativeCandidatesWithDirectFetch(secondParsed, citationPoolByCanon, sessionFetchedPages);
                }
                merge(parsed, secondParsed);
                mergeEvidence(parsed.clues, second.getCitations());
                emitProgress(progress, 3, "ROUND2_MATCHING", 2, 0, files.size(), parsed.clues.size(), 94, null, itemId, files.size(), true);
                matchAll(parsed, files, durations);
                save(item, second, parsed, evidenceHash);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw interrupted;
            } catch (LlmClient.LlmException e) {
                if (Thread.currentThread().isInterrupted() || "interrupted".equals(e.getMessage())) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedException("cancelled");
                }
                reviewQueue.updatePending(itemId, target -> {
                    appendResolutionNote(target, "第二轮联网搜索失败；已保留第一轮结果，可人工使用或重新搜索");
                    return true;
                });
            }
        }

        // 原生模式：若单轮已产出正式候选，但所有曲目均无幕后人员且未触发第 2 轮，则执行原生专用幕后人员补全（含多轮分批补漏）
        if (isNative && config.isOnlineCreditsEnrichEnabled() && !ranSecondRound && !parsed.candidates.isEmpty()) {
            ReviewItem.OnlineCandidate best = selectBestCandidate(parsed.candidates);
            if (best != null && allTracksLackCredits(best)) {
                checkInterrupted();
                try {
                    Map<String, MusicMetadata> baseCredits = collectExistingBaseCredits(item, files);
                    java.util.concurrent.atomic.AtomicReference<WebSearchClient.SearchResponse> latestCreditsResp =
                        new java.util.concurrent.atomic.AtomicReference<>();
                    boolean creditsInterrupted = runNativeCreditsEnrichmentLoop(
                        client, best, baseCredits, Map.of(),
                        citationPoolByCanon, sessionFetchedPages,
                        bridgeEnrichmentProgress(progress, itemId, files.size()),
                        resp -> {
                            latestCreditsResp.set(resp);
                            mergeEvidence(parsed.clues, resp.getCitations());
                        });
                    if (latestCreditsResp.get() != null) {
                        lastResponse = latestCreditsResp.get();
                        save(item, lastResponse, parsed, evidenceHash);
                    }
                    if (creditsInterrupted || Thread.currentThread().isInterrupted()) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedException("cancelled");
                    }
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw interrupted;
                } catch (LlmClient.LlmException e) {
                    if (Thread.currentThread().isInterrupted() || "interrupted".equals(e.getMessage())) {
                        Thread.currentThread().interrupt();
                        throw new InterruptedException("cancelled");
                    }
                    log.warn("原生模式定向幕后人员补充失败（保留首轮候选）: {}", e.getMessage());
                }
            }
        }

        // Tavily 模式：正式候选匹配后按配置触发开放域正文读取 + 状态压缩幕后人员补全
        if (isTavily && config.isOnlineCreditsEnrichEnabled() && !parsed.candidates.isEmpty()) {
            ReviewItem.OnlineCandidate best = selectBestCandidate(parsed.candidates);
            if (best != null) {
                checkInterrupted();
                Map<String, MusicMetadata> baseCredits = collectExistingBaseCredits(item, files);
                TrackCreditEnrichmentService.EnrichmentSummary summary = creditEnrichmentService.enrich(
                    best, baseCredits, bridgeEnrichmentProgress(progress, itemId, files.size()));
                if (summary.fetchedPages() != null && !summary.fetchedPages().isEmpty()) {
                    sessionFetchedPages.putAll(summary.fetchedPages());
                }
                if (summary.collectedCitations() != null && !summary.collectedCitations().isEmpty()) {
                    addCitationsToPool(citationPoolByCanon, summary.collectedCitations());
                    mergeEvidence(parsed.clues, summary.collectedCitations());
                }
                if (summary.searchCalls() > 0 || summary.pagesFetched() > 0) {
                    save(item, lastResponse, parsed, evidenceHash);
                }
                if (summary.interrupted()) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedException("cancelled");
                }
            }
        }

        // 人物级 MusicBrainz Artist MBID 三层预解析（使用本次搜索起始捕获的不可变配置快照）
        if (entityMbidResolver != null && mbidSettings.resolveEnabled() && !parsed.candidates.isEmpty()) {
            ReviewItem.OnlineCandidate best = selectBestCandidate(parsed.candidates);
            if (best != null) {
                checkInterrupted();
                emitProgress(progress, 3, "RESOLVING_MBIDS", 2, 0, 0, citationPoolByCanon.size(), 96,
                    best.getTitle(), itemId, files.size(), true);
                OnlineEntityMbidResolver.ResolutionSummary mbidSummary = entityMbidResolver.resolveForCandidate(
                    best, sessionFetchedPages, citationPoolByCanon, mbidSettings,
                    (cur, tot, person) -> emitProgress(progress, 3, "RESOLVING_MBIDS", 2, cur, tot,
                        citationPoolByCanon.size(), 96 + (tot > 0 ? Math.min(3, (cur * 3) / tot) : 0),
                        person, itemId, files.size(), true));
                if (mbidSummary.resolutions() != null && !mbidSummary.resolutions().isEmpty()) {
                    best.setEntityMbids(mbidSummary.resolutions());
                    save(item, lastResponse, parsed, evidenceHash);
                }
                if (mbidSummary.interrupted()) {
                    Thread.currentThread().interrupt();
                    throw new InterruptedException("cancelled");
                }
            }
        }
        return item;
    }

    private void checkInterrupted() throws InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("cancelled");
        }
    }

    private WebSearchClient.ProgressListener bridgeClientProgress(SearchProgressListener progress, int round,
                                                                  String itemId, int fileCount, boolean round1Saved) {
        if (progress == null) return null;
        int stepIdx = round == 1 ? 1 : 3;
        String prefix = round == 1 ? "ROUND1_" : "ROUND2_";
        return (stage, current, total, citations, detail) -> {
            String code;
            int pct;
            if ("GENERATING_QUERIES".equals(stage)) {
                code = prefix + "QUERIES";
                pct = round == 1 ? 24 : 83;
            } else if ("WEB_SEARCH".equals(stage)) {
                code = prefix + "WEB_SEARCH";
                double frac = total > 0 ? Math.min(1.0, (double) current / total) : 0.5;
                pct = round == 1 ? (int) (30 + frac * 26) : (int) (85 + frac * 6);
            } else if ("SUMMARIZING".equals(stage)) {
                code = prefix + "SUMMARIZING";
                pct = round == 1 ? 64 : 92;
            } else if ("NATIVE_RETRY".equals(stage)) {
                code = prefix + "NATIVE_RETRY";
                pct = round == 1 ? 45 : 88;
            } else {
                code = prefix + "NATIVE_SEARCH";
                pct = round == 1 ? 40 : 86;
            }
            emitProgress(progress, stepIdx, code, round, current, total, citations, pct, detail, itemId, fileCount, round1Saved);
        };
    }

    private static WebSearchClient.ProgressListener bridgeNativeCreditsProgress(WebSearchClient.ProgressListener delegate) {
        if (delegate == null) return null;
        return (stage, current, total, citations, detail) -> {
            String mapped = switch (stage == null ? "" : stage) {
                case "NATIVE_RETRY" -> "CREDITS_NATIVE_RETRY";
                case "NATIVE_SEARCH" -> "CREDITS_NATIVE_SEARCH";
                default -> (stage == null || stage.isBlank()) ? "CREDITS_NATIVE_SEARCH" : stage;
            };
            delegate.onProgress(mapped, current, total, citations, detail);
        };
    }

    private WebSearchClient.ProgressListener bridgeEnrichmentProgress(SearchProgressListener progress,
                                                                      String itemId, int fileCount) {
        if (progress == null) return null;
        return (stage, current, total, citations, detail) -> {
            int pct = switch (stage) {
                case "CREDITS_ALBUM_SEARCH" -> 82;
                case "CREDITS_FETCHING" -> 87;
                case "CREDITS_NATIVE_SEARCH" -> 88;
                case "CREDITS_NATIVE_RETRY" -> 90;
                case "CREDITS_GAP_FILL" -> 91;
                case "CREDITS_VERIFYING" -> 95;
                default -> 90;
            };
            emitProgress(progress, 3, stage, 2, current, total, citations, pct, detail, itemId, fileCount, true);
        };
    }

    private void emitProgress(SearchProgressListener progress, int stepIndex, String stageCode, int round,
                              int current, int total, int citations, int percent, String detail,
                              String reviewItemId, int fileCount, boolean round1Saved) {
        if (progress != null) {
            try {
                progress.onProgress(new SearchProgress(stepIndex, stageCode, round, current, total,
                    citations, percent, detail, reviewItemId, fileCount, round1Saved));
            } catch (Exception ignored) {
                // ignore
            }
        }
    }

    String buildPrompt(File root, List<File> files, List<Integer> durations, boolean analyzeCover) {
        StringBuilder sb = new StringBuilder();
        sb.append("Research the exact music release represented by this local album folder.\n");
        sb.append("FOLDER: ").append(root.getName()).append("\nFILE COUNT: ").append(files.size()).append('\n');
        sb.append("DURATIONS: ").append(durations).append('\n');
        sb.append("LOCAL TRACKS:\n");
        int i=1;
        for (File file : files) {
            MusicMetadata md=tagWriter.readTags(file);
            sb.append(i++).append(". file=\"").append(file.getName()).append("\"");
            if(md!=null){ sb.append(" title=\"").append(nz(md.getTitle())).append("\" artist=\"")
                .append(nz(md.getArtist())).append("\" album=\"").append(nz(md.getAlbum())).append("\"")
                .append(" disc=").append(nz(md.getDiscNo())).append(" track=").append(nz(md.getTrackNo())); }
            sb.append('\n');
        }
        sb.append("VISUAL COVER ANALYSIS REQUESTED: ").append(analyzeCover)
            .append(". This API integration currently uses cover-derived text only when available; do not claim you saw an image unless image evidence is supplied.\n");
        sb.append("Search current official and music database sources. ");
        appendRegionPreference(sb);
        appendJsonSchema(sb);
        return sb.toString();
    }

    /**
     * 「锁定专辑缺曲」专用 prompt：已经知道最接近的版本，只需要找到收录了缺失曲目的完整版本
     * （单曲的 c/w 曲、豪华版 / 数字版 bonus、更大的原声合集等）以及完整曲目表。
     * 输出格式与普通搜索一致，复用同一套来源门槛与逐曲匹配。
     */
    String buildMissingTracksPrompt(ReviewItem item, File root, List<File> files, List<Integer> durations) {
        ReviewItem.MissingTracks missing = item.getMissingTracks();
        java.util.Map<String, ReviewItem.FileEntry> identified = new java.util.HashMap<>();
        if (item.getFiles() != null) {
            for (ReviewItem.FileEntry entry : item.getFiles()) {
                if (entry.getOriginalPath() != null) identified.put(new File(entry.getOriginalPath()).getAbsolutePath(), entry);
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("A local album folder was matched to a MusicBrainz release, but that release does NOT contain\n")
          .append("all of the local tracks. Find the exact edition that contains ALL local tracks and its full tracklist.\n\n");
        sb.append("FOLDER: ").append(root.getName()).append("\nLOCAL FILE COUNT: ").append(files.size()).append('\n');
        sb.append("CLOSEST MUSICBRAINZ RELEASE: title=\"").append(nz(missing.getAlbumTitle()))
          .append("\" artist=\"").append(nz(missing.getAlbumArtist())).append("\"");
        if (missing.getReleaseTrackCount() > 0) sb.append(" tracks=").append(missing.getReleaseTrackCount());
        sb.append('\n');
        if (missing.getUnmatchedFiles() != null && !missing.getUnmatchedFiles().isEmpty()) {
            sb.append("LOCAL TRACKS CONFIRMED MISSING FROM THAT RELEASE:\n");
            for (java.util.Map.Entry<String, String> e : missing.getUnmatchedFiles().entrySet()) {
                sb.append("  - file=\"").append(e.getKey()).append("\" identified_title=\"").append(nz(e.getValue())).append("\"\n");
            }
        } else if (missing.getUnmatchedLocalCount() > 0) {
            sb.append("At least ").append(missing.getUnmatchedLocalCount())
              .append(" local track(s) have no duration counterpart in that release.\n");
        }
        sb.append("DURATIONS (seconds, local order): ").append(durations).append('\n');
        sb.append("LOCAL TRACKS (identified by acoustic fingerprint where available):\n");
        int i = 1;
        for (File file : files) {
            ReviewItem.FileEntry entry = identified.get(file.getAbsolutePath());
            MusicMetadata md = entry != null && entry.getMetadata() != null ? entry.getMetadata() : tagWriter.readTags(file);
            sb.append(i++).append(". file=\"").append(file.getName()).append("\"");
            if (md != null) {
                sb.append(" title=\"").append(nz(md.getTitle())).append("\" artist=\"").append(nz(md.getArtist())).append("\"");
            }
            if (entry != null && entry.getDuration() != null) sb.append(" duration=").append(entry.getDuration());
            sb.append('\n');
        }
        sb.append("Typical causes: a single whose coupling (c/w) track is missing on MusicBrainz, a deluxe / digital edition\n")
          .append("with bonus tracks, or a larger soundtrack collection. Prefer official store pages, the label site, VGMdb, Discogs.\n")
          .append("If the closest release above is in fact the right edition and the extra local files are simply not part of it,\n")
          .append("return it as a candidate and explain which local files do not belong to it.\n");
        appendRegionPreference(sb);
        appendJsonSchema(sb);
        return sb.toString();
    }

    private void appendRegionPreference(StringBuilder sb) {
        List<String> rawRegions = config == null ? null : config.getReleaseCountryPriority();
        if (rawRegions == null || rawRegions.isEmpty()) {
            return;
        }
        java.util.LinkedHashSet<String> normalized = new java.util.LinkedHashSet<>();
        for (String region : rawRegions) {
            if (region != null) {
                String code = region.trim().toUpperCase(Locale.ROOT);
                if (!code.isEmpty()) {
                    normalized.add(code);
                }
            }
        }
        if (normalized.isEmpty()) {
            return;
        }
        List<String> regions = new ArrayList<>(normalized);
        sb.append("\nPREFERRED RELEASE REGIONS (priority order): ")
          .append(String.join(", ", regions)).append('\n');
        sb.append("- When multiple regional editions exist, prefer editions released in regions listed earlier above.\n");

        String primaryRegion = null;
        for (String code : regions) {
            if (!"XW".equals(code) && !"XE".equals(code)) {
                primaryRegion = code;
                break;
            }
        }
        if (primaryRegion != null) {
            sb.append("- Primary naming region: ").append(primaryRegion)
              .append(" (").append(regionLanguageHint(primaryRegion)).append("). ")
              .append("For ALL artist and creator fields (\"artist\", \"artists\", \"album_artist\", \"album_artists\", ")
              .append("\"tracks[].artist\", \"tracks[].artists\", \"tracks[].composers\", \"tracks[].lyricists\", \"tracks[].arrangers\"), ")
              .append("display names in the preferred region's official/standard form as much as possible:\n")
              .append("  1. Prefer official native names directly attested on preferred-region sources (official sites, MusicBrainz, VGMdb, Wikipedia, Apple Music, Discogs).\n")
              .append("  2. If retrieved sources only list a romanized or foreign-language spelling for an artist or creator with a well-known official name in ")
              .append(primaryRegion)
              .append(" (e.g., \"Yuki Kajiura\" -> \"梶浦由記\" for JP), convert/localize it to that official name.\n")
              .append("  3. Keep official stylized Latin stage names (e.g., \"YOASOBI\", \"LiSA\", \"Aimer\", \"TeddyLoid\") and Western/international artists commonly credited in Latin in ")
              .append(primaryRegion)
              .append(" (e.g., \"Taylor Swift\", \"Hans Zimmer\") in their original Latin form; do not force phonetic transliteration on them.\n")
              .append("  4. For obscure or ambiguous personal names whose exact native characters/kanji are uncertain, keep the source's attested spelling instead of guessing.\n")
              .append("  5. Keep display strings (\"artist\", \"album_artist\", \"tracks[].artist\") and their split arrays (\"artists\", \"album_artists\", \"tracks[].artists\") in the EXACT SAME script/language and order.\n")
              .append("  6. Keep album and track titles faithful to the matched official edition's tracklist; do not freely translate track titles.\n");
        }
    }

    private static String regionLanguageHint(String code) {
        return switch (code) {
            case "JP" -> "Japanese / 日本語 (Kanji & Kana)";
            case "CN" -> "Simplified Chinese / 简体中文";
            case "TW", "HK" -> "Traditional Chinese / 繁體中文";
            case "KR" -> "Korean / 한국어";
            case "US", "GB", "AU", "CA", "NZ" -> "English / Latin";
            default -> "official language and naming used in " + code;
        };
    }

    private void appendJsonSchema(StringBuilder sb) {
        sb.append("Return strict JSON:\n")
          .append("{\"needs_second_round\":boolean,\"candidates\":[{\"title\":string,\"artist\":string,\"artists\":[string],")
          .append("\"album_artist\":string,\"album_artists\":[string],\"release_date\":string,\"edition\":string,\"country\":string,")
          .append("\"label\":string,\"catalog_number\":string,\"barcode\":string,\"release_type\":\"album|single|ep|broadcast|other\",\"media_format\":string,\"cover_url\":string,\"confidence\":number 0..1,")
          .append("\"reason\":string,\"tracks\":[{\"disc\":number,\"disc_title\":string,\"track\":number,\"title\":string,\"artist\":string,\"artists\":[string],")
          .append("\"composers\":[string],\"lyricists\":[string],\"arrangers\":[string],\"duration\":number,")
          .append("\"version_type\":\"original|remix|alternate_arrangement|live|acoustic|instrumental|other\",")
          .append("\"credit_detail\":{\"lyricists\":Field,\"composers\":Field,\"arrangers\":Field}}],")
          .append("\"source_urls\":[string]}],\"clues\":[{\"url\":string,\"title\":string,\"snippet\":string}]}\n")
          .append("where optional Field={\"names\":[string],\"status\":\"verified|probable|conflict|not_found|not_searched\",")
          .append("\"evidence\":[{\"url\":string,\"source_type\":string,\"quote\":string,\"version_match\":\"exact_version|original_only|album_level_only|mismatch|unknown\"}],")
          .append("\"candidates\":[{\"names\":[string],\"urls\":[string],\"quotes\":[string]}],\"notes\":string|null}.\n")
          .append("For \"artists\", \"album_artists\", and \"tracks[].artists\", always list each individual credited artist separately in order ")
          .append("(e.g. \"artist\":\"TeddyLoid, 佐倉綾音 & 井上和\", \"artists\":[\"TeddyLoid\",\"佐倉綾音\",\"井上和\"]), ")
          .append("and never split a single band or artist whose own name contains punctuation (e.g. \"Earth, Wind & Fire\" -> [\"Earth, Wind & Fire\"]).\n")
          .append("For \"tracks[].composers\", \"tracks[].lyricists\", \"tracks[].arrangers\", and \"credit_detail\": ")
          .append("list each credited person separately in order ONLY when explicitly attested in the cited sources (omit empty fields or use [] when unknown); ")
          .append("NEVER infer or assume the performer/artist/album_artist is the composer, lyricist, or arranger; NEVER invent MusicBrainz IDs; ")
          .append("NEVER apply album-level staff/producers to individual tracks unless explicitly credited per track; ")
          .append("for Instrumental/Off Vocal/Karaoke tracks, lyricists MUST be []; ")
          .append("for Remix/Latin/Acoustic/Live/Alternate versions, NEVER inherit the original version's arrangers and NEVER put Remixer/Producer/Mixing engineer into arrangers (mention them in notes instead); ")
          .append("For release-level metadata (\"release_date\", \"country\", \"media_format\", \"barcode\", \"catalog_number\", \"label\", \"edition\"): ")
          .append("strictly distinguish physical CD, digital download/streaming, and limited editions along with their distinct release dates; ")
          .append("NEVER default \"country\" to \"JP\" merely because the artist is Japanese or a cited storefront is Japanese; ")
          .append("NEVER set \"country\" to \"XW\" (Worldwide) based only on availability in two regions (e.g. JP and US); ")
          .append("leave \"release_date\", \"country\", \"media_format\", \"barcode\", or \"catalog_number\" null/empty whenever reliable evidence is missing rather than guessing; ")
          .append("distinguish the actual release label/imprint from copyright holder, distributor, or talent agency; ")
          .append("copy every source_urls and evidence[].url verbatim from actually searched/opened sources, with a concise verbatim quote (<=200 chars).");
    }

    Parsed parse(WebSearchClient.SearchResponse response) throws LlmClient.LlmException {
        return parse(response, List.of());
    }

    Parsed parse(WebSearchClient.SearchResponse response, List<ReviewItem.OnlineEvidence> priorEvidence) throws LlmClient.LlmException {
        Map<String, WebSearchClient.Citation> pool = new LinkedHashMap<>();
        addCitationsToPool(pool, response == null ? null : response.getCitations());
        boolean isNative = response != null && response.getProvider() != null
            && !response.getProvider().toLowerCase(Locale.ROOT).startsWith("tavily");
        return parse(response, priorEvidence, pool, Map.of(), isNative);
    }

    Parsed parse(WebSearchClient.SearchResponse response,
                 List<ReviewItem.OnlineEvidence> priorEvidence,
                 Map<String, WebSearchClient.Citation> citationPoolByCanon,
                 Map<String, WebPageFetcher.FetchedPage> fetchedPagesByCanon,
                 boolean allowNativePoolWithoutBody) throws LlmClient.LlmException {
        JsonObject json = LlmAlbumJudge.parseJsonObject(response.getText());
        if (json == null) throw new LlmClient.LlmException("llm.web.search.response.not.json");
        Parsed result=new Parsed();
        result.needsSecondRound=bool(json,"needs_second_round");
        List<ReviewItem.OnlineEvidence> evidencePool = new ArrayList<>();
        if (priorEvidence != null) {
            for (ReviewItem.OnlineEvidence prior : priorEvidence) {
                if (prior != null && prior.getUrl() != null && !prior.getUrl().isBlank()) {
                    evidencePool.add(prior);
                }
            }
        }
        List<ReviewItem.OnlineEvidence> roundEvidence = toEvidence(response.getCitations());
        result.clues.addAll(roundEvidence);
        Set<String> seenPoolUrls = new HashSet<>();
        for (ReviewItem.OnlineEvidence e : evidencePool) seenPoolUrls.add(WebSearchClient.canonicalizeUrl(e.getUrl()));
        for (ReviewItem.OnlineEvidence e : roundEvidence) {
            if (e.getUrl() != null && seenPoolUrls.add(WebSearchClient.canonicalizeUrl(e.getUrl()))) {
                evidencePool.add(e);
            }
        }
        Map<String, WebSearchClient.Citation> mergedPool = new LinkedHashMap<>();
        if (citationPoolByCanon != null) {
            mergedPool.putAll(citationPoolByCanon);
        }
        for (ReviewItem.OnlineEvidence e : evidencePool) {
            String canon = WebSearchClient.canonicalizeUrl(e.getUrl());
            if (!canon.isEmpty() && !mergedPool.containsKey(canon)) {
                mergedPool.put(canon, WebSearchClient.Citation.of(e.getUrl(), e.getTitle(), e.getSnippet()));
            }
        }
        JsonArray candidates=arr(json,"candidates");
        if(candidates!=null) for(JsonElement el:candidates){
            if(result.candidates.size()>=5) break;
            if(!el.isJsonObject()) continue;
            ReviewItem.OnlineCandidate c=parseCandidate(el.getAsJsonObject(), evidencePool,
                mergedPool, fetchedPagesByCanon, allowNativePoolWithoutBody, result.rejectionSummaries);
            if(c.isOfficialCandidate()) result.candidates.add(c);
        }
        JsonArray clues=arr(json,"clues");
        if(clues!=null) for(JsonElement el:clues){
            if(!el.isJsonObject()) continue;
            JsonObject o=el.getAsJsonObject(); ReviewItem.OnlineEvidence e=new ReviewItem.OnlineEvidence();
            e.setUrl(str(o,"url"));e.setTitle(str(o,"title"));e.setSnippet(str(o,"snippet"));e.setRetrievedAt(System.currentTimeMillis());e.setReliability("LOW");result.clues.add(e);
        }
        return result;
    }

    private static JsonArray arr(JsonObject o, String key) {
        return o != null && o.has(key) && o.get(key).isJsonArray() ? o.getAsJsonArray(key) : null;
    }

    private ReviewItem.OnlineCandidate parseCandidate(
            JsonObject o,
            List<ReviewItem.OnlineEvidence> allEvidence,
            Map<String, WebSearchClient.Citation> citationPoolByCanon,
            Map<String, WebPageFetcher.FetchedPage> fetchedPagesByCanon,
            boolean allowNativePoolWithoutBody,
            List<String> rejectionSummaries) {
        ReviewItem.OnlineCandidate c=new ReviewItem.OnlineCandidate();c.setId(UUID.randomUUID().toString());
        c.setTitle(str(o,"title"));c.setArtist(str(o,"artist"));c.setAlbumArtist(str(o,"album_artist"));
        c.setArtists(new ArrayList<>(resolveStructuredArtists(c.getArtist(), strList(o, "artists"), List.of(), null)));
        c.setAlbumArtists(new ArrayList<>(resolveStructuredArtists(c.getAlbumArtist(), strList(o, "album_artists"), c.getArtists(), c.getArtist())));
        String rawReleaseDate = str(o, "release_date");
        String normReleaseDate = MusicBrainzSeedBuilder.normalizeReleaseDate(rawReleaseDate);
        c.setReleaseDate(normReleaseDate != null ? normReleaseDate : rawReleaseDate);
        c.setEdition(str(o,"edition"));c.setCountry(str(o,"country"));c.setLabel(str(o,"label"));
        c.setCatalogNumber(str(o,"catalog_number"));
        c.setBarcode(str(o,"barcode"));
        c.setReleaseType(str(o,"release_type"));
        c.setMediaFormat(str(o,"media_format"));
        c.setCoverUrl(str(o,"cover_url"));c.setConfidence(normalizeConfidence(number(o,"confidence")));c.setReason(str(o,"reason"));
        List<String> declaredUrls = new ArrayList<>();
        Set<String> canonicalSourceUrls = new HashSet<>();
        Set<String> platformSourceKeys = new HashSet<>();
        JsonArray urls = arr(o, "source_urls");
        if (urls != null) {
            for (JsonElement u : urls) {
                if (u.isJsonPrimitive()) {
                    String raw = u.getAsString();
                    if (raw != null && !raw.isBlank()) {
                        declaredUrls.add(raw.trim());
                    }
                    String canon = WebSearchClient.canonicalizeUrl(raw);
                    if (!canon.isEmpty()) {
                        canonicalSourceUrls.add(canon);
                    }
                    String pkey = WebSearchClient.platformEntityKey(raw);
                    if (!pkey.isEmpty()) {
                        platformSourceKeys.add(pkey);
                    }
                }
            }
        }
        // 模型未标注 source_urls 时不得继承全部检索证据：否则只要本轮搜索出现过任意一个
        // HIGH 域名，候选就会无条件通过来源门槛，恰好在模型输出不规范时失效。
        // 第一轮按规范化 URL 精确匹配，第二轮按主流平台同实体 ID（如 Apple Music /us/ vs /jp/）择优回落（HIGH > MEDIUM > LOW），
        // 且始终绑定到服务端真实证据项，坚决拦截未入池或不同 ID 的捏造 URL。
        Map<String, ReviewItem.OnlineEvidence> matchedByCanon = new LinkedHashMap<>();
        Map<String, ReviewItem.OnlineEvidence> matchedByPlatformKey = new LinkedHashMap<>();
        for (ReviewItem.OnlineEvidence e : allEvidence) {
            String canon = WebSearchClient.canonicalizeUrl(e.getUrl());
            if (!canon.isEmpty() && canonicalSourceUrls.contains(canon) && !matchedByCanon.containsKey(canon)) {
                matchedByCanon.put(canon, e);
                c.getSources().add(e);
                String pkey = WebSearchClient.platformEntityKey(e.getUrl());
                if (!pkey.isEmpty()) {
                    matchedByPlatformKey.putIfAbsent(pkey, e);
                }
            }
        }
        if (!platformSourceKeys.isEmpty()) {
            Map<String, ReviewItem.OnlineEvidence> bestPoolByPlatformKey = new LinkedHashMap<>();
            for (ReviewItem.OnlineEvidence e : allEvidence) {
                String pkey = WebSearchClient.platformEntityKey(e.getUrl());
                if (pkey.isEmpty() || !platformSourceKeys.contains(pkey) || matchedByPlatformKey.containsKey(pkey)) {
                    continue;
                }
                ReviewItem.OnlineEvidence prev = bestPoolByPlatformKey.get(pkey);
                if (prev == null || evidenceReliabilityRank(e.getReliability()) > evidenceReliabilityRank(prev.getReliability())) {
                    bestPoolByPlatformKey.put(pkey, e);
                }
            }
            for (Map.Entry<String, ReviewItem.OnlineEvidence> entry : bestPoolByPlatformKey.entrySet()) {
                ReviewItem.OnlineEvidence best = entry.getValue();
                String canon = WebSearchClient.canonicalizeUrl(best.getUrl());
                if (!canon.isEmpty() && !matchedByCanon.containsKey(canon)) {
                    matchedByCanon.put(canon, best);
                    matchedByPlatformKey.put(entry.getKey(), best);
                    c.getSources().add(best);
                }
            }
        }
        long high=c.getSources().stream().filter(e->"HIGH".equals(e.getReliability())).count();
        long mediumDomains=c.getSources().stream().filter(e->"MEDIUM".equals(e.getReliability())).map(ReviewItem.OnlineEvidence::getDomain).distinct().count();
        c.setOfficialCandidate(high>=1||mediumDomains>=2);
        if (!c.isOfficialCandidate()) {
            String perUrlLog = buildPerUrlRejectionLog(c, declaredUrls, matchedByCanon, matchedByPlatformKey, high, mediumDomains);
            log.info("联网识别候选未达来源门槛已过滤: {}", perUrlLog);
            String promptSummary = buildCandidateRejectionSummary(c, declaredUrls, matchedByCanon, matchedByPlatformKey, high, mediumDomains);
            if (rejectionSummaries != null && rejectionSummaries.size() < 5) {
                rejectionSummaries.add(promptSummary);
            }
        }
        boolean applyProbable = config == null || config.isOnlineCreditsApplyProbable();
        String artistHint = c.getAlbumArtist() != null && !c.getAlbumArtist().isBlank() ? c.getAlbumArtist() : c.getArtist();
        JsonArray tracks=arr(o,"tracks");
        if(tracks!=null) {
            for(JsonElement te:tracks){
                if(!te.isJsonObject()) continue;
                JsonObject t=te.getAsJsonObject();
                ReviewItem.OnlineTrack track=new ReviewItem.OnlineTrack();
                track.setDiscNo(integer(t,"disc"));
                String discTitle = str(t, "disc_title");
                if (discTitle == null || discTitle.isBlank()) {
                    discTitle = str(t, "medium_title");
                }
                if (discTitle != null && !discTitle.isBlank()) {
                    track.setMediumTitle(discTitle.trim());
                }
                track.setTrackNo(integer(t,"track"));
                track.setTitle(str(t,"title"));
                track.setArtist(str(t,"artist"));
                track.setArtists(new ArrayList<>(resolveStructuredArtists(track.getArtist(), strList(t, "artists"), c.getArtists(), c.getArtist())));
                track.setComposers(new ArrayList<>(distinctCleanNames(strList(t, "composers"))));
                track.setLyricists(new ArrayList<>(distinctCleanNames(strList(t, "lyricists"))));
                track.setArrangers(new ArrayList<>(distinctCleanNames(strList(t, "arrangers"))));
                track.setDuration(integerNullable(t,"duration"));
                ReviewItem.TrackCreditDetail detail = CreditEvidenceVerifier.parseCreditDetailJson(t);
                if (detail != null) {
                    track.setCreditDetail(detail);
                    CreditEvidenceVerifier.verifyTrack(track, artistHint, fetchedPagesByCanon,
                        citationPoolByCanon, allowNativePoolWithoutBody, applyProbable);
                } else {
                    // 新解析曲目省略 credit_detail 时不留空绕过核验器：降级为结构化明细并执行伴奏/特殊版本护栏
                    CreditEvidenceVerifier.buildUnverifiedFlatFallbackDetail(track, applyProbable);
                }
                c.getTracks().add(track);
            }
        }
        return c;
    }

    private static List<String> distinctCleanNames(List<String> raw) {
        List<String> cleaned = ArtistCreditSupport.cleanNames(raw);
        if (cleaned.isEmpty()) {
            return List.of();
        }
        return List.copyOf(new java.util.LinkedHashSet<>(cleaned));
    }

    private List<String> resolveStructuredArtists(String display, List<String> explicit,
                                                  List<String> fallbackArtists, String fallbackDisplay) {
        List<String> cleaned = ArtistCreditSupport.cleanNames(explicit);
        if (!cleaned.isEmpty()) {
            return cleaned;
        }
        if (display == null || display.isBlank()) {
            return List.of();
        }
        String trimmed = display.trim();
        if (fallbackArtists != null && !fallbackArtists.isEmpty()
                && fallbackDisplay != null && trimmed.equalsIgnoreCase(fallbackDisplay.trim())) {
            return List.copyOf(fallbackArtists);
        }
        if (artistSplitter != null) {
            LlmArtistSplitter.SplitResult split = artistSplitter.split(trimmed);
            if (split.hasStructuredArtists()) {
                return split.artists();
            }
        }
        return List.of();
    }

    /** 提前算好逐曲匹配与覆盖率，人工确认前就能在界面上看到到底匹上了几首。 */
    private void matchAll(Parsed parsed, List<File> files, List<Integer> durations) {
        for (ReviewItem.OnlineCandidate candidate : parsed.candidates) {
            trackMatcher.match(candidate, files, durations);
        }
    }

    private static void addCitationsToPool(Map<String, WebSearchClient.Citation> pool,
                                           List<WebSearchClient.Citation> citations) {
        if (pool == null || citations == null) return;
        for (WebSearchClient.Citation c : citations) {
            if (c == null || c.getUrl() == null || c.getUrl().isBlank()) continue;
            String canon = WebSearchClient.canonicalizeUrl(c.getUrl());
            if (canon.isEmpty()) continue;
            WebSearchClient.Citation prev = pool.get(canon);
            if (prev == null) {
                pool.put(canon, c);
            } else if (c.isOpenedPage() && !prev.isOpenedPage()) {
                pool.put(canon, WebSearchClient.Citation.of(
                    prev.getUrl(),
                    prev.getTitle() != null && !prev.getTitle().isBlank() ? prev.getTitle() : c.getTitle(),
                    prev.getSnippet() != null && !prev.getSnippet().isBlank() ? prev.getSnippet() : c.getSnippet(),
                    true));
            }
        }
    }

    private static boolean hasAnyCreditDetail(Parsed parsed) {
        if (parsed == null || parsed.candidates == null) return false;
        for (ReviewItem.OnlineCandidate c : parsed.candidates) {
            if (c.getTracks() == null) continue;
            for (ReviewItem.OnlineTrack t : c.getTracks()) {
                if (t != null && t.getCreditDetail() != null) return true;
            }
        }
        return false;
    }

    /** 原生模式下对尚未尝试过的证据页面执行零费用直连正文复核，成功则升级为正文核验、失配则拦截幻觉。 */
    private void verifyNativeCandidatesWithDirectFetch(Parsed parsed,
                                                       Map<String, WebSearchClient.Citation> citationPoolByCanon,
                                                       Map<String, WebPageFetcher.FetchedPage> sessionFetchedPages)
            throws InterruptedException {
        if (webPageFetcher == null || parsed == null || parsed.candidates.isEmpty()) return;
        Set<String> alreadyAttempted = new HashSet<>();
        if (sessionFetchedPages != null) {
            alreadyAttempted.addAll(sessionFetchedPages.keySet());
        }
        String artistHint = "";
        List<ReviewItem.OnlineTrack> allTracks = new ArrayList<>();
        for (ReviewItem.OnlineCandidate c : parsed.candidates) {
            if (artistHint.isEmpty()) {
                artistHint = c.getAlbumArtist() != null && !c.getAlbumArtist().isBlank()
                    ? c.getAlbumArtist() : nz(c.getArtist());
            }
            if (c.getTracks() != null) {
                allTracks.addAll(c.getTracks());
            }
        }
        Map<String, WebPageFetcher.FetchedPage> effectiveFetched = fetchUncachedNativeEvidencePages(
            allTracks, artistHint, sessionFetchedPages, alreadyAttempted, MAX_NATIVE_DIRECT_VERIFY_PAGES);
        if (effectiveFetched.isEmpty()) return;

        boolean applyProbable = config == null || config.isOnlineCreditsApplyProbable();
        for (ReviewItem.OnlineCandidate c : parsed.candidates) {
            String albumHint = c.getAlbumArtist() != null && !c.getAlbumArtist().isBlank()
                ? c.getAlbumArtist() : nz(c.getArtist());
            if (c.getTracks() == null) continue;
            for (ReviewItem.OnlineTrack t : c.getTracks()) {
                if (t != null && t.getCreditDetail() != null) {
                    String trackHint = (t.getArtist() != null && !t.getArtist().isBlank()) ? t.getArtist() : albumHint;
                    CreditEvidenceVerifier.verifyTrack(t, trackHint, effectiveFetched, citationPoolByCanon, true, applyProbable);
                }
            }
        }
    }

    /** 仅从未缓存且未曾尝试直连的证据 URL 中按剩余预算执行直连正文复核，并记录失败尝试避免后续批次重复消耗配额。 */
    private Map<String, WebPageFetcher.FetchedPage> fetchUncachedNativeEvidencePages(
            List<ReviewItem.OnlineTrack> tracks,
            String artistHint,
            Map<String, WebPageFetcher.FetchedPage> sessionFetchedPages,
            Set<String> attemptedCanonUrls,
            int remainingBudget) throws InterruptedException {
        if (webPageFetcher == null || tracks == null || tracks.isEmpty() || remainingBudget <= 0) {
            return sessionFetchedPages == null ? Map.of() : sessionFetchedPages;
        }
        Map<String, String> urlsToFetch = new LinkedHashMap<>();
        for (ReviewItem.OnlineTrack t : tracks) {
            if (urlsToFetch.size() >= remainingBudget) break;
            ReviewItem.TrackCreditDetail d = t == null ? null : t.getCreditDetail();
            if (d == null) continue;
            collectEvidenceUrls(d.getLyricists(), urlsToFetch, attemptedCanonUrls, remainingBudget);
            collectEvidenceUrls(d.getComposers(), urlsToFetch, attemptedCanonUrls, remainingBudget);
            collectEvidenceUrls(d.getArrangers(), urlsToFetch, attemptedCanonUrls, remainingBudget);
        }
        Map<String, WebPageFetcher.FetchedPage> fetched = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : urlsToFetch.entrySet()) {
            checkInterrupted();
            if (attemptedCanonUrls != null) {
                attemptedCanonUrls.add(entry.getKey());
            }
            try {
                WebPageFetcher.FetchedPage p = webPageFetcher.fetchDirectOnly(entry.getValue(), artistHint);
                if (p != null && p.ok()) {
                    fetched.put(p.canonicalUrl(), p);
                    if (sessionFetchedPages != null) {
                        sessionFetchedPages.put(p.canonicalUrl(), p);
                    }
                }
            } catch (InterruptedException ie) {
                throw ie;
            } catch (Exception ignored) {
                // 免费直连复核失败时静默降级为原生服务端来源池核验，绝不阻塞主流程
            }
        }
        return (sessionFetchedPages != null && !sessionFetchedPages.isEmpty()) ? sessionFetchedPages : fetched;
    }

    private static void collectEvidenceUrls(ReviewItem.CreditFieldResult field,
                                            Map<String, String> out,
                                            Set<String> skipCanonUrls,
                                            int limit) {
        if (field == null || field.getEvidence() == null) return;
        for (ReviewItem.CreditEvidenceItem ev : field.getEvidence()) {
            if (out.size() >= limit) return;
            if (ev != null && ev.getUrl() != null && !ev.getUrl().isBlank()) {
                String canon = WebSearchClient.canonicalizeUrl(ev.getUrl());
                if (!canon.isEmpty()
                        && (skipCanonUrls == null || !skipCanonUrls.contains(canon))
                        && !out.containsKey(canon)) {
                    out.put(canon, ev.getUrl());
                }
            }
        }
    }

    private static ReviewItem.OnlineCandidate selectBestCandidate(List<ReviewItem.OnlineCandidate> candidates) {
        if (candidates == null || candidates.isEmpty()) return null;
        return candidates.stream()
            .max(Comparator
                .comparingLong((ReviewItem.OnlineCandidate c) -> c.getTracks() == null ? 0L
                    : c.getTracks().stream().filter(t -> t != null && t.getMatchedFilePath() != null
                        && t.getMatchConfidence() >= OnlineTrackMatcher.MIN_CONFIDENCE).count())
                .thenComparingDouble(ReviewItem.OnlineCandidate::getConfidence))
            .orElse(candidates.get(0));
    }

    private static boolean allTracksLackCredits(ReviewItem.OnlineCandidate candidate) {
        if (candidate == null || candidate.getTracks() == null || candidate.getTracks().isEmpty()) return false;
        for (ReviewItem.OnlineTrack t : candidate.getTracks()) {
            if (t == null) continue;
            if ((t.getComposers() != null && !t.getComposers().isEmpty())
                    || (t.getLyricists() != null && !t.getLyricists().isEmpty())
                    || (t.getArrangers() != null && !t.getArrangers().isEmpty())) {
                return false;
            }
            if (t.getCreditDetail() != null) {
                ReviewItem.TrackCreditDetail d = t.getCreditDetail();
                if (hasNonEmptyRole(d.getComposers()) || hasNonEmptyRole(d.getLyricists()) || hasNonEmptyRole(d.getArrangers())) {
                    return false;
                }
            }
        }
        return true;
    }

    private static boolean hasNonEmptyRole(ReviewItem.CreditFieldResult f) {
        if (f == null) return false;
        if (f.getStatus() == ReviewItem.CreditStatus.CONFLICT) return true;
        return f.getNames() != null && !f.getNames().isEmpty();
    }

    String buildNativeCreditsFollowUpPrompt(ReviewItem.OnlineCandidate candidate) {
        return buildNativeCreditsFollowUpPrompt(candidate, candidate == null ? List.of() : candidate.getTracks(),
            Map.of(), Map.of(), false);
    }

    String buildNativeCreditsFollowUpPrompt(ReviewItem.OnlineCandidate candidate,
                                            Map<String, MusicMetadata> mbExistingByPath,
                                            Map<String, MusicMetadata> localHintsByPath) {
        return buildNativeCreditsFollowUpPrompt(candidate, candidate == null ? List.of() : candidate.getTracks(),
            mbExistingByPath, localHintsByPath, false);
    }

    String buildNativeCreditsFollowUpPrompt(ReviewItem.OnlineCandidate candidate,
                                            List<ReviewItem.OnlineTrack> focusTracks,
                                            Map<String, MusicMetadata> mbExistingByPath,
                                            Map<String, MusicMetadata> localHintsByPath,
                                            boolean isBatchFollowUp) {
        boolean applyProbable = config == null || config.isOnlineCreditsApplyProbable();
        String albumArtist = candidate.getAlbumArtist() != null && !candidate.getAlbumArtist().isBlank()
            ? candidate.getAlbumArtist() : nz(candidate.getArtist());
        StringBuilder sb = new StringBuilder();
        if (isBatchFollowUp) {
            sb.append("Targeted per-track gap-fill: find the missing songwriter/composer/lyricist/arranger credits ONLY for the listed tracks below.\n")
              .append("IMPORTANT: Search EACH listed track INDIVIDUALLY using its own track artist and song title (e.g. \"<artist> <title> 作詞 作曲 編曲\" or \"<artist> <title> lyrics composer arranger\"), ")
              .append("instead of only searching the parent release title.\n");
        } else {
            sb.append("Find the track-level songwriter/composer/lyricist/arranger credits for this confirmed release.\n");
        }
        sb.append("ALBUM: ").append(nz(candidate.getTitle())).append('\n');
        if (candidate.getEdition() != null && !candidate.getEdition().isBlank()) {
            sb.append("EDITION / DISAMBIGUATION: ").append(candidate.getEdition().trim()).append('\n');
        }
        sb.append("ALBUM_ARTIST: ").append(albumArtist).append('\n')
          .append("RELEASE_DATE: ").append(nz(candidate.getReleaseDate())).append('\n');
        appendCreditsRegionPreference(sb);
        sb.append("TRACKS:\n");
        boolean hasHints = false;
        boolean hasLiveOrAcousticDisc = false;
        int i = 1;
        List<ReviewItem.OnlineTrack> tracksToList = focusTracks == null ? List.of() : focusTracks;
        for (ReviewItem.OnlineTrack t : tracksToList) {
            if (t == null) continue;
            sb.append(i++).append(". disc=").append(t.getDiscNo());
            if (t.getMediumTitle() != null && !t.getMediumTitle().isBlank()) {
                sb.append(" disc_title=\"").append(t.getMediumTitle().trim()).append('"');
                if (CreditEvidenceVerifier.isAltVersionTrack(t.getMediumTitle(), null)) {
                    hasLiveOrAcousticDisc = true;
                }
            }
            sb.append(" track=").append(t.getTrackNo())
              .append(" title=\"").append(nz(t.getTitle())).append('"');
            String trackArtist = (t.getArtist() != null && !t.getArtist().isBlank()) ? t.getArtist().trim() : albumArtist;
            if (!trackArtist.isBlank()) {
                sb.append(" artist=\"").append(trackArtist).append('"');
            }
            if (CreditEvidenceVerifier.isAltVersionTrack(t.getTitle(), null)) {
                hasLiveOrAcousticDisc = true;
            }
            String pathKey = t.getMatchedFilePath();
            MusicMetadata mbBase = (mbExistingByPath != null && pathKey != null) ? mbExistingByPath.get(pathKey) : null;
            if (mbBase != null) {
                List<String> present = new ArrayList<>(3);
                if (hasRole(mbBase.getComposers(), mbBase.getComposer())) present.add("composers");
                if (hasRole(mbBase.getLyricists(), mbBase.getLyricist())) present.add("lyricists");
                if (hasRole(mbBase.getArrangers(), mbBase.getArranger())) present.add("arrangers");
                if (!present.isEmpty()) {
                    sb.append(" already_in_musicbrainz=").append(present);
                }
            }
            if (isBatchFollowUp) {
                String confirmedSummary = formatConfirmedRolesSummary(t);
                if (!confirmedSummary.isEmpty()) {
                    sb.append(" current_credits={").append(confirmedSummary).append('}');
                }
                List<String> missingRoles = missingRequiredRolesForTrack(t, mbExistingByPath, applyProbable);
                if (!missingRoles.isEmpty()) {
                    sb.append(" still_missing_roles=").append(missingRoles);
                }
            }
            MusicMetadata localHint = (localHintsByPath != null && pathKey != null) ? localHintsByPath.get(pathKey) : null;
            if (localHint != null) {
                List<String> h = new ArrayList<>(3);
                if (hasRole(localHint.getComposers(), localHint.getComposer())) h.add("composers=" + joinRole(localHint.getComposers(), localHint.getComposer()));
                if (hasRole(localHint.getLyricists(), localHint.getLyricist())) h.add("lyricists=" + joinRole(localHint.getLyricists(), localHint.getLyricist()));
                if (hasRole(localHint.getArrangers(), localHint.getArranger())) h.add("arrangers=" + joinRole(localHint.getArrangers(), localHint.getArranger()));
                if (!h.isEmpty()) {
                    hasHints = true;
                    sb.append(" unverified_local_hints={").append(String.join("; ", h)).append("}");
                }
            }
            sb.append('\n');
        }
        if (hasLiveOrAcousticDisc) {
            sb.append("LIVE / ACOUSTIC / BONUS DISC RULE: Some listed tracks are live, acoustic, or alternate versions of existing songs. ")
              .append("Composers and lyricists belong to the original song Work — you MUST search each song individually (using its track artist + title), ")
              .append("fill composers.names and lyricists.names from authoritative original-song sources, and set version_match=\"original_only\" with status=\"probable\" ")
              .append("(NEVER leave names=[] when you found valid original-song evidence!). ")
              .append("Leave arrangers empty unless you find explicit arranger credits for THAT exact live/acoustic version (version_match=\"exact_version\").\n");
        }
        if (hasHints) {
            sb.append("NOTE: unverified_local_hints are clues from local audio file tags ONLY. Search public authoritative sources to verify them and return verbatim web evidence URLs/quotes; NEVER output a hint without real public web evidence.\n");
        }
        sb.append("Search official artist/label discography, press releases, lyric databases (Uta-Net/UtaTen/Lyrical Nonsense), YouTube descriptions, Wikipedia, and VGMdb/OTOTOY.\n")
          .append("Return ONLY JSON: {\"tracks\":[{\"disc\":number,\"track\":number,\"title\":string,\"version_type\":string,")
          .append("\"credit_detail\":{\"lyricists\":Field,\"composers\":Field,\"arrangers\":Field}}]}\n")
          .append("where Field={\"names\":[string],\"status\":\"verified|probable|conflict|not_found|not_searched\",")
          .append("\"evidence\":[{\"url\":string,\"source_type\":string,\"quote\":string,\"version_match\":\"exact_version|original_only|album_level_only|mismatch|unknown\"}],")
          .append("\"candidates\":[{\"names\":[string],\"urls\":[string],\"quotes\":[string]}],\"notes\":string|null}.\n")
          .append("Ensure every name in names[] literally appears in evidence[].quote, copy URLs verbatim from searched/opened pages, ")
          .append("and follow all anti-hallucination, Instrumental no-lyricist, Remix/Live arranger anti-inheritance, and Remixer!=Arranger rules.");
        return sb.toString();
    }

    private void appendCreditsRegionPreference(StringBuilder sb) {
        List<String> rawRegions = config == null ? null : config.getReleaseCountryPriority();
        if (rawRegions == null || rawRegions.isEmpty()) {
            return;
        }
        String primaryRegion = null;
        for (String region : rawRegions) {
            if (region == null) continue;
            String code = region.trim().toUpperCase(Locale.ROOT);
            if (!code.isEmpty() && !"XW".equals(code) && !"XE".equals(code)) {
                primaryRegion = code;
                break;
            }
        }
        if (primaryRegion != null) {
            sb.append("PREFERRED SOURCE LANGUAGE / REGION: ").append(primaryRegion)
              .append(" (").append(regionLanguageHint(primaryRegion)).append("). ")
              .append("Prefer searching authoritative sources written in this language so creator names and verbatim quotes match in native script; ")
              .append("if only a foreign/romanized source is available for a track, keep the source's exact attested spelling in names[] so it matches evidence[].quote.\n");
        }
    }

    private static boolean hasRole(List<String> list, String single) {
        if (list != null) {
            for (String s : list) {
                if (s != null && !s.isBlank()) return true;
            }
        }
        return single != null && !single.isBlank();
    }

    private static String joinRole(List<String> list, String single) {
        if (list != null && !list.isEmpty()) {
            return String.join(", ", list.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).toList());
        }
        return single == null ? "" : single.trim();
    }

    private static String formatConfirmedRolesSummary(ReviewItem.OnlineTrack t) {
        if (t == null || t.getCreditDetail() == null) return "";
        ReviewItem.TrackCreditDetail d = t.getCreditDetail();
        List<String> parts = new ArrayList<>(3);
        appendConfirmedRoleSummary(parts, "composers", d.getComposers());
        appendConfirmedRoleSummary(parts, "lyricists", d.getLyricists());
        appendConfirmedRoleSummary(parts, "arrangers", d.getArrangers());
        return String.join("; ", parts);
    }

    private static void appendConfirmedRoleSummary(List<String> parts, String role, ReviewItem.CreditFieldResult field) {
        if (field == null || field.getStatus() == null) return;
        if (field.getStatus() == ReviewItem.CreditStatus.VERIFIED && field.getNames() != null && !field.getNames().isEmpty()) {
            parts.add(role + "=VERIFIED:" + String.join(", ", field.getNames()));
        } else if (field.getStatus() == ReviewItem.CreditStatus.PROBABLE && field.getNames() != null && !field.getNames().isEmpty()) {
            parts.add(role + "=PROBABLE:" + String.join(", ", field.getNames()));
        } else if (field.getStatus() == ReviewItem.CreditStatus.CONFLICT) {
            parts.add(role + "=CONFLICT");
        }
    }

    /**
     * 将本批 Native 响应在暂存副本上完成确定性核验与免费直连正文复核后，再原子合并提交到目标曲目：
     * - 仅允许匹配本次请求的 {@code focusTracks}，拒收批次外曲目防止错写；
     * - 先解析生效版本类型（非 original 特殊/伴奏版本优先于 original），再执行直连正文复核，最后才合并；
     * - 合并后再按生效版本类型重跑护栏核验，防止跨轮版本切换放行不兼容的原版编曲或伴奏作词；
     * - 任一阶段收到中断信号直接抛出 {@link InterruptedException}，不污染目标曲目已有核验结果。
     */
    private boolean applyNativeCreditsFollowUp(ReviewItem.OnlineCandidate targetCandidate,
                                               List<ReviewItem.OnlineTrack> focusTracks,
                                               WebSearchClient.SearchResponse response,
                                               Map<String, WebSearchClient.Citation> citationPoolByCanon,
                                               Map<String, WebPageFetcher.FetchedPage> sessionFetchedPages,
                                               Set<String> attemptedDirectFetchCanon)
            throws InterruptedException {
        JsonObject json = LlmAlbumJudge.parseJsonObject(response.getText());
        if (json == null) return false;
        JsonArray tracksArr = arr(json, "tracks");
        if (tracksArr == null) {
            JsonArray cands = arr(json, "candidates");
            if (cands != null && cands.size() > 0 && cands.get(0).isJsonObject()) {
                tracksArr = arr(cands.get(0).getAsJsonObject(), "tracks");
            }
        }
        if (tracksArr == null || tracksArr.isEmpty()) return false;

        List<ReviewItem.OnlineTrack> allowedTargets = (focusTracks != null && !focusTracks.isEmpty())
            ? focusTracks : targetCandidate.getTracks();
        boolean applyProbable = config == null || config.isOnlineCreditsApplyProbable();
        String albumArtistHint = targetCandidate.getAlbumArtist() != null && !targetCandidate.getAlbumArtist().isBlank()
            ? targetCandidate.getAlbumArtist() : nz(targetCandidate.getArtist());

        // Stage 1: 在隔离 probe 上解析并做初步核验，收集待直连复核的证据 URL（此时绝不修改 target 曲目）
        record StagedIncoming(ReviewItem.OnlineTrack target, ReviewItem.OnlineTrack probe,
                              ReviewItem.TrackCreditDetail rawIncoming, String effectiveVersionType, String trackHint) {}
        List<StagedIncoming> staged = new ArrayList<>();
        Set<ReviewItem.OnlineTrack> seenTargets = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        Map<String, WebPageFetcher.FetchedPage> existingPages =
            sessionFetchedPages == null ? Map.of() : sessionFetchedPages;

        for (int i = 0; i < tracksArr.size(); i++) {
            JsonElement el = tracksArr.get(i);
            if (!el.isJsonObject()) continue;
            JsonObject to = el.getAsJsonObject();
            ReviewItem.OnlineTrack matched = matchCandidateTrack(to, allowedTargets, i);
            if (matched == null || !seenTargets.add(matched)) continue;
            ReviewItem.TrackCreditDetail rawIncoming = CreditEvidenceVerifier.parseCreditDetailJson(to);
            if (rawIncoming == null) continue;

            String existingVt = matched.getCreditDetail() != null ? matched.getCreditDetail().getVersionType() : null;
            String effectiveVt = resolveEffectiveVersionType(existingVt, rawIncoming.getVersionType());
            rawIncoming.setVersionType(effectiveVt);

            ReviewItem.OnlineTrack probe = new ReviewItem.OnlineTrack();
            probe.setTitle(matched.getTitle());
            probe.setMediumTitle(matched.getMediumTitle());
            probe.setArtist(matched.getArtist());
            probe.setCreditDetail(deepCopyCreditDetail(rawIncoming));
            String trackHint = (matched.getArtist() != null && !matched.getArtist().isBlank())
                ? matched.getArtist() : albumArtistHint;
            CreditEvidenceVerifier.verifyTrack(probe, trackHint, existingPages, citationPoolByCanon, true, applyProbable);
            staged.add(new StagedIncoming(matched, probe, rawIncoming, effectiveVt, trackHint));
        }
        if (staged.isEmpty()) {
            return false;
        }

        // Stage 2: 合并前先对本批新证据执行未缓存直连复核（受剩余预算与取消中断保护）
        int alreadyTried = attemptedDirectFetchCanon == null ? 0 : attemptedDirectFetchCanon.size();
        int remainingFetchBudget = Math.max(0, MAX_NATIVE_DIRECT_VERIFY_PAGES - alreadyTried);
        List<ReviewItem.OnlineTrack> probeTracks = staged.stream().map(StagedIncoming::probe).toList();
        Map<String, WebPageFetcher.FetchedPage> effectivePages = fetchUncachedNativeEvidencePages(
            probeTracks, albumArtistHint, sessionFetchedPages, attemptedDirectFetchCanon, remainingFetchBudget);
        checkInterrupted();

        // Stage 3: 用最终正文池重新核验每条 staged probe，并在隔离副本上执行合并与跨轮版本护栏复核
        record CommittedUpdate(ReviewItem.OnlineTrack target, ReviewItem.TrackCreditDetail mergedDetail) {}
        List<CommittedUpdate> readyToCommit = new ArrayList<>(staged.size());
        for (StagedIncoming item : staged) {
            checkInterrupted();
            ReviewItem.OnlineTrack finalProbe = new ReviewItem.OnlineTrack();
            finalProbe.setTitle(item.target().getTitle());
            finalProbe.setMediumTitle(item.target().getMediumTitle());
            finalProbe.setArtist(item.target().getArtist());
            finalProbe.setCreditDetail(deepCopyCreditDetail(item.rawIncoming()));
            CreditEvidenceVerifier.verifyTrack(
                finalProbe, item.trackHint(), effectivePages, citationPoolByCanon, true, applyProbable);

            ReviewItem.TrackCreditDetail verifiedIncoming = finalProbe.getCreditDetail();
            ReviewItem.TrackCreditDetail existingCopy = deepCopyCreditDetail(item.target().getCreditDetail());
            ReviewItem.TrackCreditDetail merged;
            if (existingCopy == null) {
                merged = verifiedIncoming;
            } else {
                merged = new ReviewItem.TrackCreditDetail();
                merged.setVersionType(item.effectiveVersionType());
                merged.setLyricists(CreditEvidenceVerifier.mergeFieldResults(existingCopy.getLyricists(), verifiedIncoming.getLyricists()));
                merged.setComposers(CreditEvidenceVerifier.mergeFieldResults(existingCopy.getComposers(), verifiedIncoming.getComposers()));
                merged.setArrangers(CreditEvidenceVerifier.mergeFieldResults(existingCopy.getArrangers(), verifiedIncoming.getArrangers()));
                // 若后续批次新发现了 live/acoustic/remix/instrumental 版本类型，必须在合并结果上重新应用版本/伴奏护栏
                ReviewItem.OnlineTrack mergedProbe = new ReviewItem.OnlineTrack();
                mergedProbe.setTitle(item.target().getTitle());
                mergedProbe.setMediumTitle(item.target().getMediumTitle());
                mergedProbe.setArtist(item.target().getArtist());
                mergedProbe.setCreditDetail(merged);
                CreditEvidenceVerifier.verifyTrack(
                    mergedProbe, item.trackHint(), effectivePages, citationPoolByCanon, true, applyProbable);
                merged = mergedProbe.getCreditDetail();
            }
            readyToCommit.add(new CommittedUpdate(item.target(), merged));
        }

        // Stage 4: 全部核验通过且未取消后一次性原子提交
        checkInterrupted();
        for (CommittedUpdate u : readyToCommit) {
            u.target().setCreditDetail(u.mergedDetail());
            CreditEvidenceVerifier.applyVerifiedCreditsToTrack(u.target(), applyProbable);
        }
        return !readyToCommit.isEmpty();
    }

    private static String resolveEffectiveVersionType(String existingVt, String incomingVt) {
        String a = normalizeVersionTypeToken(existingVt);
        String b = normalizeVersionTypeToken(incomingVt);
        if (isInstrumentalVersionToken(a) || isInstrumentalVersionToken(b)) {
            return isInstrumentalVersionToken(a) ? a : b;
        }
        if (isSpecializedNonOriginalVersion(a)) {
            return a;
        }
        if (isSpecializedNonOriginalVersion(b)) {
            return b;
        }
        if (!a.isEmpty() && !"original".equals(a)) return a;
        if (!b.isEmpty()) return b;
        return "original";
    }

    private static String normalizeVersionTypeToken(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean isInstrumentalVersionToken(String vt) {
        return "instrumental".equals(vt) || "karaoke".equals(vt);
    }

    private static boolean isSpecializedNonOriginalVersion(String vt) {
        return "remix".equals(vt) || "alternate_arrangement".equals(vt)
            || "live".equals(vt) || "acoustic".equals(vt);
    }

    private ReviewItem.TrackCreditDetail deepCopyCreditDetail(ReviewItem.TrackCreditDetail src) {
        if (src == null) return null;
        return gson.fromJson(gson.toJson(src), ReviewItem.TrackCreditDetail.class);
    }

    private static ReviewItem.OnlineTrack matchCandidateTrack(JsonObject to,
                                                              List<ReviewItem.OnlineTrack> tracks,
                                                              int fallbackIdx) {
        String title = to.has("title") && to.get("title").isJsonPrimitive() ? to.get("title").getAsString().trim() : null;
        if (to.has("track") && to.get("track").isJsonPrimitive()) {
            try {
                int tr = to.get("track").getAsInt();
                int dc = to.has("disc") && to.get("disc").isJsonPrimitive() ? to.get("disc").getAsInt() : 0;
                if (tr > 0) {
                    ReviewItem.OnlineTrack matched = null;
                    int hits = 0;
                    for (ReviewItem.OnlineTrack t : tracks) {
                        if (t.getTrackNo() == tr && (dc <= 0 || t.getDiscNo() <= 0 || t.getDiscNo() == dc)) {
                            if (title == null || title.isEmpty() || titlesCompatible(title, t.getTitle())) {
                                matched = t;
                                hits++;
                            }
                        }
                    }
                    if (hits == 1) return matched;
                }
            } catch (Exception ignored) {
            }
        }
        if (title != null && !title.isEmpty()) {
            String norm = normalizeTrackTitle(title);
            ReviewItem.OnlineTrack unique = null;
            int hits = 0;
            for (ReviewItem.OnlineTrack t : tracks) {
                if (t.getTitle() != null && normalizeTrackTitle(t.getTitle()).equals(norm)) {
                    unique = t;
                    hits++;
                }
            }
            if (hits == 1) return unique;
        }
        // 不再做无校验的位置兜底，避免错把其他曲目的幕后人员写入错误音轨
        return null;
    }

    private static boolean titlesCompatible(String a, String b) {
        String na = normalizeTrackTitle(a);
        String nb = normalizeTrackTitle(b);
        if (na.isEmpty() || nb.isEmpty()) return true;
        return na.equals(nb) || na.contains(nb) || nb.contains(na);
    }

    private static String normalizeTrackTitle(String s) {
        if (s == null) return "";
        return java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC)
            .toLowerCase(Locale.ROOT)
            .replaceAll("[\\s\\u3000\\p{Punct}]+", "");
    }

    private Map<String, MusicMetadata> collectExistingBaseCredits(ReviewItem item, List<File> files) {
        Map<String, MusicMetadata> byPath = new LinkedHashMap<>();
        Map<String, MusicMetadata> queuedByPath = new LinkedHashMap<>();
        if (item != null && item.getFiles() != null) {
            for (ReviewItem.FileEntry fe : item.getFiles()) {
                if (fe != null && fe.getOriginalPath() != null && fe.getMetadata() != null) {
                    queuedByPath.put(new File(fe.getOriginalPath()).getAbsolutePath(), fe.getMetadata());
                }
            }
        }
        if (files != null) {
            for (File f : files) {
                if (f == null) continue;
                String abs = f.getAbsolutePath();
                MusicMetadata local = tagWriter != null ? tagWriter.readTags(f) : null;
                MusicMetadata queued = queuedByPath.get(abs);
                MusicMetadata mb = MetadataUtils.extractQueuedMusicBrainzCredits(queued, local);
                MetadataUtils.ResolvedTrackCredits resolved = MetadataUtils.resolveOnlineTrackCredits(
                    null, mb, local, null, false, true);
                MusicMetadata merged = new MusicMetadata();
                MetadataUtils.applyResolvedTrackCredits(resolved, merged);
                byPath.put(abs, merged);
            }
        }
        return byPath;
    }

    /** 搜索返回时条目可能已被人工处理：只在仍待确认时写入，返回是否写入 */
    /** 搜索返回时条目可能已被人工处理：检查与写入在队列锁内一次完成，返回是否写入 */
    private boolean save(ReviewItem item,WebSearchClient.SearchResponse response,Parsed parsed,String hash){
        // 深拷贝：第二轮 merge / matchAll 会原地修改 parsed 里的候选和逐曲匹配，
        // 挂到队列条目上的对象图必须与之完全隔离，不能在锁外被改动
        List<ReviewItem.OnlineCandidate> candidates=deepCopy(parsed.candidates,ReviewItem.OnlineCandidate[].class);
        List<ReviewItem.OnlineEvidence> clues=deepCopy(parsed.clues,ReviewItem.OnlineEvidence[].class);
        String note=candidates.isEmpty()?"联网搜索未找到满足来源门槛的正式候选，已保存线索":"联网搜索完成，等待人工确认";
        long now=System.currentTimeMillis();
        boolean saved=reviewQueue.updatePending(item.getId(),target->{
            target.setOnlineCandidates(candidates);target.setOnlineClues(clues);target.setOnlineSearchedAt(now);
            target.setOnlineSearchProvider(response.getProvider());target.setOnlineSearchModel(response.getModel());target.setEvidenceHash(hash);target.setOnlineEvidenceStale(false);
            String existing=target.getResolutionNote();
            if(existing==null||existing.isBlank()||isOnlineSearchTemplate(existing))target.setResolutionNote(note);else appendResolutionNote(target,note);
            return true;
        });
        if(!saved)log.info("条目已被处理，丢弃联网搜索结果: {}",item.getFolderName());
        return saved;
    }
    static <T> List<T> deepCopy(List<T> source,Class<T[]> arrayType){
        if(source==null)return new ArrayList<>();
        Gson gson=new Gson();
        return new ArrayList<>(java.util.Arrays.asList(gson.fromJson(gson.toJson(source),arrayType)));
    }
    private boolean isOnlineSearchTemplate(String note){return note.startsWith("联网搜索完成")||note.startsWith("联网搜索未找到满足来源门槛");}
    private void appendResolutionNote(ReviewItem item,String note){String existing=item.getResolutionNote();item.setResolutionNote(existing==null||existing.isBlank()?note:existing+" | "+note);}
    private void merge(Parsed a, Parsed b) {
        Map<String, ReviewItem.OnlineCandidate> byKey = new LinkedHashMap<>();
        for (ReviewItem.OnlineCandidate c : a.candidates) {
            byKey.put(key(c), c);
        }
        boolean applyProbable = config == null || config.isOnlineCreditsApplyProbable();
        for (ReviewItem.OnlineCandidate incoming : b.candidates) {
            String k = key(incoming);
            ReviewItem.OnlineCandidate existing = byKey.get(k);
            if (existing == null) {
                if (a.candidates.size() < 5) {
                    a.candidates.add(incoming);
                    byKey.put(k, incoming);
                }
            } else {
                // 第二轮命中同一版本时合并新增来源与更优/冲突的逐曲幕后人员核验结果，避免丢弃次轮补充
                mergeCandidateSourcesAndCredits(existing, incoming, applyProbable);
            }
        }
    }

    private static void mergeCandidateSourcesAndCredits(ReviewItem.OnlineCandidate target,
                                                        ReviewItem.OnlineCandidate incoming,
                                                        boolean applyProbable) {
        if (incoming.getSources() != null) {
            Set<String> seen = new HashSet<>();
            for (ReviewItem.OnlineEvidence e : target.getSources()) {
                seen.add(WebSearchClient.canonicalizeUrl(e.getUrl()));
            }
            for (ReviewItem.OnlineEvidence e : incoming.getSources()) {
                String canon = WebSearchClient.canonicalizeUrl(e.getUrl());
                if (!canon.isEmpty() && seen.add(canon)) {
                    target.getSources().add(e);
                }
            }
        }
        if (target.getTracks() == null || incoming.getTracks() == null) return;
        for (ReviewItem.OnlineTrack incTrack : incoming.getTracks()) {
            if (incTrack == null || incTrack.getCreditDetail() == null) continue;
            ReviewItem.OnlineTrack matched = findMatchingTrackForMerge(target.getTracks(), incTrack);
            if (matched == null) continue;
            if (matched.getCreditDetail() == null) {
                matched.setCreditDetail(incTrack.getCreditDetail());
            } else {
                ReviewItem.TrackCreditDetail td = matched.getCreditDetail();
                ReviewItem.TrackCreditDetail id = incTrack.getCreditDetail();
                td.setLyricists(CreditEvidenceVerifier.mergeFieldResults(td.getLyricists(), id.getLyricists()));
                td.setComposers(CreditEvidenceVerifier.mergeFieldResults(td.getComposers(), id.getComposers()));
                td.setArrangers(CreditEvidenceVerifier.mergeFieldResults(td.getArrangers(), id.getArrangers()));
            }
            CreditEvidenceVerifier.applyVerifiedCreditsToTrack(matched, applyProbable);
        }
    }

    private static ReviewItem.OnlineTrack findMatchingTrackForMerge(List<ReviewItem.OnlineTrack> tracks,
                                                                    ReviewItem.OnlineTrack inc) {
        if (inc.getTrackNo() > 0) {
            ReviewItem.OnlineTrack hit = null;
            int count = 0;
            for (ReviewItem.OnlineTrack t : tracks) {
                if (t.getTrackNo() == inc.getTrackNo()
                        && (inc.getDiscNo() <= 0 || t.getDiscNo() <= 0 || t.getDiscNo() == inc.getDiscNo())
                        && titlesCompatible(t.getTitle(), inc.getTitle())) {
                    hit = t;
                    count++;
                }
            }
            if (count == 1) return hit;
        }
        String norm = normalizeTrackTitle(inc.getTitle());
        if (!norm.isEmpty()) {
            ReviewItem.OnlineTrack hit = null;
            int count = 0;
            for (ReviewItem.OnlineTrack t : tracks) {
                if (normalizeTrackTitle(t.getTitle()).equals(norm)) {
                    hit = t;
                    count++;
                }
            }
            if (count == 1) return hit;
        }
        return null;
    }
    private String key(ReviewItem.OnlineCandidate c){return (nz(c.getArtist())+"|"+nz(c.getTitle())+"|"+nz(c.getReleaseDate())+"|"+nz(c.getEdition())).toLowerCase(Locale.ROOT);}
    private void mergeEvidence(List<ReviewItem.OnlineEvidence> target,List<WebSearchClient.Citation> citations){Set<String> urls=new HashSet<>();for(ReviewItem.OnlineEvidence e:target)urls.add(WebSearchClient.canonicalizeUrl(e.getUrl()));for(ReviewItem.OnlineEvidence e:toEvidence(citations))if(urls.add(WebSearchClient.canonicalizeUrl(e.getUrl())))target.add(e);}
    private List<ReviewItem.OnlineEvidence> toEvidence(List<WebSearchClient.Citation> citations){List<ReviewItem.OnlineEvidence> out=new ArrayList<>();for(WebSearchClient.Citation c:citations){ReviewItem.OnlineEvidence e=new ReviewItem.OnlineEvidence();e.setUrl(c.getUrl());e.setDomain(c.getDomain());e.setTitle(c.getTitle());e.setSnippet(c.getSnippet());e.setRetrievedAt(c.getRetrievedAt());e.setReliability(c.getReliability());out.add(e);}return out;}
    private List<File> collect(File root)throws Exception{List<File> files=new ArrayList<>();if(root.isFile())files.add(root);else try(var s=Files.walk(root.toPath())){s.filter(Files::isRegularFile).map(java.nio.file.Path::toFile).filter(f->isAudio(f)).forEach(files::add);}files.sort(Comparator.comparing(File::getAbsolutePath));return files;}
    private boolean isAudio(File f){String n=f.getName().toLowerCase();for(String ext:config.getSupportedFormats())if(n.endsWith("."+ext.toLowerCase()))return true;return false;}
    /** 供人工确认阶段重算并比对，确保搜索后文件未被改动。必须与搜索时采用同一套收集语义。 */
    public String evidenceHashForFolder(File albumRoot)throws Exception{return evidenceHash(collect(albumRoot));}
    public String evidenceHash(List<File> files)throws Exception{MessageDigest md=MessageDigest.getInstance("SHA-256");for(File f:files){md.update(f.getAbsolutePath().getBytes(StandardCharsets.UTF_8));md.update(Long.toString(f.length()).getBytes());md.update(Long.toString(f.lastModified()).getBytes());MusicMetadata m=tagWriter.readTags(f);if(m!=null)md.update((nz(m.getTitle())+nz(m.getArtist())+nz(m.getAlbum())+nz(m.getTrackNo())+nz(m.getDiscNo())).getBytes(StandardCharsets.UTF_8));}StringBuilder sb=new StringBuilder();for(byte b:md.digest())sb.append(String.format("%02x",b));return sb.toString();}
    static int computeNativeAlbumSearchMaxTokens(int trackCount) {
        int safeCount = Math.max(1, trackCount);
        return Math.min(16384, 3000 + safeCount * 450);
    }

    static int computeNativeCreditsMaxTokens(int trackCount) {
        int safeCount = Math.max(1, trackCount);
        return Math.min(16384, 2500 + safeCount * 650);
    }

    private static int evidenceReliabilityRank(String rel) {
        if ("HIGH".equals(rel)) return 3;
        if ("MEDIUM".equals(rel)) return 2;
        return 1;
    }

    private static String sanitizeDiagValue(String raw, int maxLen) {
        if (raw == null) return "";
        String clean = NativeWebSearchClient.redactSecrets(raw)
            .replaceAll("[\\p{Cntrl}\\r\\n]+", " ")
            .replaceAll("\\s+", " ")
            .trim();
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen) + "...";
    }

    private static String buildPerUrlRejectionLog(ReviewItem.OnlineCandidate c,
                                                  List<String> declaredUrls,
                                                  Map<String, ReviewItem.OnlineEvidence> matchedByCanon,
                                                  Map<String, ReviewItem.OnlineEvidence> matchedByPlatformKey,
                                                  long highCount,
                                                  long mediumDomains) {
        List<String> perUrlDetails = new ArrayList<>(declaredUrls.size());
        for (String u : declaredUrls) {
            String canon = WebSearchClient.canonicalizeUrl(u);
            String pkey = WebSearchClient.platformEntityKey(u);
            ReviewItem.OnlineEvidence exact = canon.isEmpty() ? null : matchedByCanon.get(canon);
            ReviewItem.OnlineEvidence equiv = (exact == null && !pkey.isEmpty()) ? matchedByPlatformKey.get(pkey) : null;
            String safeUrl = sanitizeDiagValue(u, 180);
            if (exact != null) {
                perUrlDetails.add(safeUrl + "->MATCHED(" + exact.getReliability() + ")");
            } else if (equiv != null) {
                perUrlDetails.add(safeUrl + "->EQUIV(" + equiv.getReliability() + ","
                    + sanitizeDiagValue(equiv.getUrl(), 120) + ")");
            } else {
                perUrlDetails.add(safeUrl + "->NOT_IN_POOL");
            }
        }
        return "title=\"" + sanitizeDiagValue(c.getTitle(), 120) + '"'
            + ", declaredUrls=" + declaredUrls.size()
            + ", matchedInPool=" + c.getSources().size()
            + ", high=" + highCount
            + ", mediumDomains=" + mediumDomains
            + ", urls=" + perUrlDetails;
    }

    private static String buildCandidateRejectionSummary(ReviewItem.OnlineCandidate c,
                                                         List<String> declaredUrls,
                                                         Map<String, ReviewItem.OnlineEvidence> matchedByCanon,
                                                         Map<String, ReviewItem.OnlineEvidence> matchedByPlatformKey,
                                                         long highCount,
                                                         long mediumDomains) {
        List<String> unmatchedSamples = new ArrayList<>();
        for (String u : declaredUrls) {
            String canon = WebSearchClient.canonicalizeUrl(u);
            String pkey = WebSearchClient.platformEntityKey(u);
            boolean hit = (!canon.isEmpty() && matchedByCanon.containsKey(canon))
                || (!pkey.isEmpty() && matchedByPlatformKey.containsKey(pkey));
            if (!hit && unmatchedSamples.size() < 3) {
                unmatchedSamples.add(sanitizeDiagValue(u, 160));
            }
        }
        List<String> matchedSummary = new ArrayList<>();
        for (ReviewItem.OnlineEvidence e : c.getSources()) {
            if (matchedSummary.size() < 4) {
                String label = e.getDomain() != null && !e.getDomain().isBlank() ? e.getDomain() : e.getUrl();
                matchedSummary.add(sanitizeDiagValue(label, 120) + "(" + e.getReliability() + ")");
            }
        }
        StringBuilder sb = new StringBuilder();
        sb.append("title=\"").append(sanitizeDiagValue(c.getTitle(), 100)).append('"')
          .append(", declaredUrls=").append(declaredUrls.size())
          .append(", matchedInPool=").append(c.getSources().size())
          .append(", high=").append(highCount)
          .append(", mediumDomains=").append(mediumDomains);
        if (!matchedSummary.isEmpty()) {
            sb.append(", matched=").append(matchedSummary);
        }
        if (!unmatchedSamples.isEmpty()) {
            sb.append(", notInPool=").append(unmatchedSamples);
        }
        return sb.toString();
    }

    static class Parsed{boolean needsSecondRound;List<ReviewItem.OnlineCandidate> candidates=new ArrayList<>();List<ReviewItem.OnlineEvidence> clues=new ArrayList<>();List<String> rejectionSummaries=new ArrayList<>();}
    private List<String> strList(JsonObject o, String k) {
        if (o == null || !o.has(k) || !o.get(k).isJsonArray()) return List.of();
        List<String> out = new ArrayList<>();
        for (JsonElement el : o.getAsJsonArray(k)) {
            if (el != null && el.isJsonPrimitive() && el.getAsJsonPrimitive().isString()) {
                String value = el.getAsString().trim();
                if (!value.isEmpty()) out.add(value);
            }
        }
        return out;
    }
    private String str(JsonObject o,String k){return o.has(k)&&o.get(k).isJsonPrimitive()?o.get(k).getAsString():null;}private boolean bool(JsonObject o,String k){try{return o.has(k)&&o.get(k).getAsBoolean();}catch(Exception e){return false;}}private double number(JsonObject o,String k){try{return o.get(k).getAsDouble();}catch(Exception e){return 0;}}
    /** 兼容模型偶尔返回 85 而不是 0.85，同时挡住 NaN/Infinity 和越界值。 */
    private double normalizeConfidence(double value){if(!Double.isFinite(value))return 0;if(value>1&&value<=100)value/=100;return Math.max(0,Math.min(1,value));}
    private int integer(JsonObject o,String k){Integer i=integerNullable(o,k);return i==null?0:i;}private Integer integerNullable(JsonObject o,String k){try{return o.has(k)?o.get(k).getAsInt():null;}catch(Exception e){return null;}}private String nz(String s){return s==null?"":s;}
}
