package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MusicBrainzRecordingMatcherTest {

    private static final String ARTIST_MBID = "11111111-1111-4111-8111-111111111111";
    private static final String OTHER_ARTIST_MBID = "22222222-2222-4222-8222-222222222222";

    private static MusicConfig newConfig() throws Exception {
        var ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @Test
    void strictlySeparatesOriginalFromLiveRemixInstrumentalRemasterAndVideo() {
        MbContributionItem.ContributionTrack original = new MbContributionItem.ContributionTrack();
        original.setTitle("Prism");
        original.setDurationMs(215400L);

        List<MusicBrainzClient.RecordingSearchHit> incompatibleHits = List.of(
            rec("aaaa0001-0001-4001-8001-000000000001", "Prism (Live)", 215000L, null, false, List.of(ARTIST_MBID), List.of()),
            rec("aaaa0001-0001-4001-8001-000000000002", "Prism", 215000L, "2026 remaster", false, List.of(ARTIST_MBID), List.of()),
            rec("aaaa0001-0001-4001-8001-000000000003", "Prism (Remix)", 215000L, null, false, List.of(ARTIST_MBID), List.of()),
            rec("aaaa0001-0001-4001-8001-000000000004", "Prism -instrumental-", 215000L, null, false, List.of(ARTIST_MBID), List.of()),
            rec("aaaa0001-0001-4001-8001-000000000005", "Prism", 215000L, "live at Tokyo", false, List.of(ARTIST_MBID), List.of()),
            rec("aaaa0001-0001-4001-8001-000000000006", "Prism", 215000L, null, true, List.of(ARTIST_MBID), List.of()),
            rec("aaaa0001-0001-4001-8001-000000000007", "Prism", 215000L, null, false, List.of(ARTIST_MBID, OTHER_ARTIST_MBID), List.of())
        );

        MusicBrainzRecordingMatcher.applyEvaluation(
            original, List.of("Artist A"), List.of(ARTIST_MBID), null, incompatibleHits);

        assertNull(original.getExistingRecordingId(), "绝不得复用不同版本、视频或合作人数不符的 Recording");
        assertTrue(original.getRecordingCandidates().isEmpty());
        assertEquals(MbContributionItem.RecordingResolutionStatus.NOT_FOUND, original.getRecordingResolutionStatus());
    }

    @Test
    void keepsTitleAndDurationMatchInNeedsReviewInsteadOfAutoBinding() {
        MbContributionItem.ContributionTrack track = new MbContributionItem.ContributionTrack();
        track.setTitle("Prism");
        track.setDurationMs(215400L);

        // 先行配信单曲：Artist MBID、曲名、版本均一致，时长差 0.4s（合理取整误差），但无 ISRC/指纹
        MusicBrainzClient.RecordingSearchHit preReleaseHit = rec(
            "bbbb0001-0001-4001-8001-000000000001", "Prism", 215000L, null, false,
            List.of(ARTIST_MBID), List.of());

        MusicBrainzRecordingMatcher.applyEvaluation(
            track, List.of("Artist A"), List.of(ARTIST_MBID), null, List.of(preReleaseHit));

        assertNull(track.getExistingRecordingId(), "不得仅凭曲名与时长相近就自动绑定 Recording");
        assertEquals(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW, track.getRecordingResolutionStatus());
        assertEquals(1, track.getRecordingCandidates().size());
        assertEquals("bbbb0001-0001-4001-8001-000000000001", track.getRecordingCandidates().get(0).getRecordingId());
        assertEquals(400L, track.getRecordingCandidates().get(0).getDurationDiffMs());
    }

    @Test
    void autoBindsOnlyOnUniqueExactIsrcWithArtistMbidVersionAndDurationMatch() {
        MbContributionItem.ContributionTrack track = new MbContributionItem.ContributionTrack();
        track.setTitle("Prism");
        track.setDurationMs(215400L);
        track.setIsrc("JPAB02600001");

        MusicBrainzClient.RecordingSearchHit isrcHit = rec(
            "cccc0001-0001-4001-8001-000000000001", "Prism", 215000L, null, false,
            List.of(ARTIST_MBID), List.of("JPAB02600001"));

        MusicBrainzRecordingMatcher.applyEvaluation(
            track, List.of("Artist A"), List.of(ARTIST_MBID), "JPAB02600001", List.of(isrcHit));

        assertEquals("cccc0001-0001-4001-8001-000000000001", track.getExistingRecordingId());
        assertEquals("ISRC_EXACT", track.getExistingRecordingSource());
        assertEquals(MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED, track.getRecordingResolutionStatus());
    }

    @Test
    void parsesMusicBrainzRecordingSearchJson() throws Exception {
        MusicBrainzClient client = new MusicBrainzClient(newConfig());
        String json = """
            {
              "recordings": [
                {
                  "id": "dddd0001-0001-4001-8001-000000000001",
                  "score": 100,
                  "title": "Prism",
                  "length": 215000,
                  "disambiguation": "",
                  "video": false,
                  "first-release-date": "2026-04-01",
                  "isrcs": ["JPAB02600001"],
                  "artist-credit": [
                    {"name": "Artist A", "artist": {"id": "11111111-1111-4111-8111-111111111111", "name": "Artist A"}}
                  ],
                  "releases": [
                    {"id": "eeee0001-0001-4001-8001-000000000001", "title": "Prism - Single", "date": "2026-04-01", "country": "XW", "status": "Official", "release-group": {"primary-type": "Single"}}
                  ]
                }
              ]
            }
            """;
        List<MusicBrainzClient.RecordingSearchHit> parsed = client.parseRecordingSearchResponse(json);
        assertEquals(1, parsed.size());
        assertEquals("dddd0001-0001-4001-8001-000000000001", parsed.get(0).recordingId());
        assertEquals(215000L, parsed.get(0).lengthMs());
        assertEquals(List.of("JPAB02600001"), parsed.get(0).isrcs());
        assertEquals(List.of(ARTIST_MBID), parsed.get(0).artistMbids());
        assertEquals("2026-04-01", parsed.get(0).firstReleaseDate());
        assertEquals(1, parsed.get(0).releases().size());
    }

    @Test
    void enforcesDurationEvidenceTruncatedPageVersionQualifiersUnicodeAndFingerprintVerification() throws Exception {
        // 1. P2-5: 歌名本体 "Live Forever" 为 ORIGINAL；后缀 "(Live)" 为 LIVE；disambiguation "radio edit" / "demo" 分别隔离
        assertEquals(MusicBrainzRecordingMatcher.VersionCategory.ORIGINAL,
            MusicBrainzRecordingMatcher.classifyVersion("Live Forever", null));
        assertEquals(MusicBrainzRecordingMatcher.VersionCategory.LIVE,
            MusicBrainzRecordingMatcher.classifyVersion("Live Forever (Live)", null));
        assertEquals(MusicBrainzRecordingMatcher.VersionCategory.PARTIAL,
            MusicBrainzRecordingMatcher.classifyVersion("Prism", "radio edit"));
        assertEquals(MusicBrainzRecordingMatcher.VersionCategory.ALTERNATE,
            MusicBrainzRecordingMatcher.classifyVersion("Prism", "demo"));

        // 2. P2-7: 西里尔/阿拉伯/重音字母曲名不得被清空
        assertFalse(MusicBrainzRecordingMatcher.normalizeTitleKey("Звезда").isEmpty());
        assertFalse(MusicBrainzRecordingMatcher.normalizeTitleKey("نجمة").isEmpty());
        assertEquals(MusicBrainzRecordingMatcher.normalizeTitleKey("Звезда"),
            MusicBrainzRecordingMatcher.normalizeTitleKey("звезда!"));

        // 3. P2-1: 缺失远端时长时，ISRC 不得自动强绑（降级 NEEDS_REVIEW）；纯曲名匹配不得进入候选
        MbContributionItem.ContributionTrack missingDurIsrc = new MbContributionItem.ContributionTrack();
        missingDurIsrc.setTitle("Prism");
        missingDurIsrc.setDurationMs(215400L);
        missingDurIsrc.setIsrc("JPAB02600001");
        MusicBrainzClient.RecordingSearchHit noLenIsrcHit = rec(
            "cccc0002-0001-4001-8001-000000000001", "Prism", 0L, null, false,
            List.of(ARTIST_MBID), List.of("JPAB02600001"));
        MusicBrainzRecordingMatcher.applyEvaluation(
            missingDurIsrc, List.of("Artist A"), List.of(ARTIST_MBID), "JPAB02600001", List.of(noLenIsrcHit));
        assertNull(missingDurIsrc.getExistingRecordingId(), "未知时长不得通过 ISRC 自动强绑");
        assertEquals(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW, missingDurIsrc.getRecordingResolutionStatus());

        MbContributionItem.ContributionTrack missingDurTitle = new MbContributionItem.ContributionTrack();
        missingDurTitle.setTitle("Prism");
        missingDurTitle.setDurationMs(215400L);
        MusicBrainzClient.RecordingSearchHit noLenTitleHit = rec(
            "cccc0002-0001-4001-8001-000000000002", "Prism", 0L, null, false,
            List.of(ARTIST_MBID), List.of());
        MusicBrainzRecordingMatcher.applyEvaluation(
            missingDurTitle, List.of("Artist A"), List.of(ARTIST_MBID), null, List.of(noLenTitleHit));
        assertTrue(missingDurTitle.getRecordingCandidates().isEmpty(), "未知时长纯曲名不得冒充容差匹配候选");

        // 4. P2-6: 结果分页截断时，即使单页仅有一条精确 ISRC 命中也不得自动强绑
        MbContributionItem.ContributionTrack truncTrack = new MbContributionItem.ContributionTrack();
        truncTrack.setTitle("Prism");
        truncTrack.setDurationMs(215400L);
        truncTrack.setIsrc("JPAB02600001");
        MusicBrainzClient.RecordingSearchHit exactIsrcHit = rec(
            "cccc0003-0001-4001-8001-000000000001", "Prism", 215000L, null, false,
            List.of(ARTIST_MBID), List.of("JPAB02600001"));
        MusicBrainzRecordingMatcher.applyEvaluation(
            truncTrack, List.of("Artist A"), List.of(ARTIST_MBID), "JPAB02600001", List.of(exactIsrcHit), true);
        assertNull(truncTrack.getExistingRecordingId(), "截断分页不得自动绑定 ISRC");
        assertEquals(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW, truncTrack.getRecordingResolutionStatus());

        // 5. P2-2: 新证据不匹配时清除陈旧自动绑定；P1-1: 指纹绑定必须经 getRecordingSummaryById 核验视频/版本/艺人
        MbContributionItem.ContributionTrack staleAuto = new MbContributionItem.ContributionTrack();
        staleAuto.setTitle("Prism");
        staleAuto.setDurationMs(215400L);
        staleAuto.setExistingRecordingId("cccc0004-0001-4001-8001-000000000001");
        staleAuto.setExistingRecordingSource("ISRC_EXACT");
        staleAuto.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED);
        MusicBrainzRecordingMatcher.applyEvaluation(
            staleAuto, List.of("Artist A"), List.of(ARTIST_MBID), "JPAB02600001", List.of());
        assertNull(staleAuto.getExistingRecordingId());
        assertEquals(MbContributionItem.RecordingResolutionStatus.NOT_FOUND, staleAuto.getRecordingResolutionStatus());

        MusicBrainzClient fpStub = new MusicBrainzClient(newConfig()) {
            @Override
            public java.util.Optional<RecordingSearchHit> getRecordingSummaryById(String rawMbid) {
                if ("dddd1111-1111-4111-8111-111111111111".equals(rawMbid)) {
                    // 误绑的视频录音 -> 必须拒绝并清除
                    return java.util.Optional.of(rec(rawMbid, "Prism", 215000L, null, true, List.of(ARTIST_MBID), List.of()));
                }
                if ("dddd2222-2222-4222-8222-222222222222".equals(rawMbid)) {
                    // 匹配的音频原版 -> 核验通过并升为 AUTO_MATCHED
                    return java.util.Optional.of(rec(rawMbid, "Prism", 215000L, null, false, List.of(ARTIST_MBID), List.of()));
                }
                return java.util.Optional.empty();
            }

            @Override
            public RecordingSearchPage searchRecordingsPage(String title, String artistName, String artistMbid,
                                                            String isrc, int limit) {
                return new RecordingSearchPage(List.of(), 0);
            }
        };
        MbContributionItem.ReleaseDraft draft = new MbContributionItem.ReleaseDraft();
        draft.setAlbumArtist("Artist A");
        draft.setAlbumArtists(List.of("Artist A"));
        MbContributionItem.EntityMbidRef ref = new MbContributionItem.EntityMbidRef();
        ref.setMbid(ARTIST_MBID);
        draft.setEntityMbids(java.util.Map.of(MusicBrainzArtistCache.normalizePersonKey("Artist A"), ref));

        MbContributionItem.ContributionTrack badFp = new MbContributionItem.ContributionTrack();
        badFp.setDiscNo(1);
        badFp.setTrackNo(1);
        badFp.setTitle("Prism");
        badFp.setDurationMs(215400L);
        badFp.setExistingRecordingId("dddd1111-1111-4111-8111-111111111111");
        badFp.setExistingRecordingSource("FINGERPRINT");
        badFp.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.UNCHECKED);

        MbContributionItem.ContributionTrack goodFp = new MbContributionItem.ContributionTrack();
        goodFp.setDiscNo(1);
        goodFp.setTrackNo(2);
        goodFp.setTitle("Prism");
        goodFp.setDurationMs(215400L);
        goodFp.setExistingRecordingId("dddd2222-2222-4222-8222-222222222222");
        goodFp.setExistingRecordingSource("FINGERPRINT");
        goodFp.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.UNCHECKED);

        MbContributionItem.ContributionTrack manualNew = new MbContributionItem.ContributionTrack();
        manualNew.setDiscNo(1);
        manualNew.setTrackNo(3);
        manualNew.setTitle("Prism");
        manualNew.setDurationMs(215400L);
        manualNew.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.MANUAL_NEW);

        draft.setTracks(List.of(badFp, goodFp, manualNew));
        new MusicBrainzRecordingMatcher(fpStub).matchDraftTracks(draft);

        assertNull(badFp.getExistingRecordingId(), "视频指纹录音必须被拒绝并清除");
        assertEquals(MbContributionItem.RecordingResolutionStatus.NOT_FOUND, badFp.getRecordingResolutionStatus());
        assertEquals("dddd2222-2222-4222-8222-222222222222", goodFp.getExistingRecordingId());
        assertEquals(MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED, goodFp.getRecordingResolutionStatus());
        assertNull(manualNew.getExistingRecordingId());
        assertEquals(MbContributionItem.RecordingResolutionStatus.MANUAL_NEW, manualNew.getRecordingResolutionStatus());
    }

    private static MusicBrainzClient.RecordingSearchHit rec(String id, String title, long lenMs, String disambig,
                                                            boolean video, List<String> artistMbids, List<String> isrcs) {
        return new MusicBrainzClient.RecordingSearchHit(
            id, title, lenMs, disambig, video, "Artist A", List.of("Artist A"),
            artistMbids, isrcs, "2026-04-01",
            List.of(new MusicBrainzClient.RecordingReleaseSummary(
                "ffff0001-0001-4001-8001-000000000001", title + " - Single", "2026-04-01", "XW", "Official", "single")),
            100);
    }
}
