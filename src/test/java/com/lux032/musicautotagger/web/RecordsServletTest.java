package com.lux032.musicautotagger.web;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.service.DatabaseService;
import com.lux032.musicautotagger.service.ProcessedFileLogger;
import com.lux032.musicautotagger.service.ProcessedRecordService;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.Filter;
import jakarta.servlet.http.HttpServletRequest;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.servlet.FilterHolder;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.net.CookieManager;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;

import static org.junit.jupiter.api.Assertions.*;

/** RecordsServlet 端到端：JSON 结构、CSRF、批量操作与 CSV 导出。 */
class RecordsServletTest {
    @TempDir
    Path tempDir;

    private Server server;
    private MusicConfig config;
    private DatabaseService db;
    private ProcessedFileLogger logger;
    private ProcessedRecordService service;
    private String base;
    private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();
    private final Gson gson = new Gson();

    @BeforeEach
    void start() throws Exception {
        var ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        config = ctor.newInstance();
        config.setDbSqlitePath(tempDir.resolve("web.db").toString());
        config.setMonitorDirectory(tempDir.resolve("music").toString());
        config.setOutputDirectory(tempDir.resolve("output").toString());
        Files.createDirectories(tempDir.resolve("output"));
        db = new DatabaseService(config);
        logger = new ProcessedFileLogger(config, db);

        for (int i = 1; i <= 3; i++) {
            Path f = Files.createDirectories(tempDir.resolve("music/Album")).resolve("0" + i + ".flac");
            Files.writeString(f, "x");
            logger.markFileAsProcessed(f.toFile(), "rec-" + i, "Artist", "Song " + i, "Album, \"Deluxe\"", "rg", null);
        }
        // 处理后源文件被删除的失败记录
        Path gone = Files.writeString(tempDir.resolve("gone.mp3"), "x");
        logger.markFileAsProcessed(gone.toFile(), "FAILED", "=cmd", "gone.mp3", "Unknown Album");
        Files.delete(gone);

        service = new ProcessedRecordService(config, logger, null, null, null, () -> null);
        server = new Server(0);
        ServletContextHandler ctx = new ServletContextHandler(ServletContextHandler.SESSIONS);
        // 模拟已登录会话：固定 CSRF token
        Filter login = (req, resp, chain) -> {
            ((HttpServletRequest) req).getSession(true).setAttribute("csrfToken", "tok");
            chain.doFilter(req, resp);
        };
        ctx.addFilter(new FilterHolder(login), "/*", EnumSet.of(DispatcherType.REQUEST));
        ctx.addServlet(new ServletHolder(new RecordsServlet(service, config)), "/api/records/*");
        server.setHandler(ctx);
        server.start();
        base = "http://127.0.0.1:" + ((ServerConnector) server.getConnectors()[0]).getLocalPort();
    }

    @AfterEach
    void stop() throws Exception {
        if (server != null) server.stop();
        if (db != null) db.close();
    }

