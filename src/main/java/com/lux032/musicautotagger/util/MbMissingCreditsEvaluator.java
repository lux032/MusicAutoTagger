package com.lux032.musicautotagger.util;

import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.service.MusicBrainzArtistCache;
import com.lux032.musicautotagger.service.llm.CreditEvidenceVerifier;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * MusicBrainz 远端幕后人员（作曲/作词/编曲）缺失判定与编码工具。
 *
 * <p>编码约定（写入 {@code processed_files.mb_missing_credits} 与 {@link MusicMetadata#getMbMissingCredits()}）：
 * <ul>
 *   <li>{@code null}：未检测或不适用（历史老记录、无合法 MB Recording MBID、非 MB 匹配/失败/驳回记录）；</li>
 *   <li>{@code "NONE"}：已检测且 MusicBrainz 远端适用角色齐全（伴奏/纯音乐豁免作词）；</li>
 *   <li>{@code "C"} / {@code "L"} / {@code "A"} 按固定顺序逗号拼接（如 {@code "C,L,A"}、{@code "L,A"}）：
 *       已检测且 MusicBrainz 远端缺少对应角色（C=作曲，L=作词，A=编曲）。</li>
 * </ul>
 */
public final class MbMissingCreditsEvaluator {

    public static final String NONE = "NONE";
    public static final String ROLE_COMPOSER = "C";
    public static final String ROLE_LYRICIST = "L";
    public static final String ROLE_ARRANGER = "A";

    private MbMissingCreditsEvaluator() {
    }

    /** 复用 {@link CreditEvidenceVerifier#isInstrumentalTrack(String, String)} 判定伴奏/纯音乐（豁免作词缺失）。 */
    public static boolean isInstrumentalTitle(String title) {
        return CreditEvidenceVerifier.isInstrumentalTrack(title, null);
    }

    public static String evaluate(String recordingId, String trackTitle,
                                  boolean hasComposer, boolean hasLyricist, boolean hasArranger) {
        return evaluate(recordingId, trackTitle, false, hasComposer, hasLyricist, hasArranger);
    }

    public static String evaluate(String recordingId, String trackTitle, boolean instrumentalPerformance,
                                  boolean hasComposer, boolean hasLyricist, boolean hasArranger) {
        if (MusicBrainzArtistCache.normalizeValidMbid(recordingId) == null) {
            return null;
        }
        boolean instrumental = instrumentalPerformance || isInstrumentalTitle(trackTitle);
        List<String> missing = new ArrayList<>(3);
        if (!hasComposer) {
            missing.add(ROLE_COMPOSER);
        }
        if (!instrumental && !hasLyricist) {
            missing.add(ROLE_LYRICIST);
        }
        if (!hasArranger) {
            missing.add(ROLE_ARRANGER);
        }
        return missing.isEmpty() ? NONE : String.join(",", missing);
    }

    public static String evaluate(String recordingId, String trackTitle,
                                  List<String> composers, List<String> lyricists, List<String> arrangers) {
        return evaluate(recordingId, trackTitle, false, composers, lyricists, arrangers);
    }

    public static String evaluate(String recordingId, String trackTitle, boolean instrumentalPerformance,
                                  List<String> composers, List<String> lyricists, List<String> arrangers) {
        return evaluate(recordingId, trackTitle, instrumentalPerformance,
            hasAnyNonBlank(composers), hasAnyNonBlank(lyricists), hasAnyNonBlank(arrangers));
    }

    public static String evaluate(MusicMetadata mbMetadata) {
        if (mbMetadata == null) {
            return null;
        }
        boolean hasComposer = hasAnyNonBlank(mbMetadata.getComposers()) || !isBlank(mbMetadata.getComposer());
        boolean hasLyricist = hasAnyNonBlank(mbMetadata.getLyricists()) || !isBlank(mbMetadata.getLyricist());
        boolean hasArranger = hasAnyNonBlank(mbMetadata.getArrangers()) || !isBlank(mbMetadata.getArranger());
        return evaluate(mbMetadata.getRecordingId(), mbMetadata.getTitle(), hasComposer, hasLyricist, hasArranger);
    }

    /** 若合并后最终曲名确认是伴奏/纯音乐，从已评估的缺失集合中移除作词缺失 {@code L}。 */
    public static String applyInstrumentalExemption(String encoded, String title) {
        String norm = normalizeEncoded(encoded);
        if (norm == null || NONE.equals(norm) || !isInstrumentalTitle(title)) {
            return norm;
        }
        List<String> remaining = new ArrayList<>(3);
        for (String role : parseMissingRoles(norm)) {
            if (!ROLE_LYRICIST.equals(role)) {
                remaining.add(role);
            }
        }
        return remaining.isEmpty() ? NONE : String.join(",", remaining);
    }

    public static boolean isEvaluated(String encoded) {
        return normalizeEncoded(encoded) != null;
    }

    public static boolean isMissing(String encoded) {
        String norm = normalizeEncoded(encoded);
        return norm != null && !NONE.equals(norm);
    }

    public static List<String> parseMissingRoles(String encoded) {
        String norm = normalizeEncoded(encoded);
        if (norm == null || NONE.equals(norm)) {
            return List.of();
        }
        List<String> roles = new ArrayList<>(3);
        for (String token : norm.split(",")) {
            if (!token.isEmpty()) {
                roles.add(token);
            }
        }
        return List.copyOf(roles);
    }

    public static String normalizeEncoded(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim().toUpperCase(Locale.ROOT);
        if (NONE.equals(trimmed)) {
            return NONE;
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String part : trimmed.split("[,;\\s]+")) {
            switch (part) {
                case "C", "COMPOSER", "COMPOSERS" -> seen.add(ROLE_COMPOSER);
                case "L", "LYRICIST", "LYRICISTS" -> seen.add(ROLE_LYRICIST);
                case "A", "ARRANGER", "ARRANGERS" -> seen.add(ROLE_ARRANGER);
                default -> { /* ignore unknown token */ }
            }
        }
        if (seen.isEmpty()) {
            return null;
        }
        List<String> ordered = new ArrayList<>(3);
        if (seen.contains(ROLE_COMPOSER)) ordered.add(ROLE_COMPOSER);
        if (seen.contains(ROLE_LYRICIST)) ordered.add(ROLE_LYRICIST);
        if (seen.contains(ROLE_ARRANGER)) ordered.add(ROLE_ARRANGER);
        return String.join(",", ordered);
    }

    private static boolean hasAnyNonBlank(List<String> list) {
        if (list == null || list.isEmpty()) {
            return false;
        }
        for (String item : list) {
            if (!isBlank(item)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }
}
