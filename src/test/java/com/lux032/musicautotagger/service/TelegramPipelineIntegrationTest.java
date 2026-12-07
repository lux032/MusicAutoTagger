package com.lux032.musicautotagger.service;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ProcessResult;
import com.lux032.musicautotagger.model.ReviewDiagnosis;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.util.FileSystemUtils;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class TelegramPipelineIntegrationTest {

    private HttpServer mockServer;
    private String baseUrl;
    private final List<String> sentTexts = new CopyOnWriteArrayList<>();
    private volatile CountDownLatch latch;

    private static MusicConfig newConfig() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @BeforeEach
    void setUp() throws IOException {
        sentTexts.clear();
        mockServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mockServer.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonObject json = JsonParser.parseString(body).getAsJsonObject();
            sentTexts.add(json.get("text").getAsString());
            byte[] resp = "{\"ok\":true,\"result\":{\"message_id\":1}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
            CountDownLatch l = latch;
            if (l != null) {
                l.countDown();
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

    private MusicConfig buildConfig(Path tempDir) throws Exception {
        MusicConfig cfg = newConfig();
        cfg.setLanguage("zh_CN");
        cfg.setMonitorDirectory(tempDir.resolve("in").toString());
        cfg.setOutputDirectory(tempDir.resolve("out").toString());
        cfg.setFailedDirectory(tempDir.resolve("failed").toString());
        cfg.setPartialDirectory(tempDir.resolve("partial").toString());
        cfg.setDbType("file");
        cfg.setProcessedFileLogPath(tempDir.resolve("processed.log").toString());
        cfg.setReviewQueuePath(tempDir.resolve("review-queue.json").toString());
        cfg.setReviewStagingDirectory(tempDir.resolve("staging").toString());
        cfg.setMaxRetries(1);
        cfg.updateTelegramSettings(
            true,
            true, "999:TOKEN_TEST",
            true, "10001",
            true, "",
            true, baseUrl,
            false,
            true, true, true, true
        );
        Files.createDirectories(tempDir.resolve("in"));
        Files.createDirectories(tempDir.resolve("out"));
        return cfg;
    }

    @Test
    void reviewQueueNotifiesOnceForNewAutoItemAndStaysSilentForLibraryAndRecovery(@TempDir Path tempDir) throws Exception {
        MusicConfig cfg = buildConfig(tempDir);
        TelegramNotificationService notifier = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 50, 1000);
        try {
            ReviewQueueService queue = new ReviewQueueService(cfg);
            queue.setTelegramNotificationService(notifier);

            Path albumDir = tempDir.resolve("in").resolve("UnknownComp");
            Files.createDirectories(albumDir);
            Path f1 = albumDir.resolve("01.flac");
            Files.writeString(f1, "dummy");
            MusicMetadata md = new MusicMetadata();
            md.setTitle("Track 1");
            md.setArtist("Artist A");
            FolderAlbumCache.PendingFile pf = new FolderAlbumCache.PendingFile(f1.toFile(), f1.toFile(), null, md, null);
            FolderAlbumCache.CachedAlbumInfo synth = new FolderAlbumCache.CachedAlbumInfo(
                null, null, "UnknownComp", "Various Artists", 1, "", null, true, 0.5, FolderAlbumCache.CacheSource.DURATION_SEQUENCE);

            latch = new CountDownLatch(1);
            ReviewItem created = queue.enqueue(albumDir.toString(), List.of(pf), synth, List.of(), List.of(180),
                "无法确定专辑", 0.5, ReviewDiagnosis.of(ReviewDiagnosis.NO_DOMINANT_ALBUM));
            assertNotNull(created);
            assertTrue(latch.await(5, TimeUnit.SECONDS));

            // 重复刷新同一个待确认目录不应再次通知
            queue.enqueue(albumDir.toString(), List.of(pf), synth, List.of(), List.of(180),
                "无法确定专辑", 0.5, ReviewDiagnosis.of(ReviewDiagnosis.NO_DOMINANT_ALBUM));

            // 恢复来源条目与库内缺封面扫描条目必须静默
            Path recDir = tempDir.resolve("failed").resolve("RecAlbum");
            Files.createDirectories(recDir);
            Path rf = recDir.resolve("01.flac");
            Files.writeString(rf, "dummy");
            queue.enqueueRecoveryFolder(recDir.toString(), "FAILED", List.of(rf.toFile()), new TagWriterService(cfg), "ev-hash-1");

            ReviewItem.MissingCover libCover = new ReviewItem.MissingCover();
            libCover.setMode(ReviewItem.MissingCover.Mode.LIBRARY_EXISTING);
            libCover.setAlbumTitle("LibAlbum");
            queue.enqueueLibraryMissingCover(tempDir.resolve("out").resolve("LibAlbum").toString(),
                List.of(rf.toFile()), new TagWriterService(cfg), libCover);

            Thread.sleep(250);
            assertEquals(1, sentTexts.size(), "Only the initial auto review item should notify");
            assertTrue(sentTexts.get(0).contains("[MusicAutoTagger] 整理待确认（专辑未定）"));
            assertTrue(sentTexts.get(0).contains("UnknownComp"));
        } finally {
            notifier.shutdown();
        }
    }

    @Test
    void failedFileHandlerSendsSingleAlbumQuarantineNotification(@TempDir Path tempDir) throws Exception {
        MusicConfig cfg = buildConfig(tempDir);
        TelegramNotificationService notifier = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 50, 1000);
        try {
            ProcessedFileLogger logger = new ProcessedFileLogger(cfg, null);
            TagWriterService tagWriter = new TagWriterService(cfg);
            FileSystemUtils fsUtils = new FileSystemUtils(cfg);
            FailedFileHandler handler = new FailedFileHandler(cfg, tagWriter, null, logger, fsUtils);
            handler.setTelegramNotificationService(notifier);

            Path albumDir = tempDir.resolve("in").resolve("UnrecognizedAlbum");
            Files.createDirectories(albumDir);
            File f1 = albumDir.resolve("01.mp3").toFile();
            File f2 = albumDir.resolve("02.mp3").toFile();
            Files.writeString(f1.toPath(), "not-audio");
            Files.writeString(f2.toPath(), "not-audio");

            latch = new CountDownLatch(1);
            handler.handleAlbumFileFailed(f1, albumDir.toFile());
            assertTrue(latch.await(5, TimeUnit.SECONDS));
            Thread.sleep(200);

            assertEquals(1, sentTexts.size(), "Whole-album failure must emit exactly 1 notification");
            assertTrue(sentTexts.get(0).contains("[MusicAutoTagger] 识别失败"));
            assertTrue(sentTexts.get(0).contains("UnrecognizedAlbum"));

            // 手动静默上下文下不得发送
            try (TelegramNotificationService.SuppressionScope ignored = TelegramNotificationService.suppressCurrentThread()) {
                handler.handleLooseFileFailed(f1, f1);
            }
            Thread.sleep(200);
            assertEquals(1, sentTexts.size());
        } finally {
            notifier.shutdown();
        }
    }

    @Test
    void fileMonitorNotifiesOnAutoExceptionAndStaysSilentForManualRequeue(@TempDir Path tempDir) throws Exception {
        MusicConfig cfg = buildConfig(tempDir);
        TelegramNotificationService notifier = new TelegramNotificationService(cfg, null, 200, 10, 60_000, 50, 1000);
        ProcessedFileLogger logger = new ProcessedFileLogger(cfg, null);
        FileMonitorService monitor = new FileMonitorService(cfg, logger);
        monitor.setTelegramNotificationService(notifier);

        try {
            // 先准备一个手动重新识别的文件：放进 in 目录但提前标记为已处理，通过 requeueFiles 触发
            Path manualFile = tempDir.resolve("in").resolve("manual-track.flac");
            Files.writeString(manualFile, "dummy");
            logger.markFileAsProcessed(manualFile.toFile(), "REC-1", "Artist", "Manual", "Album");

            CountDownLatch manualDone = new CountDownLatch(1);
            monitor.setFileReadyCallbackWithResult(file -> {
                if (file.getName().equals("manual-track.flac")) {
                    try {
                        // 在手动 requeue 回调内尝试发送通知，应处于静默状态
                        assertTrue(TelegramNotificationService.isSuppressed(),
                            "Manual requeueFiles processing must run under Telegram suppression");
                        notifier.notifyLooseTrackSuccess("Manual", "Artist", "Album",
                            TelegramNotificationService.ArchiveSource.LOOSE_TRACK);
                        throw new IllegalStateException("manual-requeue-boom");
                    } finally {
                        manualDone.countDown();
                    }
                }
                throw new IllegalStateException("auto-monitor-boom");
            });

            monitor.start();
            logger.removeProcessedRecords(List.of(manualFile.toString()));
            assertEquals(1, monitor.requeueFiles(List.of(manualFile.toFile())));
            assertTrue(manualDone.await(5, TimeUnit.SECONDS));
            Thread.sleep(300);
            assertEquals(0, sentTexts.size(), "Manual requeue failure/success must stay completely silent");

            // 再投递一个自动监控新文件，触发未预期异常通知
            latch = new CountDownLatch(1);
            Path autoFile = tempDir.resolve("in").resolve("auto-broken.flac");
            Files.writeString(autoFile, "dummy-auto");
            assertTrue(latch.await(10, TimeUnit.SECONDS), "Auto monitor exception should notify Telegram");
            assertEquals(1, sentTexts.size());
            assertTrue(sentTexts.get(0).contains("[MusicAutoTagger] 监控处理异常"));
            assertTrue(sentTexts.get(0).contains("auto-broken.flac"));
        } finally {
            monitor.stop();
            notifier.shutdown();
        }
    }
}
