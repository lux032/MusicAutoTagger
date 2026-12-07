package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.model.MbContributionItem;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MusicBrainz Label 实体归一化检索与保守匹配服务。
 *
 * <p>核心原则：
 * <ul>
 *   <li>大小写、Unicode NFKC、标点符号、空白及常见公司法后缀的归一化<b>仅用于候选检索与比对</b>，绝不篡改实体正式名称；</li>
 *   <li>优先复用已有 MusicBrainz Label MBID；绝不因为 Lucene 模糊分高就强制关联不同实体；</li>
 *   <li>识别版权前缀（℗/©）、公司法后缀及 MusicBrainz 非发行厂牌类型（Holding/Distributor/Rights Society），提示人工核实实际发行厂牌与版权持有者/发行商/所属公司的区别；</li>
 *   <li>存在多个候选或仅模糊命中时标记为 {@code AMBIGUOUS} 交由人工确认，绝不自动创建重复 Label。</li>
 * </ul>
 */
@Slf4j
public class MusicBrainzLabelResolver {

    private static final int MAX_SEARCH_LIMIT = 10;
    private static final int MAX_PERSISTED_CANDIDATES = 5;

    /** 版权行前缀（如 "℗ 2026 Foo Inc." / "(P) 2025 Bar" / "© 2024 Baz"），仅用于剥离检索提示并触发角色警示。 */
    private static final Pattern COPYRIGHT_PREFIX = Pattern.compile(
        "(?i)^(?:[℗©]|\\([pc]\\)|(?:phonographic\\s+)?copyright\\s*)+\\s*(?:\\d{4}(?:\\s*[-–—,/]\\s*\\d{4})*\\s*)?");

    /** 标点与连接符归一化（保留 Unicode 字母/数字与 CJK 文字）。 */
    private static final Pattern PUNCT_TO_SPACE = Pattern.compile(
        "[\\p{Punct}\\u3000\\u3001\\u3002\\uFF0C\\uFF0E\\u30FB\\u00B7\\u2010-\\u2015\\u2018\\u2019\\u201C\\u201D]+");
    private static final Pattern MULTI_SPACE = Pattern.compile("\\s+");

    /** 常见企业法律形态后缀（仅用于候选召回与核心主体比对，不用于修改正式名称）。 */
    private static final Pattern TRAILING_CORP_SUFFIX = Pattern.compile(
        "(?i)(?:\\s+(?:co\\.?\\s*ltd\\.?|company\\s+limited|incorporated|inc\\.?|limited|ltd\\.?|corporation|corp\\.?|l\\.?l\\.?c\\.?|l\\.?l\\.?p\\.?|p\\.?l\\.?c\\.?|gmbh|ag|s\\.?a\\.?|s\\.?r\\.?l\\.?|b\\.?v\\.?|pty\\.?\\s*ltd\\.?|k\\.?k\\.?|kk|co\\.?)|\\s*(?:株式会社|有限会社|合同会社|合資会社|合名会社|\\(株\\)|（株）|\\(有\\)|（有）))+$");

    /** 常见企业法律形态前缀（如 "株式会社ANYCOLOR"）。 */
    private static final Pattern LEADING_CORP_PREFIX = Pattern.compile(
        "^(?:株式会社|有限会社|合同会社|合資会社|合名会社|\\(株\\)|（株）|\\(有\\)|（有）)\\s*");

    /** 标准化公司后缀等价映射（如 Incorporated <-> Inc, Limited <-> Ltd）。 */
    private static final Pattern LEGAL_FORM_TOKEN_END = Pattern.compile(
        "(?i)\\b(incorporated|inc|limited|ltd|corporation|corp|co\\s+ltd|company\\s+limited|llc|llp|gmbh|kk|k\\s+k)\\b$");

    private static final Set<String> NON_IMPRINT_MB_TYPES = Set.of(
        "holding", "distributor", "rights society", "production", "bootleg production"
    );

    private static final Set<String> PREFERRED_IMPRINT_MB_TYPES = Set.of(
        "original production", "imprint", "reissue production"
    );

    private final MusicBrainzClient mbClient;

    public MusicBrainzLabelResolver(MusicBrainzClient mbClient) {
        this.mbClient = mbClient;
    }

