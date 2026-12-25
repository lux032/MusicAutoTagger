package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ProcessedRecord;
import com.lux032.musicautotagger.util.FileSystemUtils;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证 ProcessedRecordService.preview 在文件夹视图与文件视图下准确统计 nonMbConfirmedCount。
 */
class ProcessedRecordServiceTest {

    @TempDir
    Path tempDir;

    private DatabaseService db;

    @AfterEach
    void tearDown() {
        if (db != null) {
            db.close();
            db = null;
        }
    }

    @Test
    void previewCountsNonMbConfirmedRecordsInFileAndFolderViews() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig config = ctor.newInstance();
        Path monitor = Files.createDirectories(tempDir.resolve("monitor"));
        Path output = Files.createDirectories(tempDir.resolve("output"));
        config.setDbType("sqlite");
        config.setDbSqlitePath(tempDir.resolve("records.db").toString());
        config.setMonitorDirectory(monitor.toString());
        config.setOutputDirectory(output.toString());
        config.setReviewQueuePath(tempDir.resolve("data/review-queue.json").toString());

        db = new DatabaseService(config);
        ProcessedFileLogger logger = new ProcessedFileLogger(config, db);
        ProcessedRecordService service = new ProcessedRecordService(
            config, logger, null, null, new FileSystemUtils(config), () -> null);

        // Folder A: 2 ONLINE_SEARCH + 1 LOCAL_TAGS
        Path folderA = Files.createDirectories(monitor.resolve("VAMPY"));
        Path a1 = Files.writeString(folderA.resolve("01.flac"), "a1");
        Path a2 = Files.writeString(folderA.resolve("02.flac"), "a2");
        Path a3 = Files.writeString(folderA.resolve("03.flac"), "a3");
        logger.markFileAsProcessed(a1.toFile(), "ONLINE_SEARCH", "HIMEHINA", "T1", "VAMPY", null, output.resolve("HIMEHINA/VAMPY/01.flac").toString());
        logger.markFileAsProcessed(a2.toFile(), "ONLINE_SEARCH", "HIMEHINA", "T2", "VAMPY", null, output.resolve("HIMEHINA/VAMPY/02.flac").toString());
        logger.markFileAsProcessed(a3.toFile(), "LOCAL_TAGS", "HIMEHINA", "T3", "VAMPY", null, output.resolve("HIMEHINA/VAMPY/03.flac").toString());

        // Folder B: 1 normal MB UUID + 1 FAILED + 1 REVIEW_REJECTED
        Path folderB = Files.createDirectories(monitor.resolve("MixedAlbum"));
        Path b1 = Files.writeString(folderB.resolve("01.flac"), "b1");
        Path b2 = Files.writeString(folderB.resolve("02.flac"), "b2");
        Path b3 = Files.writeString(folderB.resolve("03.flac"), "b3");
        logger.markFileAsProcessed(b1.toFile(), "11111111-2222-3333-4444-555555555555", "ArtistB", "S1", "MixedAlbum", "rg-b", output.resolve("ArtistB/MixedAlbum/01.flac").toString());
        logger.markFileAsProcessed(b2.toFile(), "FAILED", "fail", "02.flac", "Unknown Album");
        logger.markFileAsProcessed(b3.toFile(), "REVIEW_REJECTED", "ArtistB", "S3", "MixedAlbum");

        // File view: select a1 (ONLINE_SEARCH) + b1 (MB) + b2 (FAILED)
        List<ProcessedRecord> fileTargets = service.resolveTargets(
            List.of(a1.toString(), b1.toString(), b2.toString()), null, null);
        Map<String, Object> filePreview = service.preview(fileTargets);
        assertEquals(3, filePreview.get("total"));
        assertEquals(2, filePreview.get("successCount"));
        assertEquals(1, filePreview.get("failedCount"));
        assertEquals(1, filePreview.get("nonMbConfirmedCount"));

        // Folder view: explicit folder selection for folderA
        List<ProcessedRecord> folderATargets = service.resolveTargets(null, List.of(folderA.toString()), null);
        Map<String, Object> folderAPreview = service.preview(folderATargets);
        assertEquals(3, folderAPreview.get("total"));
        assertEquals(3, folderAPreview.get("nonMbConfirmedCount"));

        // Folder view: filter all folders
        ProcessedRecordQuery folderFilter = new ProcessedRecordQuery();
        folderFilter.view = "folder";
        List<ProcessedRecord> allFolderTargets = service.resolveTargets(null, null, folderFilter);
        Map<String, Object> allFolderPreview = service.preview(allFolderTargets);
        assertEquals(6, allFolderPreview.get("total"));
        assertEquals(2, allFolderPreview.get("folderCount"));
        assertEquals(4, allFolderPreview.get("successCount"));
        assertEquals(3, allFolderPreview.get("nonMbConfirmedCount"),
            "仅统计 SUCCESS 且 recordingId 为 ONLINE_SEARCH 或 LOCAL_TAGS 的记录");

