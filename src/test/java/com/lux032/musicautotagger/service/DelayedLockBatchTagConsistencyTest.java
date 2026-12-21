package com.lux032.musicautotagger.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 延迟锁定专辑 + 批量刷盘待处理文件标签与文件名一致性回归测试。
 */
class DelayedLockBatchTagConsistencyTest {

    @TempDir
    Path tempDir;

    private static final String MULTI_DISC_RELEASE_JSON = """
        {
          "id": "rel-ezio-2012",
          "title": "Assassin's Creed: Ezio Saga",
          "date": "2012-09-06",
          "status": "Official",
          "country": "XW",
          "artist-credit": [
            {"name": "Jesper Kyd", "joinphrase": "", "artist": {"id": "art-jk", "name": "Jesper Kyd", "sort-name": "Kyd, Jesper"}}
          ],
          "release-group": {
            "id": "rg-ezio",
            "primary-type": "Album",
            "secondary-types": [],
            "first-release-date": "2012-09-06"
          },
          "media": [
            {
              "position": 1,
              "format": "CD",
              "tracks": [
                {
                  "id": "trk-1-1",
                  "position": "1",
                  "title": "Earth",
                  "length": 240000,
                  "recording": {
                    "id": "rec-earth",
                    "title": "Earth",
                    "length": 240000,
                    "artist-credit": [
                      {"name": "Jesper Kyd", "joinphrase": "", "artist": {"id": "art-jk", "name": "Jesper Kyd", "sort-name": "Kyd, Jesper"}}
                    ]
                  }
                },
                {
                  "id": "trk-1-2",
                  "position": "2",
                  "title": "Venice Rooftops",
                  "length": 240000,
                  "recording": {
                    "id": "rec-venice",
                    "title": "Venice Rooftops",
                    "length": 240000,
                    "artist-credit": [
                      {"name": "Jesper Kyd", "joinphrase": "", "artist": {"id": "art-jk", "name": "Jesper Kyd", "sort-name": "Kyd, Jesper"}}
                    ]
                  }
                }
              ]
            },
            {
              "position": 2,
              "format": "CD",
              "tracks": [
                {
                  "id": "trk-2-1",
                  "position": "1",
                  "title": "City of Rome",
                  "length": 195000,
                  "recording": {
                    "id": "rec-rome",
                    "title": "City of Rome",
                    "length": 195000,
                    "artist-credit": [
                      {"name": "Jesper Kyd", "joinphrase": "", "artist": {"id": "art-jk", "name": "Jesper Kyd", "sort-name": "Kyd, Jesper"}}
                    ]
                  }
                }
              ]
            }
          ]
        }
        """;

    static class StubMbClient extends MusicBrainzClient {
        final Map<String, List<AlbumDurationResult>> releases = new HashMap<>();
        final JsonNode releaseNode;
        final AtomicInteger matchTrackCalls = new AtomicInteger();
        boolean returnReleaseBundle = true;

        StubMbClient(MusicConfig config) throws Exception {
            super(config);
            this.releaseNode = new ObjectMapper().readTree(MULTI_DISC_RELEASE_JSON);
        }

        @Override
        public List<AlbumDurationResult> getAllReleaseDurationSequences(String releaseGroupId) {
            return new ArrayList<>(releases.getOrDefault(releaseGroupId, List.of()));
        }

        @Override
        public ReleaseTagBundle fetchReleaseTagBundle(String releaseId) {
            if (!returnReleaseBundle) {
                return null;
            }
            return "rel-ezio-2012".equals(releaseId) ? parseReleaseTagBundle(releaseNode) : null;
        }

        @Override
        public TrackMatch matchTrackInRelease(String releaseId, String releaseGroupId, String recordingId,
                                              String recordingTitle, int fileDurationSeconds,
                                              String lockedAlbumTitle, String lockedAlbumArtist) {
            matchTrackCalls.incrementAndGet();
            if (!"rel-ezio-2012".equals(releaseId)) {
                return new TrackMatch(TrackMatchType.UNAVAILABLE, null);
            }
            return matchTrackInReleaseNode(releaseNode, releaseId, releaseGroupId, recordingId, recordingTitle,
                fileDurationSeconds, lockedAlbumTitle, lockedAlbumArtist);
        }
    }

    private MusicConfig config;
    private StubMbClient mbClient;
    private FolderAlbumCache folderAlbumCache;
    private AlbumBatchProcessor batchProcessor;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        config = ctor.newInstance();
        config.setAutoRename(true);
        config.setOutputDirectory(tempDir.resolve("out").toString());
        config.setMonitorDirectory(tempDir.resolve("src").toString());
        config.setExportLyricsToFile(false);
        config.setDbType("file");
        config.setProcessedFileLogPath(tempDir.resolve("processed.log").toString());
        config.setReviewEnabled(false);
        config.setCoverMissingRequireReview(false);

