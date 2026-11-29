package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.util.FileSystemUtils;
import com.lux032.musicautotagger.util.MetadataUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class MusicBrainzContributionServiceTest {

    private static MusicConfig newConfig(Path dir) throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig cfg = ctor.newInstance();
        cfg.setMonitorDirectory(dir.resolve("monitor").toString());
        cfg.setOutputDirectory(dir.resolve("output").toString());
        cfg.setProcessedFileLogPath(dir.resolve("processed.log").toString());
        cfg.setReviewQueuePath(dir.resolve("data/review-queue.json").toString());
        cfg.setDbType("file");
        cfg.setAcoustIdApiKey("app-key");
        cfg.setAcoustIdUserApiKey("user-key");
        return cfg;
    }

    @Test
    void runsEndToEndContributionFlowFromArchiveToCaseALinkAndAcoustIdSubmit(@TempDir Path tempDir) throws Exception {
        MusicConfig config = newConfig(tempDir);
        Path outDir = Files.createDirectories(tempDir.resolve("output/HIMEHINA/VAMPY"));
        Path archivedWav = outDir.resolve("1.01 HIMEHINA - VAMPY.wav");
        writeWav(archivedWav, 2);

        TagWriterService tagWriter = new TagWriterService(config);
        MusicMetadata initMd = new MusicMetadata();
        initMd.setTitle("VAMPY");
        initMd.setAlbum("VAMPY");
        initMd.setArtist("HIMEHINA");
        initMd.setAlbumArtist("HIMEHINA");
        initMd.setDiscNo("1");
        initMd.setTrackNo("1");
        assertTrue(tagWriter.updateTagsOnExistingFile(archivedWav.toFile(), initMd, null));

        ProcessedFileLogger logger = new ProcessedFileLogger(config, null);
        MbContributionStore store = MbContributionStore.forReviewQueuePath(config.getReviewQueuePath());

        MusicBrainzClient.ReleaseDetail officialDetail = new MusicBrainzClient.ReleaseDetail(
            "44444444-4444-4444-8444-444444444444",
            "55555555-5555-4555-8555-555555555555",
            "VAMPY", null, "official", "2026-11-27", "JP",
            "4580000000001", "Jpan", "ep", List.of(), false,
            "HIMEHINA", List.of("HIMEHINA"), null,
            "c2deade3-c5e4-4061-8c13-9bd8f53a143b", "HIMEHINA",
            "LaRa", "HH-001", "2026-11-27", "2026", 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 1, List.of(
                new MusicBrainzClient.ReleaseTrackDetail(
                    1, 1, "1",
                    "66666666-6666-4666-8666-666666666661",
                    "77777777-7777-4777-8777-777777777771",
                    "VAMPY", 2000L, "HIMEHINA", List.of("HIMEHINA"), null,
                    "c2deade3-c5e4-4061-8c13-9bd8f53a143b", "HIMEHINA")
            )))
        );

        MusicBrainzClient stubMb = new MusicBrainzClient(config) {
            @Override
            public List<ReleaseSearchHit> searchReleasesByBarcode(String rawBarcode) {
                return List.of(new ReleaseSearchHit(
                    "44444444-4444-4444-8444-444444444444", "55555555-5555-4555-8555-555555555555",
                    "VAMPY", "HIMEHINA", "2026-11-27", "JP", "Official", "4580000000001", "HH-001", 1, null, 100));
            }
            @Override
            public List<Integer> getReleaseDurationSequence(String releaseId) { return List.of(2); }
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return "44444444-4444-4444-8444-444444444444".equals(rawReleaseId)
                    ? Optional.of(officialDetail) : Optional.empty();
            }
        };

        AtomicInteger submitCalls = new AtomicInteger();
        AudioFingerprintService stubFp = new AudioFingerprintService(config) {
            @Override
            public AudioFingerprint generateFingerprint(File audioFile) {
                AudioFingerprint fp = new AudioFingerprint();
                fp.setDuration(2);
                fp.setFingerprint("AQABstub");
                return fp;
            }
            @Override
            public AcoustIdSubmitResult submitFingerprints(List<AcoustIdSubmissionItem> items,
                                                           java.util.function.Consumer<List<String>> onBatchSubmitted) {
                submitCalls.incrementAndGet();
                if (onBatchSubmitted != null) {
                    onBatchSubmitted.accept(items.stream().map(AcoustIdSubmissionItem::recordingMbid).toList());
                }
                return new AcoustIdSubmitResult(true, items.size(), List.of("sub-1"));
            }
        };

        try (MusicBrainzContributionService service = new MusicBrainzContributionService(
                config, store, stubMb, tagWriter, logger, stubFp, null, new FileSystemUtils(config))) {
            ReviewItem.OnlineCandidate cand = new ReviewItem.OnlineCandidate();
            cand.setTitle("VAMPY");
            cand.setAlbumArtist("HIMEHINA");
            cand.setAlbumArtists(List.of("HIMEHINA"));
            cand.setBarcode("4580000000001");
            cand.setOfficialCandidate(true);
            cand.setTrackCoverage(1.0);
            ReviewItem.OnlineEvidence ev = new ReviewItem.OnlineEvidence();
            ev.setUrl("https://music.apple.com/jp/album/vampy/1");
            ev.setDomain("music.apple.com");
            ev.setReliability("HIGH");
            cand.setSources(List.of(ev));
            ReviewItem.OnlineTrack ot = new ReviewItem.OnlineTrack();
            ot.setDiscNo(1);
            ot.setTrackNo(1);
            ot.setTitle("VAMPY");
            ot.setMatchedFilePath("/monitor/01.wav");
            ot.setMatchConfidence(1.0);
            cand.setTracks(List.of(ot));

            MusicBrainzContributionService.ArchiveSnapshot snap = new MusicBrainzContributionService.ArchiveSnapshot(
                "rev-case-a", cand, "VAMPY", "HIMEHINA", List.of("HIMEHINA"), "2026-11-27", "Japanese digital EP",
                outDir, List.of(archivedWav),
                Map.of(MusicBrainzArtistCache.normalizePersonKey("HIMEHINA"),
                    new MetadataUtils.EffectiveEntityMbid("c2deade3-c5e4-4061-8c13-9bd8f53a143b", "HIMEHINA")),
                Map.of("/monitor/01.wav", new MusicBrainzContributionService.ResolvedTrackSnapshot(
                    archivedWav.toString(), 2.0, null,
                    List.of("tepe (OTOIRO)"), List.of(), List.of(),
                    "ONLINE_VERIFIED", "NONE", "NONE")),
                new MusicBrainzContributionService.CoverCapture("ITUNES",
                    "https://is1-ssl.mzstatic.com/image/thumb/x/1200x1200bb.jpg",
                    "https://music.apple.com/jp/album/vampy/1", null)
            );

            // 1. 异步入队并命中 Case A
            Future<?> fut = service.enqueueAfterOnlineArchive(snap);
            assertNotNull(fut);
            fut.get(10, TimeUnit.SECONDS);

            List<MbContributionItem> list = service.list(null, true);
            assertEquals(1, list.size());
            MbContributionItem created = list.get(0);
            assertEquals(MbContributionItem.Status.EXISTING_MATCH, created.getStatus());
            assertEquals(MbContributionItem.CheckCase.EXISTING_RELEASE, created.getCheckCase());
            assertEquals("44444444-4444-4444-8444-444444444444", created.getMatchedReleaseId());

            // 2. Case A 直接关联（不传 URL 时使用预检命中的 Release MBID）并完成本地回填
            MusicBrainzContributionService.LinkReleaseResponse linked = service.linkRelease(created.getId(), null);
            assertEquals(MbContributionItem.Status.LINKED, linked.detail().item().getStatus());
            assertEquals(1, linked.backfill().updatedFiles());
            assertTrue(linked.detail().coverGuide().addCoverArtSeededUrl().contains("3000x3000bb.jpg"));
            assertTrue(linked.detail().worksGuide().hasAnyCredits());

            // 3. 提交声纹至 AcoustID
            MusicBrainzContributionService.AcoustIdSubmitResponse sub = service.submitAcoustId(created.getId());
            assertEquals(1, submitCalls.get());
            assertEquals(1, sub.result().submittedCount());
            assertEquals(1, sub.detail().item().getAcoustIdSubmittedCount());

            // 4. 关闭自动预检开关后不再自动入队
            config.setMbContributionAutoCheckAfterArchive(false);
            assertNull(service.enqueueAfterOnlineArchive(snap));
        }
    }

    @Test
    void supportsCreditsEnrichmentUpdateSafeWritebackRollbackAndRemoteRecheck(@TempDir Path tempDir) throws Exception {
        MusicConfig config = newConfig(tempDir);
        Path outDir = Files.createDirectories(tempDir.resolve("output/ArtistX/AlbumX"));
        Path track1 = outDir.resolve("01.wav");
        Path track2 = outDir.resolve("02.wav");
        writeWav(track1, 2);
        writeWav(track2, 2);

        String relId = "44444444-4444-4444-8444-444444444444";
        String rgId = "55555555-5555-4555-8555-555555555555";
        String rec1 = "77777777-7777-4777-8777-777777777771";
        String rec2 = "77777777-7777-4777-8777-777777777772";
        String compMbid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";
        String lyricMbid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2";
        String arrMbid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3";

        TagWriterService realTagWriter = new TagWriterService(config);
        for (int i = 0; i < 2; i++) {
            Path f = i == 0 ? track1 : track2;
            MusicMetadata md = new MusicMetadata();
            md.setTitle("Song " + (i + 1));
            md.setAlbum("AlbumX");
            md.setArtist("ArtistX");
            md.setAlbumArtist("ArtistX");
            md.setReleaseId(relId);
            md.setReleaseGroupId(rgId);
            md.setRecordingId(i == 0 ? rec1 : rec2);
            md.setArtistId("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb");
            md.setLyrics("Original lyrics " + (i + 1));
            if (i == 0) {
                md.setArranger("Old Arranger");
                md.setArrangers(List.of("Old Arranger"));
            }
            assertTrue(realTagWriter.updateTagsOnExistingFile(f.toFile(), md, null));
        }

        ProcessedFileLogger logger = new ProcessedFileLogger(config, null);
        logger.markFileAsProcessed(track1.toFile(), rec1, "ArtistX", "Song 1", "AlbumX",
            rgId, track1.toString(), relId, "L,A");
        logger.markFileAsProcessed(track2.toFile(), rec2, "ArtistX", "Song 2", "AlbumX",
            rgId, track2.toString(), relId, "C,L,A");

        MbContributionStore store = MbContributionStore.forReviewQueuePath(config.getReviewQueuePath());
        MbContributionItem card = new MbContributionItem();
        card.setId("credits-card-1");
        card.setKind(MbContributionItem.Kind.CREDITS_ENRICHMENT);
        card.setStatus(MbContributionItem.Status.LINKED);
        card.setLinkedReleaseId(relId);
        card.setLinkedReleaseGroupId(rgId);
        card.setArchivedOutputDir(outDir.toString());
        card.setArchivedFilePaths(List.of(track1.toString(), track2.toString()));
        card.setSourceRecordPaths(List.of(track1.toString(), track2.toString()));

        MbContributionItem.ContributionTrack ct1 = new MbContributionItem.ContributionTrack();
        ct1.setDiscNo(1);
        ct1.setTrackNo(1);
        ct1.setTitle("Song 1");
        ct1.setExistingRecordingId(rec1);
        ct1.setLocalFilePath(track1.toString());
        ct1.setSourceRecordPath(track1.toString());
        ct1.setMbExistingComposers(List.of("Comp Existing"));
        ct1.setComposers(List.of("Comp Existing"));
        ct1.setComposerSource("MUSICBRAINZ");
        ct1.setMbMissingRoles("L,A");
        // 模拟冲突候选
        ReviewItem.TrackCreditDetail cd1 = new ReviewItem.TrackCreditDetail();
        ReviewItem.CreditFieldResult lf = new ReviewItem.CreditFieldResult();
        lf.setStatus(ReviewItem.CreditStatus.CONFLICT);
        ReviewItem.CreditConflictCandidate candA = new ReviewItem.CreditConflictCandidate();
        candA.setNames(List.of("Lyric Winner"));
        candA.setUrls(List.of("https://official.example.jp/credits"));
        candA.setQuotes(List.of("作詞: Lyric Winner"));
        lf.setCandidates(List.of(candA));
        cd1.setLyricists(lf);
        ct1.setOnlineCreditDetail(cd1);

        MbContributionItem.ContributionTrack ct2 = new MbContributionItem.ContributionTrack();
        ct2.setDiscNo(1);
        ct2.setTrackNo(2);
        ct2.setTitle("Song 2");
        ct2.setExistingRecordingId(rec2);
        ct2.setLocalFilePath(track2.toString());
        ct2.setSourceRecordPath(track2.toString());
        ct2.setMbMissingRoles("C,L,A");

        card.getDraft().setTitle("AlbumX");
        card.getDraft().setAlbumArtist("ArtistX");
        card.getDraft().setTracks(List.of(ct1, ct2));
        MbContributionItem.EntityMbidRef compRef = new MbContributionItem.EntityMbidRef();
        compRef.setMbid(compMbid);
        compRef.setCanonicalName("Comp Existing");
        card.getDraft().setEntityMbids(Map.of(MusicBrainzArtistCache.normalizePersonKey("Comp Existing"), compRef));
        store.upsert(card);

        // 模拟 MB 远端在复检时已全部补齐
        MusicBrainzClient.ReleaseDetail completedDetail = new MusicBrainzClient.ReleaseDetail(
            relId, rgId, "AlbumX", null, "official", "2026-01-01", "JP",
            null, null, "album", List.of(), false,
            "ArtistX", List.of("ArtistX"), null, null, null,
            null, null, null, null, 1,
            List.of(new MusicBrainzClient.ReleaseMediumDetail(1, "Digital Media", null, 2, List.of(
                new MusicBrainzClient.ReleaseTrackDetail(1, 1, "1", "66666666-6666-4666-8666-666666666661", rec1,
                    "Song 1", 2000L, "ArtistX", List.of("ArtistX"), null, null, null,
                    List.of("Comp Existing"), List.of("Lyric Winner"), List.of("Arr Final"),
                    List.of(compMbid), List.of(lyricMbid), List.of(arrMbid), true, "NONE"),
                new MusicBrainzClient.ReleaseTrackDetail(1, 2, "2", "66666666-6666-4666-8666-666666666662", rec2,
                    "Song 2", 2000L, "ArtistX", List.of("ArtistX"), null, null, null,
                    List.of("Comp Existing"), List.of("Lyric Winner"), List.of("Arr Final"),
                    List.of(compMbid), List.of(lyricMbid), List.of(arrMbid), true, "NONE")
            ))));

        MusicBrainzClient stubMb = new MusicBrainzClient(config) {
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                return relId.equals(rawReleaseId) ? Optional.of(completedDetail) : Optional.empty();
            }
        };

        // 1. 先测试回滚：第 2 首写盘失败时，第 1 首必须回滚恢复原样
        AtomicInteger writeAttempt = new AtomicInteger();
        TagWriterService flakyTagWriter = new TagWriterService(config) {
            @Override
            public boolean updateTagsOnExistingFile(File targetFile, MusicMetadata metadata, byte[] coverArtData) {
                if (writeAttempt.incrementAndGet() == 2) {
                    return false;
                }
                return super.updateTagsOnExistingFile(targetFile, metadata, coverArtData);
            }
        };

        try (MusicBrainzContributionService flakyService = new MusicBrainzContributionService(
                config, store, stubMb, flakyTagWriter, logger, null, null, new FileSystemUtils(config))) {
            // 非法 UUID 必须返回 400
            var badEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class, () ->
                flakyService.updateCredits("credits-card-1", new MusicBrainzContributionService.CreditsPatch(
                    List.of(), Map.of("Lyric Winner", "not-a-uuid"))));
            assertEquals(400, badEx.getHttpStatus());
            assertEquals("mb.contribution.artist.mbid.invalid", badEx.getErrorCode());

            // 合法保存：Track 1 采纳冲突候选 Lyric Winner 并清空编曲，Track 2 填两人作曲（仅 1 人有 MBID 验证全有或全无对齐）
            var savedView = flakyService.updateCredits("credits-card-1", new MusicBrainzContributionService.CreditsPatch(
                List.of(
                    new MusicBrainzContributionService.TrackCreditsPatch(1, 1, rec1,
                        null, List.of("Lyric Winner"), null, null, false, true, null, "MANUAL", null),
                    new MusicBrainzContributionService.TrackCreditsPatch(1, 2, rec2,
                        List.of("Comp Existing", "Unbound CoComposer"), List.of("Lyric Winner"), List.of("Arr Final"),
                        false, false, false, "MANUAL", "MANUAL", "LOCAL")
                ),
                Map.of(
                    "Lyric Winner", "https://musicbrainz.org/artist/" + lyricMbid,
                    "Arr Final", arrMbid
                )));
            // 验证冲突候选出处已自动带入 WorksGuide Edit Note，且 MB 已有作曲 Comp Existing 在 Track 1 被过滤
            assertTrue(savedView.worksGuide().hasAnyCredits());
            var wg1 = savedView.worksGuide().tracks().get(0);
            assertTrue(wg1.composers().isEmpty());
            assertEquals(1, wg1.lyricists().size());
            assertEquals(lyricMbid, wg1.lyricists().get(0).mbid());
            assertTrue(wg1.suggestedEditNote().contains("https://official.example.jp/credits"));

            // 写盘失败触发回滚
            var writeEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class, () ->
                flakyService.applyLocalCredits("credits-card-1"));
            assertEquals(500, writeEx.getHttpStatus());
            assertEquals("mb.credits.write.failed", writeEx.getErrorCode());
            // Track 1 原有 Old Arranger 必须被回滚保留
            MusicMetadata afterRollback = realTagWriter.readTags(track1.toFile());
            assertEquals("Old Arranger", afterRollback.getArranger());
            assertNull(afterRollback.getLyricist());
        }

        // 2. 正常写回 + 复检远端消标
        try (MusicBrainzContributionService service = new MusicBrainzContributionService(
                config, store, stubMb, realTagWriter, logger, null, null, new FileSystemUtils(config))) {
            var applied = service.applyLocalCredits("credits-card-1");
            assertEquals(2, applied.updatedFiles());
            assertEquals(2, applied.detail().item().getLocalCreditsWrittenCount());
            assertTrue(applied.detail().item().getLocalCreditsWrittenAt() > 0L);

            // 验证 Track 1：作词写入并带对齐 MBID，编曲显式清空，原有 Release/Recording/Artist MBID 与歌词纹丝不动
            MusicMetadata t1After = realTagWriter.readTags(track1.toFile());
            assertEquals(relId, t1After.getReleaseId());
            assertEquals(rgId, t1After.getReleaseGroupId());
            assertEquals(rec1, t1After.getRecordingId());
            assertEquals("bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb", t1After.getArtistId());
            assertEquals("Original lyrics 1", t1After.getLyrics());
            assertEquals(List.of("Lyric Winner"), t1After.getLyricists());
            assertEquals(List.of(lyricMbid), t1After.getLyricistIds());
            assertNull(t1After.getArranger());

            // 验证 Track 2：作曲两人仅一人有 MBID，严格遵守全有或全无（composerIds 必须为空），编曲全员有 MBID 正常写入
            MusicMetadata t2After = realTagWriter.readTags(track2.toFile());
            assertEquals(List.of("Comp Existing", "Unbound CoComposer"), t2After.getComposers());
            assertNull(t2After.getComposerIds(), "多人仅部分绑定 MBID 时不得写入失配的 MUSICBRAINZ_COMPOSERID");
            assertEquals(List.of("Arr Final"), t2After.getArrangers());
            assertEquals(List.of(arrMbid), t2After.getArrangerIds());

            // 复检 MB 远端后应同步 processed_files 为 NONE，剩余缺幕后轨数为 0
            var rechecked = service.recheckRemoteCredits("credits-card-1");
            assertTrue(rechecked.allComplete());
            assertEquals(0, rechecked.remainingMissingTrackCount());
            assertEquals(2, rechecked.syncedRecordCount());
            assertTrue(rechecked.detail().item().getRemoteCreditsCheckedAt() > 0L);

            var recs = logger.findRecordsByPaths(List.of(track1.toString(), track2.toString()));
            assertEquals(2, recs.size());
            for (var r : recs) {
                assertEquals("NONE", r.mbMissingCredits);
            }
        }
    }

    @Test
    void hardensCreditsRollbackLineageWorksGateAndPatchValidation(@TempDir Path tempDir) throws Exception {
        MusicConfig config = newConfig(tempDir);
        Path outDir = Files.createDirectories(tempDir.resolve("output/ArtistH/AlbumH"));
        Path track1 = outDir.resolve("01.wav");
        Path track2 = outDir.resolve("02.wav");
        writeWav(track1, 2);
        writeWav(track2, 2);

        String relA = "44444444-4444-4444-8444-444444444441";
        String relB = "44444444-4444-4444-8444-444444444442";
        String rgId = "55555555-5555-4555-8555-555555555555";
        String rec1 = "77777777-7777-4777-8777-777777777771";
        String rec2 = "77777777-7777-4777-8777-777777777772";
        String compMbid = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1";

        TagWriterService realTagWriter = new TagWriterService(config);
        MusicMetadata init1 = new MusicMetadata();
        init1.setTitle("Song 1");
        init1.setAlbum("AlbumH");
        init1.setArtist("ArtistH");
        init1.setComposer("Local Custom Comp");
        init1.setReleaseId(relA);
        init1.setRecordingId(rec1);
        assertTrue(realTagWriter.updateTagsOnExistingFile(track1.toFile(), init1, null));

        MusicMetadata init2 = new MusicMetadata();
        init2.setTitle("Song 2");
        init2.setAlbum("AlbumH");
        init2.setArtist("ArtistH");
        init2.setArranger("Keep Original Arranger");
        init2.setReleaseId(relA);
        init2.setRecordingId(rec2);
        assertTrue(realTagWriter.updateTagsOnExistingFile(track2.toFile(), init2, null));

        ProcessedFileLogger logger = new ProcessedFileLogger(config, null);
        // Track 1 仍属于 relA，Track 2 已被重新识别迁移到 relB
        logger.markFileAsProcessed(track1.toFile(), rec1, "ArtistH", "Song 1", "AlbumH",
            rgId, track1.toString(), relA, "L");
        logger.markFileAsProcessed(track2.toFile(), rec2, "ArtistH", "Song 2", "AlbumH",
            rgId, track2.toString(), relB, "C,L,A");

        MbContributionStore store = MbContributionStore.forReviewQueuePath(config.getReviewQueuePath());

        // 非 CREDITS_ENRICHMENT 卡片必须被拒绝 (400 mb.contribution.kind.unsupported)
        MbContributionItem releaseCard = new MbContributionItem();
        releaseCard.setId("rel-card-1");
        releaseCard.setKind(MbContributionItem.Kind.RELEASE_SUBMISSION);
        releaseCard.setStatus(MbContributionItem.Status.LINKED);
        releaseCard.setLinkedReleaseId(relA);
        store.upsert(releaseCard);

        MbContributionItem card = new MbContributionItem();
        card.setId("credits-harden-1");
        card.setKind(MbContributionItem.Kind.CREDITS_ENRICHMENT);
        card.setStatus(MbContributionItem.Status.LINKED);
        card.setLinkedReleaseId(relA);
        card.setArchivedOutputDir(outDir.toString());
        card.setArchivedFilePaths(List.of(track1.toString(), track2.toString()));

        MbContributionItem.ContributionTrack ct1 = new MbContributionItem.ContributionTrack();
        ct1.setDiscNo(1);
        ct1.setTrackNo(1);
        ct1.setTitle("Song 1");
        ct1.setExistingRecordingId(rec1);
        ct1.setLocalFilePath(track1.toString());
        ct1.setSourceRecordPath(track1.toString());
        ct1.setMbExistingComposers(List.of("MB Remote Comp"));
        ct1.setComposers(List.of("MB Remote Comp"));
        ct1.setComposerSource("MUSICBRAINZ");
        ct1.setMbMissingRoles("L");

        // 两个同名冲突候选指向不同来源 URL，验证 conflictIndex 精准绑定第二个候选
        ReviewItem.TrackCreditDetail cd1 = new ReviewItem.TrackCreditDetail();
        ReviewItem.CreditFieldResult lf = new ReviewItem.CreditFieldResult();
        lf.setStatus(ReviewItem.CreditStatus.CONFLICT);
        ReviewItem.CreditConflictCandidate c0 = new ReviewItem.CreditConflictCandidate();
        c0.setNames(List.of("Same Lyricist"));
        c0.setUrls(List.of("https://source-a.example.jp/page"));
        ReviewItem.CreditConflictCandidate c1 = new ReviewItem.CreditConflictCandidate();
        c1.setNames(List.of("Same Lyricist"));
        c1.setUrls(List.of("https://source-b.example.jp/page"));
        lf.setCandidates(List.of(c0, c1));
        cd1.setLyricists(lf);
        ct1.setOnlineCreditDetail(cd1);

        MbContributionItem.ContributionTrack ct2 = new MbContributionItem.ContributionTrack();
        ct2.setDiscNo(1);
        ct2.setTrackNo(2);
        ct2.setTitle("Song 2");
        ct2.setExistingRecordingId(rec2);
        ct2.setLocalFilePath(track2.toString());
        ct2.setSourceRecordPath(track2.toString());
        ct2.setMbMissingRoles("A");

        card.getDraft().setTitle("AlbumH");
        card.getDraft().setTracks(List.of(ct1, ct2));
        MbContributionItem.EntityMbidRef compRef = new MbContributionItem.EntityMbidRef();
        compRef.setMbid(compMbid);
        compRef.setCanonicalName("MB Remote Comp");
        card.getDraft().setEntityMbids(Map.of(MusicBrainzArtistCache.normalizePersonKey("MB Remote Comp"), compRef));
        store.upsert(card);

        // 模拟写入第 2 首时：先篡改文件 B 内容再返回 false，验证回滚同时还原文件 A 与文件 B
        AtomicInteger callCount = new AtomicInteger();
        TagWriterService corruptingWriter = new TagWriterService(config) {
            @Override
            public boolean updateTagsOnExistingFile(File targetFile, MusicMetadata metadata, byte[] coverArtData) {
                if (callCount.incrementAndGet() == 2) {
                    MusicMetadata dmg = new MusicMetadata();
                    dmg.setArranger("CORRUPTED_PARTIAL_WRITE");
                    dmg.setArrangers(List.of("CORRUPTED_PARTIAL_WRITE"));
                    super.updateTagsOnExistingFile(targetFile, dmg, null);
                    return false;
                }
                return super.updateTagsOnExistingFile(targetFile, metadata, coverArtData);
            }
        };

        // 模拟 MB 远端复检：Track 1 已齐全且仍返回 MB Remote Comp 的 MBID；Track 2 relations 未返回（未知）
        MusicBrainzClient stubMb = new MusicBrainzClient(config) {
            @Override
            public Optional<ReleaseDetail> getFullReleaseWithTracklist(String rawReleaseId) {
                if (!relA.equals(rawReleaseId)) return Optional.empty();
                return Optional.of(new ReleaseDetail(
                    relA, rgId, "AlbumH", null, "official", "2026-01-01", "JP",
                    null, null, "album", List.of(), false,
                    "ArtistH", List.of("ArtistH"), null, null, null,
                    null, null, null, null, 1,
                    List.of(new ReleaseMediumDetail(1, "Digital Media", null, 2, List.of(
                        new ReleaseTrackDetail(1, 1, "1", "66666666-6666-4666-8666-666666666661", rec1,
                            "Song 1", 2000L, "ArtistH", List.of("ArtistH"), null, null, null,
                            List.of("MB Remote Comp"), List.of("Same Lyricist"), List.of("Arr 1"),
                            List.of(compMbid), List.of(), List.of(), true, "NONE"),
                        new ReleaseTrackDetail(1, 2, "2", "66666666-6666-4666-8666-666666666662", rec2,
                            "Song 2", 2000L, "ArtistH", List.of("ArtistH"), null, null, null,
                            List.of(), List.of(), List.of(),
                            List.of(), List.of(), List.of(), false, null)
                    )))));
            }
        };

        try (MusicBrainzContributionService svc = new MusicBrainzContributionService(
                config, store, stubMb, corruptingWriter, logger, null, null, new FileSystemUtils(config))) {
            // 1. 错误卡片类型拒绝
            var kindEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class, () ->
                svc.updateCredits("rel-card-1", new MusicBrainzContributionService.CreditsPatch(List.of(), Map.of())));
            assertEquals(400, kindEx.getHttpStatus());
            assertEquals("mb.contribution.kind.unsupported", kindEx.getErrorCode());

            // 2. 未知曲目选择器拒绝 & 空 key 非法 UUID 拒绝
            var unmatchedEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class, () ->
                svc.updateCredits("credits-harden-1", new MusicBrainzContributionService.CreditsPatch(
                    List.of(new MusicBrainzContributionService.TrackCreditsPatch(1, 99, null,
                        List.of("X"), null, null, null, null, null, "MANUAL", null, null)),
                    Map.of())));
            assertEquals(400, unmatchedEx.getHttpStatus());
            assertEquals("mb.contribution.track.not.found", unmatchedEx.getErrorCode());

            var blankKeyEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class, () ->
                svc.updateCredits("credits-harden-1", new MusicBrainzContributionService.CreditsPatch(
                    List.of(), Map.of("   ", "not-a-uuid"))));
            assertEquals(400, blankKeyEx.getHttpStatus());

            // 3. 合法更新：
            //    - Track 1 手工修改作曲人（即使 MB 远端已有作曲，WorksGuide 必须按缺失角色门禁严格过滤掉作曲！）
            //    - Track 1 显式选择 conflictIndex=1 -> 精准带上 source-b URL
            //    - Track 2 试图伪造 ONLINE_VERIFIED -> 服务端降级为 MANUAL
            //    - 手工解绑 MB Remote Comp 的 Artist MBID
            var updated = svc.updateCredits("credits-harden-1", new MusicBrainzContributionService.CreditsPatch(
                List.of(
                    new MusicBrainzContributionService.TrackCreditsPatch(1, 1, rec1,
                        null, List.of("Same Lyricist"), null,
                        null, false, null,
                        null, "ONLINE_VERIFIED", null,
                        null, 1, null),
                    new MusicBrainzContributionService.TrackCreditsPatch(1, 2, rec2,
                        null, null, List.of("Forged Arranger"),
                        null, null, false,
                        null, null, "ONLINE_VERIFIED")
                ),
                Map.of("MB Remote Comp", "")));

            // 校验 WorksGuide 缺失角色硬门禁 & 精确冲突出处 & 服务端派生来源
            var t1Saved = updated.item().getDraft().getTracks().get(0);
            var t2Saved = updated.item().getDraft().getTracks().get(1);
            assertEquals("MANUAL", t1Saved.getLyricistSource());
            assertEquals(List.of("https://source-b.example.jp/page"), t1Saved.getLyricistEvidenceUrls());
            assertEquals("MANUAL", t2Saved.getArrangerSource(), "未匹配已核验联网证据时不得信任调用方伪造的 ONLINE_VERIFIED");
            assertTrue(updated.worksGuide().tracks().get(0).composers().isEmpty(),
                "MB 远端已有的作曲角色绝不能进入 WorksGuide");

            // 4. 触发第 2 首写盘失败：验证文件 B 即使已中途改写也被完整回滚，且未审查的 MB 作曲未覆盖本地 Local Custom Comp
            var writeEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class, () ->
                svc.applyLocalCredits("credits-harden-1"));
            assertEquals(500, writeEx.getHttpStatus());
            assertEquals("Local Custom Comp", realTagWriter.readTags(track1.toFile()).getComposer());
            assertNull(realTagWriter.readTags(track1.toFile()).getLyricist());
            assertEquals("Keep Original Arranger", realTagWriter.readTags(track2.toFile()).getArranger(),
                "写入失败的文件 B 本身也必须从备份恢复原样");

            // 5. 复检远端：Track 2 关系未知 -> allComplete 必须为 false；手工解绑的 MBID 不得复活；
            //    且 relB 的记录绝不能被 relA 的复检覆盖
            var rechecked = svc.recheckRemoteCredits("credits-harden-1");
            assertFalse(rechecked.allComplete(), "存在未评估关系的曲目时绝不能回报 allComplete=true");
            assertFalse(rechecked.detail().item().getDraft().getEntityMbids().containsKey(
                MusicBrainzArtistCache.normalizePersonKey("MB Remote Comp")),
                "手工解绑的 Artist MBID 不得在复检时被复活");
            assertEquals("NONE", logger.findRecordsByPaths(List.of(track1.toString())).get(0).mbMissingCredits);
            assertEquals("C,L,A", logger.findRecordsByPaths(List.of(track2.toString())).get(0).mbMissingCredits,
                "已重新识别至 Release B 的记录绝不能被旧 Release A 卡片改写");
        }

        // 6. 用真实写入器验证未审查的 MUSICBRAINZ 基线作曲不覆盖文件 1 已有不同的 Local Custom Comp
        try (MusicBrainzContributionService realSvc = new MusicBrainzContributionService(
                config, store, stubMb, realTagWriter, logger, null, null, new FileSystemUtils(config))) {
            var applied = realSvc.applyLocalCredits("credits-harden-1");
            assertEquals(2, applied.updatedFiles());
            assertEquals("Local Custom Comp", realTagWriter.readTags(track1.toFile()).getComposer(),
                "未审查的 MUSICBRAINZ 预填不得静默覆盖本地已有的不同作曲人");
            assertEquals(List.of("Same Lyricist"), realTagWriter.readTags(track1.toFile()).getLyricists());
        }

        // 7. 多曲目指向同一本地文件必须返回 400 mb.credits.duplicate.target
        store.update("credits-harden-1", it -> it.getDraft().getTracks().get(1).setLocalFilePath(track1.toString()));
        try (MusicBrainzContributionService realSvc = new MusicBrainzContributionService(
                config, store, stubMb, realTagWriter, logger, null, null, new FileSystemUtils(config))) {
            var dupEx = assertThrows(MusicBrainzReleaseBackfillService.BackfillException.class, () ->
                realSvc.applyLocalCredits("credits-harden-1"));
            assertEquals(400, dupEx.getHttpStatus());
            assertEquals("mb.credits.duplicate.target", dupEx.getErrorCode());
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
