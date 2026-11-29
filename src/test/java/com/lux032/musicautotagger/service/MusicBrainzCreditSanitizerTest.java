package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.model.MbContributionItem;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MusicBrainzCreditSanitizerTest {

    @Test
    void stripsAffiliationBracketsForWorksGuideAndBuildsCaaSeededLinks() {
        MbContributionItem item = new MbContributionItem();
        item.setId("c-1");
        item.setLinkedReleaseId("44444444-4444-4444-8444-444444444444");

        MbContributionItem.EntityMbidRef tepeRef = new MbContributionItem.EntityMbidRef();
        tepeRef.setMbid("9913e701-9bad-4e37-8968-e231ef42803b");
        tepeRef.setCanonicalName("tepe");
        tepeRef.setDisambiguation("composer & arranger");

        MbContributionItem.EntityMbidRef amalaRef = new MbContributionItem.EntityMbidRef();
        amalaRef.setMbid("74b4d464-7b7c-48c4-b96d-c5adf7f8e1c9");
        amalaRef.setCanonicalName("雨良");
        amalaRef.setDisambiguation("Vocaloid producer");

        item.getDraft().setEntityMbids(Map.of(
            MusicBrainzArtistCache.normalizePersonKey("tepe (OTOIRO)"), tepeRef,
            MusicBrainzArtistCache.normalizePersonKey("雨良 Amala (ninelive.)"), amalaRef
        ));

        MbContributionItem.ContributionTrack t1 = new MbContributionItem.ContributionTrack();
        t1.setDiscNo(1);
        t1.setTrackNo(1);
        t1.setTitle("Drain Drain");
        t1.setComposers(List.of("雨良 Amala (ninelive.)"));
        t1.setComposerSource("ONLINE_PROBABLE");
        t1.setLyricists(List.of("tepe (OTOIRO)"));
        t1.setLyricistSource("ONLINE_VERIFIED");
        t1.setArrangers(List.of("冲突未决人物"));
        t1.setArrangerSource("CONFLICT");
        t1.setCreditEvidenceUrls(List.of("https://spc.himehina.jp/vampy"));
        t1.setCreditEvidenceQuotes(List.of("作詞・作曲・編曲：雨良 Amala (ninelive.)"));
        item.getDraft().setTracks(List.of(t1));

        MusicBrainzCreditSanitizer.WorksGuide guide = MusicBrainzCreditSanitizer.buildWorksGuide(item);
        assertEquals("https://musicbrainz.org/release/44444444-4444-4444-8444-444444444444/edit-relationships",
            guide.editRelationshipsUrl());
        assertTrue(guide.hasAnyCredits());
        assertEquals(1, guide.tracks().size());

        MusicBrainzCreditSanitizer.TrackWorksGuide tg = guide.tracks().get(0);
        // 雨良 Amala (ninelive.) -> 剥离 (ninelive.)，主名为 雨良，人名变体建议 credited as = 雨良 Amala，且标记 probable 需核对
        assertEquals(1, tg.composers().size());
        MusicBrainzCreditSanitizer.SanitizedCreditPerson amala = tg.composers().get(0);
        assertEquals("雨良 Amala (ninelive.)", amala.rawName());
        assertEquals("雨良 Amala", amala.cleanName());
        assertEquals("ninelive.", amala.affiliationNote());
        assertEquals("雨良 Amala", amala.suggestedCreditedAs());
        assertEquals("74b4d464-7b7c-48c4-b96d-c5adf7f8e1c9", amala.mbid());
        assertTrue(amala.needsVerification());

        // tepe (OTOIRO) -> 剥离 (OTOIRO)，与主名 tepe 一致，credited as 应为空
        assertEquals(1, tg.lyricists().size());
        MusicBrainzCreditSanitizer.SanitizedCreditPerson tepe = tg.lyricists().get(0);
        assertEquals("tepe", tepe.cleanName());
        assertEquals("OTOIRO", tepe.affiliationNote());
        assertNull(tepe.suggestedCreditedAs());
        assertFalse(tepe.needsVerification());

        // 冲突字段必须自动排除
        assertTrue(tg.arrangers().isEmpty());
        assertTrue(tg.suggestedEditNote().contains("ninelive."));
        assertTrue(tg.suggestedEditNote().contains("https://spc.himehina.jp/vampy"));

        // CAA 引导：Apple Music 1200 -> 3000 升格 + x_seed 参数
        MbContributionItem.CoverInfo cover = new MbContributionItem.CoverInfo();
        cover.setOrigin("ITUNES");
        cover.setPublicUrl("https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/aa/bb/cc/1200x1200bb.jpg");
        cover.setOriginPageUrl("https://music.apple.com/jp/album/vampy/123456");
        cover.setMime("image/jpeg");
        cover.setWidth(1200);
        cover.setHeight(1200);
        item.setCover(cover);

        MusicBrainzCreditSanitizer.CoverArtGuide caa =
            MusicBrainzCreditSanitizer.buildCoverGuidance(item, true, "/api/mb-contributions/cover");
        assertEquals("https://is1-ssl.mzstatic.com/image/thumb/Music221/v4/aa/bb/cc/3000x3000bb.jpg",
            caa.publicHighResUrl());
        assertTrue(caa.addCoverArtSeededUrl().startsWith(
            "https://musicbrainz.org/release/44444444-4444-4444-8444-444444444444/add-cover-art?"));
        assertTrue(caa.addCoverArtSeededUrl().contains("x_seed.image.0.types=%5B1%5D"));
        assertFalse(caa.addCoverArtSeededUrl().contains("x_seed.image.0.comment="));
        assertTrue(caa.addCoverArtSeededUrl().contains("3000x3000bb.jpg"));
        assertEquals("/api/mb-contributions/cover?id=c-1", caa.localDownloadUrl());

        // 本地内嵌封面回退来源时应跳过单曲歌词页，优先挑专辑商店链接；单曲按自身歌词证据推断 lyricsLanguage
        MbContributionItem.ContributionTrack jpTrack = new MbContributionItem.ContributionTrack();
        jpTrack.setDiscNo(1);
        jpTrack.setTrackNo(2);
        jpTrack.setTitle("きみキミ血ぅ毒");
        jpTrack.setLyricists(List.of("tepe (OTOIRO)"));
        jpTrack.setLyricistSource("ONLINE_VERIFIED");
        MbContributionItem.ContributionTrack instTrack = new MbContributionItem.ContributionTrack();
        instTrack.setDiscNo(1);
        instTrack.setTrackNo(3);
        instTrack.setTitle("きみキミ血ぅ毒 (Instrumental)");
        instTrack.setComposers(List.of("tepe (OTOIRO)"));
        instTrack.setComposerSource("ONLINE_VERIFIED");
        item.getDraft().setTracks(List.of(t1, jpTrack, instTrack));

        MbContributionItem.SourceUrlEntry lyricsSrc = new MbContributionItem.SourceUrlEntry();
        lyricsSrc.setUrl("https://ftp.uta-net.com/song/402836");
        lyricsSrc.setReliability("HIGH");
        MbContributionItem.SourceUrlEntry amazonSrc = new MbContributionItem.SourceUrlEntry();
        amazonSrc.setUrl("https://music.amazon.co.jp/albums/B0HR9LNDSZ");
        amazonSrc.setReliability("HIGH");
        item.getDraft().setSourceUrls(List.of(lyricsSrc, amazonSrc));

        MbContributionItem.CoverInfo embeddedCover = new MbContributionItem.CoverInfo();
        embeddedCover.setOrigin("EMBEDDED");
        embeddedCover.setOriginPageUrl("https://ftp.uta-net.com/song/402836");
        item.setCover(embeddedCover);
        MusicBrainzCreditSanitizer.CoverArtGuide localCaa =
            MusicBrainzCreditSanitizer.buildCoverGuidance(item, true, "/api/mb-contributions/cover");
        assertEquals("https://music.amazon.co.jp/albums/B0HR9LNDSZ", localCaa.originPageUrl());
        assertTrue(localCaa.suggestedComment().contains("https://music.amazon.co.jp/albums/B0HR9LNDSZ"));
        assertFalse(localCaa.suggestedComment().contains("uta-net.com"));

        // 仅剩歌词页时，CAA originPageUrl 必须留空而不是误把歌词页标成官方封面出处
        item.getDraft().setSourceUrls(List.of(lyricsSrc));
        MusicBrainzCreditSanitizer.CoverArtGuide onlyLyricsCaa =
            MusicBrainzCreditSanitizer.buildCoverGuidance(item, true, "/api/mb-contributions/cover");
        assertNull(onlyLyricsCaa.originPageUrl());
        assertFalse(onlyLyricsCaa.suggestedComment().contains("uta-net.com"));

        MusicBrainzCreditSanitizer.WorksGuide jpGuide = MusicBrainzCreditSanitizer.buildWorksGuide(item);
        assertNull(jpGuide.tracks().get(0).lyricsLanguage());
        assertEquals("jpn", jpGuide.tracks().get(1).lyricsLanguage());
        assertNull(jpGuide.tracks().get(2).lyricsLanguage());
        assertNotNull(jpGuide.tracks().get(2).workReuseTarget());
        assertEquals(2, jpGuide.tracks().get(2).workReuseTarget().trackNo());
        assertEquals("karaoke", jpGuide.tracks().get(2).suggestedPerformanceAttribute());
        assertTrue(jpGuide.tracks().get(2).suggestKaraokeRecordingLink());
        assertFalse(jpGuide.tracks().get(2).standaloneInstrumental());
    }

    @Test
    void detectsNonParenthesizedKaraokeReuseStackedTargetAndStandaloneWarning() {
        MbContributionItem item = new MbContributionItem();
        item.setId("c-karaoke");
        item.setLinkedReleaseId("44444444-4444-4444-8444-444444444444");

        MbContributionItem.ContributionTrack vocal = new MbContributionItem.ContributionTrack();
        vocal.setDiscNo(1);
        vocal.setTrackNo(1);
        vocal.setTitle("キセキ色");
        vocal.setExistingRecordingId("aaaa1111-1111-4111-8111-111111111111");
        vocal.setComposers(List.of("Naozumi Mabuchi"));
        vocal.setComposerSource("ONLINE_VERIFIED");

        MbContributionItem.ContributionTrack tvSize = new MbContributionItem.ContributionTrack();
        tvSize.setDiscNo(1);
        tvSize.setTrackNo(2);
        tvSize.setTitle("キセキ色 (TV Size)");
        tvSize.setExistingRecordingId("aaaa2222-2222-4222-8222-222222222222");

        MbContributionItem.ContributionTrack inst = new MbContributionItem.ContributionTrack();
        inst.setDiscNo(1);
        inst.setTrackNo(3);
        inst.setTitle("キセキ色 -instrumental-");
        inst.setExistingRecordingId("aaaa3333-3333-4333-8333-333333333333");
        inst.setArrangers(List.of("Naozumi Mabuchi"));
        inst.setArrangerSource("ONLINE_VERIFIED");

        MbContributionItem.ContributionTrack tvInst = new MbContributionItem.ContributionTrack();
        tvInst.setDiscNo(1);
        tvInst.setTrackNo(4);
        tvInst.setTitle("キセキ色 (TV Size) -instrumental-");
        tvInst.setExistingRecordingId("aaaa4444-4444-4444-8444-444444444444");

        MbContributionItem.ContributionTrack standalone = new MbContributionItem.ContributionTrack();
        standalone.setDiscNo(1);
        standalone.setTrackNo(5);
        standalone.setTitle("未收录原曲 -instrumental-");
        standalone.setExistingRecordingId("aaaa5555-5555-4555-8555-555555555555");

        item.getDraft().setTracks(List.of(vocal, tvSize, inst, tvInst, standalone));

        MusicBrainzCreditSanitizer.WorksGuide guide = MusicBrainzCreditSanitizer.buildWorksGuide(item);
        assertEquals(5, guide.tracks().size());

        // Track 2: TV Size -> reuse vocal Work, partial attribute, no karaoke Rec->Rec link
        var gTv = guide.tracks().get(1);
        assertNotNull(gTv.workReuseTarget());
        assertEquals(1, gTv.workReuseTarget().trackNo());
        assertEquals("partial", gTv.suggestedPerformanceAttribute());
        assertFalse(gTv.suggestKaraokeRecordingLink());

        // Track 3: -instrumental- -> reuse vocal Work, karaoke attribute + karaoke Rec->Rec link to Track 1
        var gInst = guide.tracks().get(2);
        assertNotNull(gInst.workReuseTarget());
        assertEquals(1, gInst.workReuseTarget().trackNo());
        assertEquals("aaaa1111-1111-4111-8111-111111111111", gInst.workReuseTarget().recordingId());
        assertEquals("karaoke", gInst.suggestedPerformanceAttribute());
        assertTrue(gInst.suggestKaraokeRecordingLink());
        assertEquals(1, gInst.karaokeRecordingTarget().trackNo());
        assertFalse(gInst.standaloneInstrumental());

        // Track 4: (TV Size) -instrumental- -> reuse root Track 1 Work, karaoke Rec->Rec targets Track 2 (TV Size)
        var gTvInst = guide.tracks().get(3);
        assertNotNull(gTvInst.workReuseTarget());
        assertEquals(1, gTvInst.workReuseTarget().trackNo());
        assertEquals("karaoke", gTvInst.suggestedPerformanceAttribute());
        assertTrue(gTvInst.suggestKaraokeRecordingLink());
        assertEquals(2, gTvInst.karaokeRecordingTarget().trackNo());

        // Track 5: standalone instrumental -> no reuse target, standalone warning flagged
        var gStandalone = guide.tracks().get(4);
        assertNull(gStandalone.workReuseTarget());
        assertNull(gStandalone.karaokeRecordingTarget());
        assertFalse(gStandalone.suggestKaraokeRecordingLink());
        assertTrue(gStandalone.standaloneInstrumental());
    }

    @Test
    void creditsEnrichmentStaysActionableWhenOnlyKaraokeWorkLinkIsMissing() {
        MbContributionItem item = new MbContributionItem();
        item.setId("c-enrich");
        item.setKind(MbContributionItem.Kind.CREDITS_ENRICHMENT);
        item.setLinkedReleaseId("44444444-4444-4444-8444-444444444444");

        MbContributionItem.ContributionTrack vocal = new MbContributionItem.ContributionTrack();
        vocal.setDiscNo(1);
        vocal.setTrackNo(1);
        vocal.setTitle("キセキ色");
        vocal.setExistingRecordingId("aaaa1111-1111-4111-8111-111111111111");
        vocal.setMbExistingComposers(List.of("Naozumi Mabuchi"));
        vocal.setMbExistingLyricists(List.of("Lyricist"));
        vocal.setMbExistingArrangers(List.of("Naozumi Mabuchi"));
        vocal.setMbMissingRoles("NONE");

        MbContributionItem.ContributionTrack inst = new MbContributionItem.ContributionTrack();
        inst.setDiscNo(1);
        inst.setTrackNo(2);
        inst.setTitle("キセキ色 -instrumental-");
        inst.setExistingRecordingId("aaaa2222-2222-4222-8222-222222222222");
        inst.setMbExistingArrangers(List.of("Naozumi Mabuchi"));
        inst.setMbMissingRoles("C"); // 仅缺挂原曲 Work（作曲缺失）

        item.getDraft().setTracks(List.of(vocal, inst));

        MusicBrainzCreditSanitizer.WorksGuide guide = MusicBrainzCreditSanitizer.buildWorksGuide(item);
        assertTrue(guide.hasAnyCredits(), "仅缺伴奏 Work 关联时应允许发起 Works 预填");
        assertNotNull(guide.tracks().get(1).workReuseTarget());
        assertEquals(1, guide.tracks().get(1).workReuseTarget().trackNo());
    }

    @Test
    void doesNotLinkTvSizeKaraokeToFullVocalRecordingAndGuardsAmbiguousDuplicatesAndMissingWorkLink() {
        // 1) 专辑只有整曲 Song 与 Song (TV Size) -instrumental-，没有 TV Size 人声版：
        //    应复用整曲 Work，但绝不把 karaokeRecordingTarget 盲配到完整版录音
        MbContributionItem tvOnlyItem = new MbContributionItem();
        tvOnlyItem.setId("c-tv-only");
        tvOnlyItem.setLinkedReleaseId("44444444-4444-4444-8444-444444444444");
        MbContributionItem.ContributionTrack fullVocal = new MbContributionItem.ContributionTrack();
        fullVocal.setDiscNo(1);
        fullVocal.setTrackNo(1);
        fullVocal.setTitle("Song");
        fullVocal.setExistingRecordingId("aaaa1111-1111-4111-8111-111111111111");
        MbContributionItem.ContributionTrack tvInst = new MbContributionItem.ContributionTrack();
        tvInst.setDiscNo(1);
        tvInst.setTrackNo(2);
        tvInst.setTitle("Song (TV Size) -instrumental-");
        tvInst.setExistingRecordingId("aaaa2222-2222-4222-8222-222222222222");
        tvOnlyItem.getDraft().setTracks(List.of(fullVocal, tvInst));

        MusicBrainzCreditSanitizer.WorksGuide tvGuide = MusicBrainzCreditSanitizer.buildWorksGuide(tvOnlyItem);
        assertNotNull(tvGuide.tracks().get(1).workReuseTarget(), "仍应复用主曲 Song 的 Work");
        assertEquals(1, tvGuide.tracks().get(1).workReuseTarget().trackNo());
        assertNull(tvGuide.tracks().get(1).karaokeRecordingTarget(), "缺少 TV Size 人声录音时不得猜配完整版录音");
        assertFalse(tvGuide.tracks().get(1).suggestKaraokeRecordingLink());

        // 2) 同名两首不同主曲存在歧义时，不默认猜配 karaokeRecordingTarget 或 workReuseTarget
        MbContributionItem dupItem = new MbContributionItem();
        dupItem.setId("c-dup");
        MbContributionItem.ContributionTrack d1 = new MbContributionItem.ContributionTrack();
        d1.setDiscNo(1); d1.setTrackNo(1); d1.setTitle("Echo");
        MbContributionItem.ContributionTrack d2 = new MbContributionItem.ContributionTrack();
        d2.setDiscNo(1); d2.setTrackNo(2); d2.setTitle("Echo");
        MbContributionItem.ContributionTrack dInst = new MbContributionItem.ContributionTrack();
        dInst.setDiscNo(1); dInst.setTrackNo(3); dInst.setTitle("Echo -instrumental-");
        dupItem.getDraft().setTracks(List.of(d1, d2, dInst));

        MusicBrainzCreditSanitizer.WorksGuide dupGuide = MusicBrainzCreditSanitizer.buildWorksGuide(dupItem);
        assertNull(dupGuide.tracks().get(2).workReuseTarget());
        assertNull(dupGuide.tracks().get(2).karaokeRecordingTarget());

        // 3) CREDITS_ENRICHMENT 中伴奏已有录音级 composer（mbMissingRoles=NONE）但 mbHasWorkLink=false，仍应启用预填
        MbContributionItem recCompOnly = new MbContributionItem();
        recCompOnly.setId("c-rec-comp");
        recCompOnly.setKind(MbContributionItem.Kind.CREDITS_ENRICHMENT);
        recCompOnly.setLinkedReleaseId("44444444-4444-4444-8444-444444444444");
        MbContributionItem.ContributionTrack v = new MbContributionItem.ContributionTrack();
        v.setDiscNo(1); v.setTrackNo(1); v.setTitle("キセキ色");
        v.setMbExistingComposers(List.of("Comp")); v.setMbHasWorkLink(true); v.setMbMissingRoles("NONE");
        MbContributionItem.ContributionTrack k = new MbContributionItem.ContributionTrack();
        k.setDiscNo(1); k.setTrackNo(2); k.setTitle("キセキ色 -instrumental-");
        k.setMbExistingComposers(List.of("Comp")); // 录音级作曲已存在，但缺 Work 链接
        k.setMbExistingArrangers(List.of("Arr"));
        k.setMbHasWorkLink(false);
        k.setMbMissingRoles("NONE");
        recCompOnly.getDraft().setTracks(List.of(v, k));

        MusicBrainzCreditSanitizer.WorksGuide recCompGuide = MusicBrainzCreditSanitizer.buildWorksGuide(recCompOnly);
        assertTrue(recCompGuide.hasAnyCredits(), "mbHasWorkLink=false 时即使已有录音级作曲也应允许发起 Work 复用预填");

        // 4) 裸标题 Original Karaoke 应标记为 standaloneInstrumental
        MbContributionItem bareItem = new MbContributionItem();
        bareItem.setId("c-bare");
        MbContributionItem.ContributionTrack bare = new MbContributionItem.ContributionTrack();
        bare.setDiscNo(1); bare.setTrackNo(1); bare.setTitle("Original Karaoke");
        bareItem.getDraft().setTracks(List.of(bare));
        MusicBrainzCreditSanitizer.WorksGuide bareGuide = MusicBrainzCreditSanitizer.buildWorksGuide(bareItem);
        assertTrue(bareGuide.tracks().get(0).standaloneInstrumental());
    }
}