        mbClient = new StubMbClient(config);
        folderAlbumCache = new FolderAlbumCache(new DurationSequenceService(config), mbClient, null);
        batchProcessor = new AlbumBatchProcessor(
            config,
            folderAlbumCache,
            new TagWriterService(config),
            new ProcessedFileLogger(config, null),
            new CoverArtService(null, mbClient)
        );
        batchProcessor.setMusicBrainzClient(mbClient);
    }

    private static File createLegacyTaggedFlac(Path target, String title, String artist, String album,
                                               String oldDate, String oldTrackNo, String oldTrackTotal,
                                               byte audioSeed) throws Exception {
        Files.createDirectories(target.getParent());
        ByteBuffer bytes = ByteBuffer.allocate(554);
        bytes.put(new byte[]{'f', 'L', 'a', 'C', (byte) 128, 0, 0, 34});
        bytes.putLong(18, (44100L << 44) | (1L << 41) | (15L << 36) | 5303025L);
        for (int i = 42; i < bytes.capacity(); i++) {
            bytes.put(i, (byte) ((i + audioSeed) * 7));
        }
        Files.write(target, bytes.array());
        var audio = AudioFileIO.read(target.toFile());
        Tag tag = audio.getTagOrCreateAndSetDefault();
        tag.setField(FieldKey.TITLE, title);
        tag.setField(FieldKey.ARTIST, artist);
        tag.setField(FieldKey.ALBUM, album);
        tag.setField(FieldKey.ALBUM_ARTIST, artist);
        tag.setField(FieldKey.YEAR, oldDate);
        tag.setField(FieldKey.TRACK, oldTrackNo);
        tag.setField(FieldKey.TRACK_TOTAL, oldTrackTotal);
        audio.commit();
        return target.toFile();
    }

    private static MusicMetadata trackOnlyMetadata(String recordingId, String title, String artist,
                                                   int durationSeconds, String composer) {
        MusicMetadata md = new MusicMetadata();
        md.setRecordingId(recordingId);
        md.setTitle(title);
        md.setArtist(artist);
        md.setDuration(durationSeconds);
        md.setComposer(composer);
        return md;
    }

    @Test
    void multiSampleDurationLockPropagatesReleaseDateToCachedAlbumInfo() {
        String folder = "/music/EzioCollection";
        List<Integer> durations = List.of(180, 210, 195, 240, 225, 200);
        folderAlbumCache.cacheFolderDurationSequence(folder, durations);
        mbClient.releases.put("rg-ezio", List.of(
            new MusicBrainzClient.AlbumDurationResult(
                durations, "rel-ezio-2012", "Assassin's Creed: Ezio Saga", 6,
                "CD", "album", false, "Jesper Kyd", "XW", "2012-09-06"
            )
        ));

        List<FolderAlbumCache.CandidateReleaseGroup> candidates =
            List.of(new FolderAlbumCache.CandidateReleaseGroup("rg-ezio", "Assassin's Creed: Ezio Saga"));
        FolderAlbumCache.AlbumIdentificationInfo sample1 =
            new FolderAlbumCache.AlbumIdentificationInfo(null, null, "Jesper Kyd", 0, null, null, false, candidates);
        FolderAlbumCache.AlbumIdentificationInfo sample2 =
            new FolderAlbumCache.AlbumIdentificationInfo(null, null, "Jesper Kyd", 0, null, null, false, candidates);

        assertNull(folderAlbumCache.addSample(folder, "01.flac", 6, sample1, 6, false));
        FolderAlbumCache.CachedAlbumInfo locked = folderAlbumCache.addSample(folder, "02.flac", 6, sample2, 6, false);

        assertNotNull(locked);
        assertEquals("rel-ezio-2012", locked.getReleaseId());
        assertEquals("2012-09-06", locked.getReleaseDate());
        assertEquals(FolderAlbumCache.CacheSource.DURATION_SEQUENCE, locked.getSource());
    }

    @Test
    void firstFileDurationLockPropagatesReleaseDateToCachedAlbumInfo() {
        String folder = "/music/EzioFastLock";
        List<Integer> durations = List.of(180, 210, 195, 240);
        folderAlbumCache.cacheFolderDurationSequence(folder, durations);
        mbClient.releases.put("rg-fast", List.of(
            new MusicBrainzClient.AlbumDurationResult(
                durations, "rel-fast-2012", "Ezio Fast Lock", 4,
                "CD", "album", false, "Jesper Kyd", "XW", "2012-09-06"
            )
        ));

        FolderAlbumCache.CachedAlbumInfo locked = folderAlbumCache.determineAlbumWithDurationSequence(
            folder,
            List.of(new FolderAlbumCache.CandidateReleaseGroup("rg-fast", "Ezio Fast Lock")),
            4,
            true
        );

        assertNotNull(locked);
        assertEquals("rel-fast-2012", locked.getReleaseId());
        assertEquals("2012-09-06", locked.getReleaseDate());
    }

    @Test
    void votingCoveragePinningPropagatesPinnedReleaseDate() {
        String folder = "/music/VotingPinned";
        List<Integer> durations = List.of(200, 220, 240);
        folderAlbumCache.cacheFolderDurationSequence(folder, durations);
        folderAlbumCache.setUseDurationSequenceMatching(false);
        mbClient.releases.put("rg-vote", List.of(
            new MusicBrainzClient.AlbumDurationResult(
                durations, "rel-vote-2020", "Voted Album", 3,
                "CD", "album", false, "Artist", "JP", "2020-04-20"
            )
        ));

        List<FolderAlbumCache.CandidateReleaseGroup> candidates =
            List.of(new FolderAlbumCache.CandidateReleaseGroup("rg-vote", "Voted Album"));
        FolderAlbumCache.AlbumIdentificationInfo sample =
            new FolderAlbumCache.AlbumIdentificationInfo("rg-vote", "Voted Album", "Artist", 3, "", "album", false, candidates);

        assertNull(folderAlbumCache.addSample(folder, "01.flac", 3, sample, 3, true));
        FolderAlbumCache.CachedAlbumInfo locked = folderAlbumCache.addSample(folder, "02.flac", 3, sample, 3, true);

        assertNotNull(locked);
        assertEquals("rel-vote-2020", locked.getReleaseId());
        assertEquals("2020-04-20", locked.getReleaseDate());
    }

    @Test
    void delayedLockBatchFlushMatchesPostLockSingleTrackTagsAndFilenames() throws Exception {
        Path albumSrcDir = Files.createDirectories(tempDir.resolve("src/EzioCollection2016"));
        File f1 = createLegacyTaggedFlac(albumSrcDir.resolve("01 - City of Rome.flac"),
            "City of Rome", "Jesper Kyd", "The Ezio Collection", "2016", "01", "20", (byte) 1);
        File f2 = createLegacyTaggedFlac(albumSrcDir.resolve("02 - Venice Rooftops.flac"),
            "Venice Rooftops", "Jesper Kyd", "The Ezio Collection", "2016", "02", "20", (byte) 2);
        File f3 = createLegacyTaggedFlac(albumSrcDir.resolve("03 - Earth.flac"),
            "Earth", "Jesper Kyd", "The Ezio Collection", "2016", "03", "20", (byte) 3);

        List<Integer> releaseDurations = List.of(240, 240, 195);
        String folderPath = albumSrcDir.toString();
        folderAlbumCache.cacheFolderDurationSequence(folderPath, releaseDurations);
        mbClient.releases.put("rg-ezio", List.of(
            new MusicBrainzClient.AlbumDurationResult(
                releaseDurations, "rel-ezio-2012", "Assassin's Creed: Ezio Saga", 3,
                "CD", "album", false, "Jesper Kyd", "XW", "2012-09-06"
            )
        ));

        // 1. 锁定前前 2 首仅携带曲目级元数据（有 recordingId，无 releaseId/discNo/trackNo/media/releaseDate）入队
        batchProcessor.addPendingFile(folderPath, f1, f1, null,
            trackOnlyMetadata("rec-rome", "City of Rome", "Jesper Kyd", 195, "Jesper Kyd"), null);
        batchProcessor.addPendingFile(folderPath, f2, f2, null,
            trackOnlyMetadata("rec-venice", "Venice Rooftops", "Jesper Kyd", 240, "Jesper Kyd"), null);

        List<FolderAlbumCache.CandidateReleaseGroup> candidates =
            List.of(new FolderAlbumCache.CandidateReleaseGroup("rg-ezio", "Assassin's Creed: Ezio Saga"));
        FolderAlbumCache.AlbumIdentificationInfo sample =
            new FolderAlbumCache.AlbumIdentificationInfo(null, null, "Jesper Kyd", 0, null, null, false, candidates);
        assertNull(folderAlbumCache.addSample(folderPath, f1.getName(), 3, sample, 3, false));
        FolderAlbumCache.CachedAlbumInfo locked = folderAlbumCache.addSample(folderPath, f2.getName(), 3, sample, 3, false);
        assertNotNull(locked);
        assertEquals("2012-09-06", locked.getReleaseDate());

        // 2. 第 2 首完成锁定后批量刷盘前 2 首
        AlbumBatchProcessor.BatchProcessResult batchResult =
            batchProcessor.processPendingFilesWithAlbum(folderPath, locked, false, null, false, false);
        assertEquals(2, batchResult.getSuccessCount());
        assertEquals(0, batchResult.getFailedCount());

        // 3. 锁定后第 3 首走正常单曲写入流程
        MusicBrainzClient.TrackMatch singleMatch = mbClient.matchTrackInRelease(
            locked.getReleaseId(), locked.getReleaseGroupId(), "rec-earth", "Earth", 240,
            locked.getAlbumTitle(), locked.getAlbumArtist());
        assertTrue(singleMatch.isFound());
        MusicMetadata singleMeta = singleMatch.getMetadata();
        singleMeta.setComposer("Jesper Kyd");
        assertEquals(0, batchProcessor.writeWithFolderLock(folderPath, f3, f3, singleMeta, null, false));

        // 4. 校验前 2 首批量刷盘结果与第 3 首单曲流程在全部关键标签与文件名 disc.track 前缀上完全一致
        Path outAlbumDir = tempDir.resolve("out").resolve("Jesper Kyd").resolve("Assassin's Creed Ezio Saga");
        Path out1 = outAlbumDir.resolve("2.01 Jesper Kyd - City of Rome.flac");
        Path out2 = outAlbumDir.resolve("1.02 Jesper Kyd - Venice Rooftops.flac");
        Path out3 = outAlbumDir.resolve("1.01 Jesper Kyd - Earth.flac");
        assertTrue(Files.isRegularFile(out1), "Batch track 1 should have 2.01 disc.track prefix");
        assertTrue(Files.isRegularFile(out2), "Batch track 2 should have 1.02 disc.track prefix");
        assertTrue(Files.isRegularFile(out3), "Single track 3 should have 1.01 disc.track prefix");

        Tag tag1 = AudioFileIO.read(out1.toFile()).getTag();
        Tag tag2 = AudioFileIO.read(out2.toFile()).getTag();
        Tag tag3 = AudioFileIO.read(out3.toFile()).getTag();

        for (Tag tag : List.of(tag1, tag2, tag3)) {
            assertEquals("2012-09-06", tag.getFirst(FieldKey.YEAR), "Old DATE=2016 must be overwritten");
            assertEquals("2", tag.getFirst(FieldKey.DISC_TOTAL));
            assertEquals("CD", tag.getFirst(FieldKey.MEDIA));
            assertEquals("rel-ezio-2012", tag.getFirst(FieldKey.MUSICBRAINZ_RELEASEID));
            assertEquals("Jesper Kyd", tag.getFirst(FieldKey.COMPOSER));
        }

        assertEquals("2", tag1.getFirst(FieldKey.DISC_NO));
        assertEquals("1", tag1.getFirst(FieldKey.TRACK));
        assertEquals("1", tag1.getFirst(FieldKey.TRACK_TOTAL));
        assertEquals("trk-2-1", tag1.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));

        assertEquals("1", tag2.getFirst(FieldKey.DISC_NO));
        assertEquals("2", tag2.getFirst(FieldKey.TRACK));
        assertEquals("2", tag2.getFirst(FieldKey.TRACK_TOTAL));
        assertEquals("trk-1-2", tag2.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));

        assertEquals("1", tag3.getFirst(FieldKey.DISC_NO));
        assertEquals("1", tag3.getFirst(FieldKey.TRACK));
        assertEquals("2", tag3.getFirst(FieldKey.TRACK_TOTAL));
        assertEquals("trk-1-1", tag3.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));
    }

    @Test
    void releaseTagBundleStillOverridesOldDateWhenCachedAlbumInfoLacksReleaseDate() throws Exception {
        Path albumSrcDir = Files.createDirectories(tempDir.resolve("src/BundleFallback"));
        File f1 = createLegacyTaggedFlac(albumSrcDir.resolve("City of Rome.flac"),
            "City of Rome", "Jesper Kyd", "The Ezio Collection", "2016", "06", "20", (byte) 9);
        String folderPath = albumSrcDir.toString();

        batchProcessor.addPendingFile(folderPath, f1, f1, null,
            trackOnlyMetadata("rec-rome", "City of Rome", "Jesper Kyd", 195, null), null);

        // 显式传入空 releaseDate，验证 ReleaseTagBundle 权威兜底依然能覆盖源文件 DATE=2016
        FolderAlbumCache.CachedAlbumInfo albumWithoutDate = new FolderAlbumCache.CachedAlbumInfo(
            "rg-ezio", "rel-ezio-2012", "Assassin's Creed: Ezio Saga", "Jesper Kyd",
            3, "", "album", false, 0.95, FolderAlbumCache.CacheSource.DURATION_SEQUENCE);

        AlbumBatchProcessor.BatchProcessResult result =
            batchProcessor.processPendingFilesWithAlbum(folderPath, albumWithoutDate, false, null, false, true);
        assertEquals(1, result.getSuccessCount());

        Path outFile = tempDir.resolve("out").resolve("Jesper Kyd")
            .resolve("Assassin's Creed Ezio Saga").resolve("2.01 Jesper Kyd - City of Rome.flac");
        assertTrue(Files.isRegularFile(outFile));
        Tag tag = AudioFileIO.read(outFile.toFile()).getTag();
        assertEquals("2012-09-06", tag.getFirst(FieldKey.YEAR));
        assertEquals("CD", tag.getFirst(FieldKey.MEDIA));
        assertEquals("2", tag.getFirst(FieldKey.DISC_NO));
        assertEquals("1", tag.getFirst(FieldKey.TRACK));
        assertEquals("1", tag.getFirst(FieldKey.TRACK_TOTAL));
        assertEquals("trk-2-1", tag.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));
    }

    @Test
    void twoPassResolutionResolvesIdentifiedTracksFirstAndIgnoresUnboundStaleTrackNumbers() throws Exception {
        Path albumSrcDir = Files.createDirectories(tempDir.resolve("src/TwoPassSlotOrder"));
        File unknownFile = createLegacyTaggedFlac(albumSrcDir.resolve("unknown.flac"),
            "Unknown Track", "Jesper Kyd", "Old", "2016", "01", "20", (byte) 11);
        File identifiedFile = createLegacyTaggedFlac(albumSrcDir.resolve("earth.flac"),
            "Earth", "Jesper Kyd", "Old", "2016", "02", "20", (byte) 12);
        String folderPath = albumSrcDir.toString();

        // 故意把无 recordingId 的 240s 文件排在前面，把有 recordingId 的 240s 文件排在后面，
        // 且给未绑定已识别文件带上旧曲号 trackNo="2"（实际在锁定版本中是 1:1）。
        // 两者携带不同的 composer 标记，以验证究竟是哪份输入音频被分配到 1.01 与 1.02。
        MusicMetadata unidentified = new MusicMetadata();
        unidentified.setTitle("Unknown Track");
        unidentified.setArtist("Jesper Kyd");
        unidentified.setDuration(240);
        unidentified.setComposer("Unknown Input Marker");

        MusicMetadata identifiedUnbound = trackOnlyMetadata(
            "rec-earth", "Earth", "Jesper Kyd", 240, "Earth Identified Marker");
        identifiedUnbound.setTrackNo("2"); // 旧源曲号：不应污染 1:2 槽位

        batchProcessor.addPendingFile(folderPath, unknownFile, unknownFile, null, unidentified, null);
        batchProcessor.addPendingFile(folderPath, identifiedFile, identifiedFile, null, identifiedUnbound, null);

        FolderAlbumCache.CachedAlbumInfo locked = new FolderAlbumCache.CachedAlbumInfo(
            "rg-ezio", "rel-ezio-2012", "Assassin's Creed: Ezio Saga", "Jesper Kyd",
            3, "2012-09-06", "album", false, 0.99, FolderAlbumCache.CacheSource.DURATION_SEQUENCE);

        AlbumBatchProcessor.BatchProcessResult result =
            batchProcessor.processPendingFilesWithAlbum(folderPath, locked, false, null, false, true);
        assertEquals(2, result.getSuccessCount());

        Path outAlbumDir = tempDir.resolve("out").resolve("Jesper Kyd").resolve("Assassin's Creed Ezio Saga");
        Path earthOut = outAlbumDir.resolve("1.01 Jesper Kyd - Earth.flac");
        Path veniceOut = outAlbumDir.resolve("1.02 Jesper Kyd - Venice Rooftops.flac");
        assertTrue(Files.isRegularFile(earthOut), "Pass 1 must claim 1:1 for identified rec-earth first");
        assertTrue(Files.isRegularFile(veniceOut), "Pass 2 must assign unidentified 240s track to unclaimed 1:2");

        Tag earthTag = AudioFileIO.read(earthOut.toFile()).getTag();
        Tag veniceTag = AudioFileIO.read(veniceOut.toFile()).getTag();
        assertEquals("trk-1-1", earthTag.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));
        assertEquals("Earth Identified Marker", earthTag.getFirst(FieldKey.COMPOSER),
            "Identified input must receive 1.01 Earth slot");
        assertEquals("trk-1-2", veniceTag.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));
        assertEquals("Unknown Input Marker", veniceTag.getFirst(FieldKey.COMPOSER),
            "Unidentified input must receive remaining 1.02 Venice Rooftops slot");
    }

    @Test
    void authoritativeBundleDateBeatsConflictingCachedDateAndAbsentBundleFallsBackConsistently() throws Exception {
        // 1. 权威 ReleaseTagBundle 日期（2012-09-06）优先于冲突的缓存日期（2015-01-01）与曲目旧日期（2016）
        Path conflictDir = Files.createDirectories(tempDir.resolve("src/DatePrecedenceConflict"));
        File fConflict = createLegacyTaggedFlac(conflictDir.resolve("earth.flac"),
            "Earth", "Jesper Kyd", "Old", "2016", "01", "20", (byte) 31);
        MusicMetadata boundWithOldDate = new MusicMetadata();
        boundWithOldDate.setRecordingId("rec-earth");
        boundWithOldDate.setReleaseId("rel-ezio-2012");
        boundWithOldDate.setReleaseGroupId("rg-ezio");
        boundWithOldDate.setReleaseTrackId("trk-1-1");
        boundWithOldDate.setDiscNo("1");
        boundWithOldDate.setTrackNo("1");
        boundWithOldDate.setTrackTotal("2");
        boundWithOldDate.setMediaFormat("CD");
        boundWithOldDate.setReleaseDate("2016");
        boundWithOldDate.setTitle("Earth");
        boundWithOldDate.setArtist("Jesper Kyd");
        batchProcessor.addPendingFile(conflictDir.toString(), fConflict, fConflict, null, boundWithOldDate, null);

        FolderAlbumCache.CachedAlbumInfo conflictingCache = new FolderAlbumCache.CachedAlbumInfo(
            "rg-ezio", "rel-ezio-2012", "Assassin's Creed: Ezio Saga", "Jesper Kyd",
            3, "2015-01-01", "album", false, 0.99, FolderAlbumCache.CacheSource.DURATION_SEQUENCE);
        AlbumBatchProcessor.BatchProcessResult conflictRes =
            batchProcessor.processPendingFilesWithAlbum(conflictDir.toString(), conflictingCache, false, null, false, true);
        assertEquals(1, conflictRes.getSuccessCount());

        Path outAlbumDir = tempDir.resolve("out").resolve("Jesper Kyd").resolve("Assassin's Creed Ezio Saga");
        Tag conflictTag = AudioFileIO.read(outAlbumDir.resolve("1.01 Jesper Kyd - Earth.flac").toFile()).getTag();
        assertEquals("2012-09-06", conflictTag.getFirst(FieldKey.YEAR),
            "Authoritative ReleaseTagBundle date must override conflicting cached date");

        // 2. 当 ReleaseTagBundle 不可用时，批量刷盘与单曲 writeWithFolderLock 均应用缓存日期覆盖旧日期并清除 clearReleaseDate
        mbClient.returnReleaseBundle = false;
        Path fallbackDir = Files.createDirectories(tempDir.resolve("src/CachedDateFallback"));
        File fBatch = createLegacyTaggedFlac(fallbackDir.resolve("rome.flac"),
            "City of Rome", "Jesper Kyd", "Old", "2016", "01", "20", (byte) 32);
        File fSingle = createLegacyTaggedFlac(fallbackDir.resolve("venice.flac"),
            "Venice Rooftops", "Jesper Kyd", "Old", "2016", "02", "20", (byte) 33);

        MusicMetadata batchMeta = new MusicMetadata();
        batchMeta.setRecordingId("rec-rome");
        batchMeta.setReleaseId("rel-ezio-2012");
        batchMeta.setReleaseGroupId("rg-ezio");
        batchMeta.setReleaseTrackId("trk-2-1");
        batchMeta.setDiscNo("2");
        batchMeta.setTrackNo("1");
        batchMeta.setTrackTotal("1");
        batchMeta.setMediaFormat("CD");
        batchMeta.setReleaseDate("2016");
        batchMeta.setClearReleaseDate(true);
        batchMeta.setTitle("City of Rome");
        batchMeta.setArtist("Jesper Kyd");
        batchProcessor.addPendingFile(fallbackDir.toString(), fBatch, fBatch, null, batchMeta, null);

        FolderAlbumCache.CachedAlbumInfo lockedWithCacheDate = new FolderAlbumCache.CachedAlbumInfo(
            "rg-ezio", "rel-ezio-2012", "Assassin's Creed: Ezio Saga", "Jesper Kyd",
            3, "2012-09-06", "album", false, 0.99, FolderAlbumCache.CacheSource.DURATION_SEQUENCE);
        folderAlbumCache.setFolderAlbum(fallbackDir.toString(), lockedWithCacheDate);

        MusicMetadata singleMeta = new MusicMetadata();
        singleMeta.setRecordingId("rec-venice");
        singleMeta.setReleaseId("rel-ezio-2012");
        singleMeta.setReleaseGroupId("rg-ezio");
        singleMeta.setReleaseTrackId("trk-1-2");
        singleMeta.setDiscNo("1");
        singleMeta.setTrackNo("2");
        singleMeta.setTrackTotal("2");
        singleMeta.setMediaFormat("CD");
        singleMeta.setAlbum("Assassin's Creed: Ezio Saga");
        singleMeta.setAlbumArtist("Jesper Kyd");
        singleMeta.setReleaseDate("2016");
        singleMeta.setClearReleaseDate(true);
        singleMeta.setTitle("Venice Rooftops");
        singleMeta.setArtist("Jesper Kyd");

        assertEquals(1, batchProcessor.writeWithFolderLock(fallbackDir.toString(), fSingle, fSingle, singleMeta, null, false));
        Tag batchTag = AudioFileIO.read(outAlbumDir.resolve("2.01 Jesper Kyd - City of Rome.flac").toFile()).getTag();
        Tag singleTag = AudioFileIO.read(outAlbumDir.resolve("1.02 Jesper Kyd - Venice Rooftops.flac").toFile()).getTag();
        assertEquals("2012-09-06", batchTag.getFirst(FieldKey.YEAR));
        assertEquals("2012-09-06", singleTag.getFirst(FieldKey.YEAR),
            "Single-track fallback must use cached releaseDate consistently over stale 2016 and reset clearReleaseDate");
    }

    @Test
    void extraTrackFromDifferentReleaseIsReResolvedAndBoundWithoutRecordingIdIsPreserved() throws Exception {
        Path albumSrcDir = Files.createDirectories(tempDir.resolve("src/ExtraAndNoRecIdBound"));
        File unknownFile = createLegacyTaggedFlac(albumSrcDir.resolve("unknown.flac"),
            "Unknown Track", "Jesper Kyd", "Old", "2016", "01", "20", (byte) 41);
        File preBoundNoRecId = createLegacyTaggedFlac(albumSrcDir.resolve("earth.flac"),
            "Earth", "Jesper Kyd", "Old", "2016", "01", "20", (byte) 42);
        File oldExtraFile = createLegacyTaggedFlac(albumSrcDir.resolve("rome.flac"),
            "City of Rome", "Jesper Kyd", "Old", "2016", "03", "20", (byte) 43);
        String folderPath = albumSrcDir.toString();

        // 1. 无 recordingId 的 240s 未绑定曲目排在最前面
        MusicMetadata unidentified = new MusicMetadata();
        unidentified.setTitle("Unknown Track");
        unidentified.setArtist("Jesper Kyd");
        unidentified.setDuration(240);
        unidentified.setComposer("Unknown Input");

        // 2. 已完整绑定当前锁定 Release（有 releaseId/discNo/trackNo/releaseTrackId）但无 recordingId 的曲目：
        // 必须保留其 1:1 绑定且占位，不能被前面的 unidentified 240s 曲目抢占
        MusicMetadata boundNoRec = new MusicMetadata();
        boundNoRec.setReleaseId("rel-ezio-2012");
        boundNoRec.setReleaseGroupId("rg-ezio");
        boundNoRec.setDiscNo("1");
        boundNoRec.setTrackNo("1");
        boundNoRec.setTrackTotal("2");
        boundNoRec.setReleaseTrackId("trk-1-1");
        boundNoRec.setMediaFormat("CD");
        boundNoRec.setTitle("Earth");
        boundNoRec.setArtist("Jesper Kyd");
        boundNoRec.setDuration(240);
        boundNoRec.setComposer("PreBound NoRecId Input");

        // 3. 在旧 Release（rel-other）上曾被标为 extraTrack，但在新锁定 Release（rel-ezio-2012）中实际位于 2.01
        MusicMetadata oldExtra = trackOnlyMetadata("rec-rome", "City of Rome", "Jesper Kyd", 195, "Old Extra Input");
        oldExtra.setExtraTrack(true);
        oldExtra.setReleaseId("rel-other");

        batchProcessor.addPendingFile(folderPath, unknownFile, unknownFile, null, unidentified, null);
        batchProcessor.addPendingFile(folderPath, preBoundNoRecId, preBoundNoRecId, null, boundNoRec, null);
        batchProcessor.addPendingFile(folderPath, oldExtraFile, oldExtraFile, null, oldExtra, null);

        FolderAlbumCache.CachedAlbumInfo locked = new FolderAlbumCache.CachedAlbumInfo(
            "rg-ezio", "rel-ezio-2012", "Assassin's Creed: Ezio Saga", "Jesper Kyd",
            3, "2012-09-06", "album", false, 0.99, FolderAlbumCache.CacheSource.DURATION_SEQUENCE);

        mbClient.matchTrackCalls.set(0);
        AlbumBatchProcessor.BatchProcessResult result =
            batchProcessor.processPendingFilesWithAlbum(folderPath, locked, false, null, false, true);
        assertEquals(3, result.getSuccessCount());
        assertEquals(2, mbClient.matchTrackCalls.get(),
            "Pre-bound track without recordingId should skip lookup; old-release extra and unidentified track should resolve");

        Path outAlbumDir = tempDir.resolve("out").resolve("Jesper Kyd").resolve("Assassin's Creed Ezio Saga");
        Tag earthTag = AudioFileIO.read(outAlbumDir.resolve("1.01 Jesper Kyd - Earth.flac").toFile()).getTag();
        Tag veniceTag = AudioFileIO.read(outAlbumDir.resolve("1.02 Jesper Kyd - Venice Rooftops.flac").toFile()).getTag();
        Tag romeTag = AudioFileIO.read(outAlbumDir.resolve("2.01 Jesper Kyd - City of Rome.flac").toFile()).getTag();

        assertEquals("PreBound NoRecId Input", earthTag.getFirst(FieldKey.COMPOSER));
        assertEquals("trk-1-1", earthTag.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));
        assertEquals("Unknown Input", veniceTag.getFirst(FieldKey.COMPOSER));
        assertEquals("trk-1-2", veniceTag.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));
        assertEquals("Old Extra Input", romeTag.getFirst(FieldKey.COMPOSER));
        assertEquals("trk-2-1", romeTag.getFirst(FieldKey.MUSICBRAINZ_RELEASE_TRACK_ID));
        assertEquals("2", romeTag.getFirst(FieldKey.DISC_NO));
        assertEquals("1", romeTag.getFirst(FieldKey.TRACK));
    }

    @Test
    void alreadyBoundPendingFileSkipsRedundantResolverCall() throws Exception {
        Path albumSrcDir = Files.createDirectories(tempDir.resolve("src/AlreadyBoundSkip"));
        File boundFile = createLegacyTaggedFlac(albumSrcDir.resolve("bound.flac"),
            "Earth", "Jesper Kyd", "Assassin's Creed: Ezio Saga", "2012-09-06", "1", "2", (byte) 21);
        File unboundFile = createLegacyTaggedFlac(albumSrcDir.resolve("unbound.flac"),
            "City of Rome", "Jesper Kyd", "Old", "2016", "05", "20", (byte) 22);
        String folderPath = albumSrcDir.toString();

        MusicMetadata alreadyBound = new MusicMetadata();
        alreadyBound.setRecordingId("rec-earth");
        alreadyBound.setReleaseId("rel-ezio-2012");
        alreadyBound.setReleaseGroupId("rg-ezio");
        alreadyBound.setReleaseTrackId("trk-1-1");
        alreadyBound.setDiscNo("1");
        alreadyBound.setTrackNo("1");
        alreadyBound.setTrackTotal("2");
        alreadyBound.setMediaFormat("CD");
        alreadyBound.setTitle("Earth");
        alreadyBound.setArtist("Jesper Kyd");
        alreadyBound.setDuration(240);

        MusicMetadata unbound = trackOnlyMetadata("rec-rome", "City of Rome", "Jesper Kyd", 195, null);

        batchProcessor.addPendingFile(folderPath, boundFile, boundFile, null, alreadyBound, null);
        batchProcessor.addPendingFile(folderPath, unboundFile, unboundFile, null, unbound, null);

        FolderAlbumCache.CachedAlbumInfo locked = new FolderAlbumCache.CachedAlbumInfo(
            "rg-ezio", "rel-ezio-2012", "Assassin's Creed: Ezio Saga", "Jesper Kyd",
            3, "2012-09-06", "album", false, 0.99, FolderAlbumCache.CacheSource.DURATION_SEQUENCE);

        mbClient.matchTrackCalls.set(0);
        AlbumBatchProcessor.BatchProcessResult result =
            batchProcessor.processPendingFilesWithAlbum(folderPath, locked, false, null, false, true);
        assertEquals(2, result.getSuccessCount());
        assertEquals(1, mbClient.matchTrackCalls.get(), "Only the unbound track should query LockedReleaseTrackResolver");
    }
}
