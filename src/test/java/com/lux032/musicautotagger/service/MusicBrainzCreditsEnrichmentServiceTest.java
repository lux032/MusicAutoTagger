package com.lux032.musicautotagger.service;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ProcessedRecord;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.service.llm.WebPageFetcher;
import com.lux032.musicautotagger.service.llm.WebSearchClient;
import com.lux032.musicautotagger.web.SearchQueueServlet;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.servlet.FilterHolder;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MusicBrainzCreditsEnrichmentServiceTest {

    @TempDir
    Path tempDir;

    private static final String REL_ID = "44444444-4444-4444-8444-444444444444";
    private static final String RG_ID = "55555555-5555-4555-8555-555555555555";
    private static final String REC_1 = "77777777-7777-4777-8777-777777777771";
    private static final String REC_2 = "77777777-7777-4777-8777-777777777772";
    private static final String COMP_MBID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";
    private static final String LYRIC_MBID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2";
    private static final String LOCAL_ARR_MBID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3";

    private static MusicConfig newConfig(Path tempDir) throws Exception {
        var ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig cfg = ctor.newInstance();
        cfg.setDbType("file");
        cfg.setProcessedFileLogPath(tempDir.resolve("processed.log").toString());
        cfg.setOutputDirectory(Files.createDirectories(tempDir.resolve("output")).toString());
        cfg.setReviewQueuePath(tempDir.resolve("data/review-queue.json").toString());
        return cfg;
    }

    @Test
    void localCreditsActAsCluesAndGetMbidResolvedWhileMbExistingIsSkippedAndFilteredFromWorksGuide() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        Path outAlbum = Files.createDirectories(tempDir.resolve("output/Artist/Album"));
        Path track1File = Files.writeString(outAlbum.resolve("01.flac"), "audio1");
        Path track2File = Files.writeString(outAlbum.resolve("02.flac"), "audio2");

        ProcessedFileLogger logger = new ProcessedFileLogger(cfg, null);
        logger.markFileAsProcessed(track1File.toFile(), REC_1, "Sample Artist", "Song 1", "Album",
            RG_ID, track1File.toString(), REL_ID, "L,A");
        logger.markFileAsProcessed(track2File.toFile(), REC_2, "Sample Artist", "Song 2", "Album",
            RG_ID, track2File.toString(), REL_ID, "C,L,A");

        // MB 远端 Track 1 已有作曲 Comp A，缺作词和编曲；Track 2 全缺
        MusicBrainzClient.ReleaseTrackDetail t1 = new MusicBrainzClient.ReleaseTrackDetail(
            1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1, "Song 1", 200_000L,
            "Sample Artist", List.of("Sample Artist"), null, null, null,
            List.of("Comp A"), List.of(), List.of(),
            List.of(COMP_MBID), List.of(), List.of(), true, "L,A");
        MusicBrainzClient.ReleaseTrackDetail t2 = new MusicBrainzClient.ReleaseTrackDetail(
            1, 2, "2", "66666666-6666-4666-8666-666666666662", REC_2, "Song 2", 210_000L,
            "Sample Artist", List.of("Sample Artist"), null, null, null,
            List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), true, "C,L,A");
        MusicBrainzClient.ReleaseDetail detail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "Album", null, "official", "2025-05-01", "JP", null, null, "album",
            List.of(), false, "Sample Artist", List.of("Sample Artist"), null, null, null,
            "Label", "CAT-01", null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 2, List.of(t1, t2))));

        MusicBrainzClient mbClient = new MusicBrainzClient(cfg) {
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return REL_ID.equals(rawReleaseId) ? Optional.of(detail) : Optional.empty();
            }
        };

        // Track 1 本地音频自带编曲 "Local Arranger (OTOIRO)"
        TagWriterService tagWriter = new TagWriterService(cfg) {
            @Override
            public MusicMetadata readTags(File file) {
                MusicMetadata md = new MusicMetadata();
                md.setReleaseId(REL_ID);
                if (file.getName().equals("01.flac")) {
                    md.setArranger("Local Arranger (OTOIRO)");
                    md.setArrangers(List.of("Local Arranger (OTOIRO)"));
                }
                return md;
            }
        };

        AtomicReference<Map<String, MusicMetadata>> capturedMbBase = new AtomicReference<>();
        AtomicReference<Map<String, MusicMetadata>> capturedLocalHints = new AtomicReference<>();
        AtomicReference<Map<String, Set<String>>> capturedCreatorsForMbid = new AtomicReference<>();

        OnlineIdentificationService stubOnline = new OnlineIdentificationService(cfg, null, tagWriter, null) {
            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public String activeProviderName() {
                return "tavily";
            }

            @Override
            public KnownReleaseCreditsResult enrichCreditsForKnownRelease(
                    ReviewItem.OnlineCandidate candidate,
                    Map<String, MusicMetadata> mbExistingByPath,
                    Map<String, MusicMetadata> localHintsByPath,
                    WebSearchClient.ProgressListener progress) {
                capturedMbBase.set(new LinkedHashMap<>(mbExistingByPath));
                capturedLocalHints.set(new LinkedHashMap<>(localHintsByPath));
                // 模拟联网仅核验出 Track 1 作词 Lyric B，但未找到公网编曲出处（本地线索保持为线索，不冒充 verified）
                for (ReviewItem.OnlineTrack ot : candidate.getTracks()) {
                    if ("Song 1".equals(ot.getTitle())) {
                        ReviewItem.TrackCreditDetail cd = new ReviewItem.TrackCreditDetail();
                        ReviewItem.CreditFieldResult lf = new ReviewItem.CreditFieldResult();
                        lf.setStatus(ReviewItem.CreditStatus.VERIFIED);
                        lf.setNames(List.of("Lyric B"));
                        ReviewItem.CreditEvidenceItem ev = new ReviewItem.CreditEvidenceItem();
                        ev.setUrl("https://official.example.jp/discography/album");
                        ev.setQuote("Song 1 作詞: Lyric B");
                        lf.setEvidence(List.of(ev));
                        cd.setLyricists(lf);
                        ReviewItem.CreditFieldResult af = new ReviewItem.CreditFieldResult();
                        af.setStatus(ReviewItem.CreditStatus.NOT_FOUND);
                        cd.setArrangers(af);
                        ot.setCreditDetail(cd);
                        ot.setLyricists(List.of("Lyric B"));
                    }
                }
                return new KnownReleaseCreditsResult(Map.of(), Map.of(), false, "tavily");
            }

            @Override
            public OnlineEntityMbidResolver.ResolutionSummary resolveCreatorsForRelease(
                    ReviewItem.OnlineCandidate contextCandidate,
                    Map<String, Set<String>> creatorRolesByDisplayName,
                    Map<String, WebPageFetcher.FetchedPage> fetchedPages,
                    Map<String, WebSearchClient.Citation> citationPool,
                    OnlineEntityMbidResolver.ProgressCallback progress) {
                capturedCreatorsForMbid.set(new LinkedHashMap<>(creatorRolesByDisplayName));
                Map<String, ReviewItem.EntityMbidResolution> out = new LinkedHashMap<>();
                for (String name : creatorRolesByDisplayName.keySet()) {
                    String key = MusicBrainzArtistCache.normalizePersonKey(name);
                    ReviewItem.EntityMbidResolution res = new ReviewItem.EntityMbidResolution();
                    res.setNormalizedKey(key);
                    res.setDisplayName(name);
                    res.setStatus(ReviewItem.EntityMbidStatus.RESOLVED);
                    res.setSource(ReviewItem.EntityMbidSource.MB_SEARCH_EXACT);
                    if (name.contains("Lyric B")) {
                        res.setSelectedMbid(LYRIC_MBID);
                        res.setSelectedName("Lyric B");
                    } else if (name.contains("Local Arranger")) {
                        res.setSelectedMbid(LOCAL_ARR_MBID);
                        res.setSelectedName("Local Arranger");
                    }
                    out.put(key, res);
                }
                return new OnlineEntityMbidResolver.ResolutionSummary(out, out.size(), false);
            }
        };

        MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());
        MusicBrainzCreditsEnrichmentService service = new MusicBrainzCreditsEnrichmentService(
            cfg, mbClient, tagWriter, logger, stubOnline, store);

        // 1. 先单曲触发 Track 1 补全
        var req1 = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
            REL_ID, outAlbum.toString(), "Album · Song 1",
            List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                track1File.toString(), track1File.toString(), REC_1, "Song 1", "L,A")),
            true);
        var res1 = service.enrich(req1, null);
        assertFalse(res1.alreadyCompleteInMb());
        assertNotNull(res1.item());
        assertEquals(MbContributionItem.Kind.CREDITS_ENRICHMENT, res1.item().effectiveKind());
        assertEquals(1, res1.enrichedTrackCount());

        // 验证 MB 已有进 baseCredits（跳过检索），本地已有进 localCreditHints（不跳过检索）
        String t1Key = MusicBrainzCreditsEnrichmentService.trackKey(1, 1, REC_1);
        assertEquals(List.of("Comp A"), capturedMbBase.get().get(t1Key).getComposers());
        assertNull(capturedMbBase.get().get(t1Key).getArrangers(), "本地编曲绝不能进入跳过基线 mbBase");
        assertEquals(List.of("Local Arranger (OTOIRO)"), capturedLocalHints.get().get(t1Key).getArrangers());

        // 验证本地线索创作者也被送进了 Artist MBID 解析
        assertTrue(capturedCreatorsForMbid.get().containsKey("Lyric B"));
        assertTrue(capturedCreatorsForMbid.get().containsKey("Local Arranger (OTOIRO)"));

        // 验证 WorksGuide 增量过滤：已存在于 MB 远端的 Comp A 不重复出现在补录参考卡中，新增的 Lyric B 正常出现
        MusicBrainzCreditSanitizer.WorksGuide wg = MusicBrainzCreditSanitizer.buildWorksGuide(res1.item());
        assertTrue(wg.hasAnyCredits());
        MusicBrainzCreditSanitizer.TrackWorksGuide wg1 = wg.tracks().get(0);
        assertTrue(wg1.composers().isEmpty(), "MB 远端已有的作曲人 Comp A 不应重复出现在 WorksGuide");
        assertEquals(1, wg1.lyricists().size());
        assertEquals(LYRIC_MBID, wg1.lyricists().get(0).mbid());

        // Track 1 编曲未找到公网证据，保留在 localHintArrangers，不冒充 verified
        MbContributionItem.ContributionTrack ct1 = res1.item().getDraft().getTracks().get(0);
        assertEquals(List.of("Local Arranger (OTOIRO)"), ct1.getLocalHintArrangers());
        assertTrue(ct1.getArrangers().isEmpty());

        // 2. 再触发 Track 2 补全：必须合并到同一张活跃卡片而非拆出新卡片
        var req2 = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
            REL_ID, outAlbum.toString(), "Album · Song 2",
            List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                track2File.toString(), track2File.toString(), REC_2, "Song 2", "C,L,A")),
            true);
        var res2 = service.enrich(req2, null);
        assertEquals(res1.item().getId(), res2.item().getId(), "同 Release 单曲补全应合并至同一活跃卡片");
        assertEquals(1, store.list(null, MbContributionItem.Kind.CREDITS_ENRICHMENT, true).size());

        // 3. 标记旧卡片 COMPLETED 后再触发应新建一张卡片，不篡改终态历史
        store.update(res2.item().getId(), it -> it.setStatus(MbContributionItem.Status.COMPLETED));
        var res3 = service.enrich(req2, null);
        assertNotEquals(res2.item().getId(), res3.item().getId());
        assertEquals(2, store.list(null, MbContributionItem.Kind.CREDITS_ENRICHMENT, false).size());

        // 4. 校验旧版无 kind 字段 JSON 向后兼容为 RELEASE_SUBMISSION
        MbContributionItem legacy = new Gson().fromJson(
            "{\"id\":\"legacy-1\",\"status\":\"READY_TO_SEED\"}", MbContributionItem.class);
        assertEquals(MbContributionItem.Kind.RELEASE_SUBMISSION, legacy.effectiveKind());
        assertFalse(legacy.isCreditsEnrichment());
    }

    @Test
    void skipsLlmAndSyncsProcessedFilesWhenMbRemoteIsAlreadyComplete() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        Path outAlbum = Files.createDirectories(tempDir.resolve("output/Artist/CompleteAlbum"));
        Path track1File = Files.writeString(outAlbum.resolve("01.flac"), "audio1");

        ProcessedFileLogger logger = new ProcessedFileLogger(cfg, null);
        logger.markFileAsProcessed(track1File.toFile(), REC_1, "Artist", "Song 1", "CompleteAlbum",
            RG_ID, track1File.toString(), REL_ID, "C,L,A");

        MusicBrainzClient.ReleaseTrackDetail t1Complete = new MusicBrainzClient.ReleaseTrackDetail(
            1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1, "Song 1", 200_000L,
            "Artist", List.of("Artist"), null, null, null,
            List.of("Comp"), List.of("Lyric"), List.of("Arr"),
            List.of(COMP_MBID), List.of(LYRIC_MBID), List.of(LOCAL_ARR_MBID), true, "NONE");
        MusicBrainzClient.ReleaseDetail detail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "CompleteAlbum", null, "official", "2025-05-01", "JP", null, null, "album",
            List.of(), false, "Artist", List.of("Artist"), null, null, null,
            null, null, null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 1, List.of(t1Complete))));

        MusicBrainzClient mbClient = new MusicBrainzClient(cfg) {
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return Optional.of(detail);
            }
        };

        AtomicBoolean llmCalled = new AtomicBoolean(false);
        OnlineIdentificationService stubOnline = new OnlineIdentificationService(cfg, null, null, null) {
            @Override public boolean isAvailable() { return true; }
            @Override
            public KnownReleaseCreditsResult enrichCreditsForKnownRelease(
                    ReviewItem.OnlineCandidate candidate,
                    Map<String, MusicMetadata> mbExistingByPath,
                    Map<String, MusicMetadata> localHintsByPath,
                    WebSearchClient.ProgressListener progress) {
                llmCalled.set(true);
                return new KnownReleaseCreditsResult(Map.of(), Map.of(), false, "tavily");
            }
        };

        MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());
        MusicBrainzCreditsEnrichmentService service = new MusicBrainzCreditsEnrichmentService(
            cfg, mbClient, null, logger, stubOnline, store);

        var req = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
            REL_ID, outAlbum.toString(), "CompleteAlbum",
            List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                track1File.toString(), track1File.toString(), REC_1, "Song 1", "C,L,A")),
            false);
        var res = service.enrich(req, null);
        assertTrue(res.alreadyCompleteInMb());
        assertFalse(llmCalled.get(), "MB 远端已补齐时不得浪费 LLM 搜索额度");

        // processed_files 必须同步更新为 NONE，不再命中缺幕后筛选
        List<ProcessedRecord> updated = logger.findRecordsByPaths(List.of(track1File.toString()));
        assertEquals(1, updated.size());
        assertEquals("NONE", updated.get(0).mbMissingCredits);
    }

    @Test
    void searchQueueServletEnqueuesMbCreditsTaskAndExposesContributionId() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        cfg.setMonitorDirectory(Files.createDirectories(tempDir.resolve("monitor")).toString());
        Path albumDir = Files.createDirectories(tempDir.resolve("monitor/AlbumX"));
        Path f1 = Files.writeString(albumDir.resolve("01.flac"), "audio");
        Path outDir = Files.createDirectories(tempDir.resolve("output/Artist/AlbumX"));
        Path out1 = Files.writeString(outDir.resolve("01.flac"), "audio-out");

        ProcessedFileLogger logger = new ProcessedFileLogger(cfg, null);
        logger.markFileAsProcessed(f1.toFile(), REC_1, "Artist", "Song 1", "AlbumX",
            RG_ID, out1.toString(), REL_ID, "L,A");

        ProcessedRecordService recordService = new ProcessedRecordService(cfg, logger, null, null, null, () -> null);
        MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());

        MusicBrainzClient.ReleaseTrackDetail t1 = new MusicBrainzClient.ReleaseTrackDetail(
            1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1, "Song 1", 200_000L,
            "Artist", List.of("Artist"), null, null, null,
            List.of("Comp A"), List.of(), List.of(),
            List.of(COMP_MBID), List.of(), List.of(), true, "L,A");
        MusicBrainzClient.ReleaseDetail detail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "AlbumX", null, "official", "2025-05-01", "JP", null, null, "album",
            List.of(), false, "Artist", List.of("Artist"), null, null, null,
            null, null, null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 1, List.of(t1))));
        MusicBrainzClient mbClient = new MusicBrainzClient(cfg) {
            @Override public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return Optional.of(detail);
            }
        };
        OnlineIdentificationService stubOnline = new OnlineIdentificationService(cfg, null, null, null) {
            @Override public boolean isAvailable() { return true; }
            @Override public String activeProviderName() { return "native"; }
            @Override
            public KnownReleaseCreditsResult enrichCreditsForKnownRelease(
                    ReviewItem.OnlineCandidate candidate,
                    Map<String, MusicMetadata> mbExistingByPath,
                    Map<String, MusicMetadata> localHintsByPath,
                    WebSearchClient.ProgressListener progress) {
                return new KnownReleaseCreditsResult(Map.of(), Map.of(), false, "native");
            }
            @Override
            public OnlineEntityMbidResolver.ResolutionSummary resolveCreatorsForRelease(
                    ReviewItem.OnlineCandidate contextCandidate,
                    Map<String, Set<String>> creatorRolesByDisplayName,
                    Map<String, WebPageFetcher.FetchedPage> fetchedPages,
                    Map<String, WebSearchClient.Citation> citationPool,
                    OnlineEntityMbidResolver.ProgressCallback progress) {
                return new OnlineEntityMbidResolver.ResolutionSummary(Map.of(), 0, false);
            }
        };
        MusicBrainzCreditsEnrichmentService enrichSvc = new MusicBrainzCreditsEnrichmentService(
            cfg, mbClient, null, logger, stubOnline, store);

        try (OnlineSearchQueueService queue = new OnlineSearchQueueService(cfg, null, stubOnline)) {
            queue.setMbCreditsEnrichmentService(enrichSvc);
            Server server = new Server(0);
            ServletContextHandler ctx = new ServletContextHandler(ServletContextHandler.SESSIONS);
            Filter login = (req, resp, chain) -> {
                ((HttpServletRequest) req).getSession(true).setAttribute("csrfToken", "tok");
                chain.doFilter(req, resp);
            };
            ctx.addFilter(new FilterHolder(login), "/*", EnumSet.of(DispatcherType.REQUEST));
            ctx.addServlet(new ServletHolder(new SearchQueueServlet(queue, null, recordService, enrichSvc, null)),
                "/api/search-queue/*");
            server.setHandler(ctx);
            server.start();
            try {
                String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
                Gson gson = new Gson();
                // 建立 session
                http.send(HttpRequest.newBuilder(URI.create(base + "/api/search-queue/status")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

                String payload = gson.toJson(Map.of("folderPath", albumDir.toString()));
                HttpResponse<String> resp = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/search-queue/enqueue-mb-credits"))
                        .header("Content-Type", "application/json")
                        .header("X-CSRF-Token", "tok")
                        .POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertEquals(202, resp.statusCode(), resp.body());
                JsonObject resBody = gson.fromJson(resp.body(), JsonObject.class);
                assertTrue(resBody.get("success").getAsBoolean());
                assertEquals("MB_CREDITS_ENRICH", resBody.getAsJsonObject("task").get("origin").getAsString());

                // 等待后台任务完成并校验 finished 列表返回 contributionId
                String contribId = null;
                long deadline = System.currentTimeMillis() + 5000;
                while (System.currentTimeMillis() < deadline) {
                    HttpResponse<String> st = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/search-queue/status")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    JsonObject snap = gson.fromJson(st.body(), JsonObject.class);
                    var fin = snap.getAsJsonArray("finished");
                    if (fin != null && fin.size() > 0) {
                        JsonObject ft = fin.get(0).getAsJsonObject();
                        assertEquals("SUCCEEDED", ft.get("status").getAsString());
                        contribId = ft.get("contributionId").getAsString();
                        break;
                    }
                    Thread.sleep(50);
                }
                assertNotNull(contribId, "补全完成后队列历史任务必须返回 contributionId");
                assertNotNull(store.get(contribId));
                assertEquals(MbContributionItem.Kind.CREDITS_ENRICHMENT, store.get(contribId).effectiveKind());
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void propagatesInterruptionWithoutPersistingPartialCardAndResolvesReleaseIdFromArchivedAudio() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        Path outAlbum = Files.createDirectories(tempDir.resolve("output/Artist/FallbackAlbum"));
        Path track1File = Files.writeString(outAlbum.resolve("01.flac"), "audio1");

        // 处理记录没有 mbReleaseId，依靠归档音频标签中的 MUSICBRAINZ_ALBUMID 兜底解析
        ProcessedRecord legacyRec = new ProcessedRecord();
        legacyRec.filePath = track1File.toString();
        legacyRec.targetFilePath = track1File.toString();
        legacyRec.status = ProcessedRecord.Status.SUCCESS;
        legacyRec.mbReleaseId = null;

        TagWriterService tagWriter = new TagWriterService(cfg) {
            @Override
            public MusicMetadata readTags(File file) {
                MusicMetadata md = new MusicMetadata();
                md.setReleaseId(REL_ID);
                return md;
            }
        };

        MusicBrainzClient.ReleaseTrackDetail t1 = new MusicBrainzClient.ReleaseTrackDetail(
            1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1, "Song 1", 200_000L,
            "Artist", List.of("Artist"), null, null, null,
            List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), true, "C,L,A");
        MusicBrainzClient.ReleaseDetail detail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "FallbackAlbum", null, "official", "2025-05-01", "JP", null, null, "album",
            List.of(), false, "Artist", List.of("Artist"), null, null, null,
            null, null, null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 1, List.of(t1))));
        MusicBrainzClient mbClient = new MusicBrainzClient(cfg) {
            @Override public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return REL_ID.equals(rawReleaseId) ? Optional.of(detail) : Optional.empty();
            }
        };

        OnlineIdentificationService interruptedOnline = new OnlineIdentificationService(cfg, null, tagWriter, null) {
            @Override public boolean isAvailable() { return true; }
            @Override
            public KnownReleaseCreditsResult enrichCreditsForKnownRelease(
                    ReviewItem.OnlineCandidate candidate,
                    Map<String, MusicMetadata> mbExistingByPath,
                    Map<String, MusicMetadata> localHintsByPath,
                    WebSearchClient.ProgressListener progress) {
                return new KnownReleaseCreditsResult(Map.of(), Map.of(), true, "tavily");
            }
        };

        MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());
        MusicBrainzCreditsEnrichmentService service = new MusicBrainzCreditsEnrichmentService(
            cfg, mbClient, tagWriter, null, interruptedOnline, store);

        assertEquals(REL_ID, service.resolveReleaseIdForRecords(List.of(legacyRec)));

        var req = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
            null, outAlbum.toString(), "FallbackAlbum",
            List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                track1File.toString(), track1File.toString(), REC_1, "Song 1", "C,L,A")),
            false);
        assertThrows(InterruptedException.class, () -> service.enrich(req, null));
        Thread.interrupted(); // 清理当前测试线程的中断标志
        assertTrue(store.list(null, MbContributionItem.Kind.CREDITS_ENRICHMENT, false).isEmpty(),
            "任务被中断后不得持久化半成品卡片");
    }

    @Test
    void searchQueueServletRejectsUnavailableOrMissingReleaseMbid() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        cfg.setMonitorDirectory(Files.createDirectories(tempDir.resolve("monitor")).toString());
        Path albumDir = Files.createDirectories(tempDir.resolve("monitor/NoRelease"));
        Path f1 = Files.writeString(albumDir.resolve("01.flac"), "audio");
        ProcessedFileLogger logger = new ProcessedFileLogger(cfg, null);
        logger.markFileAsProcessed(f1.toFile(), "ONLINE_SEARCH", "Artist", "Song 1", "NoRelease",
            null, null, null, null);
        ProcessedRecordService recordService = new ProcessedRecordService(cfg, logger, null, null, null, () -> null);
        MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());

        AtomicBoolean available = new AtomicBoolean(false);
        OnlineIdentificationService stubOnline = new OnlineIdentificationService(cfg, null, null, null) {
            @Override public boolean isAvailable() { return available.get(); }
        };
        MusicBrainzCreditsEnrichmentService enrichSvc = new MusicBrainzCreditsEnrichmentService(
            cfg, null, null, logger, stubOnline, store);

        try (OnlineSearchQueueService queue = new OnlineSearchQueueService(cfg, null, stubOnline)) {
            queue.setMbCreditsEnrichmentService(enrichSvc);
            Server server = new Server(0);
            ServletContextHandler ctx = new ServletContextHandler(ServletContextHandler.SESSIONS);
            Filter login = (req, resp, chain) -> {
                ((HttpServletRequest) req).getSession(true).setAttribute("csrfToken", "tok");
                chain.doFilter(req, resp);
            };
            ctx.addFilter(new FilterHolder(login), "/*", EnumSet.of(DispatcherType.REQUEST));
            ctx.addServlet(new ServletHolder(new SearchQueueServlet(queue, null, recordService, enrichSvc, null)),
                "/api/search-queue/*");
            server.setHandler(ctx);
            server.start();
            try {
                String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
                Gson gson = new Gson();
                http.send(HttpRequest.newBuilder(URI.create(base + "/api/search-queue/status")).GET().build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));

                // 1. 联网搜索不可用 -> 503
                String payload = gson.toJson(Map.of("folderPath", albumDir.toString()));
                HttpResponse<String> r503 = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/search-queue/enqueue-mb-credits"))
                        .header("Content-Type", "application/json")
                        .header("X-CSRF-Token", "tok")
                        .POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertEquals(503, r503.statusCode());

                // 2. 联网可用但记录无合法 Release MBID -> 400 mb.credits.release.missing
                available.set(true);
                HttpResponse<String> r400 = http.send(
                    HttpRequest.newBuilder(URI.create(base + "/api/search-queue/enqueue-mb-credits"))
                        .header("Content-Type", "application/json")
                        .header("X-CSRF-Token", "tok")
                        .POST(HttpRequest.BodyPublishers.ofString(payload)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                assertEquals(400, r400.statusCode());
                assertTrue(r400.body().contains("mb.credits.release.missing"));
            } finally {
                server.stop();
            }
        }
    }

    @Test
    void enforcesOneToOneBindingPreservesStage2OnStage3CancelAndRejectsUnknownRelations() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        Path outAlbum = Files.createDirectories(tempDir.resolve("output/ArtistZ/AlbumZ"));
        Path track1File = Files.writeString(outAlbum.resolve("01.flac"), "audio1");

        // 两首同名曲目拥有不同 Recording MBID；请求仅携带 REC_2 时绝不能通过标题误绑到 REC_1
        MusicBrainzClient.ReleaseTrackDetail t1 = new MusicBrainzClient.ReleaseTrackDetail(
            1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1, "Duplicate Title", 200_000L,
            "ArtistZ", List.of("ArtistZ"), null, null, null,
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), true, "C,L,A");
        MusicBrainzClient.ReleaseTrackDetail t2 = new MusicBrainzClient.ReleaseTrackDetail(
            1, 2, "2", "66666666-6666-4666-8666-666666666662", REC_2, "Duplicate Title", 200_000L,
            "ArtistZ", List.of("ArtistZ"), null, null, null,
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), true, "C,L,A");
        MusicBrainzClient.ReleaseDetail detail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "AlbumZ", null, "official", "2025-05-01", "JP", null, null, "album",
            List.of(), false, "ArtistZ", List.of("ArtistZ"), null, null, null,
            null, null, null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 2, List.of(t1, t2))));

        // 1. 未知远端关系响应（relationsEvaluated=false）必须抛 502 mb.credits.relations.unavailable
        MusicBrainzClient.ReleaseTrackDetail unknownRelTrack = new MusicBrainzClient.ReleaseTrackDetail(
            1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1, "Duplicate Title", 200_000L,
            "ArtistZ", List.of("ArtistZ"), null, null, null,
            List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), false, null);
        MusicBrainzClient.ReleaseDetail unknownDetail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "AlbumZ", null, "official", "2025-05-01", "JP", null, null, "album",
            List.of(), false, "ArtistZ", List.of("ArtistZ"), null, null, null,
            null, null, null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 1, List.of(unknownRelTrack))));

        AtomicBoolean returnUnknown = new AtomicBoolean(true);
        MusicBrainzClient mbClient = new MusicBrainzClient(cfg) {
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return Optional.of(returnUnknown.get() ? unknownDetail : detail);
            }
        };

        // Stage 2 产出核验作曲人，但 Stage 3 解析 MBID 时被中断 -> 必须保留 Stage 2 成果并返回带卡片 ID 的中断异常
        OnlineIdentificationService stage3CancelOnline = new OnlineIdentificationService(cfg, null, null, null) {
            @Override public boolean isAvailable() { return true; }
            @Override
            public KnownReleaseCreditsResult enrichCreditsForKnownRelease(
                    ReviewItem.OnlineCandidate candidate,
                    Map<String, MusicMetadata> mbExistingByPath,
                    Map<String, MusicMetadata> localHintsByPath,
                    WebSearchClient.ProgressListener progress) {
                for (ReviewItem.OnlineTrack ot : candidate.getTracks()) {
                    ReviewItem.TrackCreditDetail cd = new ReviewItem.TrackCreditDetail();
                    ReviewItem.CreditFieldResult cf = new ReviewItem.CreditFieldResult();
                    cf.setStatus(ReviewItem.CreditStatus.VERIFIED);
                    cf.setNames(List.of("Stage2 Verified Comp"));
                    cd.setComposers(cf);
                    ot.setCreditDetail(cd);
                    ot.setComposers(List.of("Stage2 Verified Comp"));
                }
                return new KnownReleaseCreditsResult(Map.of(), Map.of(), false, "tavily");
            }
            @Override
            public OnlineEntityMbidResolver.ResolutionSummary resolveCreatorsForRelease(
                    ReviewItem.OnlineCandidate contextCandidate,
                    Map<String, Set<String>> creatorRolesByDisplayName,
                    Map<String, WebPageFetcher.FetchedPage> fetchedPages,
                    Map<String, WebSearchClient.Citation> citationPool,
                    OnlineEntityMbidResolver.ProgressCallback progress) {
                return new OnlineEntityMbidResolver.ResolutionSummary(Map.of(), 0, true);
            }
        };

        MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());
        MusicBrainzCreditsEnrichmentService svc = new MusicBrainzCreditsEnrichmentService(
            cfg, mbClient, null, null, stage3CancelOnline, store);

        var reqUnknown = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
            REL_ID, outAlbum.toString(), "AlbumZ",
            List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                track1File.toString(), track1File.toString(), REC_1, "Duplicate Title", "C,L,A")),
            true);
        var relEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class,
            () -> svc.enrich(reqUnknown, null));
        assertEquals(502, relEx.getHttpStatus());
        assertEquals("mb.credits.relations.unavailable", relEx.getErrorCode());

        // 2. 切换为正常双同名轨 Release：传入不存在的 recordingId 绝不通过标题误绑 -> 400 mb.credits.tracks.unmatched
        returnUnknown.set(false);
        var reqWrongRec = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
            REL_ID, outAlbum.toString(), "AlbumZ",
            List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                track1File.toString(), track1File.toString(),
                "99999999-9999-4999-8999-999999999999", "Duplicate Title", "C,L,A")),
            true);
        var unmatchEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class,
            () -> svc.enrich(reqWrongRec, null));
        assertEquals(400, unmatchEx.getHttpStatus());
        assertEquals("mb.credits.tracks.unmatched", unmatchEx.getErrorCode());

        // 3. 传入 REC_2：严格只绑定到 Track 2，且 Stage 3 被中断时保留 Stage 2 已核验结果并携带 contributionId
        var reqRec2 = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
            REL_ID, outAlbum.toString(), "AlbumZ",
            List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                track1File.toString(), track1File.toString(), REC_2, "Duplicate Title", "C,L,A")),
            true);
        var partialEx = assertThrows(MusicBrainzCreditsEnrichmentService.PartialSavedInterruptedException.class,
            () -> svc.enrich(reqRec2, null));
        Thread.interrupted();
        assertNotNull(partialEx.getContributionId());
        MbContributionItem saved = store.get(partialEx.getContributionId());
        assertNotNull(saved);
        assertNull(saved.getDraft().getTracks().get(0).getLocalFilePath(), "Track 1 不得错误绑定 Track 2 的本地文件");
        assertEquals(track1File.toString(), saved.getDraft().getTracks().get(1).getLocalFilePath());
        assertEquals(List.of("Stage2 Verified Comp"), saved.getDraft().getTracks().get(1).getComposers());

        // 4. 校验队列按 Release 统一去重（整张任务与单曲任务互斥，不并发竞态修改同一张卡片）
        java.util.concurrent.CountDownLatch entered = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch releaseBlock = new java.util.concurrent.CountDownLatch(1);
        MusicBrainzCreditsEnrichmentService blockingSvc = new MusicBrainzCreditsEnrichmentService(
                cfg, mbClient, null, null, stage3CancelOnline, store) {
            @Override
            public EnrichmentResult enrich(EnrichmentRequest request, OnlineIdentificationService.SearchProgressListener p)
                    throws InterruptedException {
                entered.countDown();
                releaseBlock.await(5, java.util.concurrent.TimeUnit.SECONDS);
                return new EnrichmentResult(saved, false, 1, 0);
            }
        };
        try (OnlineSearchQueueService queue = new OnlineSearchQueueService(cfg, null, stage3CancelOnline)) {
            queue.setMbCreditsEnrichmentService(blockingSvc);
            var albumReq = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
                REL_ID, outAlbum.toString(), "AlbumZ", List.of(), false);
            var first = queue.enqueueMbCreditsEnrich(albumReq);
            assertFalse(first.alreadyActive());
            assertTrue(entered.await(3, java.util.concurrent.TimeUnit.SECONDS));
            var second = queue.enqueueMbCreditsEnrich(reqRec2);
            assertTrue(second.alreadyActive(), "同 Release 的单曲任务在整张任务运行中必须去重复用，不得并发竞态");
            releaseBlock.countDown();
        }
    }

    @Test
    void nativeModeCreditsEnrichmentBridgesNativeStagesWithoutLeakingRawCodes() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        cfg.setWebSearchProvider("native");
        Path outAlbum = Files.createDirectories(tempDir.resolve("output/Artist/NativeAlbum"));
        Path track1File = Files.writeString(outAlbum.resolve("01.flac"), "audio1");

        MusicBrainzClient.ReleaseTrackDetail t1 = new MusicBrainzClient.ReleaseTrackDetail(
            1, 1, "1", "66666666-6666-4666-8666-666666666671", REC_1, "Native Song", 200_000L,
            "Sample Artist", List.of("Sample Artist"), null, null, null,
            List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), true, "C,L,A");
        MusicBrainzClient.ReleaseDetail detail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "NativeAlbum", null, "official", "2025-05-01", "JP", null, null, "album",
            List.of(), false, "Sample Artist", List.of("Sample Artist"), null, null, null,
            "Label", "CAT-02", null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 1, List.of(t1))));

        MusicBrainzClient mbClient = new MusicBrainzClient(cfg) {
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return REL_ID.equals(rawReleaseId) ? Optional.of(detail) : Optional.empty();
            }
        };

        WebSearchClient fakeNativeClient = new WebSearchClient() {
            @Override
            public boolean hasEnabledEndpoint() { return true; }

            @Override
            public String name() { return "native"; }

            @Override
            public SearchResponse search(String systemPrompt, String userPrompt) {
                return search(systemPrompt, userPrompt, null);
            }

            @Override
            public SearchResponse search(String systemPrompt, String userPrompt, ProgressListener progress) {
                if (progress != null) {
                    progress.onProgress("NATIVE_SEARCH", 1, 2, 1, "gpt-test");
                    progress.onProgress("NATIVE_RETRY", 1, 2, 2, "gpt-test");
                }
                SearchResponse resp = new SearchResponse();
                resp.setProvider("native");
                resp.setModel("gpt-test");
                resp.setText("{\"tracks\":[]}");
                return resp;
            }
        };

        try (OnlineIdentificationService realOnlineWithNative = new OnlineIdentificationService(
                cfg, null, null, null, null, fakeNativeClient, offlineFetcher(cfg), null)) {
            MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());
            MusicBrainzCreditsEnrichmentService svc = new MusicBrainzCreditsEnrichmentService(
                cfg, mbClient, null, null, realOnlineWithNative, store);

            List<OnlineIdentificationService.SearchProgress> events = new ArrayList<>();
            var req = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
                REL_ID, outAlbum.toString(), "NativeAlbum",
                List.of(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                    track1File.toString(), track1File.toString(), REC_1, "Native Song", "C,L,A")),
                true);
            svc.enrich(req, events::add);

            List<String> codes = events.stream().map(OnlineIdentificationService.SearchProgress::stageCode).toList();
            assertFalse(codes.contains("NATIVE_SEARCH"), "不应泄露未映射的底层阶段码 NATIVE_SEARCH: " + codes);
            assertFalse(codes.contains("NATIVE_RETRY"), "不应泄露未映射的底层阶段码 NATIVE_RETRY: " + codes);
            assertTrue(codes.contains("CREDITS_NATIVE_SEARCH"), "应上报 CREDITS_NATIVE_SEARCH: " + codes);
            assertTrue(codes.contains("CREDITS_NATIVE_RETRY"), "应上报 CREDITS_NATIVE_RETRY: " + codes);
            assertTrue(codes.contains("CREDITS_VERIFYING"), "应上报 CREDITS_VERIFYING: " + codes);

            OnlineIdentificationService.SearchProgress searchEv = events.stream()
                .filter(e -> "CREDITS_NATIVE_SEARCH".equals(e.stageCode())).findFirst().orElseThrow();
            assertEquals(1, searchEv.current());
            assertEquals(2, searchEv.total());
            assertEquals(45, searchEv.percent());

            OnlineIdentificationService.SearchProgress retryEv = events.stream()
                .filter(e -> "CREDITS_NATIVE_RETRY".equals(e.stageCode())).findFirst().orElseThrow();
            assertEquals(1, retryEv.current());
            assertEquals(2, retryEv.total());
            assertEquals(2, retryEv.citations());
            assertEquals(50, retryEv.percent());
        }
    }

    @Test
    void forwardsMultiDiscMediumTitleEditionAndPerTrackArtistToNativeCreditsPrompt() throws Exception {
        MusicConfig cfg = newConfig(tempDir);
        cfg.setReleaseCountryPriority(List.of("JP", "US"));
        Path outAlbum = Files.createDirectories(tempDir.resolve("output/星街すいせい/だって僕は"));
        Path f1 = Files.writeString(outAlbum.resolve("2.01.flac"), "a1");
        Path f2 = Files.writeString(outAlbum.resolve("2.06.flac"), "a2");

        MusicBrainzClient.ReleaseTrackDetail t1 = new MusicBrainzClient.ReleaseTrackDetail(
            2, 1, "1", "66666666-6666-4666-8666-666666666611", REC_1, "ビビデバ", 180_000L,
            "星街すいせい", List.of("星街すいせい"), null, null, null,
            List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), true, "C,L,A");
        MusicBrainzClient.ReleaseTrackDetail t2 = new MusicBrainzClient.ReleaseTrackDetail(
            2, 6, "6", "66666666-6666-4666-8666-666666666616", REC_2, "夜を待つよ", 220_000L,
            "Midnight Grand Orchestra", List.of("Midnight Grand Orchestra"), null, null, null,
            List.of(), List.of(), List.of(),
            List.of(), List.of(), List.of(), true, "C,L,A");
        MusicBrainzClient.ReleaseDetail detail = new MusicBrainzClient.ReleaseDetail(
            REL_ID, RG_ID, "だって僕は", "完全生産限定盤", "official", "2026-12-09", "JP", null, null, "single",
            List.of(), false, "星街すいせい", List.of("星街すいせい"), null, null, null,
            "Label", null, null, null, 2,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(
                2, "CD", "8TH ANNIVERSARY ACOUSTIC LIVE", 2, List.of(t1, t2))));

        MusicBrainzClient mbClient = new MusicBrainzClient(cfg) {
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return REL_ID.equals(rawReleaseId) ? Optional.of(detail) : Optional.empty();
            }
        };

        List<String> capturedSystems = new ArrayList<>();
        List<String> capturedPrompts = new ArrayList<>();
        WebSearchClient stubNative = new WebSearchClient() {
            @Override public boolean hasEnabledEndpoint() { return true; }
            @Override public String name() { return "native"; }
            @Override public SearchResponse search(String sys, String usr) { return search(sys, usr, null, 0); }
            @Override
            public SearchResponse search(String sys, String usr, ProgressListener progress, int maxTokens) {
                capturedSystems.add(sys);
                capturedPrompts.add(usr);
                SearchResponse resp = new SearchResponse();
                resp.setProvider("openai");
                resp.setModel("gpt-6-luna");
                resp.addCitation(Citation.of("https://www.uta-net.com/song/366918/", "Uta-Net", null, true));
                resp.setText("""
                    {"tracks":[
                      {"disc":2,"track":1,"title":"ビビデバ","version_type":"live","credit_detail":{
                        "composers":{"names":["ツミキ"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/366918/","quote":"作曲：ツミキ","version_match":"original_only"}]},
                        "lyricists":{"names":["ツミキ"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/366918/","quote":"作詞：ツミキ","version_match":"original_only"}]},
                        "arrangers":{"names":["ツミキ"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/366918/","quote":"編曲：ツミキ","version_match":"original_only"}]}
                      }},
                      {"disc":2,"track":6,"title":"夜を待つよ","version_type":"live","credit_detail":{
                        "composers":{"names":["TAKU INOUE"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/366918/","quote":"作曲：TAKU INOUE","version_match":"original_only"}]},
                        "lyricists":{"names":["星街すいせい"],"status":"probable","evidence":[{"url":"https://www.uta-net.com/song/366918/","quote":"作詞：星街すいせい","version_match":"original_only"}]},
                        "arrangers":{"names":[],"status":"not_found","evidence":[]}
                      }}
                    ]}
                    """);
                return resp;
            }
        };

        try (OnlineIdentificationService realOnline = new OnlineIdentificationService(
                cfg, null, null, null, null, stubNative, offlineFetcher(cfg), null)) {
            MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());
            MusicBrainzCreditsEnrichmentService svc = new MusicBrainzCreditsEnrichmentService(
                cfg, mbClient, null, null, realOnline, store);

            var req = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
                REL_ID, outAlbum.toString(), "だって僕は",
                List.of(
                    new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(f1.toString(), f1.toString(), REC_1, "ビビデバ", "C,L,A"),
                    new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(f2.toString(), f2.toString(), REC_2, "夜を待つよ", "C,L,A")),
                false);
            var res = svc.enrich(req, null);

            assertEquals(1, capturedPrompts.size(), "两首现场曲词曲均在首轮满足后应早停（不因缺现场编曲触发多余补漏）");
            assertFalse(capturedSystems.get(0).contains("five candidates"), "应使用专用幕后系统提示而非专辑候选系统提示");
            String p0 = capturedPrompts.get(0);
            assertTrue(p0.contains("EDITION / DISAMBIGUATION: 完全生産限定盤"));
            assertTrue(p0.contains("disc_title=\"8TH ANNIVERSARY ACOUSTIC LIVE\""));
            assertTrue(p0.contains("artist=\"Midnight Grand Orchestra\""));
            assertTrue(p0.contains("LIVE / ACOUSTIC / BONUS DISC RULE"));
            assertTrue(p0.contains("PREFERRED SOURCE LANGUAGE / REGION: JP"));

            MbContributionItem.ContributionTrack ct1 = res.item().getDraft().getTracks().get(0);
            assertEquals(List.of("ツミキ"), ct1.getComposers());
            assertEquals(List.of("ツミキ"), ct1.getLyricists());
            assertTrue(ct1.getArrangers().isEmpty(), "现场不插电碟必须阻断原版编曲继承");
            MbContributionItem.ContributionTrack ct2 = res.item().getDraft().getTracks().get(1);
            assertEquals(List.of("TAKU INOUE"), ct2.getComposers());
            assertEquals(List.of("星街すいせい"), ct2.getLyricists());
        }
    }

    private static WebPageFetcher offlineFetcher(MusicConfig cfg) {
        return new WebPageFetcher(cfg, null) {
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
}
