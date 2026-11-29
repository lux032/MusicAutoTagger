package com.lux032.musicautotagger.service;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.service.llm.WebPageFetcher;
import com.lux032.musicautotagger.service.llm.WebSearchClient;
import com.lux032.musicautotagger.util.AdminCredentialsStore;
import com.lux032.musicautotagger.util.FileSystemUtils;
import com.lux032.musicautotagger.util.MbMissingCreditsEvaluator;
import com.lux032.musicautotagger.util.MetadataUtils;
import com.lux032.musicautotagger.util.SetupStateStore;
import com.lux032.musicautotagger.web.AuthFilter;
import com.lux032.musicautotagger.web.AuthServlet;
import com.lux032.musicautotagger.web.MbContributionServlet;
import com.lux032.musicautotagger.web.RecordsServlet;
import com.lux032.musicautotagger.web.SearchQueueServlet;
import jakarta.servlet.DispatcherType;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 跨层端到端集成测试：覆盖常规 MB 入库标缺 → SQLite 持久化与 RecordsServlet 筛选 → SearchQueueServlet 投递 →
 * 本地线索驱动 LLM 补全与 Artist MBID 解析 → CREDITS_ENRICHMENT 卡片人工微调保存与原位安全写回 →
 * 增量 WorksGuide 生成 → 模拟 MB 远端补齐后复检消除处理记录缺失标识。
 */
class MbMissingCreditsEndToEndTest {

    private static final String REL_ID = "44444444-4444-4444-8444-444444444444";
    private static final String RG_ID = "55555555-5555-4555-8555-555555555555";
    private static final String REC_1 = "77777777-7777-4777-8777-777777777771";
    private static final String ARTIST_MBID = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb";
    private static final String COMP_MBID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";
    private static final String LYRIC_MBID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2";
    private static final String ARR_MBID = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3";

    private final Gson gson = new Gson();