    /**
     * 对草稿中拆分后的所有厂牌名称执行只读 MusicBrainz Label 实体匹配。
     */
    public List<MbContributionItem.LabelResolution> resolveAll(List<String> rawLabels,
                                                               List<MbContributionItem.LabelResolution> existingResolutions)
            throws IOException, InterruptedException {
        if (rawLabels == null || rawLabels.isEmpty()) {
            return List.of();
        }
        Map<String, MbContributionItem.LabelResolution> existingByNorm = new LinkedHashMap<>();
        if (existingResolutions != null) {
            for (MbContributionItem.LabelResolution lr : existingResolutions) {
                if (lr != null && lr.getRawName() != null && !lr.getRawName().isBlank()) {
                    existingByNorm.putIfAbsent(normalizeForComparison(lr.getRawName()), lr);
                }
            }
        }
        List<MbContributionItem.LabelResolution> out = new ArrayList<>(rawLabels.size());
        for (String raw : rawLabels) {
            if (raw == null || raw.isBlank()) continue;
            String trimmed = raw.trim();
            // 保留用户此前显式手工覆盖/解绑的 Label 选择
            MbContributionItem.LabelResolution prev = existingByNorm.get(normalizeForComparison(trimmed));
            if (prev != null && prev.isManualOverride()) {
                prev.setRawName(trimmed);
                out.add(prev);
                continue;
            }
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("cancelled");
            }
            out.add(resolveSingle(trimmed));
        }
        return out;
    }

    /** 解析单个厂牌名称，绝不篡改 MusicBrainz 正式名称或强绑模糊候选。 */
    public MbContributionItem.LabelResolution resolveSingle(String rawLabel)
            throws IOException, InterruptedException {
        MbContributionItem.LabelResolution res = new MbContributionItem.LabelResolution();
        res.setRawName(rawLabel == null ? "" : rawLabel.trim());
        if (rawLabel == null || rawLabel.isBlank()) {
            res.setStatus(MbContributionItem.LabelResolutionStatus.SKIPPED);
            res.setReason("厂牌名称为空");
            return res;
        }
        String trimmed = rawLabel.trim();
        boolean hasCopyrightPrefix = hasCopyrightPrefix(trimmed);
        String strippedCopyright = stripCopyrightPrefix(trimmed);
        if (strippedCopyright.isBlank()) {
            res.setStatus(MbContributionItem.LabelResolutionStatus.NOT_FOUND);
            res.setRoleWarning("该字段仅含版权标记/年份，未包含有效发行厂牌名");
            res.setReason("未提取到有效厂牌名");
            return res;
        }

        if (mbClient == null) {
            res.setStatus(MbContributionItem.LabelResolutionStatus.SKIPPED);
            res.setRoleWarning(buildRoleWarning(trimmed, hasCopyrightPrefix, null));
            res.setReason("MusicBrainz 客户端不可用");
            return res;
        }

        List<String> queryVariants = buildSearchVariants(strippedCopyright);
        List<MusicBrainzClient.LabelMatch> hits;
        try {
            hits = mbClient.searchLabelsAny(queryVariants, MAX_SEARCH_LIMIT);
        } catch (InterruptedException ie) {
            throw ie;
        } catch (IOException e) {
            log.warn("检索 MusicBrainz Label 失败 ({}): {}", trimmed, e.getMessage());
            res.setStatus(MbContributionItem.LabelResolutionStatus.SKIPPED);
            res.setRoleWarning(buildRoleWarning(trimmed, hasCopyrightPrefix, null));
            res.setReason("MusicBrainz Label 检索异常: " + e.getMessage());
            return res;
        }

        return evaluateCandidates(trimmed, strippedCopyright, hasCopyrightPrefix, hits);
    }

    /** 纯函数匹配评估器（便于单元测试覆盖各种标点/后缀/歧义/模糊场景）。 */
    static MbContributionItem.LabelResolution evaluateCandidates(String rawLabel,
                                                                 String cleanQueryBase,
                                                                 boolean hasCopyrightPrefix,
                                                                 List<MusicBrainzClient.LabelMatch> hits) {
        MbContributionItem.LabelResolution res = new MbContributionItem.LabelResolution();
        res.setRawName(rawLabel);

        if (hits == null || hits.isEmpty()) {
            res.setStatus(MbContributionItem.LabelResolutionStatus.NOT_FOUND);
            res.setRoleWarning(buildRoleWarning(rawLabel, hasCopyrightPrefix, null));
            res.setReason("MusicBrainz 中未检索到匹配厂牌，提交前请核实是否存在拼写差异，避免创建重复 Label");
            return res;
        }

        String targetPunctNorm = normalizeForComparison(cleanQueryBase);
        String targetLegalNorm = normalizeLegalFormEquivalent(cleanQueryBase);
        String targetCoreStem = stripCorporateAffixes(cleanQueryBase);
        boolean targetHasCorpAffix = hasCorporateAffix(cleanQueryBase);

        List<ScoredMatch> tier1Exact = new ArrayList<>();
        List<ScoredMatch> tier2LegalEquiv = new ArrayList<>();
        List<ScoredMatch> tier3StemOnly = new ArrayList<>();
        List<ScoredMatch> fuzzyOnly = new ArrayList<>();

        Set<String> seenMbids = new LinkedHashSet<>();
        for (MusicBrainzClient.LabelMatch hit : hits) {
            if (hit == null || hit.mbid() == null || !seenMbids.add(hit.mbid())) continue;
            MatchTier tier = classifyCandidate(hit, targetPunctNorm, targetLegalNorm, targetCoreStem, targetHasCorpAffix);
            switch (tier) {
                case TIER1_PUNCT_EXACT -> tier1Exact.add(new ScoredMatch(hit, "名称/别名归一化精确匹配"));
                case TIER2_LEGAL_FORM_EQUIV -> tier2LegalEquiv.add(new ScoredMatch(hit, "公司法律后缀等价匹配"));
                case TIER3_CORE_STEM_ONLY -> tier3StemOnly.add(new ScoredMatch(hit, "去除公司后缀后的主体名匹配（需人工确认）"));
                case FUZZY -> {
                    if (hit.score() >= 70) {
                        fuzzyOnly.add(new ScoredMatch(hit, "模糊检索候选（不自动关联）"));
                    }
                }
            }
        }

        // 汇总最多 MAX_PERSISTED_CANDIDATES 个候选供人工审阅
        List<MbContributionItem.LabelCandidate> allCandidates = new ArrayList<>();
        appendCandidates(allCandidates, tier1Exact);
        appendCandidates(allCandidates, tier2LegalEquiv);
        appendCandidates(allCandidates, tier3StemOnly);
        appendCandidates(allCandidates, fuzzyOnly);
        res.setCandidates(allCandidates);

        // Tier 1：标点/大小写/Unicode 归一化精确命中（如 "ANYCOLOR, Inc." == "ANYCOLOR Inc."）
        if (tier1Exact.size() == 1 && tier2LegalEquiv.isEmpty()) {
            MusicBrainzClient.LabelMatch chosen = tier1Exact.get(0).match();
            if (!"bootleg production".equalsIgnoreCase(chosen.type())) {
                bindResolved(res, chosen, rawLabel, hasCopyrightPrefix,
                    "通过归一化精确复用已有 MusicBrainz Label 实体（保留官方正式名称）");
                return res;
            }
        }
        if (tier1Exact.size() > 1) {
            // 仅当存在唯一 Original Production / Imprint 而其余明确为 Rights Society / Holding / Bootleg 时仍交由人工确认（保守防错绑）
            res.setStatus(MbContributionItem.LabelResolutionStatus.AMBIGUOUS);
            res.setRoleWarning(buildRoleWarning(rawLabel, hasCopyrightPrefix, null));
            res.setReason("MusicBrainz 存在多个归一化同名的 Label 候选，请人工核对类型与地区后选择正确 MBID");
            return res;
        }

        // Tier 2：仅法律形态缩写差异（例如 "Foo Incorporated" vs "Foo Inc."），且无竞争候选
        if (tier1Exact.isEmpty() && tier2LegalEquiv.size() == 1 && tier3StemOnly.isEmpty()) {
            MusicBrainzClient.LabelMatch chosen = tier2LegalEquiv.get(0).match();
            if (!"bootleg production".equalsIgnoreCase(chosen.type())) {
                bindResolved(res, chosen, rawLabel, hasCopyrightPrefix,
                    "通过公司法律形态等价匹配复用已有 MusicBrainz Label 实体（保留官方正式名称）");
                return res;
            }
        }

        // Tier 3（去公司后缀后的主体匹配）或模糊匹配：绝不强制自动关联，保留候选交由人工确认
        if (!allCandidates.isEmpty()) {
            res.setStatus(MbContributionItem.LabelResolutionStatus.AMBIGUOUS);
            res.setRoleWarning(buildRoleWarning(rawLabel, hasCopyrightPrefix, null));
            res.setReason(!tier3StemOnly.isEmpty()
                ? "检测到去除公司后缀后的近似厂牌候选，可能区分公司主体与发行厂牌，请人工确认是否关联"
                : "仅检索到模糊匹配厂牌候选，为避免错绑不同实体未自动关联，请人工确认");
            return res;
        }

        res.setStatus(MbContributionItem.LabelResolutionStatus.NOT_FOUND);
        res.setRoleWarning(buildRoleWarning(rawLabel, hasCopyrightPrefix, null));
        res.setReason("MusicBrainz 中未找到可靠匹配的已有 Label，提交前请人工核实避免重复建厂牌");
        return res;
    }

    private enum MatchTier {
        TIER1_PUNCT_EXACT,
        TIER2_LEGAL_FORM_EQUIV,
        TIER3_CORE_STEM_ONLY,
        FUZZY
    }

    private record ScoredMatch(MusicBrainzClient.LabelMatch match, String reason) { }

    private static MatchTier classifyCandidate(MusicBrainzClient.LabelMatch hit,
                                               String targetPunctNorm,
                                               String targetLegalNorm,
                                               String targetCoreStem,
                                               boolean targetHasCorpAffix) {
        List<String> namesToCheck = new ArrayList<>();
        if (hit.name() != null) namesToCheck.add(hit.name());
        if (hit.aliases() != null) namesToCheck.addAll(hit.aliases());

        boolean legalMatch = false;
        boolean stemMatch = false;
        for (String candName : namesToCheck) {
            if (candName == null || candName.isBlank()) continue;
            String candPunct = normalizeForComparison(candName);
            if (!targetPunctNorm.isEmpty() && targetPunctNorm.equals(candPunct)) {
                return MatchTier.TIER1_PUNCT_EXACT;
            }
            String candLegal = normalizeLegalFormEquivalent(candName);
            if (!targetLegalNorm.isEmpty() && targetLegalNorm.equals(candLegal)) {
                legalMatch = true;
            }
            String candStem = stripCorporateAffixes(candName);
            if (isSpecificCoreStem(targetCoreStem)
                    && targetCoreStem.equals(candStem)
                    && (targetHasCorpAffix || hasCorporateAffix(candName))) {
                stemMatch = true;
            }
        }
        if (legalMatch) return MatchTier.TIER2_LEGAL_FORM_EQUIV;
        if (stemMatch) return MatchTier.TIER3_CORE_STEM_ONLY;
        return MatchTier.FUZZY;
    }

    private static void bindResolved(MbContributionItem.LabelResolution res,
                                     MusicBrainzClient.LabelMatch chosen,
                                     String rawLabel,
                                     boolean hasCopyrightPrefix,
                                     String reason) {
        res.setStatus(MbContributionItem.LabelResolutionStatus.RESOLVED);
        res.setSelectedMbid(chosen.mbid());
        // 严格保留 MusicBrainz 官方实体正式名称，绝不改写
        res.setCanonicalName(chosen.name());
        res.setType(chosen.type());
        res.setCountry(chosen.country());
        res.setDisambiguation(chosen.disambiguation());
        res.setRoleWarning(buildRoleWarning(rawLabel, hasCopyrightPrefix, chosen.type()));
        res.setReason(reason);
    }

    private static void appendCandidates(List<MbContributionItem.LabelCandidate> target, List<ScoredMatch> matches) {
        for (ScoredMatch sm : matches) {
            if (target.size() >= MAX_PERSISTED_CANDIDATES) break;
            MusicBrainzClient.LabelMatch m = sm.match();
            MbContributionItem.LabelCandidate c = new MbContributionItem.LabelCandidate();
            c.setMbid(m.mbid());
            c.setName(m.name());
            c.setSortName(m.sortName());
            c.setType(m.type());
            c.setCountry(m.country());
            c.setDisambiguation(m.disambiguation());
            c.setLabelCode(m.labelCode());
            c.setScore(m.score());
            c.setMatchReason(sm.reason());
            target.add(c);
        }
    }

    /** 构造用于 Lucene OR 检索的名称变体（原文、去标点变体、去公司后缀主体）。 */
    static List<String> buildSearchVariants(String cleanBase) {
        LinkedHashSet<String> variants = new LinkedHashSet<>();
        if (cleanBase == null || cleanBase.isBlank()) {
            return List.of();
        }
        String trimmed = cleanBase.trim();
        variants.add(trimmed);

        String noPunct = MULTI_SPACE.matcher(PUNCT_TO_SPACE.matcher(
            Normalizer.normalize(trimmed, Normalizer.Form.NFKC)).replaceAll(" ")).replaceAll(" ").trim();
        if (!noPunct.isEmpty()) {
            variants.add(noPunct);
        }
        String stem = stripCorporateAffixesPreserveCase(trimmed);
        if (isSpecificCoreStem(normalizeForComparison(stem))) {
            variants.add(stem);
        }
        return new ArrayList<>(variants);
    }

    /** Unicode NFKC + 小写 + 标点/空白归一化（仅用于比较，不得用于展示或覆盖实体正式名）。 */
    public static String normalizeForComparison(String raw) {
        if (raw == null) return "";
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        String noPunct = PUNCT_TO_SPACE.matcher(nfkc).replaceAll(" ");
        return MULTI_SPACE.matcher(noPunct).replaceAll(" ").trim();
    }

    /** 统一企业法律形态缩写等价写法（如 Incorporated -> inc, Limited -> ltd, Co Ltd -> co ltd）。 */
    static String normalizeLegalFormEquivalent(String raw) {
        String base = normalizeForComparison(raw);
        if (base.isEmpty()) return "";
        Matcher m = LEGAL_FORM_TOKEN_END.matcher(base);
        if (!m.find()) {
            return base;
        }
        String token = m.group(1).toLowerCase(Locale.ROOT).replaceAll("\\s+", " ");
        String canonSuffix = switch (token) {
            case "incorporated", "inc" -> "inc";
            case "limited", "ltd" -> "ltd";
            case "corporation", "corp" -> "corp";
            case "company limited", "co ltd" -> "co ltd";
            case "k k", "kk" -> "kk";
            default -> token;
        };
        return (base.substring(0, m.start()) + canonSuffix).trim();
    }

    /** 去除首尾常见公司法后缀并归一化（仅用于候选召回与歧义提示，不用于直接自动强绑）。 */
    static String stripCorporateAffixes(String raw) {
        if (raw == null) return "";
        String stripped = stripCorporateAffixesPreserveCase(raw);
        return normalizeForComparison(stripped);
    }

    private static String stripCorporateAffixesPreserveCase(String raw) {
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim();
        String s = LEADING_CORP_PREFIX.matcher(nfkc).replaceFirst("").trim();
        String prev;
        do {
            prev = s;
            s = TRAILING_CORP_SUFFIX.matcher(s).replaceFirst("").trim();
            s = s.replaceAll("[,，、.。]+$", "").trim();
        } while (!s.equals(prev) && !s.isEmpty());
        return s;
    }

    static boolean hasCorporateAffix(String raw) {
        if (raw == null || raw.isBlank()) return false;
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).trim();
        return LEADING_CORP_PREFIX.matcher(nfkc).find() || TRAILING_CORP_SUFFIX.matcher(nfkc).find();
    }

    static boolean hasCopyrightPrefix(String raw) {
        if (raw == null || raw.isBlank()) return false;
        Matcher m = COPYRIGHT_PREFIX.matcher(raw.trim());
        return m.find() && m.end() > 0;
    }

    static String stripCopyrightPrefix(String raw) {
        if (raw == null) return "";
        return COPYRIGHT_PREFIX.matcher(raw.trim()).replaceFirst("").trim();
    }

    static String buildRoleWarning(String rawLabel, boolean hasCopyrightPrefix, String mbLabelType) {
        if (mbLabelType != null && !mbLabelType.isBlank()) {
            String lowerType = mbLabelType.trim().toLowerCase(Locale.ROOT);
            if (NON_IMPRINT_MB_TYPES.contains(lowerType)) {
                return "该 MusicBrainz 实体的类型为「" + mbLabelType
                    + "」（非发行厂牌 Imprint），请核实其是否为实际发行厂牌而非版权持有者、发行商或母公司。";
            }
        }
        if (hasCopyrightPrefix) {
            return "厂牌原文包含版权声明前缀（℗/©），请确认填写的是实际发行厂牌而非版权持有者或发行商。";
        }
        if (hasCorporateAffix(rawLabel)) {
            return "厂牌名称包含公司法律后缀，请核实其为实际发行厂牌而非版权持有者、发行商或艺人所属公司。";
        }
        return null;
    }

    private static boolean isSpecificCoreStem(String stem) {
        if (stem == null || stem.isEmpty()) return false;
        int cjkCount = 0;
        for (int i = 0; i < stem.length(); i++) {
            Character.UnicodeScript sc = Character.UnicodeScript.of(stem.charAt(i));
            if (sc == Character.UnicodeScript.HAN || sc == Character.UnicodeScript.HIRAGANA
                    || sc == Character.UnicodeScript.KATAKANA || sc == Character.UnicodeScript.HANGUL) {
                cjkCount++;
            }
        }
        return cjkCount >= 2 || stem.length() >= 3;
    }
}
