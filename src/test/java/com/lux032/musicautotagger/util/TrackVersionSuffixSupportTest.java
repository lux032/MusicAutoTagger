package com.lux032.musicautotagger.util;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TrackVersionSuffixSupportTest {

    @Test
    void peelsNonParenthesizedAndCjkKaraokeSuffixes() {
        var r1 = TrackVersionSuffixSupport.analyze("キセキ色 -instrumental-");
        assertEquals("キセキ色", r1.strippedBaseTitle());
        assertEquals("キセキ色", r1.karaokeBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r1.primaryKind());
        assertEquals("karaoke", r1.suggestedPerformanceAttribute());

        var r2 = TrackVersionSuffixSupport.analyze("Resistance! -off-vocal-");
        assertEquals("Resistance!", r2.strippedBaseTitle());
        assertEquals("Resistance!", r2.karaokeBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r2.primaryKind());

        var r3 = TrackVersionSuffixSupport.analyze("ユメミテル ～instrumental～");
        assertEquals("ユメミテル", r3.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r3.primaryKind());

        var r4 = TrackVersionSuffixSupport.analyze("花れ話れ 【オリジナル・カラオケ】");
        assertEquals("花れ話れ", r4.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r4.primaryKind());

        var r5 = TrackVersionSuffixSupport.analyze("Get out!! - Inst.");
        assertEquals("Get out!!", r5.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r5.primaryKind());

        var r6 = TrackVersionSuffixSupport.analyze("君と奏でる五線譜 / Off Vocal Ver.");
        assertEquals("君と奏でる五線譜", r6.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r6.primaryKind());

        var r7 = TrackVersionSuffixSupport.analyze("Starlight (Less Vocal)");
        assertEquals("Starlight", r7.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r7.primaryKind());

        var r8 = TrackVersionSuffixSupport.analyze("青空 (伴奏)");
        assertEquals("青空", r8.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r8.primaryKind());
    }

    @Test
    void peelsStackedSuffixesAndBuildsExactKaraokeBaseTitle() {
        var r = TrackVersionSuffixSupport.analyze("キセキ色 (TV Size) -instrumental-");
        assertEquals("キセキ色", r.strippedBaseTitle());
        assertEquals("キセキ色 (TV Size)", r.karaokeBaseTitle());
        assertEquals(List.of("キセキ色 (TV Size)", "キセキ色"), r.intermediateBases());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, r.primaryKind());
        assertTrue(r.matchedKinds().contains(TrackVersionSuffixSupport.VersionKind.PARTIAL));
        assertTrue(r.matchedKinds().contains(TrackVersionSuffixSupport.VersionKind.KARAOKE));

        var swapped = TrackVersionSuffixSupport.analyze("キセキ色 -instrumental- (TV Size)");
        assertEquals("キセキ色", swapped.strippedBaseTitle());
        assertEquals("キセキ色 (TV Size)", swapped.karaokeBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, swapped.primaryKind());
    }

    @Test
    void handlesFullWidthWhitespaceAtBoundariesAndAroundSeparators() {
        var fwParen = TrackVersionSuffixSupport.analyze("Song\u3000(instrumental)");
        assertEquals("Song", fwParen.strippedBaseTitle());
        assertEquals("song", TrackVersionSuffixSupport.normalizeTitleKey(fwParen.strippedBaseTitle()));
        assertEquals("song", TrackVersionSuffixSupport.normalizeTitleKey("\u3000Song\u3000"));

        var fwSep = TrackVersionSuffixSupport.analyze("Song\u3000/\u3000Off Vocal");
        assertEquals("Song", fwSep.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, fwSep.primaryKind());
    }

    @Test
    void validatesWholeTailAfterRightmostUnpairedSeparator() {
        assertNull(TrackVersionSuffixSupport.stripVersionSuffix("Day / Live and Let Die"));

        var rightmost = TrackVersionSuffixSupport.analyze("Rock - Roll - Live");
        assertEquals("Rock - Roll", rightmost.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.LIVE, rightmost.primaryKind());
    }

    @Test
    void distinguishesInstrumentalArrangementLivePartialAcousticAndOther() {
        var piano = TrackVersionSuffixSupport.analyze("キセキ色 (Piano Ver.)");
        assertEquals("キセキ色", piano.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.INSTRUMENTAL, piano.primaryKind());
        assertEquals("instrumental", piano.suggestedPerformanceAttribute());
        assertTrue(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("キセキ色 (Piano Ver.)"));

        var pianoInst = TrackVersionSuffixSupport.analyze("キセキ色 -Piano Instrumental-");
        assertEquals("キセキ色", pianoInst.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.INSTRUMENTAL, pianoInst.primaryKind());

        // Acoustic Ver. 通常仍带人声，应归类为 OTHER 且不豁免作词
        var acoustic = TrackVersionSuffixSupport.analyze("キセキ色 (Acoustic Ver.)");
        assertEquals("キセキ色", acoustic.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.OTHER, acoustic.primaryKind());
        assertFalse(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("キセキ色 (Acoustic Ver.)"));

        var live = TrackVersionSuffixSupport.analyze("VAMPY (Live at Budokan)");
        assertEquals("VAMPY", live.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.LIVE, live.primaryKind());
        assertEquals("live", live.suggestedPerformanceAttribute());

        var tv = TrackVersionSuffixSupport.analyze("キセキ色 (TV Size)");
        assertEquals("キセキ色", tv.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.PARTIAL, tv.primaryKind());
        assertEquals("partial", tv.suggestedPerformanceAttribute());

        var other = TrackVersionSuffixSupport.analyze("VAMPY (Latin Night Version)");
        assertEquals("VAMPY", other.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.OTHER, other.primaryKind());
        assertNull(other.suggestedPerformanceAttribute());
    }

    @Test
    void guardsAgainstFalsePositives() {
        assertNull(TrackVersionSuffixSupport.stripVersionSuffix("Song (Midnight)"));
        assertNull(TrackVersionSuffixSupport.stripVersionSuffix("Rock - Roll"));
        assertNull(TrackVersionSuffixSupport.stripVersionSuffix("Song (feat. Alice)"));
        assertNull(TrackVersionSuffixSupport.stripVersionSuffix("Instant Crush"));
        assertFalse(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Instant Crush"));
        assertFalse(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Instrument of Love"));
        // 無伴奏 / 无伴奏 表示清唱，绝不能误判为伴奏
        assertFalse(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Song (無伴奏合唱版)"));
        assertFalse(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Song (无伴奏合唱)"));
        assertFalse(TrackVersionSuffixSupport.isExplicitKaraokeTitle("Song (無伴奏合唱版)"));

        // 复合限定词括号 (TV Size Instrumental) 可复用主曲 Work，但 karaokeBaseTitle 留空防止猜配完整版录音
        var compound = TrackVersionSuffixSupport.analyze("Song (TV Size Instrumental)");
        assertEquals("Song", compound.strippedBaseTitle());
        assertNull(compound.karaokeBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.KARAOKE, compound.primaryKind());

        // 保留裸 (Orchestral) 衍生版识别
        var orch = TrackVersionSuffixSupport.analyze("Song (Orchestral)");
        assertEquals("Song", orch.strippedBaseTitle());
        assertEquals(TrackVersionSuffixSupport.VersionKind.INSTRUMENTAL, orch.primaryKind());
    }

    @Test
    void detectsStandaloneAndSuffixedInstrumentalTitles() {
        assertTrue(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("キセキ色 -instrumental-"));
        assertTrue(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Song (Without Vocal)"));
        assertTrue(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Song -Backing Track-"));
        assertTrue(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Song (Minus One)"));
        assertTrue(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("曲名（カラオケ）"));
        assertTrue(TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle("Instrumental"));
        assertTrue(TrackVersionSuffixSupport.isExplicitKaraokeTitle("Original Karaoke"));
        assertFalse(TrackVersionSuffixSupport.isExplicitKaraokeTitle("Instrumental"));
    }
}
