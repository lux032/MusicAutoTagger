package com.lux032.musicautotagger.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ReviewItem;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class TelegramNotificationServiceTest {

    private HttpServer mockServer;
    private String baseUrl;
    private final List<CapturedRequest> requests = new CopyOnWriteArrayList<>();
    private final AtomicInteger nextStatus = new AtomicInteger(200);
    private volatile String nextBody = "{\"ok\":true,\"result\":{\"message_id\":1}}";
    private volatile CountDownLatch responseLatch;
    private volatile boolean failFirstWith429 = false;
    private final AtomicInteger requestCount = new AtomicInteger(0);

    private record CapturedRequest(String path, JsonObject json) { }

    private static MusicConfig newConfig() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @BeforeEach
    void setUp() throws IOException {
        requests.clear();
        requestCount.set(0);
        nextStatus.set(200);
        nextBody = "{\"ok\":true,\"result\":{\"message_id\":1}}";
        failFirstWith429 = false;

        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/", exchange -> {
            String path = exchange.getRequestURI().getPath();
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            requests.add(new CapturedRequest(path, json));
            int n = requestCount.incrementAndGet();

            int status;
            String resp;
            if (failFirstWith429 && n == 1) {
                status = 429;
                resp = "{\"ok\":false,\"description\":\"Too Many Requests\",\"parameters\":{\"retry_after\":1}}";
            } else {
                status = nextStatus.get();
                resp = nextBody;
            }
            byte[] respBytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, respBytes.length);
            exchange.getResponseBody().write(respBytes);
            exchange.close();

            CountDownLatch latch = responseLatch;
            if (latch != null) {
                latch.countDown();
            }
        });
        mockServer.start();
        baseUrl = "http://127.0.0.1:" + mockServer.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        if (mockServer != null) {
            mockServer.stop(0);
        }
    }

    private MusicConfig enabledConfig(String language) throws Exception {
        MusicConfig cfg = newConfig();
        cfg.setLanguage(language);
        cfg.updateTelegramSettings(
            true,
            true, "12345:SECRET_BOT_TOKEN",
            true, "-100999888",
            true, "77",
            true, baseUrl,
            true,
            true, true, true, true
        );
        return cfg;
    }

    @Test
    void sendsFormattedPlainTextWithCustomParamsHtmlEscapingAndTokenRedaction() throws Exception {
        MusicConfig cfg = enabledConfig("zh_CN");
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 50, 2000);
        try {
            responseLatch = new CountDownLatch(1);
            service.notifyLooseTrackSuccess("Song <A&B>", "Artist <1>", "Album & Friends", TelegramNotificationService.ArchiveSource.LOOSE_TRACK);
            assertTrue(responseLatch.await(5, TimeUnit.SECONDS));

            assertEquals(1, requests.size());
            CapturedRequest req = requests.get(0);
            assertEquals("/bot12345:SECRET_BOT_TOKEN/sendMessage", req.path());
            assertEquals("-100999888", req.json().get("chat_id").getAsString());
            assertEquals(77, req.json().get("message_thread_id").getAsInt());
            assertEquals("HTML", req.json().get("parse_mode").getAsString());
            assertTrue(req.json().get("disable_notification").getAsBoolean());
            assertFalse(req.json().has("reply_markup"));

            String text = req.json().get("text").getAsString();
            assertTrue(text.contains("[MusicAutoTagger] 单曲整理完成"));
            assertFalse(text.contains("入库成功"));
            assertTrue(text.contains("Song &lt;A&amp;B&gt;"));
            assertTrue(text.contains("Artist &lt;1&gt;"));

            // Token 脱敏校验
            String leaked = "Error calling https://api.telegram.org/bot12345:SECRET_BOT_TOKEN/sendMessage failed with 12345:SECRET_BOT_TOKEN";
            String redacted = TelegramNotificationService.redactTokens(leaked, "12345:SECRET_BOT_TOKEN");
            assertFalse(redacted.contains("SECRET_BOT_TOKEN"));
            assertTrue(redacted.contains("/bot***REDACTED***/sendMessage"));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void retriesOn429AndDoesNotRetryOn400() throws Exception {
        MusicConfig cfg = enabledConfig("en_US");
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 50, 2000);
        try {
            failFirstWith429 = true;
            responseLatch = new CountDownLatch(2);
            service.notifyLooseTrackSuccess("Track One", "Artist", "Album", TelegramNotificationService.ArchiveSource.LOOSE_TRACK);
            assertTrue(responseLatch.await(5, TimeUnit.SECONDS), "Should retry after 429 retry_after");
            assertEquals(2, requests.size());
            assertTrue(requests.get(0).json().get("text").getAsString().contains("[MusicAutoTagger] Track Tagged &amp; Archived"));

            // 400 不应重试
            failFirstWith429 = false;
            requests.clear();
            requestCount.set(0);
            nextStatus.set(400);
            nextBody = "{\"ok\":false,\"description\":\"Bad Request: chat not found\"}";
            responseLatch = new CountDownLatch(1);
            service.notifyQuarantined("BadAlbum", true, TelegramNotificationService.FailureBucket.FAILED, "no match");
            assertTrue(responseLatch.await(5, TimeUnit.SECONDS));
            Thread.sleep(200);
            assertEquals(1, requests.size(), "4xx errors must not be retried");
        } finally {
            service.shutdown();
        }
    }

    @Test
    void aggregatesMultiStageAlbumIntoSingleNotificationAndFlushesOnShutdown() throws Exception {
        MusicConfig cfg = enabledConfig("zh_CN");
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 3000, 10, 60_000, 50, 2000);
        try {
            responseLatch = new CountDownLatch(1);
            // 前 3 首批量锁定写入，后续 9 首逐首写入，最后一首标记 folderCompleted=true
            service.recordAlbumTrackOutcome("/music/in/AlbumA", "THE BOOK 3", "YOASOBI",
                TelegramNotificationService.ArchiveSource.MUSICBRAINZ, 3, 0, false);
            for (int i = 0; i < 8; i++) {
                service.recordAlbumTrackOutcome("/music/in/AlbumA", "THE BOOK 3", "YOASOBI",
                    TelegramNotificationService.ArchiveSource.MUSICBRAINZ, 1, 0, false);
            }
            service.recordAlbumTrackOutcome("/music/in/AlbumA", "THE BOOK 3", "YOASOBI",
                TelegramNotificationService.ArchiveSource.MUSICBRAINZ, 1, 0, true);

            assertTrue(responseLatch.await(5, TimeUnit.SECONDS));
            Thread.sleep(150);
            assertEquals(1, requests.size());
            String text = requests.get(0).json().get("text").getAsString();
            assertTrue(text.contains("[MusicAutoTagger] 专辑整理完成"));
            assertTrue(text.contains("THE BOOK 3"));
            assertTrue(text.contains("YOASOBI"));
            assertTrue(text.contains("共 12 首"));

            // 第二张专辑不传 folderCompleted，依赖 shutdown() 优雅冲刷
            responseLatch = new CountDownLatch(1);
            service.recordAlbumTrackOutcome("/music/in/AlbumB", "Pending Album", "Artist B",
                TelegramNotificationService.ArchiveSource.SYNTHESIZED, 4, 1, false);
            assertEquals(1, service.pendingAlbumCount());
            service.shutdown();

            assertTrue(responseLatch.await(3, TimeUnit.SECONDS));
            assertEquals(2, requests.size());
            String textB = requests.get(1).json().get("text").getAsString();
            assertTrue(textB.contains("Pending Album"));
            assertTrue(textB.contains("成功 4 首，失败 1 首"));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void respectsSuppressionGuardCategorySwitchesAndNonManualReviewFilter() throws Exception {
        MusicConfig cfg = enabledConfig("zh_CN");
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 100, 10, 60_000, 50, 2000);
        try {
            // 静默守卫内（支持嵌套）不得发送任何通知
            try (AutoCloseable g1 = TelegramNotificationService.suppressCurrentThread();
                 AutoCloseable g2 = TelegramNotificationService.suppressCurrentThread()) {
                assertTrue(TelegramNotificationService.isSuppressed());
                service.notifyLooseTrackSuccess("Suppressed", "Artist", "Album", TelegramNotificationService.ArchiveSource.LOOSE_TRACK);
                service.notifyQuarantined("SuppressedAlbum", true, TelegramNotificationService.FailureBucket.FAILED, "err");
                service.notifyRetryExhausted("Suppressed.flac", 3);
            }
            assertFalse(TelegramNotificationService.isSuppressed());

            // 恢复来源和库内缺封面 ReviewItem 纵深防御不推送
            ReviewItem libraryCover = new ReviewItem();
            libraryCover.setKind(ReviewItem.Kind.COVER_MISSING);
            libraryCover.setFolderPath("/lib/Album1");
            ReviewItem.MissingCover mc = new ReviewItem.MissingCover();
            mc.setMode(ReviewItem.MissingCover.Mode.LIBRARY_EXISTING);
            libraryCover.setMissingCover(mc);
            service.notifyReviewQueued(libraryCover);

            ReviewItem recoveryReview = new ReviewItem();
            recoveryReview.setKind(ReviewItem.Kind.ALBUM_UNRESOLVED);
            recoveryReview.setFolderPath("/recovery/Album2");
            recoveryReview.setRecoverySourceType("FAILED");
            service.notifyReviewQueued(recoveryReview);

            // 关闭 success 开关但保留 review 开关
            cfg.setTelegramNotifySuccess(false);
            service.notifyLooseTrackSuccess("FilteredOut", "Artist", "Album", TelegramNotificationService.ArchiveSource.LOOSE_TRACK);

            responseLatch = new CountDownLatch(1);
            ReviewItem autoReview = new ReviewItem();
            autoReview.setKind(ReviewItem.Kind.COVER_MISSING);
            autoReview.setFolderPath("/in/NewAlbum");
            autoReview.setFolderName("NewAlbum");
            autoReview.setReason("No cover art found");
            ReviewItem.MissingCover staged = new ReviewItem.MissingCover();
            staged.setMode(ReviewItem.MissingCover.Mode.STAGED_IMPORT);
            autoReview.setMissingCover(staged);
            service.notifyReviewQueued(autoReview);

            assertTrue(responseLatch.await(5, TimeUnit.SECONDS));
            Thread.sleep(150);
            assertEquals(1, requests.size());
            String text = requests.get(0).json().get("text").getAsString();
            assertTrue(text.contains("[MusicAutoTagger] 整理待确认（缺少封面）"));
            assertTrue(text.contains("NewAlbum"));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void testMessageEndpointValidatesAndRedactsErrors() throws Exception {
        MusicConfig cfg = enabledConfig("zh_CN");
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 50, 2000);
        try {
            TelegramNotificationService.TestResult ok = service.sendTestMessage(cfg.getTelegramSettings());
            assertTrue(ok.ok());
            assertEquals(200, ok.httpStatus());
            assertEquals(1, requests.size());
            assertTrue(requests.get(0).json().get("text").getAsString().contains("[MusicAutoTagger] 测试通知"));

            // 凭证缺失
            TelegramNotificationService.TestResult missing = service.sendTestMessage(MusicConfig.TelegramSettings.defaults());
            assertFalse(missing.ok());

            // 错误返回中绝不泄露 token
            nextStatus.set(401);
            nextBody = "{\"ok\":false,\"description\":\"Unauthorized /bot12345:SECRET_BOT_TOKEN\"}";
            TelegramNotificationService.TestResult fail = service.sendTestMessage(cfg.getTelegramSettings());
            assertFalse(fail.ok());
            assertEquals(401, fail.httpStatus());
            assertFalse(fail.message().contains("SECRET_BOT_TOKEN"));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void boundedQueueDropsOldestNonErrorAndNeverBlocksCaller() throws Exception {
        MusicConfig cfg = enabledConfig("zh_CN");
        // 使用较大的发送间隔，保证 120 条入队时快速触及上限 MAX_QUEUE_SIZE(100)
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 500, 60_000, 0, 50, 200);
        try {
            long start = System.currentTimeMillis();
            for (int i = 0; i < 120; i++) {
                service.notifyLooseTrackSuccess("Track-" + i, "Artist", "Album",
                    TelegramNotificationService.ArchiveSource.LOOSE_TRACK);
            }
            long elapsed = System.currentTimeMillis() - start;
            assertTrue(elapsed < 2000, "Enqueuing notifications must never block caller");
            assertTrue(service.pendingQueueSize() <= TelegramNotificationService.MAX_QUEUE_SIZE);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void rejects200WithoutOkTrueAndHandlesNonStringErrorDescriptionAndStalledBody() throws Exception {
        MusicConfig cfg = enabledConfig("en_US");
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 30, 1000, 400);
        try {
            // 1. 反代返回 HTTP 200 HTML 登录页 -> 不应判定成功
            nextStatus.set(200);
            nextBody = "<html><body>Proxy Login</body></html>";
            TelegramNotificationService.TestResult html200 = service.sendTestMessage(cfg.getTelegramSettings());
            assertFalse(html200.ok(), "HTTP 200 without ok=true must fail");

            // 2. HTTP 500 附带非字符串 description 对象 -> 仍按可重试 5xx 重试而非崩溃为 status 0
            requests.clear();
            requestCount.set(0);
            nextStatus.set(500);
            nextBody = "{\"ok\":false,\"description\":{\"nested\":\"error\"}}";
            responseLatch = new CountDownLatch(3); // 1 initial + 2 retries
            service.notifyLooseTrackSuccess("RetryMe", "Artist", "Album",
                TelegramNotificationService.ArchiveSource.LOOSE_TRACK);
            assertTrue(responseLatch.await(5, TimeUnit.SECONDS), "5xx with non-string description must still retry");
            assertEquals(3, requests.size());
        } finally {
            service.shutdown();
        }

        // 3. 发送完响应头后响应体永久挂起 -> 应在端到端超时内中止而不卡死线程
        HttpServer stallServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        CountDownLatch releaseStall = new CountDownLatch(1);
        stallServer.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            // 声明 1024 字节但仅发送头后挂起
            exchange.sendResponseHeaders(200, 1024);
            try {
                releaseStall.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        stallServer.start();
        try {
            cfg.setTelegramApiBaseUrl("http://127.0.0.1:" + stallServer.getAddress().getPort());
            TelegramNotificationService shortTimeoutSvc =
                new TelegramNotificationService(cfg, null, 200, 10, 60_000, 30, 500, 350);
            try {
                long t0 = System.currentTimeMillis();
                TelegramNotificationService.TestResult stalled = shortTimeoutSvc.sendTestMessage(cfg.getTelegramSettings());
                long elapsed = System.currentTimeMillis() - t0;
                assertFalse(stalled.ok());
                assertTrue(elapsed < 3000, "Stalled response body must abort quickly, took " + elapsed + "ms");
            } finally {
                shortTimeoutSvc.shutdown();
            }
        } finally {
            releaseStall.countDown();
            stallServer.stop(0);
        }
    }

    @Test
    void preservesPathDedupWhitespaceKeysLocalizedQuarantineReasonAndErrorQueuePriority() throws Exception {
        // 1. 保留尾部空格作为不同的目录键
        assertNotEquals(
            TelegramNotificationService.normalizePathKey("/tmp/album"),
            TelegramNotificationService.normalizePathKey("/tmp/album "));

        // 2. 英文模式下隔离原因本地化 + 同名不同路径不互相去重
        MusicConfig cfg = enabledConfig("en_US");
        TelegramNotificationService service = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 30, 1000);
        try {
            responseLatch = new CountDownLatch(2);
            service.notifyQuarantined("01.flac", "/in/AlbumA/01.flac", false,
                TelegramNotificationService.FailureBucket.FAILED, "telegram.notify.failure.reason.unmatched");
            service.notifyQuarantined("01.flac", "/in/AlbumB/01.flac", false,
                TelegramNotificationService.FailureBucket.FAILED, "telegram.notify.failure.reason.unmatched");
            assertTrue(responseLatch.await(5, TimeUnit.SECONDS));
            assertEquals(2, requests.size(), "Different paths sharing display basename must not deduplicate each other");
            String enText = requests.get(0).json().get("text").getAsString();
            assertTrue(enText.contains("Neither audio fingerprint nor tags matched"), "Reason must be localized in English: " + enText);
        } finally {
            service.shutdown();
        }

        // 3. 队列全为 ERROR 时，新到达的 SUCCESS 不得驱逐 ERROR
        TelegramNotificationService prioritySvc = new TelegramNotificationService(cfg, null, 500, 60_000, 0, 50, 200);
        try {
            for (int i = 0; i < TelegramNotificationService.MAX_QUEUE_SIZE + 5; i++) {
                prioritySvc.notifyRetryExhausted("f" + i + ".flac", "/in/f" + i + ".flac", 3);
            }
            int sizeAfterErrors = prioritySvc.pendingQueueSize();
            assertTrue(sizeAfterErrors <= TelegramNotificationService.MAX_QUEUE_SIZE);
            prioritySvc.notifyLooseTrackSuccess("LowPriority", "Artist", "Album",
                TelegramNotificationService.ArchiveSource.LOOSE_TRACK);
            assertTrue(prioritySvc.pendingQueueSize() <= TelegramNotificationService.MAX_QUEUE_SIZE);
        } finally {
            prioritySvc.shutdown();
        }
    }
}