        // Folder view: folderB only -> 0 non-MB confirmed
        List<ProcessedRecord> folderBTargets = service.resolveTargets(null, List.of(folderB.toString()), null);
        assertEquals(0, service.preview(folderBTargets).get("nonMbConfirmedCount"));
    }

    @Test
    void forgetClearsAllFolderCachesIncludingMultiDiscAndAllowsCleanRematch() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig config = ctor.newInstance();
        Path monitor = Files.createDirectories(tempDir.resolve("monitor-forget"));
        Path output = Files.createDirectories(tempDir.resolve("output-forget"));
        config.setDbType("sqlite");
        config.setDbSqlitePath(tempDir.resolve("records-forget.db").toString());
        config.setMonitorDirectory(monitor.toString());
        config.setOutputDirectory(output.toString());
        config.setSupportedFormats(new String[]{"flac"});
        config.setReviewQueuePath(tempDir.resolve("data/review-queue-forget.json").toString());

        db = new DatabaseService(config);
        ProcessedFileLogger logger = new ProcessedFileLogger(config, db);
        FileSystemUtils fsUtils = new FileSystemUtils(config);

        List<Integer> fullTenDurations = List.of(201, 212, 223, 234, 245, 256, 267, 278, 289, 300);
        MusicBrainzClient stubMb = new MusicBrainzClient(config) {
            @Override
            public List<AlbumDurationResult> getAllReleaseDurationSequences(String releaseGroupId) {
                if ("rg-10".equals(releaseGroupId)) {
                    return List.of(new AlbumDurationResult(
                        fullTenDurations, "rel-10-cd", "Datte Boku Wa", 10, "CD", "album", false, "Artist", "JP", "2024-01-01"));
                }
                return List.of();
            }
        };
        AudioFingerprintService stubFp = new AudioFingerprintService(config) {
            @Override
            public List<Integer> extractDurationSequence(List<java.io.File> audioFiles) {
                return fullTenDurations.subList(0, Math.min(audioFiles.size(), fullTenDurations.size()));
            }
        };

        FolderAlbumCache folderCache = new FolderAlbumCache(new DurationSequenceService(config), stubMb, stubFp);
        folderCache.setFileSystemUtils(fsUtils);
        CoverArtCache coverArtCache = new CoverArtCache(null, tempDir.resolve("cover-cache").toString(), config);
        CoverArtService coverArtService = new CoverArtService(coverArtCache, stubMb);
        QuickScanService quickScanService = new QuickScanService(config, stubMb, new DurationSequenceService(config), stubFp);
        TagWriterService tagWriter = new TagWriterService(config);
        AlbumBatchProcessor batchProcessor = new AlbumBatchProcessor(config, folderCache, tagWriter, logger, coverArtService);
        AudioFileProcessorService processor = new AudioFileProcessorService(
            config, stubFp, stubMb, tagWriter, new LyricsService(config), logger,
            quickScanService, coverArtService, batchProcessor,
            new FailedFileHandler(config, tagWriter, coverArtService, logger, fsUtils),
            fsUtils, folderCache);

        ProcessedRecordService service = new ProcessedRecordService(
            config, logger, folderCache, coverArtService, fsUtils, () -> null);
        service.setQuickScanService(quickScanService);
        service.setAudioFileProcessorService(processor);
        service.setAlbumBatchProcessor(batchProcessor);

        // 构造 2CD 专辑目录（前 3 首曾被记录为 REVIEW_REJECTED，且残留全套文件夹级缓存）
        Path albumDir = Files.createDirectories(monitor.resolve("Datte Boku Wa"));
        Path cd1Dir = Files.createDirectories(albumDir.resolve("CD1"));
        Path cd2Dir = Files.createDirectories(albumDir.resolve("CD2"));
        List<Path> tracks = new java.util.ArrayList<>();
        for (int i = 1; i <= 5; i++) {
            tracks.add(Files.writeString(cd1Dir.resolve(String.format("%02d.flac", i)), "cd1-" + i));
        }
        for (int i = 6; i <= 10; i++) {
            tracks.add(Files.writeString(cd2Dir.resolve(String.format("%02d.flac", i)), "cd2-" + i));
        }
        for (int i = 0; i < 3; i++) {
            logger.markFileAsProcessed(tracks.get(i).toFile(), "REVIEW_REJECTED", "Artist", "T" + (i + 1), "Datte Boku Wa");
        }

        // 同时放一个无关专辑与一个监控根散曲，确认删除散曲不误伤其他专辑缓存
        Path otherAlbum = Files.createDirectories(monitor.resolve("Other Album"));
        Path otherTrack = Files.writeString(otherAlbum.resolve("01.flac"), "other");
        Path looseTrack = Files.writeString(monitor.resolve("loose.flac"), "loose");
        logger.markFileAsProcessed(looseTrack.toFile(), "REVIEW_REJECTED", "LooseArtist", "Loose", "Single");
        folderCache.setFolderAlbum(otherAlbum.toFile().getAbsolutePath(),
            new FolderAlbumCache.CachedAlbumInfo("rg-other", "rel-other", "Other Album", "OtherArtist", 1, "2024", 1.0,
                FolderAlbumCache.CacheSource.DURATION_SEQUENCE));

        String albumKey = albumDir.toFile().getAbsolutePath();
        folderCache.cacheFolderDurationSequence(albumKey, List.of(201, 212, 223));
        folderCache.addSample(albumKey, "01.flac", 3,
            new FolderAlbumCache.AlbumIdentificationInfo("rg-10", "Datte Boku Wa", "Artist", 1, ""), 3, true);
        folderCache.markFolderTracksMissing(albumKey,
            new FolderAlbumCache.MissingTracksInfo("rg-10", "rel-1", "Datte Boku Wa", "Artist",
                "single", false, "", 1, 3, 2, FolderAlbumCache.MissingTracksInfo.DETECTED_AT_LOCK));
        folderCache.addPendingFile(albumKey, tracks.get(0).toFile(), tracks.get(0).toFile(), null, null, null);

        // 填充 QuickScanService / CoverArtService / FileSystemUtils / AudioFileProcessorService 缓存
        java.lang.reflect.Field qsCacheField = QuickScanService.class.getDeclaredField("folderDurationCache");
        qsCacheField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> qsCache = (Map<String, Object>) qsCacheField.get(quickScanService);
        qsCache.put(albumDir.toFile().getCanonicalPath(), List.of(201, 212, 223));

        java.lang.reflect.Method putCover = CoverArtService.class.getDeclaredMethod("putFolderCover", String.class, byte[].class, String.class);
        putCover.setAccessible(true);
        putCover.invoke(coverArtService, cd1Dir.toFile().getAbsolutePath(), new byte[]{1, 2, 3}, "rg-10");
        putCover.invoke(coverArtService, cd2Dir.toFile().getAbsolutePath(), new byte[]{7, 8, 9}, "rg-10");
        putCover.invoke(coverArtService, albumKey, new byte[]{4, 5, 6}, "rg-10");

        fsUtils.inspectMusicFilesInFolder(tracks.get(0).toFile());
        java.lang.reflect.Field unprocessedField = AudioFileProcessorService.class.getDeclaredField("folderUnprocessedCounts");
        unprocessedField.setAccessible(true);
        @SuppressWarnings("unchecked")
        Map<String, Object> unprocessedMap = (Map<String, Object>) unprocessedField.get(processor);
        unprocessedMap.put(albumKey, 3);

        // 先删除监控根散曲：不得误清其他专辑的 FolderAlbumCache
        List<ProcessedRecord> looseTargets = service.resolveTargets(List.of(looseTrack.toString()), null, null);
        service.forget(looseTargets);
        assertNotNull(folderCache.peekFolderAlbum(otherAlbum.toFile().getAbsolutePath()),
            "删除监控根散曲记录不应误清其他专辑目录的缓存");

        // 删除 2CD 专辑前 3 条记录：所有目录级缓存必须被清零
        List<ProcessedRecord> targets = service.resolveTargets(
            List.of(tracks.get(0).toString(), tracks.get(1).toString(), tracks.get(2).toString()), null, null);
        Map<String, Object> forgetRes = service.forget(targets);
        assertEquals(3, forgetRes.get("removed"));

        assertFalse(folderCache.isFolderUnresolved(albumKey), "forget 后 unresolved 标记应被清除");
        assertNull(folderCache.getMissingTracksInfo(albumKey), "forget 后 missingTracks 应被清除");
        assertNull(folderCache.getFolderDurationSequence(albumKey), "forget 后旧时长序列应被清除");
        assertEquals(0, folderCache.getPendingFileCount(albumKey), "forget 后残留 pendingFiles 应被清除");
        assertEquals(0, folderCache.getStatistics().getCollectingFolders(), "forget 后残留样本收集器应被清除");
        assertTrue(qsCache.isEmpty(), "forget 后 QuickScanService 时长缓存应被清除");
        assertNull(coverArtService.getFolderCachedCover(albumKey), "forget 后专辑根封面缓存应被清除");
        assertNull(coverArtService.getFolderCachedCover(cd1Dir.toFile().getAbsolutePath()), "forget 后碟片子目录封面缓存应被清除");
        assertNull(coverArtService.getFolderCachedCover(cd2Dir.toFile().getAbsolutePath()), "仅删除 CD1 记录时兄弟碟片 CD2 的封面缓存也必须一并清除");
        assertFalse(unprocessedMap.containsKey(albumKey), "forget 后未处理计数缓存应被清除");

        // 模拟恢复监控重扫全部 10 首：可以正常通过首曲时长匹配锁定 10 首 CD 版
        FolderAlbumCache.CachedAlbumInfo locked = folderCache.determineAlbumWithDurationSequence(
            albumKey,
            List.of(new FolderAlbumCache.CandidateReleaseGroup("rg-10", "Datte Boku Wa")),
            10,
            true);
        assertNotNull(locked, "清除目录缓存后重扫 10 首应成功匹配并锁定 CD 版");
        assertEquals("rel-10-cd", locked.getReleaseId());
        assertEquals(10, locked.getTrackCount());
    }
}