    private HttpResponse<String> get(String path) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create(base + path)).GET().build(),
            HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> post(String path, String json, String token) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(base + path))
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json));
        if (token != null) b.header("X-CSRF-Token", token);
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    @Test
    void listReturnsPageCountsAndEnrichedItems() throws Exception {
        HttpResponse<String> resp = get("/api/records/list?limit=2&sort=TITLE&status=SUCCESS");
        assertEquals(200, resp.statusCode());
        JsonObject body = gson.fromJson(resp.body(), JsonObject.class);
        assertEquals(3, body.get("total").getAsInt());
        assertEquals(4, body.getAsJsonObject("counts").get("ALL").getAsInt());
        assertEquals(1, body.getAsJsonObject("counts").get("FAILED").getAsInt());
        assertEquals("SQLite", body.get("storage").getAsString());
        var items = body.getAsJsonArray("items");
        assertEquals(2, items.size());
        JsonObject first = items.get(0).getAsJsonObject();
        assertEquals("Song 1", first.get("title").getAsString());
        assertEquals("SUCCESS", first.get("status").getAsString());
        assertTrue(first.get("sourceExists").getAsBoolean());
        assertTrue(first.get("inMonitorDirectory").getAsBoolean());
        assertNotNull(first.get("processedTime"));
    }

    @Test
    void postRequiresCsrfToken() throws Exception {
        get("/api/records/list"); // 建立会话
        assertEquals(403, post("/api/records/forget", "{\"paths\":[\"x\"]}", null).statusCode());
        assertEquals(403, post("/api/records/forget", "{\"paths\":[\"x\"]}", "wrong").statusCode());
        assertEquals(400, post("/api/records/forget", "{}", "tok").statusCode());
    }

    @Test
    void previewThenReidentifyByFilterAndForgetByPath() throws Exception {
        get("/api/records/list");
        String albumFilter = "{\"filter\":{\"album\":\"Album, \\\"Deluxe\\\"\"}}";
        JsonObject preview = gson.fromJson(post("/api/records/preview", albumFilter, "tok").body(), JsonObject.class);
        assertEquals(3, preview.get("total").getAsInt());
        assertEquals(3, preview.get("requeueable").getAsInt());
        assertFalse(preview.get("monitoringActive").getAsBoolean());

        HttpResponse<String> rejected = post("/api/records/reidentify", albumFilter, "tok");
        assertEquals(500, rejected.statusCode());
        JsonObject reid = gson.fromJson(rejected.body(), JsonObject.class);
        assertEquals("records.operation.failed", reid.get("error").getAsString());
        assertTrue(reid.get("message").getAsString().contains("consumer unavailable"));

        String gone = new File(tempDir.toFile(), "gone.mp3").getAbsolutePath();
        JsonObject missingPreview = gson.fromJson(post("/api/records/preview",
            gson.toJson(java.util.Map.of("paths", java.util.List.of(gone))), "tok").body(), JsonObject.class);
        assertEquals(1, missingPreview.get("sourceMissing").getAsInt());

        JsonObject forget = gson.fromJson(post("/api/records/forget",
            gson.toJson(java.util.Map.of("paths", java.util.List.of(gone))), "tok").body(), JsonObject.class);
        assertEquals(1, forget.get("removed").getAsInt());

        JsonObject after = gson.fromJson(get("/api/records/list").body(), JsonObject.class);
        assertEquals(3, after.get("total").getAsInt(), "Rejected reidentify preserves the three album records");
    }

    @Test
    void exportProducesExcelFriendlyCsv() throws Exception {
        HttpResponse<String> resp = get("/api/records/export?q=" + URLEncoder.encode("", StandardCharsets.UTF_8));
        assertEquals(200, resp.statusCode());
        assertTrue(resp.headers().firstValue("Content-Disposition").orElse("").contains("processed-records-"));
        String csv = resp.body();
        assertTrue(csv.startsWith("\uFEFFstatus,processed_time"), "UTF-8 BOM + 表头");
        assertTrue(csv.contains(",folder_path\r\n"), "表头末尾包含 folder_path 列");
        assertTrue(csv.contains("\"Album, \"\"Deluxe\"\"\""), "逗号与引号需正确转义");
        assertTrue(csv.contains(",'=cmd,"), "公式注入防护");
        assertEquals(5, csv.split("\r\n").length);
    }

    @Test
    void folderViewListExpandPreviewAndForgetWorkEndToEnd() throws Exception {
        HttpResponse<String> resp = get("/api/records/list?view=folder&sort=PATH");
        assertEquals(200, resp.statusCode());
        JsonObject body = gson.fromJson(resp.body(), JsonObject.class);
        assertEquals("folder", body.get("view").getAsString());
        assertEquals(2, body.get("total").getAsInt());
        assertEquals(4, body.get("totalFiles").getAsInt());
        assertEquals(1, body.getAsJsonObject("counts").get("SUCCESS").getAsInt());
        assertEquals(1, body.getAsJsonObject("counts").get("FAILED").getAsInt());

        String albumFolderPath = null;
        for (var el : body.getAsJsonArray("items")) {
            JsonObject f = el.getAsJsonObject();
            if ("Album".equals(f.get("folderName").getAsString())) {
                albumFolderPath = f.get("folderPath").getAsString();
                assertEquals("Album, \"Deluxe\"", f.get("primaryAlbum").getAsString());
                assertEquals(3, f.get("totalCount").getAsInt());
                assertEquals("rg", f.get("coverReleaseGroupId").getAsString());
            }
        }
        assertNotNull(albumFolderPath);

        // 展开文件夹子文件
        HttpResponse<String> filesResp = get("/api/records/folder-files?folder=" + URLEncoder.encode(albumFolderPath, StandardCharsets.UTF_8));
        assertEquals(200, filesResp.statusCode());
        JsonObject filesBody = gson.fromJson(filesResp.body(), JsonObject.class);
        assertEquals(3, filesBody.getAsJsonArray("items").size());

        // 按文件夹预览与删除
        String payload = gson.toJson(java.util.Map.of("folders", java.util.List.of(albumFolderPath)));
        JsonObject preview = gson.fromJson(post("/api/records/preview", payload, "tok").body(), JsonObject.class);
        assertEquals(1, preview.get("folderCount").getAsInt());
        assertEquals(3, preview.get("total").getAsInt());

        JsonObject forget = gson.fromJson(post("/api/records/forget", payload, "tok").body(), JsonObject.class);
        assertEquals(3, forget.get("removed").getAsInt());

        JsonObject after = gson.fromJson(get("/api/records/list?view=folder").body(), JsonObject.class);
        assertEquals(1, after.get("total").getAsInt());
    }

    @Test
    void missingMbCreditsFilterAndActiveContributionLinkWorkInFileAndFolderViews() throws Exception {
        String relId = "44444444-4444-4444-8444-444444444444";
        Path f1 = Files.createDirectories(tempDir.resolve("music/IncompleteAlbum")).resolve("01.flac");
        Path f2 = tempDir.resolve("music/IncompleteAlbum/02.flac");
        Files.writeString(f1, "a");
        Files.writeString(f2, "b");
        logger.markFileAsProcessed(f1.toFile(), "77777777-7777-4777-8777-777777777771",
            "Artist", "Track 1", "IncompleteAlbum", "rg-inc", null, relId, "L,A");
        logger.markFileAsProcessed(f2.toFile(), "77777777-7777-4777-8777-777777777772",
            "Artist", "Track 2", "IncompleteAlbum", "rg-inc", null, relId, "NONE");
        service.setActiveCreditsContributionLookup((rid, dir) -> relId.equals(rid) ? "contrib-credits-1" : null);

        // 文件视图仅返回缺幕后人员的 1 条（老记录与 NONE 不误报）
        JsonObject fileFiltered = gson.fromJson(get("/api/records/list?view=file&missingMbCredits=1").body(), JsonObject.class);
        assertEquals(1, fileFiltered.get("total").getAsInt());
        JsonObject item = fileFiltered.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("L,A", item.get("mbMissingCredits").getAsString());
        assertEquals(relId, item.get("mbReleaseId").getAsString());
        assertEquals("contrib-credits-1", item.get("activeContributionId").getAsString());

        // 文件夹视图仅返回含缺失曲目的 1 个文件夹并聚合计数与活跃卡片 ID
        JsonObject folderFiltered = gson.fromJson(get("/api/records/list?view=folder&missingMbCredits=1").body(), JsonObject.class);
        assertEquals(1, folderFiltered.get("total").getAsInt());
        JsonObject folder = folderFiltered.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("IncompleteAlbum", folder.get("folderName").getAsString());
        assertEquals(1, folder.get("mbMissingCreditsCount").getAsInt());
        assertEquals(2, folder.get("mbMissingCreditsCheckedCount").getAsInt());
        assertEquals(relId, folder.get("primaryReleaseId").getAsString());
        assertEquals("contrib-credits-1", folder.get("activeContributionId").getAsString());
    }

    @Test
    void missingAcoustIdFilterAndManualSubmitAcoustIdEndpointWorkEndToEnd() throws Exception {
        String relId = "3a0de701-4829-45f7-86a4-0984254df70b";
        String recMiss = "3a2e99ac-6e92-4078-b114-83cd2981a46d";
        String recHit = "3a2e99ac-6e92-4078-b114-83cd2981a46e";
        Path srcDir = Files.createDirectories(tempDir.resolve("music/LusterPiece"));
        Path outDir = Files.createDirectories(tempDir.resolve("output/Artist/LusterPiece"));
        Path src1 = Files.writeString(srcDir.resolve("01.flac"), "audio1");
        Path src2 = Files.writeString(srcDir.resolve("02.flac"), "audio2");
        Path out1 = Files.writeString(outDir.resolve("01.flac"), "audio1-out");
        Path out2 = Files.writeString(outDir.resolve("02.flac"), "audio2-out");

        logger.markFileAsProcessed(src1.toFile(), recMiss, "鈴木このみ", "Luster piece", "Luster piece",
            "rg-luster", out1.toString(), relId, "NONE", Boolean.TRUE);
        logger.markFileAsProcessed(src2.toFile(), recHit, "鈴木このみ", "Luster piece (Inst)", "Luster piece",
            "rg-luster", out2.toString(), relId, "NONE", Boolean.FALSE);

        // 1. 筛选 missingAcoustId=1 在文件与文件夹视图均只命中缺声纹记录
        JsonObject fileList = gson.fromJson(get("/api/records/list?view=file&missingAcoustId=1").body(), JsonObject.class);
        assertEquals(1, fileList.get("total").getAsInt());
        assertFalse(fileList.get("acoustIdUserKeySet").getAsBoolean());
        assertTrue(fileList.getAsJsonArray("items").get(0).getAsJsonObject().get("acoustIdMissing").getAsBoolean());

        JsonObject folderList = gson.fromJson(get("/api/records/list?view=folder&missingAcoustId=1").body(), JsonObject.class);
        assertEquals(1, folderList.get("total").getAsInt());
        JsonObject folder = folderList.getAsJsonArray("items").get(0).getAsJsonObject();
        assertEquals("LusterPiece", folder.get("folderName").getAsString());
        assertEquals(1, folder.get("acoustIdMissingCount").getAsInt());
        String folderPath = folder.get("folderPath").getAsString();

        // 2. 未配置 userApiKey 时返回 400 + 固定错误码（不泄露密钥）
        config.setAcoustIdApiKey("client-key-test");
        config.setAcoustIdUserApiKey("");
        String folderPayload = gson.toJson(java.util.Map.of("folders", java.util.List.of(folderPath)));
        HttpResponse<String> noUserKey = post("/api/records/submit-acoustid", folderPayload, "tok");
        assertEquals(400, noUserKey.statusCode());
        assertEquals("acoustid.user.key.missing", gson.fromJson(noUserKey.body(), JsonObject.class).get("error").getAsString());

        // 3. 配置 userApiKey + stub AudioFingerprintService -> 提交成功、跳过已命中曲目、并清除 acoustid_missing
        config.setAcoustIdUserApiKey("user-key-test");
        java.util.List<String> submittedRecIds = new java.util.ArrayList<>();
        com.lux032.musicautotagger.service.AudioFingerprintService stubFp =
            new com.lux032.musicautotagger.service.AudioFingerprintService(config) {
                @Override
                public AudioFingerprint generateFingerprint(File audioFile) {
                    AudioFingerprint fp = new AudioFingerprint();
                    fp.setDuration(240);
                    fp.setFingerprint("AQAA-stub-fp");
                    return fp;
                }

                @Override
                public AcoustIdSubmitResult submitFingerprints(
                        java.util.List<AcoustIdSubmissionItem> items,
                        java.util.function.Consumer<java.util.List<String>> onBatchSubmitted) {
                    java.util.List<String> ids = new java.util.ArrayList<>();
                    for (AcoustIdSubmissionItem it : items) {
                        submittedRecIds.add(it.recordingMbid());
                        ids.add(it.recordingMbid());
                    }
                    if (onBatchSubmitted != null) {
                        onBatchSubmitted.accept(ids);
                    }
                    return new AcoustIdSubmitResult(true, items.size(), java.util.List.of("sub-1"));
                }
            };
        service.setFingerprintService(stubFp);

        HttpResponse<String> okResp = post("/api/records/submit-acoustid", folderPayload, "tok");
        assertEquals(200, okResp.statusCode());
        JsonObject okBody = gson.fromJson(okResp.body(), JsonObject.class);
        assertTrue(okBody.get("success").getAsBoolean());
        assertEquals(1, okBody.get("submittedCount").getAsInt());
        assertEquals(1, okBody.get("skippedCount").getAsInt());
        assertEquals(1, okBody.get("syncedRecordCount").getAsInt());
        assertEquals(java.util.List.of(recMiss), submittedRecIds);

        // 再次查询缺声纹列表应清零
        JsonObject after = gson.fromJson(get("/api/records/list?view=file&missingAcoustId=1").body(), JsonObject.class);
        assertEquals(0, after.get("total").getAsInt());
        assertTrue(after.get("acoustIdReady").getAsBoolean());
        assertTrue(after.get("acoustIdUserKeySet").getAsBoolean());
    }
}