    private static MusicConfig newSqliteConfig(Path dir) throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig cfg = ctor.newInstance();
        cfg.setMonitorDirectory(Files.createDirectories(dir.resolve("monitor")).toString());
        cfg.setOutputDirectory(Files.createDirectories(dir.resolve("output")).toString());
        cfg.setFailedDirectory(Files.createDirectories(dir.resolve("failed")).toString());
        cfg.setPartialDirectory(Files.createDirectories(dir.resolve("partial")).toString());
        cfg.setCoverArtCacheDirectory(Files.createDirectories(dir.resolve("cover_cache")).toString());
        cfg.setReviewQueuePath(dir.resolve("data/review-queue.json").toString());
        cfg.setProcessedFileLogPath(dir.resolve("processed.log").toString());
        cfg.setDbType("sqlite");
        cfg.setDbSqlitePath(dir.resolve("data/music.db").toString());
        return cfg;
    }

    @Test
    void fullEndToEndMissingCreditsDetectionEnrichmentWritebackAndClearFlow(@TempDir Path tempDir) throws Exception {
        MusicConfig cfg = newSqliteConfig(tempDir);
        Path monitorAlbumDir = Files.createDirectories(tempDir.resolve("monitor/StarAlbum"));
        Path sourceWav = monitorAlbumDir.resolve("01 Starlight.wav");
        writeWav(sourceWav, 2);

        // 历史未检测记录所在目录（升级前数据：mb_release_id=null, mb_missing_credits=null）
        Path legacyDir = Files.createDirectories(tempDir.resolve("monitor/LegacyAlbum"));
        Path legacyWav = Files.writeString(legacyDir.resolve("01 Old.wav"), "legacy");

        // 源文件本地自带编曲标签与歌词（模拟“本地有词曲编但 MB 远端缺失”的真实场景）
        TagWriterService tagWriter = new TagWriterService(cfg);
        MusicMetadata srcLocal = new MusicMetadata();
        srcLocal.setTitle("Starlight");
        srcLocal.setArtist("Star Artist");
        srcLocal.setAlbum("StarAlbum");
        srcLocal.setAlbumArtist("Star Artist");
        srcLocal.setArranger("Local Arr (Studio)");
        srcLocal.setArrangers(List.of("Local Arr (Studio)"));
        srcLocal.setLyrics("Keep my original lyrics");
        assertTrue(tagWriter.updateTagsOnExistingFile(sourceWav.toFile(), srcLocal, null));

        // 1. 模拟常规 MusicBrainz 入库：MB 远端仅有作曲 Comp MB，缺少作词与编曲
        MusicMetadata mbRemoteMeta = new MusicMetadata();
        mbRemoteMeta.setTitle("Starlight");
        mbRemoteMeta.setArtist("Star Artist");
        mbRemoteMeta.setArtists(List.of("Star Artist"));
        mbRemoteMeta.setAlbum("StarAlbum");
        mbRemoteMeta.setAlbumArtist("Star Artist");
        mbRemoteMeta.setAlbumArtists(List.of("Star Artist"));
        mbRemoteMeta.setReleaseId(REL_ID);
        mbRemoteMeta.setReleaseGroupId(RG_ID);
        mbRemoteMeta.setRecordingId(REC_1);
        mbRemoteMeta.setArtistId(ARTIST_MBID);
        mbRemoteMeta.setAlbumArtistId(ARTIST_MBID);
        mbRemoteMeta.setTrackNo("1");
        mbRemoteMeta.setDiscNo("1");
        mbRemoteMeta.setComposer("Comp MB");
        mbRemoteMeta.setComposers(List.of("Comp MB"));
        mbRemoteMeta.setComposerIds(List.of(COMP_MBID));
        mbRemoteMeta.setMbMissingCredits(MbMissingCreditsEvaluator.evaluate(
            REC_1, "Starlight", List.of("Comp MB"), List.of(), List.of()));
        assertEquals("L,A", mbRemoteMeta.getMbMissingCredits());

        MusicMetadata readBackLocal = tagWriter.readTags(sourceWav.toFile());
        MusicMetadata mergedForArchive = MetadataUtils.mergeMetadata(readBackLocal, mbRemoteMeta);
        assertEquals("Local Arr (Studio)", mergedForArchive.getArranger(), "常规入库必须保留源文件既有编曲标签");
        assertEquals("L,A", mergedForArchive.getMbMissingCredits(), "本地自带编曲标签不得遮蔽 MB 远端缺幕后标记");

        TagWriterService.TagProcessResult archived = tagWriter.processFileWithResult(sourceWav.toFile(), mergedForArchive, null);
        assertTrue(archived.isSuccess());
        Path archivedWav = archived.getTargetFile().toPath();

        // 2. 使用真实 SQLite 数据库落盘处理记录（含 1 条新标缺记录 + 1 条历史未检记录）
        DatabaseService dbService = new DatabaseService(cfg);
        try {
            ProcessedFileLogger logger = new ProcessedFileLogger(cfg, dbService);
            logger.markFileAsProcessed(sourceWav.toFile(), REC_1, "Star Artist", "Starlight", "StarAlbum",
                RG_ID, archivedWav.toString(), REL_ID, mergedForArchive.getMbMissingCredits());
            logger.markFileAsProcessed(legacyWav.toFile(), "11111111-1111-4111-8111-111111111111",
                "Old Artist", "Old Song", "LegacyAlbum", null, null, null, null);

            MbContributionStore store = MbContributionStore.forReviewQueuePath(cfg.getReviewQueuePath());
            ProcessedRecordService recordService = new ProcessedRecordService(cfg, logger, null, null, null, () -> null);
            recordService.setActiveCreditsContributionLookup(
                (releaseId, dirHint) -> store.findActiveCreditsEnrichmentByReleaseId(releaseId, dirHint)
                    .map(MbContributionItem::getId).orElse(null));

            // 模拟 MB 远端状态开关（初始缺 L,A；提交后切为全部齐全）
            AtomicBoolean mbRemoteCompleted = new AtomicBoolean(false);
            MusicBrainzClient stubMb = new MusicBrainzClient(cfg) {
                @Override
                public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                    if (!REL_ID.equals(rawReleaseId)) return Optional.empty();
                    ReleaseTrackDetail track = mbRemoteCompleted.get()
                        ? new ReleaseTrackDetail(1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1,
                            "Starlight", 2000L, "Star Artist", List.of("Star Artist"), null, ARTIST_MBID, null,
                            List.of("Comp MB"), List.of("Lyric Web"), List.of("Local Arr"),
                            List.of(COMP_MBID), List.of(LYRIC_MBID), List.of(ARR_MBID), true, "NONE")
                        : new ReleaseTrackDetail(1, 1, "1", "66666666-6666-4666-8666-666666666661", REC_1,
                            "Starlight", 2000L, "Star Artist", List.of("Star Artist"), null, ARTIST_MBID, null,
                            List.of("Comp MB"), List.of(), List.of(),
                            List.of(COMP_MBID), List.of(), List.of(), true, "L,A");
                    return Optional.of(new ReleaseDetail(
                        REL_ID, RG_ID, "StarAlbum", null, "official", "2026-05-01", "JP",
                        null, null, "album", List.of(), false,
                        "Star Artist", List.of("Star Artist"), null, ARTIST_MBID, null,
                        "Star Label", "ST-001", null, null, 1,
                        List.of(new ReleaseMediumDetail(1, "Digital Media", null, 1, List.of(track)))));
                }
            };

            AtomicReference<Map<String, MusicMetadata>> seenMbBase = new AtomicReference<>();
            AtomicReference<Map<String, MusicMetadata>> seenLocalHints = new AtomicReference<>();
            OnlineIdentificationService stubOnline = new OnlineIdentificationService(cfg, null, tagWriter, null) {
                @Override public boolean isAvailable() { return true; }
                @Override public String activeProviderName() { return "tavily"; }

                @Override
                public KnownReleaseCreditsResult enrichCreditsForKnownRelease(
                        ReviewItem.OnlineCandidate candidate,
                        Map<String, MusicMetadata> mbExistingByPath,
                        Map<String, MusicMetadata> localHintsByPath,
                        WebSearchClient.ProgressListener progress) {
                    seenMbBase.set(new LinkedHashMap<>(mbExistingByPath));
                    seenLocalHints.set(new LinkedHashMap<>(localHintsByPath));
                    for (ReviewItem.OnlineTrack ot : candidate.getTracks()) {
                        ReviewItem.TrackCreditDetail cd = new ReviewItem.TrackCreditDetail();
                        ReviewItem.CreditFieldResult lf = new ReviewItem.CreditFieldResult();
                        lf.setStatus(ReviewItem.CreditStatus.VERIFIED);
                        lf.setNames(List.of("Lyric Web"));
                        ReviewItem.CreditEvidenceItem ev = new ReviewItem.CreditEvidenceItem();
                        ev.setUrl("https://official.example.jp/star-album");
                        ev.setQuote("Starlight 作詞：Lyric Web");
                        lf.setEvidence(List.of(ev));
                        cd.setLyricists(lf);
                        ReviewItem.CreditFieldResult af = new ReviewItem.CreditFieldResult();
                        af.setStatus(ReviewItem.CreditStatus.NOT_FOUND);
                        cd.setArrangers(af);
                        ot.setCreditDetail(cd);
                        ot.setLyricists(List.of("Lyric Web"));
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
                    Map<String, ReviewItem.EntityMbidResolution> out = new LinkedHashMap<>();
                    for (String name : creatorRolesByDisplayName.keySet()) {
                        String key = MusicBrainzArtistCache.normalizePersonKey(name);
                        ReviewItem.EntityMbidResolution res = new ReviewItem.EntityMbidResolution();
                        res.setNormalizedKey(key);
                        res.setDisplayName(name);
                        res.setStatus(ReviewItem.EntityMbidStatus.RESOLVED);
                        res.setSource(ReviewItem.EntityMbidSource.MB_SEARCH_EXACT);
                        if (name.contains("Lyric Web")) {
                            res.setSelectedMbid(LYRIC_MBID);
                            res.setSelectedName("Lyric Web");
                        } else if (name.contains("Local Arr")) {
                            res.setSelectedMbid(ARR_MBID);
                            res.setSelectedName("Local Arr");
                        }
                        out.put(key, res);
                    }
                    return new OnlineEntityMbidResolver.ResolutionSummary(out, out.size(), false);
                }
            };

            MusicBrainzCreditsEnrichmentService enrichService = new MusicBrainzCreditsEnrichmentService(
                cfg, stubMb, tagWriter, logger, stubOnline, store);

            AdminCredentialsStore adminStore = new AdminCredentialsStore(tempDir.resolve("data/admin.json"));
            SetupStateStore stateStore = new SetupStateStore(tempDir.resolve("data/setup.json"));

            try (MusicBrainzContributionService contribService = new MusicBrainzContributionService(
                     cfg, store, stubMb, tagWriter, logger, null, null, new FileSystemUtils(cfg));
                 OnlineSearchQueueService searchQueue = new OnlineSearchQueueService(cfg, null, stubOnline)) {
                searchQueue.setMbCreditsEnrichmentService(enrichService);

                Server server = new Server(0);
                ServletContextHandler ctx = new ServletContextHandler(ServletContextHandler.SESSIONS);
                ctx.addFilter(AuthFilter.class, "/api/*", EnumSet.of(DispatcherType.REQUEST));
                ctx.addServlet(new ServletHolder(new AuthServlet(adminStore, stateStore, cfg, tempDir.resolve("config.properties"))), "/api/auth/*");
                ctx.addServlet(new ServletHolder(new RecordsServlet(recordService, cfg)), "/api/records/*");
                ctx.addServlet(new ServletHolder(new SearchQueueServlet(searchQueue, null, recordService, enrichService, contribService)), "/api/search-queue/*");
                ctx.addServlet(new ServletHolder(new MbContributionServlet(contribService)), "/api/mb-contributions/*");
                server.setHandler(ctx);
                server.start();

                try {
                    String base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
                    HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

                    // 登录并获取 CSRF
                    HttpResponse<String> authResp = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/auth/setup"))
                            .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"admin\",\"password\":\"password123\"}")).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(200, authResp.statusCode());
                    String csrf = gson.fromJson(authResp.body(), JsonObject.class).get("csrfToken").getAsString();

                    // 3. RecordsServlet 筛选：只命中 StarAlbum，绝不误报历史未检记录 LegacyAlbum
                    HttpResponse<String> folderMissing = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/records/list?view=folder&missingMbCredits=1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(200, folderMissing.statusCode());
                    JsonArray folderItems = gson.fromJson(folderMissing.body(), JsonObject.class).getAsJsonArray("items");
                    assertEquals(1, folderItems.size());
                    JsonObject starFolder = folderItems.get(0).getAsJsonObject();
                    assertEquals("StarAlbum", starFolder.get("primaryAlbum").getAsString());
                    assertEquals(1, starFolder.get("mbMissingCreditsCount").getAsInt());
                    assertTrue(starFolder.get("activeContributionId") == null || starFolder.get("activeContributionId").isJsonNull());

                    // 4. 投递后台 LLM 幕后人员补全队列
                    HttpResponse<String> enqResp = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/search-queue/enqueue-mb-credits"))
                            .header("Content-Type", "application/json")
                            .header("X-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of("folderPath", monitorAlbumDir.toString())))).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(202, enqResp.statusCode(), enqResp.body());

                    // 等待队列任务完成并拿到 contributionId
                    String contribId = null;
                    long deadline = System.currentTimeMillis() + 5000;
                    while (System.currentTimeMillis() < deadline) {
                        HttpResponse<String> sq = http.send(
                            HttpRequest.newBuilder(URI.create(base + "/api/search-queue/status")).GET().build(),
                            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                        JsonArray finished = gson.fromJson(sq.body(), JsonObject.class).getAsJsonArray("finished");
                        if (finished != null && finished.size() > 0) {
                            JsonObject ft = finished.get(0).getAsJsonObject();
                            assertEquals("SUCCEEDED", ft.get("status").getAsString());
                            contribId = ft.get("contributionId").getAsString();
                            break;
                        }
                        Thread.sleep(50);
                    }
                    assertNotNull(contribId);

                    // 验证本地编曲作为线索注入而非跳过基线
                    String tk = MusicBrainzCreditsEnrichmentService.trackKey(1, 1, REC_1);
                    assertEquals(List.of("Comp MB"), seenMbBase.get().get(tk).getComposers());
                    assertNull(seenMbBase.get().get(tk).getArrangers());
                    assertEquals(List.of("Local Arr (Studio)"), seenLocalHints.get().get(tk).getArrangers());

                    // 处理记录列表现在关联到活跃补录卡片 ID
                    HttpResponse<String> folderAfterEnrich = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/records/list?view=folder&missingMbCredits=1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(contribId, gson.fromJson(folderAfterEnrich.body(), JsonObject.class)
                        .getAsJsonArray("items").get(0).getAsJsonObject().get("activeContributionId").getAsString());

                    // 5. 在工作台采纳本地线索并保存，验证增量 WorksGuide（过滤 MB 已有作曲，包含新增作词与本地采纳编曲并剥离括号）
                    HttpResponse<String> saveResp = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/mb-contributions/update-credits"))
                            .header("Content-Type", "application/json")
                            .header("X-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of(
                                "id", contribId,
                                "tracks", List.of(Map.of(
                                    "discNo", 1, "trackNo", 1, "recordingId", REC_1,
                                    "composers", List.of("Comp MB"), "composerSource", "MUSICBRAINZ",
                                    "lyricists", List.of("Lyric Web"), "lyricistSource", "ONLINE_VERIFIED",
                                    "arrangers", List.of("Local Arr (Studio)"), "arrangerSource", "LOCAL"
                                ))
                            )))).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(200, saveResp.statusCode(), saveResp.body());
                    JsonObject savedWgTrack = gson.fromJson(saveResp.body(), JsonObject.class)
                        .getAsJsonObject("worksGuide").getAsJsonArray("tracks").get(0).getAsJsonObject();
                    assertEquals(0, savedWgTrack.getAsJsonArray("composers").size(), "MB 远端已有作曲不得重复输出");
                    assertEquals(1, savedWgTrack.getAsJsonArray("lyricists").size());
                    assertEquals(1, savedWgTrack.getAsJsonArray("arrangers").size());
                    assertEquals("Local Arr", savedWgTrack.getAsJsonArray("arrangers").get(0).getAsJsonObject().get("cleanName").getAsString());
                    assertEquals("Studio", savedWgTrack.getAsJsonArray("arrangers").get(0).getAsJsonObject().get("affiliationNote").getAsString());
                    assertTrue(savedWgTrack.getAsJsonArray("arrangers").get(0).getAsJsonObject().get("needsVerification").getAsBoolean());

                    // 6. 独立原位写回本地已归档音频，校验词曲编 + 全员对齐 MBID 落盘且原 MBID 与歌词纹丝不动
                    HttpResponse<String> applyResp = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/mb-contributions/apply-local-credits"))
                            .header("Content-Type", "application/json")
                            .header("X-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of("id", contribId)))).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(200, applyResp.statusCode(), applyResp.body());
                    assertEquals(1, gson.fromJson(applyResp.body(), JsonObject.class).get("updatedFiles").getAsInt());

                    MusicMetadata finalTags = tagWriter.readTags(archivedWav.toFile());
                    assertEquals(REL_ID, finalTags.getReleaseId());
                    assertEquals(RG_ID, finalTags.getReleaseGroupId());
                    assertEquals(REC_1, finalTags.getRecordingId());
                    assertEquals(ARTIST_MBID, finalTags.getArtistId());
                    assertEquals("Keep my original lyrics", finalTags.getLyrics());
                    assertEquals(List.of("Comp MB"), finalTags.getComposers());
                    assertEquals(List.of(COMP_MBID), finalTags.getComposerIds());
                    assertEquals(List.of("Lyric Web"), finalTags.getLyricists());
                    assertEquals(List.of(LYRIC_MBID), finalTags.getLyricistIds());
                    assertEquals(List.of("Local Arr (Studio)"), finalTags.getArrangers());
                    assertEquals(List.of(ARR_MBID), finalTags.getArrangerIds());

                    // 7. 模拟用户在 MusicBrainz 提交后点击「重新校验 MB 幕后人员」：同步 SQLite 并消除处理记录页缺幕后标识
                    mbRemoteCompleted.set(true);
                    HttpResponse<String> recheckResp = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/mb-contributions/recheck-remote-credits"))
                            .header("Content-Type", "application/json")
                            .header("X-CSRF-Token", csrf)
                            .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of("id", contribId)))).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(200, recheckResp.statusCode(), recheckResp.body());
                    JsonObject rc = gson.fromJson(recheckResp.body(), JsonObject.class);
                    assertTrue(rc.get("allComplete").getAsBoolean());
                    assertEquals(0, rc.get("remainingMissingTrackCount").getAsInt());
                    assertEquals(1, rc.get("syncedRecordCount").getAsInt());

                    // 处理记录页「仅看 MB 缺幕后人员」筛选在文件夹与文件两视图下均归零
                    HttpResponse<String> folderCleared = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/records/list?view=folder&missingMbCredits=1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(0, gson.fromJson(folderCleared.body(), JsonObject.class).getAsJsonArray("items").size());
                    HttpResponse<String> fileCleared = http.send(
                        HttpRequest.newBuilder(URI.create(base + "/api/records/list?view=file&missingMbCredits=1")).GET().build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    assertEquals(0, gson.fromJson(fileCleared.body(), JsonObject.class).getAsJsonArray("items").size());
                } finally {
                    server.stop();
                }
            }
        } finally {
            dbService.close();
        }
    }

    private static void writeWav(Path path, int seconds) throws Exception {
        int sampleRate = 8000;
        int dataSize = sampleRate * 2 * seconds;
        int chunkSize = 36 + dataSize;
        byte[] wav = new byte[44 + dataSize];
        wav[0] = 'R'; wav[1] = 'I'; wav[2] = 'F'; wav[3] = 'F';
        putLeInt(wav, 4, chunkSize);
        wav[8] = 'W'; wav[9] = 'A'; wav[10] = 'V'; wav[11] = 'E';
        wav[12] = 'f'; wav[13] = 'm'; wav[14] = 't'; wav[15] = ' ';
        putLeInt(wav, 16, 16);
        wav[20] = 1; wav[22] = 1;
        putLeInt(wav, 24, sampleRate);
        putLeInt(wav, 28, sampleRate * 2);
        wav[32] = 2; wav[34] = 16;
        wav[36] = 'd'; wav[37] = 'a'; wav[38] = 't'; wav[39] = 'a';
        putLeInt(wav, 40, dataSize);
        Files.write(path, wav);
    }

    private static void putLeInt(byte[] b, int off, int val) {
        b[off] = (byte) (val & 0xFF);
        b[off + 1] = (byte) ((val >>> 8) & 0xFF);
        b[off + 2] = (byte) ((val >>> 16) & 0xFF);
        b[off + 3] = (byte) ((val >>> 24) & 0xFF);
    }
}
