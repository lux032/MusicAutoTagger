package com.lux032.musicautotagger.util;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 曲目衍生版本与伴奏后缀的统一解析与分类工具。
 *
 * <p>供 MusicBrainz Works 补录指引、伴奏作词豁免、Seed 歌词语言推断以及远端关系拉回共用，
 * 规则与浏览器配套脚本 {@code mb-works-helper.user.js} 保持一致。
 */
public final class TrackVersionSuffixSupport {

    private static final int MAX_PEEL_PASSES = 3;
    private static final int MAX_SUFFIX_LEN = 80;

    /** 显式卡拉 OK / 消音伴奏标记（排除「無伴奏 / 无伴奏」清唱写法）。 */
    private static final Pattern EXPLICIT_KARAOKE_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:karaoke|off[\\s\\u3000]*-?[\\s\\u3000]*vocal(?:[\\s\\u3000]+ver\\.?)?|offvocal|less[\\s\\u3000]*-?[\\s\\u3000]*vocal|without[\\s\\u3000]+vocals?|no[\\s\\u3000]+vocals?|vocal[\\s\\u3000]*-?[\\s\\u3000]*less|vocalless|backing[\\s\\u3000]+track|back[\\s\\u3000]+track|minus[\\s\\u3000]+one)(?![a-z0-9])|カラオケ|(?<![無无])伴奏"
    );

    /**
     * 明确由特定乐器演奏主旋律的纯器乐改编（在 MusicBrainz 中更适合标记为 instrumental 属性而非 karaoke）。
     * 注意：单纯的 {@code Acoustic Ver.} 通常仍带人声，不在此列；仅 {@code Acoustic Instrumental/Solo} 才归为纯器乐；
     * 保留裸 {@code (Orchestral)} / {@code (Orchestra)} 识别以兼容既有衍生版匹配。
     */
    private static final Pattern INSTRUMENTAL_ARRANGEMENT_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:(?:piano|orchestra(?:l)?|strings|violin|cello|harp|music[\\s\\u3000]*box|orgel)[\\s\\u3000]+(?:ver\\.?|version|arr\\.?|arrangement|inst\\.?|instrumental|mix|solo)|orchestra(?:l)?|acoustic[\\s\\u3000]+(?:inst\\.?|instrumental|solo)|music[\\s\\u3000]*box|orgel)(?![a-z0-9])|オルゴール|(?:ピアノ|オーケストラ|ストリングス).{0,6}(?:バージョン|アレンジ|インスト|ver\\.?)"
    );

    /** 伴奏后缀内若混有节选/现场/混音等其它版本限定词（如 "(TV Size Instrumental)"），则无法直接推导精确原版人声录音名。 */
    private static final Pattern COMPOUND_QUALIFIER_IN_KARAOKE = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:tv[\\s\\u3000]*size|tv[\\s\\u3000]*ver\\.?|anime[\\s\\u3000]*size|short[\\s\\u3000]*ver\\.?|short[\\s\\u3000]*edit|movie[\\s\\u3000]*size|game[\\s\\u3000]*size|radio[\\s\\u3000]*edit|live|remix|acoustic|ballad|dub|club[\\s\\u3000]*mix|extended|piano|orchestra(?:l)?|strings)(?![a-z0-9])|ライブ|ライヴ|リミックス|リアレンジ"
    );

    /** 常规伴奏 / 纯音乐标记（流行/ACG 发行中 -instrumental- / (Instrumental) 通常为消音伴奏）。 */
    private static final Pattern GENERIC_INSTRUMENTAL_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:instrumental|inst\\.?)(?![a-z0-9])|インスト|純音楽|纯音乐"
    );

    /** 现场版标记。 */
    private static final Pattern LIVE_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])live(?![a-z0-9])|ライブ|ライヴ"
    );

    /** 节选 / 缩短版标记。 */
    private static final Pattern PARTIAL_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:tv[\\s\\u3000]*size|tv[\\s\\u3000]*ver\\.?|anime[\\s\\u3000]*size|short[\\s\\u3000]*ver\\.?|short[\\s\\u3000]*edit|movie[\\s\\u3000]*size|game[\\s\\u3000]*size|radio[\\s\\u3000]*edit)(?![a-z0-9])"
    );

    /** 其它衍生版本 / 重混 / 重编标记（排除非版本括号如 Midnight / feat. 等）。 */
    private static final Pattern OTHER_VERSION_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:ver\\.?|version|remix|mix|edit|acoustic|full[\\s\\u3000]*ver\\.?|ballad|dub|club[\\s\\u3000]*mix|extended|reprise|demo|arrangement|arr\\.?|remaster(?:ed)?)(?![a-z0-9])|リアレンジ|アレンジ|リミックス|バージョン"
    );

    /**
     * 无闭合分隔符（如 {@code Song - Instrumental}、{@code Song / Off Vocal Ver.}）尾部必须整段匹配版本短语，
     * 防止把 {@code Day / Live and Let Die} 等普通副标题误判为版本后缀。
     */
    private static final Pattern WHOLE_UNPAIRED_VERSION_PHRASE = Pattern.compile(
        "(?i)^(?:"
            + "(?:original|tv|anime|movie|game|short|full|radio|piano|orchestra(?:l)?|strings|violin|cello|harp|acoustic|club|extended|ballad|dub|bonus|solo|music[\\s\\u3000]*box|orgel)[\\s\\u3000\\-・]*"
            + "|(?:オリジナル|ピアノ|オーケストラ|ストリングス|アコースティック)[\\s\\u3000・]*"
            + "){0,2}"
            + "(?:"
            + "karaoke|off[\\s\\u3000]*-?[\\s\\u3000]*vocal|offvocal|less[\\s\\u3000]*-?[\\s\\u3000]*vocal|without[\\s\\u3000]+vocals?|no[\\s\\u3000]+vocals?|vocal[\\s\\u3000]*-?[\\s\\u3000]*less|vocalless|backing[\\s\\u3000]+track|back[\\s\\u3000]+track|minus[\\s\\u3000]+one"
            + "|instrumental|inst\\.?"
            + "|live|tv[\\s\\u3000]*size|tv[\\s\\u3000]*ver\\.?|anime[\\s\\u3000]*size|short[\\s\\u3000]*ver\\.?|short[\\s\\u3000]*edit|movie[\\s\\u3000]*size|game[\\s\\u3000]*size|radio[\\s\\u3000]*edit"
            + "|remix|mix|edit|ver\\.?|version|arrangement|arr\\.?|remaster(?:ed)?|reprise|demo|orchestra(?:l)?|music[\\s\\u3000]*box|orgel"
            + "|カラオケ|インスト(?:ゥルメンタル)?|(?<![無无])伴奏|純音楽|纯音乐|ライブ|ライヴ|オルゴール|リアレンジ|アレンジ|リミックス|バージョン"
            + ")"
            + "(?:[\\s\\u3000\\-・]*(?:ver\\.?|version|edit|mix|arr\\.?|arrangement|track|solo|inst\\.?|instrumental|バージョン|アレンジ)){0,2}$"
    );

    /** 成对括弧类后缀：(...)、（...）、[...]、【...】、《...》。支持全角空白 U+3000。 */
    private static final Pattern TRAILING_PAREN = Pattern.compile("^(.*?)[\\s\\u3000]*\\(([^()]{1," + MAX_SUFFIX_LEN + "})\\)[\\s\\u3000]*$");
    private static final Pattern TRAILING_FULL_PAREN = Pattern.compile("^(.*?)[\\s\\u3000]*\uFF08([^\uFF08\uFF09]{1," + MAX_SUFFIX_LEN + "})\uFF09[\\s\\u3000]*$");
    private static final Pattern TRAILING_BRACKET = Pattern.compile("^(.*?)[\\s\\u3000]*\\[([^\\[\\]]{1," + MAX_SUFFIX_LEN + "})\\][\\s\\u3000]*$");
    private static final Pattern TRAILING_CJK_BRACKET = Pattern.compile("^(.*?)[\\s\\u3000]*\u3010([^\u3010\u3011]{1," + MAX_SUFFIX_LEN + "})\u3011[\\s\\u3000]*$");
    private static final Pattern TRAILING_ANGLE_BRACKET = Pattern.compile("^(.*?)[\\s\\u3000]*\u300A([^\u300A\u300B]{1," + MAX_SUFFIX_LEN + "})\u300B[\\s\\u3000]*$");

    /** 尾部波浪号包裹：~...~ / 〜...〜 / ～...～。 */
    private static final Pattern TRAILING_TILDE = Pattern.compile("^(.*?)[\\s\\u3000]*[~\u301C\uFF5E][\\s\\u3000]*([^~\u301C\uFF5E]{1," + MAX_SUFFIX_LEN + "}?)[\\s\\u3000]*[~\u301C\uFF5E][\\s\\u3000]*$");

    /** 尾部无闭合分隔符（贪婪前缀定位到最右侧分隔符）：Song - Instrumental / Rock - Roll - Live / Song　/　Off Vocal。 */
    private static final Pattern TRAILING_SEPARATOR = Pattern.compile("^(.*)[\\s\\u3000]+[-–—/／][\\s\\u3000]+([^()\\[\\]\uFF08\uFF09\u3010\u3011]{1,48})$");

    private TrackVersionSuffixSupport() {
    }

    public enum VersionKind {
        KARAOKE("karaoke"),
        INSTRUMENTAL("instrumental"),
        LIVE("live"),
        PARTIAL("partial"),
        OTHER(null),
        NONE(null);

        private final String performanceAttribute;

        VersionKind(String performanceAttribute) {
            this.performanceAttribute = performanceAttribute;
        }

        /** 对应 MusicBrainz recording-work (performance) 关系属性名；无默认属性时返回 {@code null}。 */
        public String performanceAttribute() {
            return performanceAttribute;
        }
    }

    /**
     * 曲目标题衍生后缀解析结果。
     *
     * @param strippedBaseTitle 逐层剥离后的根曲名；若未剥离出任何衍生后缀则为 {@code null}
     * @param karaokeBaseTitle  仅剥离 KARAOKE 后缀后的对应同版本人声曲名（例如 {@code Song (TV Size) -instrumental-} -> {@code Song (TV Size)}），
     *                          用于精确配对 recording-recording {@code karaoke version of}；无 KARAOKE 后缀时为 {@code null}
     * @param intermediateBases 按剥离顺序列出的中间基准曲名（从最浅层到最深层）
     * @param primaryKind       最高优先级的版本类别（KARAOKE > INSTRUMENTAL > LIVE > PARTIAL > OTHER > NONE）
     * @param matchedKinds      全部命中的版本类别集合
     */
    public record ParsedVersion(
        String strippedBaseTitle,
        String karaokeBaseTitle,
        List<String> intermediateBases,
        VersionKind primaryKind,
        Set<VersionKind> matchedKinds
    ) {
        public boolean hasDerivativeSuffix() {
            return strippedBaseTitle != null && !strippedBaseTitle.isBlank();
        }

        public String suggestedPerformanceAttribute() {
            return primaryKind == null ? null : primaryKind.performanceAttribute();
        }

        public boolean isKaraokeLike() {
            return primaryKind == VersionKind.KARAOKE;
        }

        public boolean isInstrumentalOrKaraoke() {
            return primaryKind == VersionKind.KARAOKE || primaryKind == VersionKind.INSTRUMENTAL;
        }
    }

    /** 判定标题本身是否包含显式卡拉 OK / 消音伴奏词（含无后缀的裸标题如 {@code Original Karaoke}）。 */
    public static boolean isExplicitKaraokeTitle(String title) {
        if (title == null || title.isBlank()) {
            return false;
        }
        return EXPLICIT_KARAOKE_PATTERN.matcher(title).find();
    }

    /**
     * 判定曲目标题是否属于伴奏 / 卡拉 OK / 纯器乐改编曲目（用于作词豁免、歌词跳过与远端作词过滤）。
     */
    public static boolean isInstrumentalOrKaraokeTitle(String title) {
        if (title == null || title.isBlank()) {
            return false;
        }
        if (EXPLICIT_KARAOKE_PATTERN.matcher(title).find()
                || GENERIC_INSTRUMENTAL_PATTERN.matcher(title).find()) {
            return true;
        }
        return analyze(title).isInstrumentalOrKaraoke();
    }

    /** 规范化曲目标题键：同时剥离半角与全角空白（U+3000），合并连续空白并转小写。 */
    public static String normalizeTitleKey(String title) {
        if (title == null) {
            return "";
        }
        return title.strip()
            .toLowerCase(Locale.ROOT)
            .replaceAll("[\\u3000\\s]+", " ");
    }

    /**
     * 迭代剥离曲目标题末尾的衍生版本/伴奏后缀并分类。
     */
    public static ParsedVersion analyze(String rawTitle) {
        if (rawTitle == null || rawTitle.isBlank()) {
            return new ParsedVersion(null, null, List.of(), VersionKind.NONE, Set.of());
        }
        String original = rawTitle.strip();
        String current = original;
        List<String> intermediates = new ArrayList<>();
        List<PeelStep> steps = new ArrayList<>();
        EnumSet<VersionKind> kinds = EnumSet.noneOf(VersionKind.class);

        for (int pass = 0; pass < MAX_PEEL_PASSES; pass++) {
            PeelResult step = peelOnce(current);
            if (step == null || step.base().isEmpty() || step.base().equals(current)) {
                break;
            }
            kinds.add(step.kind());
            steps.add(new PeelStep(step.kind(), step.rawSuffix()));
            current = step.base();
            intermediates.add(current);
        }

        if (intermediates.isEmpty()) {
            return new ParsedVersion(null, null, List.of(), VersionKind.NONE, Set.of());
        }

        // 重建仅去除纯 KARAOKE 后缀、保留其它版本标记（如 (TV Size)）的精确人声对照曲名；
        // 若某个 KARAOKE 括号本身混合了其它版本限定词（如 "(TV Size Instrumental)"），无法安全推导精确人声录音名，留空
        String karaokeBase = null;
        if (kinds.contains(VersionKind.KARAOKE)) {
            boolean hasCompoundKaraokeStep = false;
            for (PeelStep st : steps) {
                if (st.kind() == VersionKind.KARAOKE && COMPOUND_QUALIFIER_IN_KARAOKE.matcher(st.rawSuffix()).find()) {
                    hasCompoundKaraokeStep = true;
                    break;
                }
            }
            if (!hasCompoundKaraokeStep) {
                StringBuilder kb = new StringBuilder(current);
                for (int i = steps.size() - 1; i >= 0; i--) {
                    PeelStep st = steps.get(i);
                    if (st.kind() != VersionKind.KARAOKE && !st.rawSuffix().isEmpty()) {
                        kb.append(st.rawSuffix());
                    }
                }
                String built = kb.toString().strip();
                if (!built.isEmpty() && !built.equals(original)) {
                    karaokeBase = built;
                }
            }
        }

        return new ParsedVersion(
            current,
            karaokeBase,
            List.copyOf(intermediates),
            pickPrimaryKind(kinds),
            Set.copyOf(kinds)
        );
    }

    /** 仅返回剥离后的根曲名；若无衍生后缀则返回 {@code null}。 */
    public static String stripVersionSuffix(String rawTitle) {
        return analyze(rawTitle).strippedBaseTitle();
    }

    private record PeelResult(String base, String rawSuffix, VersionKind kind) { }

    private record PeelStep(VersionKind kind, String rawSuffix) { }

    private static PeelResult peelOnce(String text) {
        PeelResult r;
        if ((r = matchPairedRegex(text, TRAILING_PAREN)) != null) return r;
        if ((r = matchPairedRegex(text, TRAILING_FULL_PAREN)) != null) return r;
        if ((r = matchPairedRegex(text, TRAILING_BRACKET)) != null) return r;
        if ((r = matchPairedRegex(text, TRAILING_CJK_BRACKET)) != null) return r;
        if ((r = matchPairedRegex(text, TRAILING_ANGLE_BRACKET)) != null) return r;
        if ((r = matchPairedRegex(text, TRAILING_TILDE)) != null) return r;
        if ((r = matchHyphenWrapped(text)) != null) return r;
        return matchTrailingSeparator(text);
    }

    private static PeelResult matchPairedRegex(String text, Pattern pattern) {
        Matcher m = pattern.matcher(text);
        if (!m.matches()) {
            return null;
        }
        String rawBase = m.group(1) == null ? "" : m.group(1);
        String base = rawBase.strip();
        String inside = m.group(2) == null ? "" : m.group(2).strip();
        if (base.isEmpty() || inside.isEmpty()) {
            return null;
        }
        VersionKind kind = classifySegment(inside);
        if (kind == VersionKind.NONE) {
            return null;
        }
        String rawSuffix = text.substring(base.length());
        return new PeelResult(base, rawSuffix, kind);
    }

    /**
     * 匹配连字符包裹的后缀（例如 {@code キセキ色 -instrumental-}、{@code キセキ色 -off-vocal-}）。
     * 从右向左寻找合法起始连字符，避免内部连字符（如 {@code off-vocal}）被错误截断。
     */
    private static PeelResult matchHyphenWrapped(String text) {
        int end = text.length() - 1;
        if (end < 3 || !isDashChar(text.charAt(end))) {
            return null;
        }
        int minOpen = Math.max(1, end - MAX_SUFFIX_LEN - 1);
        for (int open = end - 1; open >= minOpen; open--) {
            if (!isDashChar(text.charAt(open))) {
                continue;
            }
            // 起始连字符前不得紧贴 ASCII 字母或数字，避免把 "-off-vocal-" 中间的连字符误作开边界
            if (isAsciiAlnum(text.charAt(open - 1))) {
                continue;
            }
            String inside = text.substring(open + 1, end).strip();
            if (inside.isEmpty() || inside.length() > MAX_SUFFIX_LEN) {
                continue;
            }
            VersionKind kind = classifySegment(inside);
            if (kind == VersionKind.NONE) {
                continue;
            }
            String base = text.substring(0, open).strip();
            if (!base.isEmpty()) {
                return new PeelResult(base, text.substring(base.length()), kind);
            }
        }
        return null;
    }

    /**
     * 匹配尾部最右侧无闭合分隔符的衍生后缀（例如 {@code キセキ色 - instrumental}、{@code Rock - Roll - Live}）。
     * 整段尾部短语必须符合版本短语模式，防止误拆 {@code Day / Live and Let Die} 等普通副标题。
     */
    private static PeelResult matchTrailingSeparator(String text) {
        Matcher m = TRAILING_SEPARATOR.matcher(text);
        if (!m.matches()) {
            return null;
        }
        String base = m.group(1) == null ? "" : m.group(1).strip();
        String tail = m.group(2) == null ? "" : m.group(2).strip();
        if (base.isEmpty() || tail.isEmpty() || tail.length() > 36) {
            return null;
        }
        if (!WHOLE_UNPAIRED_VERSION_PHRASE.matcher(tail).matches()) {
            return null;
        }
        VersionKind kind = classifySegment(tail);
        if (kind == VersionKind.NONE) {
            return null;
        }
        return new PeelResult(base, text.substring(base.length()), kind);
    }

    /** 判定单个候选后缀片段的衍生版本类别。 */
    public static VersionKind classifySegment(String segment) {
        if (segment == null || segment.isBlank()) {
            return VersionKind.NONE;
        }
        String s = segment.strip();
        if (EXPLICIT_KARAOKE_PATTERN.matcher(s).find()) {
            return VersionKind.KARAOKE;
        }
        if (INSTRUMENTAL_ARRANGEMENT_PATTERN.matcher(s).find()) {
            return VersionKind.INSTRUMENTAL;
        }
        if (GENERIC_INSTRUMENTAL_PATTERN.matcher(s).find()) {
            return VersionKind.KARAOKE;
        }
        if (LIVE_PATTERN.matcher(s).find()) {
            return VersionKind.LIVE;
        }
        if (PARTIAL_PATTERN.matcher(s).find()) {
            return VersionKind.PARTIAL;
        }
        if (OTHER_VERSION_PATTERN.matcher(s).find()) {
            return VersionKind.OTHER;
        }
        return VersionKind.NONE;
    }

    private static VersionKind pickPrimaryKind(Set<VersionKind> kinds) {
        if (kinds.contains(VersionKind.KARAOKE)) return VersionKind.KARAOKE;
        if (kinds.contains(VersionKind.INSTRUMENTAL)) return VersionKind.INSTRUMENTAL;
        if (kinds.contains(VersionKind.LIVE)) return VersionKind.LIVE;
        if (kinds.contains(VersionKind.PARTIAL)) return VersionKind.PARTIAL;
        if (kinds.contains(VersionKind.OTHER)) return VersionKind.OTHER;
        return VersionKind.NONE;
    }

    private static boolean isDashChar(char c) {
        return c == '-' || c == '–' || c == '—';
    }

    private static boolean isAsciiAlnum(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9');
    }
}
