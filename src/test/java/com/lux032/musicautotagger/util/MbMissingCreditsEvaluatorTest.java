package com.lux032.musicautotagger.util;

import com.lux032.musicautotagger.model.MusicMetadata;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MbMissingCreditsEvaluatorTest {

    private static final String VALID_REC_ID = "11111111-1111-4111-8111-111111111111";

    @Test
    void evaluateDetectsMissingRolesAndAllComplete() {
        assertEquals("C,L,A", MbMissingCreditsEvaluator.evaluate(VALID_REC_ID, "Blue Bird", false, false, false));
        assertEquals("L,A", MbMissingCreditsEvaluator.evaluate(VALID_REC_ID, "Blue Bird", true, false, false));
        assertEquals("A", MbMissingCreditsEvaluator.evaluate(VALID_REC_ID, "Blue Bird", true, true, false));
        assertEquals("NONE", MbMissingCreditsEvaluator.evaluate(VALID_REC_ID, "Blue Bird", true, true, true));

        assertTrue(MbMissingCreditsEvaluator.isMissing("L,A"));
        assertFalse(MbMissingCreditsEvaluator.isMissing("NONE"));
        assertFalse(MbMissingCreditsEvaluator.isMissing(null));
        assertTrue(MbMissingCreditsEvaluator.isEvaluated("NONE"));
        assertFalse(MbMissingCreditsEvaluator.isEvaluated(null));
        assertEquals(List.of("L", "A"), MbMissingCreditsEvaluator.parseMissingRoles("L,A"));
        assertTrue(MbMissingCreditsEvaluator.parseMissingRoles("NONE").isEmpty());
    }

    @Test
    void instrumentalAndOffVocalExemptLyricist() {
        assertEquals("NONE", MbMissingCreditsEvaluator.evaluate(
            VALID_REC_ID, "Blue Bird (Instrumental)", true, false, true));
        assertEquals("NONE", MbMissingCreditsEvaluator.evaluate(
            VALID_REC_ID, "Blue Bird -Off Vocal-", true, false, true));
        assertEquals("NONE", MbMissingCreditsEvaluator.evaluate(
            VALID_REC_ID, "夜に駆ける (伴奏)", true, false, true));
        assertEquals("A", MbMissingCreditsEvaluator.evaluate(
            VALID_REC_ID, "Blue Bird (Karaoke)", true, false, false));
        assertEquals("C,A", MbMissingCreditsEvaluator.evaluate(
            VALID_REC_ID, "Blue Bird (インスト)", false, false, false));
    }

    @Test
    void nonMusicBrainzRecordingReturnsNull() {
        assertNull(MbMissingCreditsEvaluator.evaluate("ONLINE_SEARCH", "Song", false, false, false));
        assertNull(MbMissingCreditsEvaluator.evaluate("FAILED", "Song", false, false, false));
        assertNull(MbMissingCreditsEvaluator.evaluate("00000000-0000-0000-0000-000000000000", "Song", false, false, false));
        assertNull(MbMissingCreditsEvaluator.evaluate((String) null, "Song", false, false, false));
    }

    @Test
    void normalizeAndApplyInstrumentalExemption() {
        assertEquals("C,L,A", MbMissingCreditsEvaluator.normalizeEncoded("a, c, l"));
        assertEquals("NONE", MbMissingCreditsEvaluator.normalizeEncoded(" none "));
        assertNull(MbMissingCreditsEvaluator.normalizeEncoded("  "));
        assertEquals("NONE", MbMissingCreditsEvaluator.applyInstrumentalExemption("L", "Track (Instrumental)"));
        assertEquals("A", MbMissingCreditsEvaluator.applyInstrumentalExemption("L,A", "Track (Off Vocal)"));
        assertEquals("L,A", MbMissingCreditsEvaluator.applyInstrumentalExemption("L,A", "Track"));

        MusicMetadata md = new MusicMetadata();
        md.setRecordingId(VALID_REC_ID);
        md.setTitle("Test Song");
        md.setComposers(List.of("Composer A"));
        assertEquals("L,A", MbMissingCreditsEvaluator.evaluate(md));
    }
}
