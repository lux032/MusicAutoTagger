package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.service.llm.LlmArtistSplitter;
import com.lux032.musicautotagger.service.llm.LlmClient;
import com.lux032.musicautotagger.service.llm.TavilyWebSearchClient;
import com.lux032.musicautotagger.service.llm.WebPageFetcher;
import com.lux032.musicautotagger.service.llm.WebSearchClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class OnlineIdentificationServiceCreditsAndRegionTest {

    @TempDir Path dir;

    private MusicConfig config;
    private ReviewQueueService reviewQueue;
    private TagWriterService tagWriter;
    private OnlineIdentificationService service;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        config = ctor.newInstance();
        config.setReviewQueuePath(dir.resolve("review.json").toString());
        config.setReviewStagingDirectory(dir.resolve("staging").toString());
        reviewQueue = new ReviewQueueService(config);
        tagWriter = new TagWriterService(config);
        service = new OnlineIdentificationService(config, reviewQueue, tagWriter, null, null);
    }

    private WebPageFetcher offlineFetcher() {
        return new WebPageFetcher(config, null) {
            @Override
            public FetchedPage fetchDirectOnly(String rawUrl, String artistHint) {
                return FetchedPage.failed(
                    rawUrl,
                    WebSearchClient.SourceReliability.classifySourceType(rawUrl, artistHint),
                    "direct_http",
                    "offline_test_stub");
            }
        };
    }

    @Test
    void parsesTrackCreatorCreditsCleansDuplicatesAndHandlesOmittedFields() throws Exception {
        WebSearchClient.SearchResponse resp = new WebSearchClient.SearchResponse();
        resp.addCitation(WebSearchClient.Citation.of("https://vgmdb.net/album/12345", "Album Page", "credits"));
        resp.setText("""
            {
              "needs_second_round": false,
              "candidates": [
                {
                  "title": "Sample OST",
                  "artist": "梶浦由記",
                  "artists": ["梶浦由記"],
                  "album_artist": "梶浦由記",
                  "album_artists": ["梶浦由記"],
                  "release_date": "2026-01-01",
                  "country": "JP",
                  "confidence": 0.92,
                  "source_urls": ["https://vgmdb.net/album/12345"],
                  "tracks": [
                    {
                      "disc": 1,
                      "track": 1,
                      "title": "Track One",
                      "artist": "梶浦由記",
                      "artists": ["梶浦由記"],
                      "composers": [" 梶浦由記 ", "", "梶浦由記", "澤野弘之"],
                      "lyricists": ["  ", "梶浦由記", null, 123, true, {}],
                      "arrangers": ["森空青", "森空青"],
                      "duration": 240
                    },
                    {
                      "disc": 1,
                      "track": 2,
                      "title": "Track Two",
                      "artist": "梶浦由記",
                      "duration": 180
                    }
                  ]
                }
              ],
              "clues": []
            }
            """);

        OnlineIdentificationService.Parsed parsed = service.parse(resp);
        assertEquals(1, parsed.candidates.size());
        List<ReviewItem.OnlineTrack> tracks = parsed.candidates.get(0).getTracks();
        assertEquals(2, tracks.size());

        ReviewItem.OnlineTrack t1 = tracks.get(0);
        assertEquals(List.of("梶浦由記", "澤野弘之"), t1.getComposers());
        assertEquals(List.of("梶浦由記"), t1.getLyricists());
        assertEquals(List.of("森空青"), t1.getArrangers());

        ReviewItem.OnlineTrack t2 = tracks.get(1);
        assertNotNull(t2.getComposers());
        assertTrue(t2.getComposers().isEmpty());
        assertNotNull(t2.getLyricists());
        assertTrue(t2.getLyricists().isEmpty());
        assertNotNull(t2.getArrangers());
        assertTrue(t2.getArrangers().isEmpty());
    }

    @Test
    void promptsRespectReleaseCountryPriorityDynamicallyAndIncludeCreditGuardrails() throws Exception {
        Path albumDir = Files.createDirectory(dir.resolve("Yuki Kajiura - OST"));
        File f1 = Files.writeString(albumDir.resolve("01. Track.flac"), "dummy").toFile();

        // 1. 空配置：不附加地区本地化指令，但包含幕后人员 schema 与防幻觉规则
        config.setReleaseCountryPriority(List.of());
        String emptyPrompt = service.buildPrompt(albumDir.toFile(), List.of(f1), List.of(240), false);
        assertFalse(emptyPrompt.contains("PREFERRED RELEASE REGIONS"));
        assertTrue(emptyPrompt.contains("\"composers\":[string]"));
        assertTrue(emptyPrompt.contains("\"lyricists\":[string]"));
        assertTrue(emptyPrompt.contains("\"arrangers\":[string]"));
        assertTrue(emptyPrompt.contains("NEVER infer or assume the performer/artist/album_artist is the composer, lyricist, or arranger"));

        // 2. 单地区 JP：动态生效，注入日文偏好、允许转换、保留拉丁艺名与欧美艺人、保持官方曲名
        config.setReleaseCountryPriority(List.of("jp"));
        String jpPrompt = service.buildPrompt(albumDir.toFile(), List.of(f1), List.of(240), false);
        assertTrue(jpPrompt.contains("PREFERRED RELEASE REGIONS (priority order): JP"));
        assertTrue(jpPrompt.contains("Primary naming region: JP (Japanese / 日本語 (Kanji & Kana))"));
        assertTrue(jpPrompt.contains("YOASOBI"));
        assertTrue(jpPrompt.contains("Taylor Swift"));
        assertTrue(jpPrompt.contains("do not freely translate track titles"));

        // 3. 多地区 XW, JP, US：跳过通用 XW，选 JP 作为主本地化地区，同时在 missing-tracks prompt 中同样生效
        config.setReleaseCountryPriority(List.of("XW", "JP", "US"));
        ReviewItem item = new ReviewItem();
        ReviewItem.MissingTracks missing = new ReviewItem.MissingTracks();
        missing.setAlbumTitle("OST");
        missing.setAlbumArtist("Yuki Kajiura");
        missing.setReleaseTrackCount(1);
        item.setMissingTracks(missing);
        String missingPrompt = service.buildMissingTracksPrompt(item, albumDir.toFile(), List.of(f1), List.of(240));
        assertTrue(missingPrompt.contains("PREFERRED RELEASE REGIONS (priority order): XW, JP, US"));
        assertTrue(missingPrompt.contains("Primary naming region: JP"));
    }

    @Test
    void tavilyQueryPromptReceivesPreferredReleaseRegionsAndNativeGuidance() throws Exception {
        AtomicReference<String> capturedSystem = new AtomicReference<>();
        AtomicReference<String> capturedUser = new AtomicReference<>();
        LlmClient stubLlm = new LlmClient(config) {
            @Override
            public LlmResponse complete(String systemPrompt, String userPrompt, int maxTokens) {
                capturedSystem.set(systemPrompt);
                capturedUser.set(userPrompt);
                return new LlmResponse("{\"queries\":[\"梶浦由記 OST 作詞 作曲 編曲\"]}", "stub-model", "stub");
            }
        };
        TavilyWebSearchClient tavily = new TavilyWebSearchClient(config, stubLlm);
        config.setReleaseCountryPriority(List.of("JP", "US"));
        Path albumDir = Files.createDirectory(dir.resolve("AlbumForTavily"));
        File f1 = Files.writeString(albumDir.resolve("01. Song.flac"), "dummy").toFile();
        String prompt = service.buildPrompt(albumDir.toFile(), List.of(f1), List.of(200), false);

        Method generateQueries = TavilyWebSearchClient.class.getDeclaredMethod("generateQueries", String.class);
        generateQueries.setAccessible(true);
        @SuppressWarnings("unchecked")
        List<String> queries = (List<String>) generateQueries.invoke(tavily, prompt);

        assertEquals(List.of("梶浦由記 OST 作詞 作曲 編曲"), queries);
        assertNotNull(capturedSystem.get());
        assertTrue(capturedSystem.get().contains("PREFERRED RELEASE REGIONS"));
        assertTrue(capturedSystem.get().contains("track credits"));
        assertNotNull(capturedUser.get());
        assertTrue(capturedUser.get().contains("PREFERRED RELEASE REGIONS (priority order): JP, US"));
    }

    @Test
    void matchesCanonicalSourceUrlsAndRejectsFabricatedUrlsNotInPool() throws Exception {
        WebSearchClient.SearchResponse resp = new WebSearchClient.SearchResponse();
        // 模拟原生 /v1/responses 动作池返回带追踪参数与尾斜杠的 URL
        resp.addCitation(WebSearchClient.Citation.of(
            "https://music.apple.com/jp/album/vampy-ep/6833337851/?utm_source=openai", "Apple Music", null, false));
        resp.addCitation(WebSearchClient.Citation.of(
            "https://ototoy.jp/_/default/p/2319747/", "OTOTOY", null, true));
        resp.setText("""
            {
              "needs_second_round": false,
              "candidates": [
                {
                  "title": "VAMPY",
                  "artist": "HIMEHINA",
                  "release_date": "2026-11-27",
                  "confidence": 0.95,
                  "source_urls": [
                    "https://music.apple.com/jp/album/vampy-ep/6833337851",
                    "https://musicbrainz.org/release/fabricated-id"
                  ],
                  "tracks": [{"disc": 1, "track": 1, "title": "VAMPY", "artist": "HIMEHINA"}]
                },
                {
                  "title": "Fabricated Only",
                  "artist": "Nobody",
                  "confidence": 0.99,
                  "source_urls": ["https://musicbrainz.org/release/not-in-pool"],
                  "tracks": []
                }
              ]
            }
            """);

        OnlineIdentificationService.Parsed parsed = service.parse(resp);
        assertEquals(1, parsed.candidates.size());
        ReviewItem.OnlineCandidate accepted = parsed.candidates.get(0);
        assertEquals("VAMPY", accepted.getTitle());
        // 只保留在来源池中规范化命中的 Apple Music，捏造的 MusicBrainz URL 必须被过滤
        assertEquals(1, accepted.getSources().size());
        assertEquals("https://music.apple.com/jp/album/vampy-ep/6833337851/", accepted.getSources().get(0).getUrl());
    }

    @Test
    void nativeSearchParsesAndVerifiesStructuredCreditDetailAndTriggersTavilyEnrichmentInTavilyMode() throws Exception {
        // 1. 原生模式：单轮直接产出结构化 credit_detail，走 CreditEvidenceVerifier 与免费直连复核
        WebSearchClient.SearchResponse nativeResp = new WebSearchClient.SearchResponse();
        nativeResp.setProvider("openai-compatible");
        nativeResp.setModel("gpt-6-luna");
        nativeResp.addCitation(WebSearchClient.Citation.of("https://ototoy.jp/_/default/p/2319747/", "OTOTOY VAMPY", "", true));
        nativeResp.addCitation(WebSearchClient.Citation.of("https://himehina.jp/discography/vampy?utm_source=openai", "HIMEHINA Official", "", true));
        nativeResp.setText("""
            {
              "needs_second_round": false,
              "candidates": [{
                "title": "VAMPY",
                "artist": "HIMEHINA",
                "album_artist": "HIMEHINA",
                "release_date": "2026-11-27",
                "confidence": 0.95,
                "source_urls": ["https://ototoy.jp/_/default/p/2319747", "https://himehina.jp/discography/vampy"],
                "tracks": [
                  {
                    "disc": 1, "track": 1, "title": "VAMPY", "artist": "HIMEHINA",
                    "version_type": "original",
                    "credit_detail": {
                      "lyricists": {"names": ["Gohgo"], "status": "verified", "evidence": [{"url": "https://himehina.jp/discography/vampy", "source_type": "artist_official", "quote": "作詞：Gohgo", "version_match": "exact_version"}]},
                      "composers": {"names": ["Soma Genda"], "status": "verified", "evidence": [{"url": "https://himehina.jp/discography/vampy", "source_type": "artist_official", "quote": "作曲：Soma Genda", "version_match": "exact_version"}]},
                      "arrangers": {"names": ["Fake Name"], "status": "verified", "evidence": [{"url": "https://fabricated.example.com/fake", "source_type": "artist_official", "quote": "編曲：Fake Name", "version_match": "exact_version"}]}
                    }
                  },
                  {
                    "disc": 1, "track": 2, "title": "VAMPY (Latin Night Version)", "artist": "HIMEHINA",
                    "version_type": "alternate_arrangement",
                    "credit_detail": {
                      "lyricists": {"names": ["Gohgo"], "status": "verified", "evidence": [{"url": "https://himehina.jp/discography/vampy", "source_type": "artist_official", "quote": "作詞：Gohgo", "version_match": "original_only"}]},
                      "composers": {"names": ["Soma Genda"], "status": "verified", "evidence": [{"url": "https://himehina.jp/discography/vampy", "source_type": "artist_official", "quote": "作曲：Soma Genda", "version_match": "original_only"}]},
                      "arrangers": {"names": ["Soma Genda"], "status": "verified", "evidence": [{"url": "https://himehina.jp/discography/vampy", "source_type": "artist_official", "quote": "編曲：Soma Genda", "version_match": "original_only"}]}
                    }
                  }
                ]
              }]
            }
            """);

        OnlineIdentificationService.Parsed parsed = service.parse(nativeResp);
        assertEquals(1, parsed.candidates.size());
        ReviewItem.OnlineTrack t1 = parsed.candidates.get(0).getTracks().get(0);
        assertEquals(ReviewItem.CreditStatus.VERIFIED, t1.getCreditDetail().getLyricists().getStatus());
        assertEquals(List.of("Gohgo"), t1.getLyricists());
        assertEquals(ReviewItem.CreditStatus.NOT_FOUND, t1.getCreditDetail().getArrangers().getStatus(),
            "Fabricated evidence URL must be rejected");
        assertTrue(t1.getArrangers().isEmpty());

        ReviewItem.OnlineTrack t2 = parsed.candidates.get(0).getTracks().get(1);
        assertEquals(ReviewItem.CreditStatus.PROBABLE, t2.getCreditDetail().getLyricists().getStatus());
        assertEquals(ReviewItem.CreditStatus.NOT_FOUND, t2.getCreditDetail().getArrangers().getStatus(),
            "Alt version must not inherit original arranger");
        assertTrue(t2.getArrangers().isEmpty());

        // 2. Tavily 模式：首轮匹配后触发 TrackCreditEnrichmentService 并安全深拷贝落盘
        Path albumDir = Files.createDirectory(dir.resolve("HIMEHINA - VAMPY"));
        Files.writeString(albumDir.resolve("01. VAMPY.flac"), "dummy");

        WebSearchClient stubTavilySearch = new WebSearchClient() {
            @Override public String name() { return "tavily"; }
            @Override public boolean hasEnabledEndpoint() { return true; }
            @Override
            public SearchResponse search(String systemPrompt, String userPrompt) {
                SearchResponse r = new SearchResponse();
                r.setProvider("tavily+stub");
                r.setModel("stub");
                r.addCitation(Citation.of("https://ototoy.jp/_/default/p/2319747/", "OTOTOY VAMPY", "VAMPY"));
                r.setText("""
                    {"needs_second_round":false,"candidates":[{
                      "title":"VAMPY","artist":"HIMEHINA","album_artist":"HIMEHINA","release_date":"2026-11-27",
                      "confidence":0.9,"source_urls":["https://ototoy.jp/_/default/p/2319747/"],
                      "tracks":[{"disc":1,"track":1,"title":"VAMPY","artist":"HIMEHINA"}]
                    }]}
                    """);
                return r;
            }
        };

        AtomicReference<Boolean> enrichmentTriggered = new AtomicReference<>(false);
        com.lux032.musicautotagger.service.llm.TrackCreditEnrichmentService stubEnricher =
            new com.lux032.musicautotagger.service.llm.TrackCreditEnrichmentService(config, null, null, null) {
                @Override
                public EnrichmentSummary enrich(ReviewItem.OnlineCandidate candidate,
                                                java.util.Map<String, com.lux032.musicautotagger.model.MusicMetadata> existing,
                                                WebSearchClient.ProgressListener progress) {
                    enrichmentTriggered.set(true);
                    ReviewItem.OnlineTrack tr = candidate.getTracks().get(0);
                    ReviewItem.TrackCreditDetail d = new ReviewItem.TrackCreditDetail();
                    d.setVersionType("original");
                    ReviewItem.CreditFieldResult comp = new ReviewItem.CreditFieldResult();
                    comp.setStatus(ReviewItem.CreditStatus.VERIFIED);
                    comp.setNames(List.of("Soma Genda"));
                    d.setComposers(comp);
                    tr.setCreditDetail(d);
                    tr.setComposers(List.of("Soma Genda"));
                    return new EnrichmentSummary(1, 1, 0, null, List.of(), false);
                }
            };

        config.setOnlineCreditsEnrichEnabled(true);
        try (OnlineIdentificationService tavilySvc = new OnlineIdentificationService(
                config, reviewQueue, tagWriter, null, null, stubTavilySearch, null, stubEnricher)) {
            ReviewItem savedItem = tavilySvc.search(albumDir.toFile(), "MANUAL", false);
            assertTrue(enrichmentTriggered.get(), "Tavily mode must invoke TrackCreditEnrichmentService");
            ReviewItem reloaded = reviewQueue.get(savedItem.getId());
            assertNotNull(reloaded);
            assertEquals(1, reloaded.getOnlineCandidates().size());
            ReviewItem.OnlineTrack persistedTrack = reloaded.getOnlineCandidates().get(0).getTracks().get(0);
            assertEquals(List.of("Soma Genda"), persistedTrack.getComposers());
            assertNotNull(persistedTrack.getCreditDetail());
            assertEquals(ReviewItem.CreditStatus.VERIFIED, persistedTrack.getCreditDetail().getComposers().getStatus());
        }
    }

    @Test
    void freshFlatCreditsWithoutCreditDetailCannotBypassApplyProbableOrGuardrails() throws Exception {
        config.setOnlineCreditsApplyProbable(false);
        WebSearchClient.SearchResponse resp = new WebSearchClient.SearchResponse();
        resp.addCitation(WebSearchClient.Citation.of("https://vgmdb.net/album/99999", "Album", "credits"));
        resp.setText("""
            {
              "needs_second_round": false,
              "candidates": [{
                "title": "Flat Fallback EP",
                "artist": "HIMEHINA",
                "confidence": 0.9,
                "source_urls": ["https://vgmdb.net/album/99999"],
                "tracks": [
                  {"disc": 1, "track": 1, "title": "Main Song", "composers": ["Hallucinated Composer"]},
                  {"disc": 1, "track": 2, "title": "Main Song (Instrumental)", "lyricists": ["Wrong Lyricist"]},
                  {"disc": 1, "track": 3, "title": "Main Song (Remix)", "arrangers": ["Original Arranger"]}
                ]
              }]
            }
            """);

        OnlineIdentificationService.Parsed parsed = service.parse(resp);
        assertEquals(1, parsed.candidates.size());
        List<ReviewItem.OnlineTrack> tracks = parsed.candidates.get(0).getTracks();
        // applyProbable=false 时，无 credit_detail 的扁平作曲不得进入默认数组
        assertNotNull(tracks.get(0).getCreditDetail());
        assertEquals(ReviewItem.CreditStatus.PROBABLE, tracks.get(0).getCreditDetail().getComposers().getStatus());
        assertTrue(tracks.get(0).getComposers().isEmpty());
        // 伴奏作词与 Remix 编曲必须直接降为 NOT_FOUND
        assertEquals(ReviewItem.CreditStatus.NOT_FOUND, tracks.get(1).getCreditDetail().getLyricists().getStatus());
        assertTrue(tracks.get(1).getLyricists().isEmpty());
        assertEquals(ReviewItem.CreditStatus.NOT_FOUND, tracks.get(2).getCreditDetail().getArrangers().getStatus());
        assertTrue(tracks.get(2).getArrangers().isEmpty());
    }

    @Test
    void acceptsOfficialLabelAsHighAndMatchesCrossRegionAppleMusicWhileRejectingWrongEntityId() throws Exception {
        WebSearchClient.SearchResponse resp = new WebSearchClient.SearchResponse();
        resp.addCitation(WebSearchClient.Citation.of(
            "https://music.apple.com/us/album/tribute-to-khaos/6850084964", null, null, false));
        resp.addCitation(WebSearchClient.Citation.of(
            "https://www.sonymusic.co.jp/artist/tk_from_sigure/discography/AIXX03058B00Z", null, null, true));
        resp.setText("""
            {
              "needs_second_round": false,
              "candidates": [
                {
                  "title": "Tribute to Khaos (Sony Label Official)",
                  "artist": "Various Artists",
                  "confidence": 0.95,
                  "source_urls": ["https://www.sonymusic.co.jp/artist/tk_from_sigure/discography/AIXX03058B00Z"],
                  "tracks": [{"disc": 1, "track": 1, "title": "first death", "artist": "ano"}]
                },
                {
                  "title": "Tribute to Khaos (Cross-Region Apple)",
                  "artist": "Various Artists",
                  "confidence": 0.93,
                  "source_urls": ["https://music.apple.com/jp/album/tribute-to-khaos/6850084964"],
                  "tracks": [{"disc": 1, "track": 1, "title": "first death", "artist": "ano"}]
                },
                {
                  "title": "Tribute to Khaos (Wrong Apple ID)",
                  "artist": "Various Artists",
                  "confidence": 0.99,
                  "source_urls": ["https://music.apple.com/jp/album/tribute-to-khaos/9999999999"],
                  "tracks": [{"disc": 1, "track": 1, "title": "first death", "artist": "ano"}]
                }
              ]
            }
            """);

        OnlineIdentificationService.Parsed parsed = service.parse(resp);
        assertEquals(2, parsed.candidates.size());
        assertEquals("Tribute to Khaos (Sony Label Official)", parsed.candidates.get(0).getTitle());
        assertEquals("HIGH", parsed.candidates.get(0).getSources().get(0).getReliability());

        assertEquals("Tribute to Khaos (Cross-Region Apple)", parsed.candidates.get(1).getTitle());
        assertEquals("https://music.apple.com/us/album/tribute-to-khaos/6850084964",
            parsed.candidates.get(1).getSources().get(0).getUrl(),
            "Must bind to the real server-pool evidence URL on platform entity equivalence match");

        // 第 3 个捏造 ID 的候选必须被拒并留下诊断摘要
        assertEquals(1, parsed.rejectionSummaries.size());
        assertTrue(parsed.rejectionSummaries.get(0).contains("Wrong Apple ID"));
        assertTrue(parsed.rejectionSummaries.get(0).contains("notInPool"));
    }

    @Test
    void injectsFirstRoundRejectionReasonsIntoSecondRoundPromptAndScalesNativeMaxTokens() throws Exception {
        Path albumDir = Files.createDirectory(dir.resolve("Various - Tribute to Khaos"));
        for (int i = 1; i <= 13; i++) {
            Files.writeString(albumDir.resolve(String.format("%02d. Track %d.flac", i, i)), "dummy");
        }
        java.util.List<String> prompts = new java.util.ArrayList<>();
        java.util.List<Integer> maxTokenOverrides = new java.util.ArrayList<>();
        WebSearchClient stubNative = new WebSearchClient() {
            @Override public String name() { return "native"; }
            @Override public boolean hasEnabledEndpoint() { return true; }
            @Override public SearchResponse search(String systemPrompt, String userPrompt) {
                return search(systemPrompt, userPrompt, null, 0);
            }
            @Override
            public SearchResponse search(String systemPrompt, String userPrompt, ProgressListener progress, int maxOutputTokensOverride) {
                prompts.add(userPrompt);
                maxTokenOverrides.add(maxOutputTokensOverride);
                SearchResponse r = new SearchResponse();
                r.setProvider("openai");
                r.setModel("gpt-6-luna");
                if (prompts.size() == 1) {
                    r.addCitation(Citation.of("https://random-blog.example.org/khaos", "Blog", null));
                    r.setText("""
                        {"needs_second_round":true,"candidates":[{
                          "title":"Tribute to Khaos","artist":"Various Artists","confidence":0.8,
                          "source_urls":["https://random-blog.example.org/khaos"],"tracks":[]
                        }]}
                        """);
                } else {
                    r.addCitation(Citation.of("https://www.sonymusic.co.jp/artist/tk_from_sigure/discography/AIXX03058B00Z", "Sony", null, true));
                    r.setText("""
                        {"needs_second_round":false,"candidates":[{
                          "title":"Tribute to Khaos","artist":"Various Artists","confidence":0.95,
                          "source_urls":["https://www.sonymusic.co.jp/artist/tk_from_sigure/discography/AIXX03058B00Z"],
                          "tracks":[{"disc":1,"track":1,"title":"Track 1","artist":"ano"}]
                        }]}
                        """);
                }
                return r;
            }
        };

        config.setOnlineCreditsEnrichEnabled(false);
        try (OnlineIdentificationService nativeSvc = new OnlineIdentificationService(
                config, reviewQueue, tagWriter, null, null, stubNative, offlineFetcher(), null)) {
            ReviewItem saved = nativeSvc.search(albumDir.toFile(), "MANUAL", false);
            assertEquals(2, prompts.size());
            assertTrue(prompts.get(1).contains("FIRST ROUND CANDIDATE REJECTION REASONS"),
                "Round 2 prompt must explain why round 1 candidate failed threshold");
            assertTrue(prompts.get(1).contains("random-blog.example.org(LOW)"));
            assertTrue(maxTokenOverrides.get(0) >= 8850,
                "13-track album must dynamically lift native max_output_tokens well above 4000");
            ReviewItem reloaded = reviewQueue.get(saved.getId());
            assertEquals(1, reloaded.getOnlineCandidates().size());
        }
    }

    @Test
    void nativeCreditsEnrichmentBatchesMissingTracksAcrossFollowUpRoundsAndHonorsInterruption() throws Exception {
        config.setOnlineCreditsMaxFollowUpRounds(2);
        config.setOnlineCreditsMaxSearchCalls(6);
        config.setOnlineCreditsApplyProbable(true);

        ReviewItem.OnlineCandidate candidate = new ReviewItem.OnlineCandidate();
        candidate.setTitle("だって僕は");
        candidate.setEdition("完全生産限定盤");
        candidate.setAlbumArtist("星街すいせい");
        candidate.setReleaseDate("2026-12-09");
        List<ReviewItem.OnlineTrack> tracks = new java.util.ArrayList<>();
        String[] titles = {"もうどうなってもいいや", "ビビデバ", "月に向かって撃て", "綺麗事", "ムーンライト", "Stellar Stellar"};
        for (int i = 0; i < titles.length; i++) {
            ReviewItem.OnlineTrack tr = new ReviewItem.OnlineTrack();
            tr.setDiscNo(2);
            tr.setTrackNo(i + 1);
            tr.setMediumTitle("8TH ANNIVERSARY ACOUSTIC LIVE");
            tr.setTitle(titles[i]);
            tr.setArtist("星街すいせい");
            tr.setMatchedFilePath("2:" + (i + 1));
            tr.setMatchConfidence(1.0);
            tracks.add(tr);
        }
        candidate.setTracks(tracks);

        java.util.List<String> prompts = new java.util.ArrayList<>();
        java.util.List<String> stages = new java.util.ArrayList<>();
        WebSearchClient stubNative = new WebSearchClient() {
            @Override public boolean hasEnabledEndpoint() { return true; }
            @Override public String name() { return "native"; }
            @Override public SearchResponse search(String sys, String usr) throws LlmClient.LlmException { return search(sys, usr, null, 0); }
            @Override
            public SearchResponse search(String sys, String usr, ProgressListener progress, int maxTokens) {
                int call = prompts.size() + 1;
                prompts.add(usr);
                if (progress != null) progress.onProgress("NATIVE_SEARCH", 1, 1, call, "gpt-6-luna");
                SearchResponse r = new SearchResponse();
                r.setProvider("openai");
                r.setModel("gpt-6-luna");
                String u = "https://www.uta-net.com/song/10000" + call + "/";
                r.addCitation(Citation.of(u, "Uta-Net", null, true));
                if (call == 1) {
                    // 首轮仅找到第 3 首，剩余 5 首进入分批补漏（4 + 1）
                    r.setText("""
                        {"tracks":[
                          {"disc":2,"track":3,"title":"月に向かって撃て","version_type":"live","credit_detail":{
                            "composers":{"names":["岩見 陸"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100001/","quote":"作曲: 岩見 陸","version_match":"original_only"}]},
                            "lyricists":{"names":["ナナホシ管弦楽団"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100001/","quote":"作詞: ナナホシ管弦楽団","version_match":"original_only"}]}
                          }}
                        ]}
                        """);
                } else if (call == 2) {
                    // Round 1 Batch 1 (前 4 首剩余曲目: track 1, 2, 4, 5)
                    r.setText("""
                        {"tracks":[
                          {"disc":2,"track":1,"title":"もうどうなってもいいや","version_type":"live","credit_detail":{
                            "composers":{"names":["TAKU INOUE"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作曲: TAKU INOUE","version_match":"original_only"}]},
                            "lyricists":{"names":["星街すいせい"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作詞: 星街すいせい","version_match":"original_only"}]}
                          }},
                          {"disc":2,"track":2,"title":"ビビデバ","version_type":"live","credit_detail":{
                            "composers":{"names":["ツミキ"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作曲: ツミキ","version_match":"original_only"}]},
                            "lyricists":{"names":["ツミキ"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作詞: ツミキ","version_match":"original_only"}]}
                          }},
                          {"disc":2,"track":4,"title":"綺麗事","version_type":"live","credit_detail":{
                            "composers":{"names":["星街すいせい"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作曲: 星街すいせい","version_match":"original_only"}]},
                            "lyricists":{"names":["星街すいせい"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作詞: 星街すいせい","version_match":"original_only"}]}
                          }},
                          {"disc":2,"track":5,"title":"ムーンライト","version_type":"live","credit_detail":{
                            "composers":{"names":["なとり"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作曲: なとり","version_match":"original_only"}]},
                            "lyricists":{"names":["なとり"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100002/","quote":"作詞: なとり","version_match":"original_only"}]}
                          }}
                        ]}
                        """);
                } else {
                    // Round 1 Batch 2 (第 5 首剩余曲目: track 6 Stellar Stellar)
                    r.setText("""
                        {"tracks":[
                          {"disc":2,"track":6,"title":"Stellar Stellar","version_type":"live","credit_detail":{
                            "composers":{"names":["TAKU INOUE"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100003/","quote":"作曲: TAKU INOUE","version_match":"original_only"}]},
                            "lyricists":{"names":["星街すいせい"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/100003/","quote":"作詞: 星街すいせい","version_match":"original_only"}]}
                          }}
                        ]}
                        """);
                }
                return r;
            }
        };

        try (OnlineIdentificationService nativeSvc = new OnlineIdentificationService(
                config, reviewQueue, tagWriter, null, null, stubNative, offlineFetcher(), null)) {
            var res = nativeSvc.enrichCreditsForKnownRelease(candidate, java.util.Map.of(), java.util.Map.of(),
                (stage, cur, tot, cit, det) -> stages.add(stage));
            assertFalse(res.interrupted());
            assertEquals(3, prompts.size(), "Round 0 (6首) + Round 1 Batch 1 (4首) + Round 1 Batch 2 (1首)，满足后早停");
            assertTrue(prompts.get(1).contains("Targeted per-track gap-fill"));
            assertFalse(prompts.get(1).contains("月に向かって撃て"), "已满足曲目不得重复出现在补漏批次中");
            assertTrue(prompts.get(2).contains("Stellar Stellar"));
            assertTrue(stages.contains("CREDITS_GAP_FILL"));
            assertTrue(stages.contains("CREDITS_NATIVE_SEARCH"));

            // 验证全部 6 首曲目的词曲均完整保留合并，且首轮结果未被后续批次覆盖
            assertEquals(List.of("TAKU INOUE"), candidate.getTracks().get(0).getComposers());
            assertEquals(List.of("ツミキ"), candidate.getTracks().get(1).getComposers());
            assertEquals(List.of("岩見 陸"), candidate.getTracks().get(2).getComposers());
            assertEquals(List.of("星街すいせい"), candidate.getTracks().get(3).getComposers());
            assertEquals(List.of("なとり"), candidate.getTracks().get(4).getComposers());
            assertEquals(List.of("TAKU INOUE"), candidate.getTracks().get(5).getComposers());
        }

        // 中断保护：第 1 批补漏后收到线程中断，应立即停止并保留已完成轮次成果
        ReviewItem.OnlineCandidate interruptedCand = new ReviewItem.OnlineCandidate();
        interruptedCand.setTitle("InterruptTest");
        interruptedCand.setAlbumArtist("Artist");
        List<ReviewItem.OnlineTrack> iTracks = new java.util.ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            ReviewItem.OnlineTrack t = new ReviewItem.OnlineTrack();
            t.setDiscNo(1); t.setTrackNo(i); t.setTitle("Song " + i); t.setArtist("Artist");
            t.setMatchedFilePath("1:" + i); t.setMatchConfidence(1.0);
            iTracks.add(t);
        }
        interruptedCand.setTracks(iTracks);
        java.util.concurrent.atomic.AtomicInteger callCounter = new java.util.concurrent.atomic.AtomicInteger();
        WebSearchClient interruptClient = new WebSearchClient() {
            @Override public boolean hasEnabledEndpoint() { return true; }
            @Override public String name() { return "native"; }
            @Override public SearchResponse search(String sys, String usr) throws LlmClient.LlmException { return search(sys, usr, null, 0); }
            @Override
            public SearchResponse search(String sys, String usr, ProgressListener progress, int maxTokens) throws LlmClient.LlmException {
                int c = callCounter.incrementAndGet();
                if (c == 1) {
                    SearchResponse r = new SearchResponse();
                    r.setProvider("openai"); r.setModel("gpt-6-luna");
                    r.addCitation(Citation.of("https://ototoy.jp/_/default/p/777777/", "OTOTOY", null, true));
                    r.setText("""
                        {"tracks":[{"disc":1,"track":1,"title":"Song 1","version_type":"original","credit_detail":{
                          "composers":{"names":["Comp One"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/777777/","quote":"作曲: Comp One","version_match":"exact_version"}]},
                          "lyricists":{"names":["Lyr One"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/777777/","quote":"作詞: Lyr One","version_match":"exact_version"}]},
                          "arrangers":{"names":["Arr One"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/777777/","quote":"編曲: Arr One","version_match":"exact_version"}]}
                        }}]}
                        """);
                    return r;
                }
                Thread.currentThread().interrupt();
                throw new LlmClient.LlmException("interrupted");
            }
        };
        try (OnlineIdentificationService intSvc = new OnlineIdentificationService(
                config, reviewQueue, tagWriter, null, null, interruptClient, offlineFetcher(), null)) {
            var res = intSvc.enrichCreditsForKnownRelease(interruptedCand, java.util.Map.of(), java.util.Map.of(), null);
            assertTrue(res.interrupted());
            assertEquals(2, callCounter.get(), "收到中断后必须立刻中止后续批次");
            assertEquals(List.of("Comp One"), interruptedCand.getTracks().get(0).getComposers(), "中断前已核验成果不得丢弃");
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void enforcesBatchScopingCrossRoundVersionGuardrailsDirectFetchBeforeMergeAndDynamicFloor() throws Exception {
        // 1. 动态 token 计算不硬编码 4000 下限，交由客户端叠加用户配置下限
        assertEquals(3450, OnlineIdentificationService.computeNativeAlbumSearchMaxTokens(1));
        assertEquals(3150, OnlineIdentificationService.computeNativeCreditsMaxTokens(1));

        // 2. 常规专辑识别解析 disc_title 并择优绑定同实体 HIGH 来源（忽略池内排在前面的低可信同实体 URL）
        WebSearchClient.SearchResponse prefResp = new WebSearchClient.SearchResponse();
        prefResp.addCitation(WebSearchClient.Citation.of("https://itunes.apple.com/us/album/demo/6850084964", "iTunes", null, false));
        prefResp.addCitation(WebSearchClient.Citation.of("https://music.apple.com/us/album/demo/6850084964", "Apple Music", null, false));
        prefResp.setText("""
            {
              "needs_second_round": false,
              "candidates": [{
                "title": "Demo",
                "artist": "Artist",
                "confidence": 0.9,
                "source_urls": ["https://music.apple.com/jp/album/demo/6850084964"],
                "tracks": [{"disc": 2, "disc_title": "Acoustic Live Bonus", "track": 1, "title": "Song A"}]
              }]
            }
            """);
        OnlineIdentificationService.Parsed prefParsed = service.parse(prefResp);
        assertEquals(1, prefParsed.candidates.size());
        assertEquals("HIGH", prefParsed.candidates.get(0).getSources().get(0).getReliability());
        assertEquals("https://music.apple.com/us/album/demo/6850084964", prefParsed.candidates.get(0).getSources().get(0).getUrl());
        assertEquals("Acoustic Live Bonus", prefParsed.candidates.get(0).getTracks().get(0).getMediumTitle());

        // 3. 验证：批次隔离（批次外已完结曲目不可被篡改）+ 跨轮版本护栏保留（round0=live 后 round1=original 不可混入编曲）
        //    + 直连正文复核先于合并（round1 声称的直连正文不符时不得抹掉 round0 已有合法 PROBABLE）
        config.setOnlineCreditsMaxFollowUpRounds(1);
        config.setOnlineCreditsMaxSearchCalls(4);
        config.setOnlineCreditsApplyProbable(true);

        ReviewItem.OnlineCandidate cand = new ReviewItem.OnlineCandidate();
        cand.setTitle("Live Single");
        cand.setAlbumArtist("Artist");
        ReviewItem.OnlineTrack t1 = new ReviewItem.OnlineTrack();
        t1.setDiscNo(1); t1.setTrackNo(1); t1.setTitle("Track 1"); t1.setArtist("Artist");
        t1.setMatchedFilePath("1:1"); t1.setMatchConfidence(1.0);
        ReviewItem.OnlineTrack t2 = new ReviewItem.OnlineTrack();
        t2.setDiscNo(1); t2.setTrackNo(2); t2.setTitle("Track 2"); t2.setArtist("Artist");
        t2.setMatchedFilePath("1:2"); t2.setMatchConfidence(1.0);
        cand.setTracks(new java.util.ArrayList<>(List.of(t1, t2)));

        String goodUrl = "https://ototoy.jp/_/default/p/111111/";
        String badVerifyUrl = "https://himehina.jp/discography/contradict";
        com.lux032.musicautotagger.service.llm.WebPageFetcher stubFetcher =
            new com.lux032.musicautotagger.service.llm.WebPageFetcher(config, null) {
                @Override
                public FetchedPage fetchDirectOnly(String rawUrl, String artistHint) {
                    String canon = WebSearchClient.canonicalizeUrl(rawUrl);
                    if (rawUrl.contains("contradict")) {
                        // 正文完全不包含模型声称的幻觉人名
                        return new FetchedPage(rawUrl, canon, "artist_official", true, "direct_http", "ok",
                            "Unrelated page body without those credits.", "Unrelated page body without those credits.");
                    }
                    return FetchedPage.failed(rawUrl, "music_store_platform", "direct_http", "http_403");
                }
            };

        java.util.List<String> capturedBatchPrompts = new java.util.ArrayList<>();
        WebSearchClient stubClient = new WebSearchClient() {
            @Override public boolean hasEnabledEndpoint() { return true; }
            @Override public String name() { return "native"; }
            @Override public SearchResponse search(String sys, String usr) { return search(sys, usr, null, 0); }
            @Override
            public SearchResponse search(String sys, String usr, ProgressListener progress, int maxTokens) {
                capturedBatchPrompts.add(usr);
                SearchResponse r = new SearchResponse();
                r.setProvider("openai"); r.setModel("gpt-6-luna");
                if (capturedBatchPrompts.size() == 1) {
                    r.addCitation(Citation.of(goodUrl, "OTOTOY", null, true));
                    // Round 0: Track 1 全齐（VERIFIED），Track 2 仅拿到 live 版本下的 PROBABLE 作曲（仍缺作词）
                    r.setText("""
                        {"tracks":[
                          {"disc":1,"track":1,"title":"Track 1","version_type":"original","credit_detail":{
                            "composers":{"names":["Orig Comp 1"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/111111/","quote":"作曲: Orig Comp 1","version_match":"exact_version"}]},
                            "lyricists":{"names":["Orig Lyr 1"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/111111/","quote":"作詞: Orig Lyr 1","version_match":"exact_version"}]},
                            "arrangers":{"names":["Orig Arr 1"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/111111/","quote":"編曲: Orig Arr 1","version_match":"exact_version"}]}
                          }},
                          {"disc":1,"track":2,"title":"Track 2","version_type":"live","credit_detail":{
                            "composers":{"names":["Valid Comp 2"],"status":"probable","evidence":[{"url":"https://ototoy.jp/_/default/p/111111/","quote":"作曲: Valid Comp 2","version_match":"original_only"}]}
                          }}
                        ]}
                        """);
                } else {
                    // Round 1 仅请求 Track 2，但恶意响应企图：① 篡改批次外 Track 1；② 将 Track 2 标回 original 注入 studio arranger；③ 用正文失配页面覆盖 Track 2 作曲
                    r.addCitation(Citation.of(badVerifyUrl, "Contradict", null, true));
                    r.setText("""
                        {"tracks":[
                          {"disc":1,"track":1,"title":"Track 1","version_type":"original","credit_detail":{
                            "composers":{"names":["Tampered Comp"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/111111/","quote":"作曲: Tampered Comp","version_match":"exact_version"}]}
                          }},
                          {"disc":1,"track":2,"title":"Track 2","version_type":"original","credit_detail":{
                            "composers":{"names":["Hallucinated Comp"],"status":"verified","evidence":[{"url":"https://himehina.jp/discography/contradict","quote":"作曲: Hallucinated Comp","version_match":"exact_version"}]},
                            "lyricists":{"names":["Valid Lyr 2"],"status":"probable","evidence":[{"url":"https://ototoy.jp/_/default/p/111111/","quote":"作詞: Valid Lyr 2","version_match":"original_only"}]},
                            "arrangers":{"names":["Studio Arr"],"status":"verified","evidence":[{"url":"https://ototoy.jp/_/default/p/111111/","quote":"編曲: Studio Arr","version_match":"original_only"}]}
                          }}
                        ]}
                        """);
                }
                return r;
            }
        };

        try (OnlineIdentificationService svc = new OnlineIdentificationService(
                config, reviewQueue, tagWriter, null, null, stubClient, stubFetcher, null)) {
            var res = svc.enrichCreditsForKnownRelease(cand, java.util.Map.of(), java.util.Map.of(), null);
            assertFalse(res.interrupted());
            assertEquals(2, capturedBatchPrompts.size());
            assertTrue(capturedBatchPrompts.get(1).contains("current_credits={composers=PROBABLE:Valid Comp 2}"),
                "Follow-up batch prompt must include compressed verified/probable credit state");

            // 批次外 Track 1 不得被篡改或合成假冲突
            assertEquals(ReviewItem.CreditStatus.VERIFIED, t1.getCreditDetail().getComposers().getStatus());
            assertEquals(List.of("Orig Comp 1"), t1.getComposers());

            // Track 2 原有 PROBABLE 作曲不得被直连核验失败的幻觉 VERIFIED 抹掉；新补全作词生效；live 版本仍拦截 original_only 编曲
            assertEquals(List.of("Valid Comp 2"), t2.getComposers());
            assertEquals(List.of("Valid Lyr 2"), t2.getLyricists());
            assertTrue(t2.getArrangers().isEmpty(), "Prior live version guardrail must block original_only arranger from later batch");
            assertEquals("live", t2.getCreditDetail().getVersionType());
        } finally {
            stubFetcher.close();
        }
    }
}
