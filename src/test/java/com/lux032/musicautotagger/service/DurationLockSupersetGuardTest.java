package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ReviewDiagnosis;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 时长序列自动锁定超集曲目数保护与跨专辑被淘汰强竞争对手歧义保护单元测试。
 */
class DurationLockSupersetGuardTest {

    @TempDir
    Path tempDir;

    static class StubMbClient extends MusicBrainzClient {
        final Map<String, List<AlbumDurationResult>> allReleases = new HashMap<>();
        final Map<String, AlbumDurationResult> singleReleases = new HashMap<>();
        List<MusicMetadata> searchResults = List.of();

        StubMbClient(MusicConfig config) {
            super(config);
        }

        @Override
        public List<AlbumDurationResult> getAllReleaseDurationSequences(String releaseGroupId) {
            return new ArrayList<>(allReleases.getOrDefault(releaseGroupId, List.of()));
        }

        @Override
        public AlbumDurationResult getAlbumDurationSequence(String releaseGroupId) {
            return singleReleases.getOrDefault(releaseGroupId, new AlbumDurationResult(List.of(), null));
        }

        @Override
        public List<MusicMetadata> searchAlbum(String album, String artist) {
            return new ArrayList<>(searchResults);
        }
    }

    private MusicConfig config;
    private StubMbClient mb;
    private FolderAlbumCache cache;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        config = ctor.newInstance();
        config.setMonitorDirectory(tempDir.resolve("src").toString());
        mb = new StubMbClient(config);
        cache = new FolderAlbumCache(new DurationSequenceService(config), mb, null);
    }

    private static DurationSequenceService.AlbumDurationInfo album(
            String rgId, String releaseId, String title, List<Integer> durations, String format) {
        DurationSequenceService.AlbumDurationInfo info = new DurationSequenceService.AlbumDurationInfo(
            rgId, releaseId, title, "Jesper Kyd", durations, format, "album", false);
        info.setReleaseTrackCount(durations.size());
        info.setReleaseDate("2016-11-15");
        return info;
    }

    private static MusicBrainzClient.AlbumDurationResult releaseResult(
            String releaseId, String title, List<Integer> durations, String date) {
        return new MusicBrainzClient.AlbumDurationResult(
            durations, releaseId, title, durations.size(), "CD", "album", false, "Jesper Kyd", "XW", date);
    }

    private static List<Integer> makeDurations(int count) {
        List<Integer> list = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            list.add(150 + (i % 10) * 12);
        }
        return list;
    }

    @Test
    void supersetTrackCountThresholdsMatchReliableAndUnreliableRules() {
        // 可靠目录：local + max(2, ceil(local * 0.30))
        assertEquals(3, DurationSequenceService.maxAllowedCandidateTrackCount(1, true));
        assertEquals(6, DurationSequenceService.maxAllowedCandidateTrackCount(4, true));
        assertEquals(13, DurationSequenceService.maxAllowedCandidateTrackCount(10, true));
        assertEquals(52, DurationSequenceService.maxAllowedCandidateTrackCount(40, true));

        assertFalse(DurationSequenceService.isExcessiveSuperset(10, 12, true));
        assertFalse(DurationSequenceService.isExcessiveSuperset(10, 13, true));
        assertTrue(DurationSequenceService.isExcessiveSuperset(10, 14, true));
        assertTrue(DurationSequenceService.isExcessiveSuperset(40, 135, true));

        // 不可靠目录：local + max(5, ceil(local * 0.50))
        assertEquals(6, DurationSequenceService.maxAllowedCandidateTrackCount(1, false));
        assertEquals(9, DurationSequenceService.maxAllowedCandidateTrackCount(4, false));
        assertEquals(15, DurationSequenceService.maxAllowedCandidateTrackCount(10, false));
        assertEquals(60, DurationSequenceService.maxAllowedCandidateTrackCount(40, false));

        assertFalse(DurationSequenceService.isExcessiveSuperset(40, 50, false));
        assertFalse(DurationSequenceService.isExcessiveSuperset(40, 60, false));
        assertTrue(DurationSequenceService.isExcessiveSuperset(40, 61, false));
        assertTrue(DurationSequenceService.isExcessiveSuperset(40, 135, false));

        // 未知曲目数不误拦
        assertFalse(DurationSequenceService.isExcessiveSuperset(0, 135, true));
        assertFalse(DurationSequenceService.isExcessiveSuperset(40, 0, false));
    }

    @Test
    void excludedCrossGroupRivalBlocksUncontestedAutoLockWithoutWinningItself() {
        DurationSequenceService service = new DurationSequenceService();
        List<Integer> local = makeDurations(40);

        List<Integer> trueAlbumDurations = new ArrayList<>(local);
        trueAlbumDurations.set(5, trueAlbumDurations.get(5) + 12);
        trueAlbumDurations.set(17, trueAlbumDurations.get(17) + 10);
        trueAlbumDurations.set(29, trueAlbumDurations.get(29) - 11);
        var excludedTrueAlbum = album("rg-ezio-collection", "rel-ezio-collection",
            "Assassin's Creed: The Ezio Collection", trueAlbumDurations, "CD");

        List<Integer> wrongCompDurations = new ArrayList<>(local);
        for (int i = 0; i < 10; i++) {
            wrongCompDurations.add(210 + i * 5);
        }
        var coveringWrongComp = album("rg-wrong-comp", "rel-wrong-comp",
            "Ubisoft Anthology Box", wrongCompDurations, "CD");

        assertNotNull(service.selectBestMatchWithFolderName(
            local, List.of(coveringWrongComp), "Jesper Kyd - Assassin's Creed (The Ezio Collection) [FLAC-CD]"));

        assertNull(service.selectBestMatchWithFolderName(
            local,
            List.of(coveringWrongComp),
            List.of(excludedTrueAlbum),
            "Jesper Kyd - Assassin's Creed (The Ezio Collection) [FLAC-CD]"
        ));
    }

    @Test
    void excludedStandardEditionInSameReleaseGroupDoesNotBlockDeluxeEdition() {
        DurationSequenceService service = new DurationSequenceService();
        List<Integer> deluxeDurations = List.of(180, 195, 210, 225, 240, 200, 215, 230, 190, 205, 250, 260);
        List<Integer> standardDurations = deluxeDurations.subList(0, 10);

        var deluxe = album("rg-same", "rel-deluxe", "Heroic Tales", deluxeDurations, "CD");
        var excludedStandard = album("rg-same", "rel-standard", "Heroic Tales", standardDurations, "CD");

        var match = service.selectBestMatchWithFolderName(
            deluxeDurations, List.of(deluxe), List.of(excludedStandard), "Heroic Tales [FLAC-CD]");
        assertNotNull(match);
        assertEquals("rel-deluxe", match.getAlbumInfo().getReleaseId());
    }

    @Test
    void multiSampleUnreliableFolderRejects135TrackSupersetAndPreservesTrackCountUnreliableDiagnosis() {
        // 完整复现线上故障：本地 40 首 + .cue（musicFilesCountReliable=false），
        // 真版本 40 首因 3 首时长差 >5s 未完全覆盖，135 首大合集靠曲目池覆盖全部 40 首
        String folder = "/music/Jesper Kyd, Lorne Balfe - Assassin's Creed (The Ezio Collection) (2016) [FLAC-CD]";
        List<Integer> local40 = makeDurations(40);
        cache.cacheFolderDurationSequence(folder, local40);

        List<Integer> ezioCollection40 = new ArrayList<>(local40);
        ezioCollection40.set(3, ezioCollection40.get(3) + 14);
        ezioCollection40.set(19, ezioCollection40.get(19) + 12);
        ezioCollection40.set(35, ezioCollection40.get(35) - 11);

        List<Integer> ezioSaga135 = new ArrayList<>(local40);
        for (int i = 0; i < 95; i++) {
            ezioSaga135.add(140 + (i % 20) * 8);
        }

        mb.allReleases.put("rg-ezio-collection", List.of(
            releaseResult("rel-ezio-collection", "Assassin's Creed: The Ezio Collection: Best of the Original Game Soundtrack",
                ezioCollection40, "2016-11-15")
        ));
        mb.allReleases.put("rg-ezio-saga", List.of(
            releaseResult("rel-ezio-saga", "ASSASSIN'S CREED EZIO SAGA Original Soundtrack",
                ezioSaga135, "2012-09-06")
        ));

        List<FolderAlbumCache.CandidateReleaseGroup> candidates = List.of(
            new FolderAlbumCache.CandidateReleaseGroup("rg-ezio-collection", "Assassin's Creed: The Ezio Collection"),
            new FolderAlbumCache.CandidateReleaseGroup("rg-ezio-saga", "ASSASSIN'S CREED EZIO SAGA Original Soundtrack")
        );
        FolderAlbumCache.AlbumIdentificationInfo sample =
            new FolderAlbumCache.AlbumIdentificationInfo(null, null, "Jesper Kyd", 0, null, null, false, candidates);

        for (int i = 1; i <= 5; i++) {
            assertNull(cache.addSample(folder, String.format("%02d.flac", i), 40, sample, 40, false),
                "40-track folder must NOT auto-lock onto 135-track Ezio Saga box set");
        }
        assertNull(cache.peekFolderAlbum(folder));
        assertNull(cache.getMissingTracksInfo(folder), "Unreliable track count should not assert missing tracks");

        ReviewDiagnosis diagnosis = cache.getFolderDiagnosis(folder);
        assertNotNull(diagnosis);
        assertEquals(ReviewDiagnosis.TRACK_COUNT_UNRELIABLE, diagnosis.getCode(),
            "Must preserve TRACK_COUNT_UNRELIABLE instead of overwriting with NO_ALBUM_INFO");
        assertEquals(3, diagnosis.getFacts().get("unmatched"));
        assertEquals(40, diagnosis.getFacts().get("total"));
    }

    @Test
    void multiSampleReliableFolderAllowsDeluxeBonusEditionWithinToleranceAndBlocksSuperset() {
        String folder = "/music/Jesper Kyd - Regular Album [FLAC-CD]";
        List<Integer> local10 = makeDurations(10);
        cache.cacheFolderDurationSequence(folder, local10);

        List<Integer> deluxe12 = new ArrayList<>(local10);
        deluxe12.add(260);
        deluxe12.add(275);

        List<Integer> superset20 = new ArrayList<>(local10);
        for (int i = 0; i < 10; i++) {
            superset20.add(260 + i * 7);
        }

        mb.allReleases.put("rg-deluxe", List.of(
            releaseResult("rel-deluxe-12", "Regular Album", deluxe12, "2020-05-01")
        ));
        mb.allReleases.put("rg-box", List.of(
            releaseResult("rel-box-20", "Regular Album Box Set", superset20, "2021-01-01")
        ));

        List<FolderAlbumCache.CandidateReleaseGroup> candidates = List.of(
            new FolderAlbumCache.CandidateReleaseGroup("rg-deluxe", "Regular Album"),
            new FolderAlbumCache.CandidateReleaseGroup("rg-box", "Regular Album Box Set")
        );
        FolderAlbumCache.AlbumIdentificationInfo sample =
            new FolderAlbumCache.AlbumIdentificationInfo(null, null, "Jesper Kyd", 0, null, null, false, candidates);

        assertNull(cache.addSample(folder, "01.flac", 10, sample, 10, true));
        assertNull(cache.addSample(folder, "02.flac", 10, sample, 10, true));
        FolderAlbumCache.CachedAlbumInfo locked = cache.addSample(folder, "03.flac", 10, sample, 10, true);

        assertNotNull(locked, "12-track deluxe edition within 30% tolerance of 10 local tracks must auto-lock");
        assertEquals("rel-deluxe-12", locked.getReleaseId());
        assertNull(cache.getFolderDiagnosis(folder), "Successful lock must clear any stale diagnosis");
    }

    @Test
    void multiSampleExcludedPlausibleTrueAlbumBlocks50TrackWrongCompilation() {
        String folder = "/music/Jesper Kyd - Assassin's Creed (The Ezio Collection) [FLAC-CD]";
        List<Integer> local40 = makeDurations(40);
        cache.cacheFolderDurationSequence(folder, local40);

        List<Integer> true40 = new ArrayList<>(local40);
        true40.set(4, true40.get(4) + 12);
        true40.set(16, true40.get(16) + 10);
        true40.set(28, true40.get(28) - 9);

        List<Integer> comp50 = new ArrayList<>(local40);
        for (int i = 0; i < 10; i++) {
            comp50.add(210 + i * 5);
        }

        mb.allReleases.put("rg-true", List.of(
            releaseResult("rel-true-40", "Assassin's Creed: The Ezio Collection", true40, "2016-11-15")
        ));
        mb.allReleases.put("rg-comp", List.of(
            releaseResult("rel-comp-50", "Ubisoft Anthology Box", comp50, "2015-01-01")
        ));

        List<FolderAlbumCache.CandidateReleaseGroup> candidates = List.of(
            new FolderAlbumCache.CandidateReleaseGroup("rg-true", "Assassin's Creed: The Ezio Collection"),
            new FolderAlbumCache.CandidateReleaseGroup("rg-comp", "Ubisoft Anthology Box")
        );
        FolderAlbumCache.AlbumIdentificationInfo sample =
            new FolderAlbumCache.AlbumIdentificationInfo(null, null, "Jesper Kyd", 0, null, null, false, candidates);

        for (int i = 1; i <= 5; i++) {
            assertNull(cache.addSample(folder, String.format("%02d.flac", i), 40, sample, 40, false),
                "Excluded 40-track true album rival must prevent uncontested lock onto 50-track compilation");
        }
        assertNull(cache.peekFolderAlbum(folder));
    }

    @Test
    void votingCoverageVerificationRejectsSupersetReleaseInsteadOfPinningIt() {
        String folder = "/music/VotedSuperset";
        List<Integer> local40 = makeDurations(40);
        cache.cacheFolderDurationSequence(folder, local40);
        cache.setUseDurationSequenceMatching(false);

        List<Integer> superset135 = new ArrayList<>(local40);
        for (int i = 0; i < 95; i++) {
            superset135.add(140 + (i % 20) * 8);
        }
        mb.allReleases.put("rg-saga", List.of(
            releaseResult("rel-saga-135", "Ezio Saga", superset135, "2012-09-06")
        ));

        List<FolderAlbumCache.CandidateReleaseGroup> candidates = List.of(
            new FolderAlbumCache.CandidateReleaseGroup("rg-saga", "Ezio Saga")
        );
        FolderAlbumCache.AlbumIdentificationInfo sample =
            new FolderAlbumCache.AlbumIdentificationInfo("rg-saga", "Ezio Saga", "Jesper Kyd", 135, "2012-09-06", "album", false, candidates);

        for (int i = 1; i <= 5; i++) {
            assertNull(cache.addSample(folder, String.format("%02d.flac", i), 40, sample, 40, false),
                "Voting verifyCoverageBeforeLock must reject 135-track superset instead of pinning it");
        }
        assertNull(cache.peekFolderAlbum(folder));
    }

    @Test
    void quickScanRejects135TrackSupersetEvenWhenTrackCountIsUnreliable() throws Exception {
        Path albumDir = Files.createDirectories(tempDir.resolve("src/Jesper Kyd - Ezio Collection [FLAC-CD]"));
        File dummyAudio = albumDir.resolve("01 - Earth.flac").toFile();
        Files.write(dummyAudio.toPath(), new byte[]{0});

        List<Integer> local40 = makeDurations(40);
        List<Integer> superset135 = new ArrayList<>(local40);
        for (int i = 0; i < 95; i++) {
            superset135.add(140 + (i % 20) * 8);
        }

        MusicMetadata searchHit = new MusicMetadata();
        searchHit.setAlbum("ASSASSIN'S CREED EZIO SAGA Original Soundtrack");
        searchHit.setAlbumArtist("Jesper Kyd");
        searchHit.setReleaseGroupId("rg-ezio-saga");
        searchHit.setReleaseId("rel-ezio-saga");
        searchHit.setTrackCount(135);
        mb.searchResults = List.of(searchHit);
        mb.singleReleases.put("rg-ezio-saga",
            releaseResult("rel-ezio-saga", "ASSASSIN'S CREED EZIO SAGA Original Soundtrack", superset135, "2012-09-06"));

        QuickScanService quickScan = new QuickScanService(config, mb, new DurationSequenceService(config), null);
        QuickScanService.QuickScanResult result = quickScan.quickScan(dummyAudio, 40, false, local40);
        assertNull(result, "QuickScan must reject 135-track superset for 40-track folder even when unreliable");
    }

    @Test
    void quickScanExcludedCrossGroupRivalBlocks50TrackCompilationRegardlessOfOrder() throws Exception {
        Path albumDir = Files.createDirectories(
            tempDir.resolve("src/Jesper Kyd - Assassin's Creed (The Ezio Collection) [FLAC-CD]"));
        File dummyAudio = albumDir.resolve("01 - Earth.flac").toFile();
        Files.write(dummyAudio.toPath(), new byte[]{0});

        List<Integer> local40 = makeDurations(40);
        List<Integer> true40 = new ArrayList<>(local40);
        true40.set(4, true40.get(4) + 12);
        true40.set(16, true40.get(16) + 10);
        true40.set(28, true40.get(28) - 9);

        List<Integer> comp50 = new ArrayList<>(local40);
        for (int i = 0; i < 10; i++) {
            comp50.add(210 + i * 5);
        }

        MusicMetadata trueHit = new MusicMetadata();
        trueHit.setAlbum("Assassin's Creed: The Ezio Collection");
        trueHit.setAlbumArtist("Jesper Kyd");
        trueHit.setReleaseGroupId("rg-true");
        trueHit.setReleaseId("rel-true-40");
        trueHit.setTrackCount(40);

        MusicMetadata compHit = new MusicMetadata();
        compHit.setAlbum("Ubisoft Anthology Box");
        compHit.setAlbumArtist("Jesper Kyd");
        compHit.setReleaseGroupId("rg-comp");
        compHit.setReleaseId("rel-comp-50");
        compHit.setTrackCount(50);

        mb.singleReleases.put("rg-true",
            releaseResult("rel-true-40", "Assassin's Creed: The Ezio Collection", true40, "2016-11-15"));
        mb.singleReleases.put("rg-comp",
            releaseResult("rel-comp-50", "Ubisoft Anthology Box", comp50, "2015-01-01"));

        QuickScanService quickScan = new QuickScanService(config, mb, new DurationSequenceService(config), null);

        // 先验证无竞争对手时 50 首合集本身能通过快速扫描门槛，确保下方拦截确实由跨专辑 rival 触发
        mb.searchResults = List.of(compHit);
        QuickScanService.QuickScanResult uncontested = quickScan.quickScan(dummyAudio, 40, false, local40);
        assertNotNull(uncontested, "Uncontested 50-track covering compilation should pass QuickScan threshold");

        // 无论 50 首合集排在前面还是后面，40 首真版本（仅 3 首未覆盖）都必须阻断快速锁定
        mb.searchResults = List.of(compHit, trueHit);
        assertNull(quickScan.quickScan(dummyAudio, 40, false, local40),
            "QuickScan must not short-circuit onto 50-track compilation before checking excluded plausible rival");

        mb.searchResults = List.of(trueHit, compHit);
        assertNull(quickScan.quickScan(dummyAudio, 40, false, local40),
            "QuickScan must retain excluded plausible rival to block 50-track compilation");
    }

    @Test
    void quickScanReconcilesEffectiveTrackCountBeforeReliableToleranceGate() throws Exception {
        Path albumDir = Files.createDirectories(tempDir.resolve("src/Jesper Kyd - Regular Album [FLAC-CD]"));
        File dummyAudio = albumDir.resolve("01 - Track.flac").toFile();
        Files.write(dummyAudio.toPath(), new byte[]{0});

        List<Integer> local10 = makeDurations(10);
        List<Integer> release13 = new ArrayList<>(local10);
        release13.add(255);
        release13.add(265);
        release13.add(275);

        // 搜索命中的 releaseId 与时长查询返回的 releaseId 相同，但搜索曲目数 10 过期、实际版本为 13 首
        MusicMetadata staleHit = new MusicMetadata();
        staleHit.setAlbum("Regular Album");
        staleHit.setAlbumArtist("Jesper Kyd");
        staleHit.setReleaseGroupId("rg-reg");
        staleHit.setReleaseId("rel-reg-same");
        staleHit.setTrackCount(10);

        mb.searchResults = List.of(staleHit);
        mb.singleReleases.put("rg-reg", releaseResult("rel-reg-same", "Regular Album", release13, "2020-05-01"));

        QuickScanService quickScan = new QuickScanService(config, mb, new DurationSequenceService(config), null);
        // 可靠目录 10 首：超集上限 13 允许，但快速扫描 ±20% 上限为 12，必须按真实有效曲目数 13 拦截
        assertNull(quickScan.quickScan(dummyAudio, 10, true, local10),
            "QuickScan must reconcile effective track count (13) before enforcing ±20% reliable gate (max 12)");

        // 若实际版本为 12 首（在 ±20% 内），不仅放行，而且返回 metadata 的 trackCount 也必须更新为 12
        List<Integer> release12 = release13.subList(0, 12);
        MusicMetadata staleHitFor12 = new MusicMetadata();
        staleHitFor12.setAlbum("Regular Album");
        staleHitFor12.setAlbumArtist("Jesper Kyd");
        staleHitFor12.setReleaseGroupId("rg-reg");
        staleHitFor12.setReleaseId("rel-reg-same");
        staleHitFor12.setTrackCount(10);
        mb.searchResults = List.of(staleHitFor12);
        mb.singleReleases.put("rg-reg", releaseResult("rel-reg-same", "Regular Album", release12, "2020-05-01"));

        QuickScanService.QuickScanResult accepted = quickScan.quickScan(dummyAudio, 10, true, local10);
        assertNotNull(accepted, "12-track release within ±20% of 10 reliable tracks should pass QuickScan");
        assertEquals(12, accepted.getMetadata().getTrackCount(),
            "Returned candidate metadata must carry reconciled effective track count");
    }

    @Test
    void verifyCoverageBeforeLockRepinsDisqualifiedPreSetSupersetReleaseAndSyncsDate() {
        String folder = "/music/PreSetSupersetRelease";
        List<Integer> local40 = makeDurations(40);
        cache.cacheFolderDurationSequence(folder, local40);

        List<Integer> superset135 = new ArrayList<>(local40);
        for (int i = 0; i < 95; i++) {
            superset135.add(140 + (i % 20) * 8);
        }

        mb.allReleases.put("rg-ezio", List.of(
            releaseResult("rel-135", "Ezio Saga 5CD", superset135, "2012-09-06"),
            releaseResult("rel-40", "Ezio Collection 2CD", local40, "2016-11-15")
        ));

        FolderAlbumCache.CachedAlbumInfo incoming = new FolderAlbumCache.CachedAlbumInfo(
            "rg-ezio", "rel-135", "Ezio Collection", "Jesper Kyd", 135, "2012-09-06",
            "album", false, 0.9, FolderAlbumCache.CacheSource.VOTING);
        incoming.setAlbumArtists(List.of("Jesper Kyd", "Lorne Balfe"));

        FolderAlbumCache.CachedAlbumInfo validated = cache.verifyCoverageBeforeLock(folder, incoming, false);
        assertNotNull(validated);
        assertEquals("rel-40", validated.getReleaseId(), "Must repin away from disqualified 135-track release");
        assertEquals(40, validated.getTrackCount());
        assertEquals("2016-11-15", validated.getReleaseDate());
        assertEquals(List.of("Jesper Kyd", "Lorne Balfe"), validated.getAlbumArtists());

        // 若改固定到的有效版本本身没有发行日期，不能把旧 135 首版本的错误日期带过去
        mb.allReleases.put("rg-ezio", List.of(
            releaseResult("rel-135", "Ezio Saga 5CD", superset135, "2012-09-06"),
            releaseResult("rel-40-nodate", "Ezio Collection 2CD", local40, "")
        ));
        FolderAlbumCache.CachedAlbumInfo validatedNoDate = cache.verifyCoverageBeforeLock(folder, incoming, false);
        assertNotNull(validatedNoDate);
        assertEquals("rel-40-nodate", validatedNoDate.getReleaseId());
        assertEquals("", validatedNoDate.getReleaseDate(),
            "Switching away from disqualified release must not retain stale date when new release has no date");
    }

    @Test
    void verifyCoverageBeforeLockRejectsKnownSupersetEvenWithoutDurations() {
        String folder = "/music/NoDurationSuperset";
        List<Integer> local40 = makeDurations(40);
        cache.cacheFolderDurationSequence(folder, local40);

        // 唯一版本缺少时长序列，但已知曲目数为 135 首
        mb.allReleases.put("rg-nodur-superset", List.of(
            new MusicBrainzClient.AlbumDurationResult(
                List.of(), "rel-135-nodur", "Ezio Saga 5CD", 135, "CD", "album", false, "Jesper Kyd", "XW", "2012-09-06")
        ));

        FolderAlbumCache.CachedAlbumInfo supersetAlbum = new FolderAlbumCache.CachedAlbumInfo(
            "rg-nodur-superset", null, "Ezio Saga", "Jesper Kyd", 135, "2012-09-06",
            "album", false, 0.9, FolderAlbumCache.CacheSource.VOTING);
        assertNull(cache.verifyCoverageBeforeLock(folder, supersetAlbum, false),
            "Known 135-track superset without duration data must still be rejected");

        // 对比：规模合理但缺少时长数据的版本仍按原结果放行（无法判定覆盖）
        mb.allReleases.put("rg-nodur-normal", List.of(
            new MusicBrainzClient.AlbumDurationResult(
                List.of(), "rel-40-nodur", "Ezio Collection 2CD", 40, "CD", "album", false, "Jesper Kyd", "XW", "2016-11-15")
        ));
        FolderAlbumCache.CachedAlbumInfo normalAlbum = new FolderAlbumCache.CachedAlbumInfo(
            "rg-nodur-normal", null, "Ezio Collection", "Jesper Kyd", 40, "2016-11-15",
            "album", false, 0.9, FolderAlbumCache.CacheSource.VOTING);
        assertSame(normalAlbum, cache.verifyCoverageBeforeLock(folder, normalAlbum, false));
    }

    @Test
    void unreliableFolderRecordsTrackCountUnreliableEvenWhenTwoPlausibleRivalsTieOnMargin() {
        String folder = "/music/Jesper Kyd - Assassin's Creed (The Ezio Collection) [FLAC-CD]";
        List<Integer> local40 = makeDurations(40);
        cache.cacheFolderDurationSequence(folder, local40);

        List<Integer> nearMatchA = new ArrayList<>(local40);
        nearMatchA.set(2, nearMatchA.get(2) + 12);
        nearMatchA.set(15, nearMatchA.get(15) + 11);
        nearMatchA.set(30, nearMatchA.get(30) - 10);

        List<Integer> nearMatchB = new ArrayList<>(local40);
        nearMatchB.set(3, nearMatchB.get(3) + 12);
        nearMatchB.set(16, nearMatchB.get(16) + 11);
        nearMatchB.set(31, nearMatchB.get(31) - 10);

        mb.allReleases.put("rg-tie-a", List.of(
            releaseResult("rel-tie-a", "Assassin's Creed: The Ezio Collection", nearMatchA, "2016-11-15")
        ));
        mb.allReleases.put("rg-tie-b", List.of(
            releaseResult("rel-tie-b", "Assassin's Creed: The Ezio Collection", nearMatchB, "2016-11-16")
        ));

        List<FolderAlbumCache.CandidateReleaseGroup> candidates = List.of(
            new FolderAlbumCache.CandidateReleaseGroup("rg-tie-a", "Assassin's Creed: The Ezio Collection"),
            new FolderAlbumCache.CandidateReleaseGroup("rg-tie-b", "Assassin's Creed: The Ezio Collection")
        );
        FolderAlbumCache.AlbumIdentificationInfo sample =
            new FolderAlbumCache.AlbumIdentificationInfo(null, null, "Jesper Kyd", 0, null, null, false, candidates);

        for (int i = 1; i <= 5; i++) {
            assertNull(cache.addSample(folder, String.format("%02d.flac", i), 40, sample, 40, false));
        }
        assertNull(cache.peekFolderAlbum(folder));
        assertNull(cache.getMissingTracksInfo(folder));

        ReviewDiagnosis diagnosis = cache.getFolderDiagnosis(folder);
        assertNotNull(diagnosis);
        assertEquals(ReviewDiagnosis.TRACK_COUNT_UNRELIABLE, diagnosis.getCode(),
            "Two close plausible near-matches must still record TRACK_COUNT_UNRELIABLE instead of NO_ALBUM_INFO");
        assertEquals(3, diagnosis.getFacts().get("unmatched"));
        assertEquals(40, diagnosis.getFacts().get("total"));

        // 对比：曲目数可靠时，跨专辑分差不足仍必须保留歧义否决，不能草率判缺曲锁定某一专辑
        String reliableFolder = "/music/Jesper Kyd - Assassin's Creed (The Ezio Collection) Reliable [FLAC-CD]";
        cache.cacheFolderDurationSequence(reliableFolder, local40);
        for (int i = 1; i <= 5; i++) {
            assertNull(cache.addSample(reliableFolder, String.format("%02d.flac", i), 40, sample, 40, true));
        }
        assertNull(cache.getMissingTracksInfo(reliableFolder),
            "Reliable folder must preserve ambiguity veto instead of asserting missing tracks on a cross-group tie");
    }

    @Test
    void sameGroupExcludedRivalsSkipDtwComputation() {
        java.util.concurrent.atomic.AtomicInteger dtwCalls = new java.util.concurrent.atomic.AtomicInteger();
        DurationSequenceService spyService = new DurationSequenceService() {
            @Override
            public double calculateSimilarityDTW(List<Integer> seq1, List<Integer> seq2) {
                dtwCalls.incrementAndGet();
                return super.calculateSimilarityDTW(seq1, seq2);
            }
        };

        List<Integer> deluxeDurations = List.of(180, 195, 210, 225, 240, 200, 215, 230, 190, 205, 250, 260);
        List<Integer> standardDurations = deluxeDurations.subList(0, 10);

        var deluxe = album("rg-same", "rel-deluxe", "Heroic Tales", deluxeDurations, "CD");
        var excludedStd1 = album("rg-same", "rel-std-jp", "Heroic Tales", standardDurations, "CD");
        var excludedStd2 = album("rg-same", "rel-std-us", "Heroic Tales", standardDurations, "CD");
        var excludedStd3 = album("rg-same", "rel-std-eu", "Heroic Tales", standardDurations, "CD");
        var excludedOtherGroup = album("rg-other", "rel-other", "Unrelated Anthology",
            List.of(310, 320, 330, 340, 350, 360, 370, 380, 390, 400), "CD");

        var match = spyService.selectBestMatchWithFolderName(
            deluxeDurations,
            List.of(deluxe),
            List.of(excludedStd1, excludedStd2, excludedStd3, excludedOtherGroup),
            "Heroic Tales [FLAC-CD]"
        );

        assertNotNull(match);
        assertEquals("rel-deluxe", match.getAlbumInfo().getReleaseId());
        assertEquals(2, dtwCalls.get(),
            "Only the covering candidate and the single cross-group excluded rival should incur DTW computation");
    }
}
