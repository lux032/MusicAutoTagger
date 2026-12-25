package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.util.FileSystemUtils;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 验证目录音频快照变化（如 3 首增至 10 首）时的全链路缓存自动失效行为：
 * - FolderAlbumCache（时长序列、unresolved、missingTracks、非人工自动锁定、样本收集器）
 * - QuickScanService.folderDurationCache
 * - FolderNormalizationCoordinator.Plan
 * - 人工确认锁定（MANUAL_CONFIRMED）在目录新增文件时保持不被推翻
 */
class FolderSnapshotInvalidationTest {

    @TempDir
    Path tempDir;

    private MusicConfig config;
    private FileSystemUtils fsUtils;
    private Path monitorDir;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        config = ctor.newInstance();
        monitorDir = Files.createDirectories(tempDir.resolve("monitor"));
        config.setMonitorDirectory(monitorDir.toString());
        config.setSupportedFormats(new String[]{"flac"});
        config.setAudioNormalizeEnabled(false);
        fsUtils = new FileSystemUtils(config);
    }

    @Test
    void folderGrowthFromThreeToTenInvalidatesStaleSnapshotAndLocksTenTrackCdRelease() throws Exception {
        Path albumDir = Files.createDirectories(monitorDir.resolve("Datte Boku Wa"));
        for (int i = 1; i <= 3; i++) {
            Files.writeString(albumDir.resolve(String.format("%02d.flac", i)), "track-" + i);
        }
        File firstFile = albumDir.resolve("01.flac").toFile();
        String folderPath = albumDir.toFile().getAbsolutePath();

        List<Integer> tenDurations = List.of(201, 212, 223, 234, 245, 256, 267, 278, 289, 300);
        MusicBrainzClient stubMb = new MusicBrainzClient(config) {
            @Override
            public List<AlbumDurationResult> getAllReleaseDurationSequences(String releaseGroupId) {
                if ("rg-album".equals(releaseGroupId)) {
                    return List.of(
                        new AlbumDurationResult(List.of(201), "rel-1-digital", "Datte Boku Wa", 1,
                            "Digital Media", "single", false, "Artist", "JP", "2024-01-01"),
                        new AlbumDurationResult(tenDurations, "rel-10-cd", "Datte Boku Wa", 10,
                            "CD", "album", false, "Artist", "JP", "2024-01-01")
                    );
                }
                return List.of();
            }

            @Override
            public List<MusicMetadata> searchAlbum(String albumName, String artistName) {
                MusicMetadata md = new MusicMetadata();
                md.setAlbum("Datte Boku Wa");
                md.setAlbumArtist("Artist");
                md.setReleaseGroupId("rg-album");
                md.setReleaseId("rel-10-cd");
                md.setTrackCount(10);
                return List.of(md);
            }

            @Override
            public AlbumDurationResult getAlbumDurationSequence(String releaseGroupId) {
                return new AlbumDurationResult(tenDurations, "rel-10-cd", "Datte Boku Wa", 10,
                    "CD", "album", false, "Artist", "JP", "2024-01-01");
            }
        };

        AtomicInteger extractCalls = new AtomicInteger();
        AudioFingerprintService stubFp = new AudioFingerprintService(config) {
            @Override
            public List<Integer> extractDurationSequence(List<File> audioFiles) {
                extractCalls.incrementAndGet();
                List<Integer> out = new ArrayList<>(audioFiles.size());
                for (int i = 0; i < audioFiles.size(); i++) {
                    out.add(tenDurations.get(i % tenDurations.size()));
                }
                return out;
            }
        };

        FolderAlbumCache folderCache = new FolderAlbumCache(new DurationSequenceService(config), stubMb, stubFp);
        folderCache.setFileSystemUtils(fsUtils);
        QuickScanService quickScan = new QuickScanService(config, stubMb, new DurationSequenceService(config), stubFp);
        FolderNormalizationCoordinator normCoordinator =
            new FolderNormalizationCoordinator(new AudioFormatNormalizer(config), fsUtils);

        // 阶段 1：仅 3 首文件在盘上 -> 10 首 CD 版因超集上限（3 + 2 = 5）被排除，1 首数字版缺曲，目录被判 unresolved + missingTracks
        FileSystemUtils.MusicFileCountResult count3 = fsUtils.inspectMusicFilesInFolder(firstFile);
        assertEquals(3, count3.getCount());
        assertFalse(folderCache.syncFolderSnapshot(folderPath, count3.getSnapshot()));

        FolderNormalizationCoordinator.Plan plan3 = normCoordinator.getOrPreparePlan(
            firstFile, albumDir.toFile(), false, count3.getSnapshot(), count3.getAudioFiles());
        List<Integer> planDurations3 = plan3.getOrComputeDurationSequence(stubFp);
        assertEquals(3, planDurations3.size());
        folderCache.cacheFolderDurationSequence(folderPath, planDurations3);

        // QuickScan 用 3 首缓存时长尝试 -> 10 首被超集排除返回 null，但已缓存 3 首时长
        assertNull(quickScan.quickScan(firstFile, 3, true, null, count3.getSnapshot()));

        FolderAlbumCache.AlbumIdentificationInfo sampleInfo = new FolderAlbumCache.AlbumIdentificationInfo(
            "rg-album", "Datte Boku Wa", "Artist", 1, "2024-01-01",
            List.of(new FolderAlbumCache.CandidateReleaseGroup("rg-album", "Datte Boku Wa")));
        assertNull(folderCache.addSample(folderPath, "01.flac", 3, sampleInfo, 3, true));
        assertNull(folderCache.addSample(folderPath, "02.flac", 3, sampleInfo, 3, true));
        assertTrue(folderCache.isFolderUnresolved(folderPath), "3 首快照下应因 1 首数字版缺曲标记 unresolved");
        assertNotNull(folderCache.getMissingTracksInfo(folderPath));
        assertEquals(3, folderCache.getMissingTracksInfo(folderPath).getLocalTrackCount());

        // 阶段 2：其余 7 首文件落盘，目录增长为 10 首
        for (int i = 4; i <= 10; i++) {
            Files.writeString(albumDir.resolve(String.format("%02d.flac", i)), "track-" + i);
        }

        FileSystemUtils.MusicFileCountResult count10 = fsUtils.inspectMusicFilesInFolder(firstFile);
        assertEquals(10, count10.getCount(), "巡检缓存应感知快照变化立即返回 10 首");
        assertTrue(folderCache.syncFolderSnapshot(folderPath, count10.getSnapshot()),
            "目录从 3 首变 10 首后 syncFolderSnapshot 必须返回 true 并失效旧状态");

        assertFalse(folderCache.isFolderUnresolved(folderPath), "快照变化后旧 unresolved 必须失效");
        assertNull(folderCache.getMissingTracksInfo(folderPath), "快照变化后旧 missingTracks 必须失效");
        assertNull(folderCache.getFolderDurationSequence(folderPath), "快照变化后旧 3 首时长序列必须失效");

        // FolderNormalizationCoordinator.Plan 也应同步更新到 10 首并重算时长
        FolderNormalizationCoordinator.Plan plan10 = normCoordinator.getOrPreparePlan(
            firstFile, albumDir.toFile(), false, count10.getSnapshot(), count10.getAudioFiles());
        List<Integer> planDurations10 = plan10.getOrComputeDurationSequence(stubFp);
        assertEquals(10, planDurations10.size(), "规格化计划应自动同步新增曲目并刷新为 10 首时长");

        // QuickScan 绑定新快照后应自动重提 10 首时长，成功匹配 10 首 CD 版
        int callsBeforeQuickScan = extractCalls.get();
        QuickScanService.QuickScanResult quickResult = quickScan.quickScan(
            firstFile, 10, true, null, count10.getSnapshot());
        assertNotNull(quickResult, "10 首完整目录应通过 QuickScan 成功匹配 10 首 CD 版");
        assertEquals("rel-10-cd", quickResult.getMetadata().getReleaseId());
        assertTrue(extractCalls.get() > callsBeforeQuickScan, "QuickScan 缓存应因快照变化重新提取时长");

        // FolderAlbumCache 第一文件快速匹配也能重新正常锁定 10 首 CD 版
        FolderAlbumCache.CachedAlbumInfo locked = folderCache.determineAlbumWithDurationSequence(
            folderPath,
            List.of(new FolderAlbumCache.CandidateReleaseGroup("rg-album", "Datte Boku Wa")),
            10,
            true);
        assertNotNull(locked, "快照失效后首曲时长匹配应成功锁定 10 首 CD 版");
        assertEquals("rel-10-cd", locked.getReleaseId());
        assertEquals(10, locked.getTrackCount());
    }

    @Test
    void snapshotChangePreservesManualLockAndRetainsValidSamplesWhenPendingExists() throws Exception {
        Path albumDir = Files.createDirectories(monitorDir.resolve("ManualAndPending"));
        File f1 = Files.writeString(albumDir.resolve("01.flac"), "1").toFile();
        File f2 = Files.writeString(albumDir.resolve("02.flac"), "2").toFile();
        File f3 = Files.writeString(albumDir.resolve("03.flac"), "3").toFile();
        String folderPath = albumDir.toFile().getAbsolutePath();

        FolderAlbumCache folderCache = new FolderAlbumCache(new DurationSequenceService(config), null, null);
        FileSystemUtils.FolderAudioSnapshot snap3 = fsUtils.captureFolderAudioSnapshot(albumDir.toFile(), false);
        folderCache.syncFolderSnapshot(folderPath, snap3);

        // 1) 人工确认锁定 + 待处理文件场景
        FolderAlbumCache.CachedAlbumInfo manual = new FolderAlbumCache.CachedAlbumInfo(
            "rg-manual", "rel-manual", "Manual Album", "Artist", 4, "2024", 1.0,
            FolderAlbumCache.CacheSource.MANUAL_CONFIRMED);
        folderCache.forceSetFolderAlbum(folderPath, manual);
        folderCache.cacheFolderDurationSequence(folderPath, List.of(200, 210, 220));

        // 新增第 4 首
        Files.writeString(albumDir.resolve("04.flac"), "4");
        FileSystemUtils.FolderAudioSnapshot snap4 = fsUtils.captureFolderAudioSnapshot(albumDir.toFile(), false);
        assertTrue(folderCache.syncFolderSnapshot(folderPath, snap4));

        assertSame(manual, folderCache.peekFolderAlbum(folderPath), "人工确认锁定不得因目录新增文件被自动失效");
        assertNull(folderCache.getFolderDurationSequence(folderPath), "旧时长序列仍应随快照变化失效");

        // 2) 非人工自动锁定应被失效；且有 pending 时样本保留仍存在于新快照的文件
        folderCache.clearFolderCache(folderPath);
        folderCache.syncFolderSnapshot(folderPath, snap3);
        folderCache.setFolderAlbum(folderPath, new FolderAlbumCache.CachedAlbumInfo(
            "rg-auto", "rel-auto", "Auto Album", "Artist", 3, "2024", 0.95,
            FolderAlbumCache.CacheSource.DURATION_SEQUENCE));
        assertTrue(folderCache.syncFolderSnapshot(folderPath, snap4));
        assertNull(folderCache.peekFolderAlbum(folderPath), "非人工自动锁定应随快照变化被失效");

        // 3) 收集中途（存在 pending）目录增长：保留已有样本而非丢弃
        folderCache.clearFolderCache(folderPath);
        folderCache.syncFolderSnapshot(folderPath, snap3);
        folderCache.addPendingFile(folderPath, f1, f1, null, null, null);
        folderCache.addPendingFile(folderPath, f2, f2, null, null, null);
        FolderAlbumCache.AlbumIdentificationInfo s = new FolderAlbumCache.AlbumIdentificationInfo(
            "rg-x", "Album X", "Artist", 4, "");
        folderCache.addSample(folderPath, "01.flac", 3, s, 3, true);
        assertEquals(1, folderCache.getStatistics().getCollectingFolders());

        assertTrue(folderCache.syncFolderSnapshot(folderPath, snap4));
        assertEquals(1, folderCache.getStatistics().getCollectingFolders(),
            "存在 pending 文件时应保留仍在新快照内的已收集样本");
        assertEquals(2, folderCache.getPendingFileCount(folderPath),
            "pending 文件不应因快照增长被误清");
    }

    @Test
    void snapshotChangeReconcilesDeletedOrModifiedPendingFilesAndCleansTempFiles() throws Exception {
        Path albumDir = Files.createDirectories(monitorDir.resolve("ReconcilePending"));
        File f1 = Files.writeString(albumDir.resolve("01.flac"), "track-1").toFile();
        File f2 = Files.writeString(albumDir.resolve("02.flac"), "track-2").toFile();
        File f3 = Files.writeString(albumDir.resolve("03.flac"), "track-3").toFile();
        String folderPath = albumDir.toFile().getAbsolutePath();

        Path tempConvDir1 = Files.createDirectories(tempDir.resolve("conv-1"));
        Path tempConvFile1 = Files.writeString(tempConvDir1.resolve("01.flac"), "converted-1");
        Path tempConvDir2 = Files.createDirectories(tempDir.resolve("conv-2"));
        Path tempConvFile2 = Files.writeString(tempConvDir2.resolve("02.flac"), "converted-2");
        Path tempConvDir3 = Files.createDirectories(tempDir.resolve("conv-3"));
        Path tempConvFile3 = Files.writeString(tempConvDir3.resolve("03.flac"), "converted-3");

        FolderAlbumCache folderCache = new FolderAlbumCache(new DurationSequenceService(config), null, null);
        FileSystemUtils.FolderAudioSnapshot snapInitial = fsUtils.captureFolderAudioSnapshot(albumDir.toFile(), false);
        folderCache.syncFolderSnapshot(folderPath, snapInitial);

        folderCache.addPendingFile(folderPath, f1, tempConvFile1.toFile(), tempConvDir1, null, null);
        folderCache.addPendingFile(folderPath, f2, tempConvFile2.toFile(), tempConvDir2, null, null);
        folderCache.addPendingFile(folderPath, f3, tempConvFile3.toFile(), tempConvDir3, null, null);
        FolderAlbumCache.AlbumIdentificationInfo sample = new FolderAlbumCache.AlbumIdentificationInfo(
            "rg-reconcile", "Reconcile Album", "Artist", 3, "");
        folderCache.addSample(folderPath, "01.flac", 3, sample, 3, true);
        folderCache.addSample(folderPath, "02.flac", 3, sample, 3, true);

        // 删除 01.flac，覆写修改 02.flac，保持 03.flac 不变
        Files.delete(f1.toPath());
        Files.writeString(f2.toPath(), "track-2-overwritten-longer-content");
        FileSystemUtils.FolderAudioSnapshot snapUpdated = fsUtils.captureFolderAudioSnapshot(albumDir.toFile(), false);

        assertTrue(folderCache.syncFolderSnapshot(folderPath, snapUpdated));
        assertEquals(1, folderCache.getPendingFileCount(folderPath),
            "已删除与已修改的 pending 条目必须被移除，仅保留未变的 03.flac");
        assertEquals("03.flac", folderCache.getPendingFiles(folderPath).get(0).getAudioFile().getName());
        assertFalse(Files.exists(tempConvFile1), "已删除曲目的临时转码文件应被清理");
        assertFalse(Files.exists(tempConvFile2), "已修改曲目的旧临时转码文件应被清理");
        assertTrue(Files.exists(tempConvFile3), "未变化曲目的临时转码文件应保留");
        assertEquals(0, folderCache.getStatistics().getCollectingFolders(),
            "01.flac 与 02.flac 的旧样本均已失效，样本收集器应清空而非保留脏样本");
    }

    @Test
    void normalizationPlanRebuildsModifiedSourceFileOnSnapshotChange() throws Exception {
        Path albumDir = Files.createDirectories(monitorDir.resolve("NormModified"));
        File f1 = Files.writeString(albumDir.resolve("01.flac"), "v1-short").toFile();
        File f2 = Files.writeString(albumDir.resolve("02.flac"), "v1-track2").toFile();

        AtomicInteger f1NormalizeCalls = new AtomicInteger();
        List<Path> createdTemps = new ArrayList<>();
        AudioFormatNormalizer stubNormalizer = new AudioFormatNormalizer(config) {
            @Override
            public NormalizationResult normalizeIfNeeded(File sourceFile) {
                if ("01.flac".equals(sourceFile.getName())) {
                    int ver = f1NormalizeCalls.incrementAndGet();
                    try {
                        Path dir = Files.createDirectories(tempDir.resolve("norm-v" + ver));
                        Path out = Files.writeString(dir.resolve("01.flac"), "norm-" + ver);
                        createdTemps.add(out);
                        return NormalizationResult.converted(out.toFile(), dir);
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    }
                }
                return NormalizationResult.noop(sourceFile);
            }
        };

        FolderNormalizationCoordinator coordinator = new FolderNormalizationCoordinator(stubNormalizer, fsUtils);
        FileSystemUtils.MusicFileCountResult c1 = fsUtils.inspectMusicFilesInFolder(f1);
        FolderNormalizationCoordinator.Plan plan1 = coordinator.getOrPreparePlan(
            f1, albumDir.toFile(), false, c1.getSnapshot(), c1.getAudioFiles());
        assertEquals(1, f1NormalizeCalls.get());
        assertEquals(createdTemps.get(0).toFile(), plan1.getResult(f1).getProcessingFile());
        assertTrue(Files.exists(createdTemps.get(0)));

        // 原地覆写 01.flac（大小改变），快照变化后计划必须清理旧转码并重新规范化
        Files.writeString(f1.toPath(), "v2-much-longer-rewritten-audio-payload");
        FileSystemUtils.MusicFileCountResult c2 = fsUtils.inspectMusicFilesInFolder(f1);
        FolderNormalizationCoordinator.Plan plan2 = coordinator.getOrPreparePlan(
            f1, albumDir.toFile(), false, c2.getSnapshot(), c2.getAudioFiles());

        assertEquals(2, f1NormalizeCalls.get(), "源文件大小变化后必须重新执行规范化而非复用旧结果");
        assertEquals(createdTemps.get(1).toFile(), plan2.getResult(f1).getProcessingFile());
        assertFalse(Files.exists(createdTemps.get(0)), "旧版本转换临时文件必须被清理");
        assertTrue(Files.exists(createdTemps.get(1)), "新版本转换临时文件应存在");
        assertEquals(f2, plan2.getResult(f2).getProcessingFile());
    }

    @Test
    void quickScanUsesInspectedAudioListWithoutReScanningNewArrivals() throws Exception {
        Path albumDir = Files.createDirectories(monitorDir.resolve("QuickScanConsistent"));
        for (int i = 1; i <= 3; i++) {
            Files.writeString(albumDir.resolve(String.format("%02d.flac", i)), "t-" + i);
        }
        File first = albumDir.resolve("01.flac").toFile();
        FileSystemUtils.MusicFileCountResult inspected3 = fsUtils.inspectMusicFilesInFolder(first);
        assertEquals(3, inspected3.getCount());

        // 在调用 quickScan 之前磁盘又新增了 7 首（目录已有 10 首）
        for (int i = 4; i <= 10; i++) {
            Files.writeString(albumDir.resolve(String.format("%02d.flac", i)), "t-" + i);
        }

        List<Integer> capturedCounts = new ArrayList<>();
        MusicBrainzClient stubMb = new MusicBrainzClient(config) {
            @Override
            public List<MusicMetadata> searchAlbum(String albumName, String artistName) {
                MusicMetadata md = new MusicMetadata();
                md.setAlbum("QuickScanConsistent");
                md.setAlbumArtist("Artist");
                md.setReleaseGroupId("rg-qsc");
                md.setTrackCount(3);
                return List.of(md);
            }

            @Override
            public AlbumDurationResult getAlbumDurationSequence(String releaseGroupId) {
                return new AlbumDurationResult(List.of(200, 210, 220), "rel-3", "QuickScanConsistent", 3,
                    "CD", "album", false, "Artist", "JP", "2024");
            }
        };
        AudioFingerprintService stubFp = new AudioFingerprintService(config) {
            @Override
            public List<Integer> extractDurationSequence(List<File> audioFiles) {
                capturedCounts.add(audioFiles.size());
                List<Integer> out = new ArrayList<>(audioFiles.size());
                for (int i = 0; i < audioFiles.size(); i++) {
                    out.add(200 + i * 10);
                }
                return out;
            }
        };

        QuickScanService quickScan = new QuickScanService(config, stubMb, new DurationSequenceService(config), stubFp);
        QuickScanService.QuickScanResult res = quickScan.quickScan(
            first, inspected3.getCount(), true, null, inspected3.getSnapshot(), inspected3.getAudioFiles());
        assertNotNull(res);
        assertEquals(List.of(3), capturedCounts,
            "传入 inspectedAudioFiles 后 QuickScan 必须严格基于这 3 首提取时长，不得二次扫盘混入新到的 10 首");
    }
}
