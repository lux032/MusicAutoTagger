package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.model.MbContributionItem;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MusicBrainz Release 提交前统一校验器。
 *
 * <p>集中检查：
 * <ol>
 *   <li>Release / Release Group / Artist / Label / Recording 实体关联状态；</li>
 *   <li>外部 URL 格式与 MusicBrainz Relationship Type 数值 ID 合法性；</li>
 *   <li>发行日期、地区范围、发行类型、媒介格式、条码合法性与防编造规则；</li>
 *   <li>曲目数量、碟位顺序、编号连续性、时长合理性及 Seed 表单字段传递完整性；</li>
 *   <li>重复实体（Case A / Case B / 重复厂牌 / 已有录音）与错误关联风险。</li>
 * </ol>
 *
 * <p>校验结果严格分为三档：{@link Severity#BLOCKING}（阻断性错误）、
 * {@link Severity#WARNING}（需人工确认的警告）与 {@link Severity#INFO}（普通提示）。
 * 本校验基于权威草稿与 Seeding 载荷执行，不依赖抓取 MusicBrainz Release Editor DOM 中可能处于隐藏状态的提示节点。
 */
public final class MusicBrainzPreSubmitValidator {

    public static final long DURATION_ROUNDING_TOLERANCE_MS = 2000L;
    public static final long DURATION_DISCREPANCY_WARN_MS = 5000L;

    private static final Set<String> VALID_PRIMARY_TYPES = Set.of("album", "single", "ep", "broadcast", "other");
    /** 仅允许用于数字发行地区证据统计的 Release 级数字分发关系类型（74/75/85/980）。 */
    private static final Set<Integer> DIGITAL_RELEASE_LINK_TYPES = Set.of(
        MusicBrainzUrlNormalizer.LINK_TYPE_PURCHASE_FOR_DOWNLOAD,
        MusicBrainzUrlNormalizer.LINK_TYPE_DOWNLOAD_FOR_FREE,
        MusicBrainzUrlNormalizer.LINK_TYPE_FREE_STREAMING,
        MusicBrainzUrlNormalizer.LINK_TYPE_STREAMING
    );
    /** MusicBrainz 合法发行地区代码集合（ISO 3166-1 alpha-2 + MB 特殊/历史区域码）。 */
    private static final Set<String> VALID_MB_COUNTRY_CODES = buildValidMbCountryCodes();
    private static final Set<String> KNOWN_MEDIA_FORMATS = Set.of(
        "digital media", "cd", "cd-r", "sacd", "shm-cd", "blu-spec cd", "blu-spec cd2", "hqcd", "uhqcd",
        "vinyl", "12\" vinyl", "7\" vinyl", "10\" vinyl", "cassette", "dvd", "blu-ray", "mini-cd", "minidisc"
    );
    private static final Pattern TRACK_FIELD = Pattern.compile("^mediums\\.(\\d+)\\.track\\.(\\d+)\\.(name|number|length|recording)$");
    private static final Pattern URL_FIELD = Pattern.compile("^urls\\.(\\d+)\\.url$");
    private static final Pattern URL_LINK_TYPE_FIELD = Pattern.compile("^urls\\.(\\d+)\\.link_type$");

    private static Set<String> buildValidMbCountryCodes() {
        Set<String> codes = new LinkedHashSet<>();
        for (String iso : Locale.getISOCountries()) {
            if (iso != null && iso.length() == 2) {
                codes.add(iso.toUpperCase(Locale.ROOT));
            }
        }
        // MusicBrainz 官方特殊区域码与历史区域码：XW (Worldwide), XE (Europe), XU ([Unknown]),
        // XC (Czechoslovakia), XG (East Germany), YU (Yugoslavia), SU (Soviet Union),
        // DD (East Germany), CS (Serbia and Montenegro), AN (Netherlands Antilles)
        codes.addAll(Set.of("XW", "XE", "XU", "XC", "XG", "YU", "SU", "DD", "CS", "AN"));
        return Set.copyOf(codes);
    }

    /** 校验给定代码是否为 MusicBrainz 支持的合法发行地区代码（ISO 3166-1 alpha-2 或 MB 特殊/历史码）。 */
    public static boolean isValidMusicBrainzCountryCode(String rawCountry) {
        String c = trimToNull(rawCountry);
        if (c == null) return false;
        return VALID_MB_COUNTRY_CODES.contains(c.toUpperCase(Locale.ROOT));
    }

    private MusicBrainzPreSubmitValidator() { }

    public enum Severity {
        /** 阻断性错误：必须修复后才允许生成/打开 Release Editor Seeding。 */
        BLOCKING,
        /** 人工确认警告：存在歧义、待确认实体或潜在风险，允许在人工审阅后继续提交。 */
        WARNING,
        /** 普通提示：自动归一化说明、已复用已有实体信息或建议补充项。 */
        INFO
    }

    public record ValidationIssue(
        Severity severity,
        String code,
        String field,
        String message
    ) { }

    public record ValidationReport(
        boolean validForSeed,
        int blockingCount,
        int warningCount,
        int infoCount,
        List<ValidationIssue> issues
    ) {
        public static ValidationReport of(List<ValidationIssue> issues) {
            List<ValidationIssue> safe = issues == null ? List.of() : List.copyOf(issues);
            int blocking = 0;
            int warning = 0;
            int info = 0;
            for (ValidationIssue issue : safe) {
                if (issue == null || issue.severity() == null) continue;
                switch (issue.severity()) {
                    case BLOCKING -> blocking++;
                    case WARNING -> warning++;
                    case INFO -> info++;
                }
            }
            return new ValidationReport(blocking == 0, blocking, warning, info, safe);
        }

        public List<String> warningMessages() {
            List<String> out = new ArrayList<>();
            for (ValidationIssue issue : issues) {
                if (issue != null && (issue.severity() == Severity.BLOCKING || issue.severity() == Severity.WARNING)) {
                    out.add(issue.message());
                }
            }
            return List.copyOf(out);
        }
    }

    /**
     * 对待回馈条目、归一化后的来源与生成的 Seeding 表单字段执行完整提交前校验。
     */
    public static ValidationReport validate(MbContributionItem item,
                                            List<MusicBrainzSeedBuilder.SeedField> emittedFields,
                                            List<MusicBrainzUrlNormalizer.NormalizedUrl> analyzedSources,
                                            int seedUrlCount,
                                            boolean hasUnattachedCatalogNumber) {
        List<ValidationIssue> issues = new ArrayList<>();
        if (item == null || item.getDraft() == null) {
            issues.add(new ValidationIssue(Severity.BLOCKING, "DRAFT_MISSING", "draft", "缺少发行草稿数据"));
            return ValidationReport.of(issues);
        }

        MbContributionItem.ReleaseDraft draft = item.getDraft();

        // 1. Release / Release Group 状态与重复风险校验
        validateReleaseAndGroup(item, draft, issues);

        // 2. Artist 实体关联校验
        validateArtists(draft, issues);

        // 3. Label 实体关联与角色区分校验
        validateLabels(draft, hasUnattachedCatalogNumber, issues);

        // 4. 发行日期、发行地区、发行类型、媒介格式、条码校验
        validateReleaseEventAndAttributes(draft, analyzedSources, issues);

        // 5. 曲目表、编号、时长合理性、Recording 去重与 Seed 字段传递完整性校验
        validateTracksAndRecordings(draft, emittedFields, issues);

        // 6. 外部 URL 与 Relationship Type 合法性校验
        validateUrls(draft, analyzedSources, emittedFields, seedUrlCount, issues);

        // 7. 跨数据源冲突提示
        if (draft.getConflictNotes() != null) {
            for (MbContributionItem.FieldConflictNote note : draft.getConflictNotes()) {
                if (note == null || blank(note.getSummary())) continue;
                String msg = note.getSummary().trim();
                if (!blank(note.getAdoptedValue())) {
                    msg += "（当前采用：" + note.getAdoptedValue().trim() + "）";
                }
                issues.add(new ValidationIssue(Severity.WARNING, "SOURCE_CONFLICT",
                    blank(note.getField()) ? "sources" : note.getField().trim(), msg));
            }
        }

        return ValidationReport.of(issues);
    }

    private static void validateReleaseAndGroup(MbContributionItem item,
                                                MbContributionItem.ReleaseDraft draft,
                                                List<ValidationIssue> issues) {
        if (item.getCheckCase() == MbContributionItem.CheckCase.EXISTING_RELEASE
                || item.getStatus() == MbContributionItem.Status.EXISTING_MATCH) {
            issues.add(new ValidationIssue(Severity.BLOCKING, "EXISTING_RELEASE_DUPLICATE", "release",
                "MusicBrainz 已存在精确匹配的 Release，禁止重复新建；请直接关联已有 Release 并回填本地标签。"));
        }
        if (blank(draft.getTitle())) {
            issues.add(new ValidationIssue(Severity.BLOCKING, "TITLE_MISSING", "title", "缺少发行标题（name）。"));
        }
        if (item.getCheckCase() == MbContributionItem.CheckCase.MISSING_EDITION) {
            String rgMbid = item.getMatchedReleaseGroupId();
            if (item.isUseExistingReleaseGroup()) {
                if (MusicBrainzArtistCache.normalizeValidMbid(rgMbid) == null) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "RELEASE_GROUP_MBID_INVALID", "release_group",
                        "待挂入的既有 Release Group MBID 格式非法：" + rgMbid));
                } else {
                    issues.add(new ValidationIssue(Severity.INFO, "RELEASE_GROUP_REUSED", "release_group",
                        "将挂入已有 Release Group（" + rgMbid + "），避免创建重复专辑组。"));
                }
            } else {
                issues.add(new ValidationIssue(Severity.WARNING, "RELEASE_GROUP_DUPLICATE_RISK", "release_group",
                    "预检已命中同名同艺人 Release Group，但当前选择「新建 Release Group」，提交前请确认确实不是同一专辑的不同版本。"));
            }
        }
    }

    private static void validateArtists(MbContributionItem.ReleaseDraft draft, List<ValidationIssue> issues) {
        List<String> albumArtists = resolveArtistsList(draft.getAlbumArtists(), draft.getAlbumArtist());
        if (albumArtists.isEmpty()) {
            issues.add(new ValidationIssue(Severity.BLOCKING, "ALBUM_ARTIST_MISSING", "artist_credit",
                "缺少专辑艺人（artist_credit）。"));
            return;
        }
        Map<String, MbContributionItem.EntityMbidRef> mbids = draft.getEntityMbids();
        Map<String, com.lux032.musicautotagger.model.ReviewItem.EntityMbidResolution> resolutions =
            draft.getEntityMbidResolutions();

        int unboundAlbumArtists = 0;
        for (String name : albumArtists) {
            if (AlbumArtistPolicy.VARIOUS_ARTISTS.equalsIgnoreCase(name)) continue;
            String key = MusicBrainzArtistCache.normalizePersonKey(name);
            MbContributionItem.EntityMbidRef ref = mbids == null ? null : mbids.get(key);
            if (ref != null && !blank(ref.getMbid())) {
                if (MusicBrainzArtistCache.normalizeValidMbid(ref.getMbid()) == null) {
                    unboundAlbumArtists++;
                    issues.add(new ValidationIssue(Severity.WARNING, "ARTIST_MBID_IGNORED_INVALID", "artist_credit",
                        "专辑艺人「" + name + "」原绑定的 Artist MBID 格式无效，已自动忽略并降级为名称预填，请人工确认实体。"));
                }
            } else {
                unboundAlbumArtists++;
                com.lux032.musicautotagger.model.ReviewItem.EntityMbidResolution res =
                    resolutions == null ? null : resolutions.get(key);
                if (res != null && res.getStatus() == com.lux032.musicautotagger.model.ReviewItem.EntityMbidStatus.AMBIGUOUS) {
                    issues.add(new ValidationIssue(Severity.WARNING, "ARTIST_MBID_AMBIGUOUS", "artist_credit",
                        "专辑艺人「" + name + "」在 MusicBrainz 存在多个同名候选，请人工确认实体以避免错绑。"));
                }
            }
        }
        if (unboundAlbumArtists > 0) {
            issues.add(new ValidationIssue(Severity.WARNING, "ARTIST_MBID_UNBOUND", "artist_credit",
                "有 " + unboundAlbumArtists + " 位专辑艺人尚未绑定已核验的 Artist MBID，提交前请在 Release Editor 中确认关联既有艺人。"));
        }
    }

    private static void validateLabels(MbContributionItem.ReleaseDraft draft,
                                       boolean hasUnattachedCatalogNumber,
                                       List<ValidationIssue> issues) {
        List<String> labels = MusicBrainzSeedBuilder.splitCompositeLabels(draft.getLabel());
        List<MbContributionItem.LabelResolution> resolutions = draft.getLabelResolutions();
        Map<String, MbContributionItem.LabelResolution> resByKey = new LinkedHashMap<>();
        if (resolutions != null) {
            for (MbContributionItem.LabelResolution lr : resolutions) {
                if (lr != null && !blank(lr.getRawName())) {
                    resByKey.putIfAbsent(MusicBrainzLabelResolver.normalizeForComparison(lr.getRawName()), lr);
                }
            }
        }

        for (String labelName : labels) {
            MbContributionItem.LabelResolution res = resByKey.get(MusicBrainzLabelResolver.normalizeForComparison(labelName));
            if (res == null) {
                issues.add(new ValidationIssue(Severity.WARNING, "LABEL_MBID_UNRESOLVED", "label",
                    "厂牌「" + labelName + "」尚未完成 MusicBrainz Label 实体匹配，提交前请核实已有厂牌 MBID，避免创建重复厂牌。"));
                String roleWarn = MusicBrainzLabelResolver.buildRoleWarning(
                    labelName, MusicBrainzLabelResolver.hasCopyrightPrefix(labelName), null);
                if (roleWarn != null) {
                    issues.add(new ValidationIssue(Severity.WARNING, "LABEL_ROLE_CHECK", "label",
                        "厂牌「" + labelName + "」：" + roleWarn));
                }
                continue;
            }
            if (!blank(res.getSelectedMbid()) && MusicBrainzArtistCache.normalizeValidMbid(res.getSelectedMbid()) == null) {
                issues.add(new ValidationIssue(Severity.BLOCKING, "LABEL_MBID_INVALID", "label",
                    "厂牌「" + labelName + "」绑定的 Label MBID 格式非法：" + res.getSelectedMbid()));
                continue;
            }
            if (res.getStatus() == MbContributionItem.LabelResolutionStatus.RESOLVED
                    && MusicBrainzArtistCache.normalizeValidMbid(res.getSelectedMbid()) != null) {
                String canonical = blank(res.getCanonicalName()) ? labelName : res.getCanonicalName();
                issues.add(new ValidationIssue(Severity.INFO, "LABEL_MBID_REUSED", "label",
                    "厂牌「" + labelName + "」已复用 MusicBrainz 既有厂牌「" + canonical + "」（" + res.getSelectedMbid() + "）。"));
            } else if (res.getStatus() == MbContributionItem.LabelResolutionStatus.AMBIGUOUS) {
                int candCount = res.getCandidates() == null ? 0 : res.getCandidates().size();
                issues.add(new ValidationIssue(Severity.WARNING, "LABEL_MBID_AMBIGUOUS", "label",
                    "厂牌「" + labelName + "」存在 " + candCount + " 个 MusicBrainz 近似/同名候选，未自动强绑；请在下方人工确认或核实，避免创建重复 Label。"));
            } else if (res.getStatus() == MbContributionItem.LabelResolutionStatus.SKIPPED) {
                issues.add(new ValidationIssue(Severity.WARNING, "LABEL_MBID_SKIPPED", "label",
                    "厂牌「" + labelName + "」因查询异常、离线或检索预算限制跳过了 MusicBrainz 实体检索，提交前请人工搜索核实既有厂牌，避免创建重复 Label。"));
            } else {
                issues.add(new ValidationIssue(Severity.WARNING, "LABEL_MBID_NOT_FOUND", "label",
                    "厂牌「" + labelName + "」未在 MusicBrainz 中找到精确匹配的已有实体，提交前请人工搜索核对拼写，避免创建重复 Label。"));
            }
            if (!blank(res.getRoleWarning())) {
                issues.add(new ValidationIssue(Severity.WARNING, "LABEL_ROLE_CHECK", "label",
                    "厂牌「" + labelName + "」：" + res.getRoleWarning()));
            }
        }
        if (hasUnattachedCatalogNumber) {
            issues.add(new ValidationIssue(Severity.WARNING, "MULTI_LABEL_CATALOG_NUMBER", "catalog_number",
                "检测到多厂牌拼接，已拆分厂牌并将目录号放入编辑说明，请在 Release Editor 中挂到对应厂牌。"));
        }
    }

    private static void validateReleaseEventAndAttributes(MbContributionItem.ReleaseDraft draft,
                                                          List<MusicBrainzUrlNormalizer.NormalizedUrl> analyzedSources,
                                                          List<ValidationIssue> issues) {
        // 1. 发行日期
        String rawDate = trimToNull(draft.getReleaseDate());
        if (rawDate == null) {
            issues.add(new ValidationIssue(Severity.WARNING, "RELEASE_DATE_MISSING", "release_date",
                "缺少可靠发行日期（已留空，未编造）；提交前请根据一手官方来源补充。"));
        } else {
            String normalized = MusicBrainzSeedBuilder.normalizeReleaseDate(rawDate);
            if (normalized == null) {
                issues.add(new ValidationIssue(Severity.BLOCKING, "RELEASE_DATE_INVALID", "release_date",
                    "发行日期格式或日历日期非法：「" + rawDate + "」（需合法 YYYY / YYYY-MM / YYYY-MM-DD）。"));
            } else if (!normalized.equals(rawDate)) {
                issues.add(new ValidationIssue(Severity.INFO, "RELEASE_DATE_NORMALIZED", "release_date",
                    "发行日期已从「" + rawDate + "」规范化为「" + normalized + "」。"));
            }
        }

        // 2. 发行地区（防凭国籍默认 JP、防凭两区断定 XW）
        String rawCountry = trimToNull(draft.getCountry());
        String mediaFormat = MusicBrainzSeedBuilder.normalizeMediaFormat(draft.getMediaFormat());
        boolean isDigital = "Digital Media".equalsIgnoreCase(mediaFormat);
        TerritoryEvidence territory = collectTerritoryEvidence(analyzedSources);

        if (rawCountry != null) {
            String upper = rawCountry.toUpperCase(Locale.ROOT);
            if (!isValidMusicBrainzCountryCode(upper)) {
                issues.add(new ValidationIssue(Severity.BLOCKING, "COUNTRY_INVALID", "country",
                    "发行地区代码非法：「" + rawCountry + "」（须为受支持的 ISO 3166-1 两位国家码或 MusicBrainz 特殊区域码如 XW/XE）。"));
            } else if (isDigital) {
                if ("XW".equals(upper)) {
                    if (territory.concreteCountries().size() < 3) {
                        String observed = territory.concreteCountries().isEmpty()
                            ? "无明确多国商店区域线索"
                            : String.join("/", territory.concreteCountries());
                        issues.add(new ValidationIssue(Severity.WARNING, "TERRITORY_XW_INSUFFICIENT_EVIDENCE", "country",
                            "当前数字发行标记为 Worldwide (XW)，但来源链接仅覆盖 " + territory.concreteCountries().size()
                                + " 个明确地区（" + observed + "）；不得仅凭少数两地区可用就断定为 Worldwide，请人工核实发行范围或留空。"));
                    }
                } else if ("JP".equals(upper)) {
                    boolean hasNonJpCountry = territory.concreteCountries().stream().anyMatch(c -> !"JP".equals(c));
                    if (hasNonJpCountry || territory.hasGlobalPlatform()) {
                        issues.add(new ValidationIssue(Severity.WARNING, "TERRITORY_JP_CONFLICTS_GLOBAL", "country",
                            "当前数字发行标记为 JP，但来源包含国际或非日区平台链接；请勿因艺人国籍或日区平台默认 JP，请核实实际发行范围。"));
                    } else {
                        issues.add(new ValidationIssue(Severity.WARNING, "TERRITORY_JP_UNCONFIRMED_DIGITAL", "country",
                            "当前数字发行标记为 JP 且仅观察到日区平台线索；请人工确认是否为日本独占数字发行，若无法确认建议留空。"));
                    }
                }
            }
        } else {
            issues.add(new ValidationIssue(Severity.INFO, "COUNTRY_OMITTED", "country",
                "发行地区当前留空（未在缺少可靠证据时编造），可在核实发行范围后于 Release Editor 中补充。"));
        }

        // 3. 发行类型
        String rawType = trimToNull(draft.getReleaseType());
        if (rawType != null && !VALID_PRIMARY_TYPES.contains(rawType.toLowerCase(Locale.ROOT))) {
            issues.add(new ValidationIssue(Severity.BLOCKING, "RELEASE_TYPE_INVALID", "release_type",
                "发行类型非法：「" + rawType + "」（仅支持 album / single / ep / broadcast / other）。"));
        }

        // 4. 媒介格式
        if (mediaFormat == null) {
            issues.add(new ValidationIssue(Severity.WARNING, "MEDIA_FORMAT_MISSING", "media_format",
                "未能可靠推断媒介格式（已留空，避免误将实体 CD 标为 Digital Media），请在提交前确认介质格式。"));
        } else if (!KNOWN_MEDIA_FORMATS.contains(mediaFormat.toLowerCase(Locale.ROOT))) {
            issues.add(new ValidationIssue(Severity.WARNING, "MEDIA_FORMAT_UNRECOGNIZED", "media_format",
                "媒介格式「" + mediaFormat + "」不在常见 MusicBrainz 介质白名单中，请确认 Release Editor 是否识别该名称。"));
        }

        // 5. 条码合法性 + GTIN/EAN/UPC 校验位
        String rawBarcode = trimToNull(draft.getBarcode());
        if (rawBarcode != null) {
            String digits = MusicBrainzClient.normalizeBarcodeDigits(rawBarcode);
            if (digits == null) {
                issues.add(new ValidationIssue(Severity.BLOCKING, "BARCODE_INVALID", "barcode",
                    "条码格式非法：「" + rawBarcode + "」（应为 8..14 位有效数字条码）。"));
            } else if ((digits.length() == 8 || digits.length() == 12 || digits.length() == 13 || digits.length() == 14)
                    && !isValidGtinCheckDigit(digits)) {
                issues.add(new ValidationIssue(Severity.WARNING, "BARCODE_CHECKSUM_MISMATCH", "barcode",
                    "条码「" + digits + "」未通过 GTIN/EAN/UPC 校验位验证，请核实条码是否存在录入错误。"));
            }
        }
    }

    private static void validateTracksAndRecordings(MbContributionItem.ReleaseDraft draft,
                                                    List<MusicBrainzSeedBuilder.SeedField> emittedFields,
                                                    List<ValidationIssue> issues) {
        List<MbContributionItem.ContributionTrack> tracks = draft.getTracks();
        if (tracks == null || tracks.isEmpty()) {
            issues.add(new ValidationIssue(Severity.BLOCKING, "TRACKLIST_EMPTY", "tracks", "曲目表为空，无法生成有效 Release。"));
            return;
        }

        Map<Integer, List<Integer>> trackNosByDisc = new LinkedHashMap<>();
        Set<String> seenPos = new LinkedHashSet<>();
        int missingDurationCount = 0;
        int localMatchedCount = 0;
        int localPlatformAgreedCount = 0;
        int needsRecordingReviewCount = 0;
        int skippedRecordingCheckCount = 0;
        int unverifiedFingerprintCount = 0;
        int autoReusedRecordingCount = 0;
        int durationDiscrepancyCount = 0;

        for (int i = 0; i < tracks.size(); i++) {
            MbContributionItem.ContributionTrack tr = tracks.get(i);
            if (tr == null) {
                issues.add(new ValidationIssue(Severity.BLOCKING, "TRACK_NULL", "tracks", "曲目列表包含空项。"));
                continue;
            }
            int disc = tr.getDiscNo() > 0 ? tr.getDiscNo() : 1;
            int trackNo = tr.getTrackNo();
            if (trackNo <= 0) {
                issues.add(new ValidationIssue(Severity.BLOCKING, "TRACK_NUMBER_INVALID", "tracks",
                    "第 " + (i + 1) + " 条曲目缺少合法正整数编号（trackNo=" + trackNo + "）。"));
            } else {
                String posKey = disc + ":" + trackNo;
                if (!seenPos.add(posKey)) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "TRACK_NUMBER_DUPLICATE", "tracks",
                        "检测到重复曲目编号：Disc " + disc + " Track " + trackNo + "。"));
                }
                trackNosByDisc.computeIfAbsent(disc, k -> new ArrayList<>()).add(trackNo);
            }
            if (blank(tr.getTitle())) {
                issues.add(new ValidationIssue(Severity.BLOCKING, "TRACK_TITLE_MISSING", "tracks",
                    "Disc " + disc + " Track " + (trackNo > 0 ? trackNo : (i + 1)) + " 缺少曲目标题。"));
            }
            if (!blank(tr.getLocalFilePath())) {
                localMatchedCount++;
            }
            long effectiveDur = tr.getDurationMs();
            if (effectiveDur <= 0) {
                missingDurationCount++;
            }
            if (tr.getDurationMs() > 0 && tr.getPlatformDurationMs() > 0
                    && "LOCAL_PRECISE".equalsIgnoreCase(tr.getDurationSource())) {
                long diff = Math.abs(tr.getDurationMs() - tr.getPlatformDurationMs());
                if (diff > DURATION_DISCREPANCY_WARN_MS) {
                    durationDiscrepancyCount++;
                    issues.add(new ValidationIssue(Severity.WARNING, "TRACK_DURATION_DISCREPANCY", "tracks",
                        String.format(Locale.ROOT,
                            "曲目 %d-%d「%s」本地实测时长（%.1fs）与平台标注时长（%.1fs）相差 %.1fs，请核实是否为不同版本或错轨。",
                            disc, trackNo, tr.getTitle(),
                            tr.getDurationMs() / 1000.0, tr.getPlatformDurationMs() / 1000.0, diff / 1000.0)));
                } else if (diff <= DURATION_ROUNDING_TOLERANCE_MS) {
                    localPlatformAgreedCount++;
                }
            }
            // Recording MBID 校验与去重候选/跳过状态提示
            if (!blank(tr.getExistingRecordingId())) {
                if (MusicBrainzArtistCache.normalizeValidMbid(tr.getExistingRecordingId()) == null) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "RECORDING_MBID_INVALID", "tracks",
                        "曲目 " + disc + "-" + trackNo + " 绑定的 Recording MBID 非法：" + tr.getExistingRecordingId()));
                } else if (MusicBrainzSeedBuilder.seedableRecordingMbid(tr) == null) {
                    unverifiedFingerprintCount++;
                } else {
                    autoReusedRecordingCount++;
                }
            } else if (tr.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW
                    && tr.getRecordingCandidates() != null && !tr.getRecordingCandidates().isEmpty()) {
                needsRecordingReviewCount++;
            } else if (tr.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.SKIPPED) {
                skippedRecordingCheckCount++;
            }
        }

        // 检查同碟曲目编号连续性（缺号为阻断性错误，防止漏轨提交）
        for (Map.Entry<Integer, List<Integer>> e : trackNosByDisc.entrySet()) {
            List<Integer> nums = new ArrayList<>(e.getValue());
            nums.sort(Integer::compareTo);
            for (int k = 0; k < nums.size(); k++) {
                if (nums.get(k) != k + 1) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "TRACK_NUMBER_GAP", "tracks",
                        "Disc " + e.getKey() + " 曲目编号不连续（期望从 1 起连续递增），请核实并补全遗漏曲目或修正编号后再提交。"));
                    break;
                }
            }
        }

        if (localMatchedCount > 0 && localMatchedCount < tracks.size()) {
            issues.add(new ValidationIssue(Severity.WARNING, "PARTIAL_LOCAL_TRACK_COVERAGE", "tracks",
                String.format("本地已归档 %d/%d 首，已按官方完整 %d 首曲目表预填，仅对本地匹配曲目补强精准毫秒时长。",
                    localMatchedCount, tracks.size(), tracks.size())));
        }
        if (missingDurationCount > 0) {
            issues.add(new ValidationIssue(Severity.WARNING, "TRACK_DURATION_MISSING", "tracks",
                "有 " + missingDurationCount + " 首曲目缺少时长信息，建议在 Release Editor 中核实补全。"));
        }
        if (needsRecordingReviewCount > 0) {
            issues.add(new ValidationIssue(Severity.WARNING, "RECORDING_CANDIDATES_NEED_REVIEW", "recordings",
                "有 " + needsRecordingReviewCount + " 首曲目在 MusicBrainz 检索到疑似已有录音/先行配信候选，未自动强绑，请在草稿曲目表中人工审核确认是否复用。"));
        }
        if (unverifiedFingerprintCount > 0) {
            issues.add(new ValidationIssue(Severity.WARNING, "RECORDING_FINGERPRINT_UNVERIFIED", "recordings",
                "有 " + unverifiedFingerprintCount + " 首曲目的音频指纹 Recording 尚未通过 MusicBrainz 兼容性核验，已暂不自动预填，请先重检或人工确认。"));
        }
        if (skippedRecordingCheckCount > 0) {
            issues.add(new ValidationIssue(Severity.WARNING, "RECORDING_CHECK_SKIPPED", "recordings",
                "有 " + skippedRecordingCheckCount + " 首曲目因缺少 Artist MBID/ISRC、远端查询异常或超出单专辑预算而跳过了 Recording 去重预检，提交前请人工核查是否已有录音。"));
        }
        if (autoReusedRecordingCount > 0) {
            issues.add(new ValidationIssue(Severity.INFO, "RECORDING_MBID_REUSED", "recordings",
                "已有 " + autoReusedRecordingCount + " 首曲目绑定经核验或人工确认的既有 Recording MBID。"));
        }
        if (durationDiscrepancyCount == 0 && localPlatformAgreedCount > 0) {
            issues.add(new ValidationIssue(Severity.INFO, "TRACK_DURATION_MEASURED", "tracks",
                "本地实测曲目时长与平台时长在合理取整误差（≤2s）内，已保留本地精确毫秒时长用于预填。"));
        }

        // 核验 Seed 表单字段传递完整性（逐碟逐轨比对 key 与 value，杜绝重复键、漏传或错位）
        if (emittedFields != null) {
            Map<String, String> expectedTrackFields = buildExpectedTrackFieldMap(tracks);
            Map<String, String> emittedTrackFields = new LinkedHashMap<>();
            boolean hasDuplicateTrackField = false;
            for (MusicBrainzSeedBuilder.SeedField f : emittedFields) {
                if (f == null || f.name() == null) continue;
                if (TRACK_FIELD.matcher(f.name()).matches()) {
                    if (emittedTrackFields.putIfAbsent(f.name(), f.value()) != null) {
                        hasDuplicateTrackField = true;
                        issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_TRACK_FIELD_DUPLICATE", "tracks",
                            "Seeding 表单存在重复曲目字段键：" + f.name()));
                    }
                }
            }
            if (!hasDuplicateTrackField) {
                boolean trackMetaMismatch = false;
                boolean durationMismatch = false;
                for (Map.Entry<String, String> exp : expectedTrackFields.entrySet()) {
                    String actual = emittedTrackFields.get(exp.getKey());
                    if (!Objects.equals(exp.getValue(), actual)) {
                        if (exp.getKey().endsWith(".length")) {
                            durationMismatch = true;
                        } else {
                            trackMetaMismatch = true;
                        }
                    }
                }
                for (String actualKey : emittedTrackFields.keySet()) {
                    if (!expectedTrackFields.containsKey(actualKey)) {
                        if (actualKey.endsWith(".length")) {
                            durationMismatch = true;
                        } else {
                            trackMetaMismatch = true;
                        }
                    }
                }
                if (trackMetaMismatch) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_TRACK_TRANSMISSION_LOSS", "tracks",
                        "Seeding 表单曲目名称、编号或 Recording 绑定与草稿存在丢失、多余或错位。"));
                }
                if (durationMismatch) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_DURATION_TRANSMISSION_LOSS", "tracks",
                        "Seeding 表单曲目时长与草稿存在丢失、多余或错位。"));
                }
            }
        }
    }

    private static Map<String, String> buildExpectedTrackFieldMap(List<MbContributionItem.ContributionTrack> rawTracks) {
        List<MbContributionItem.ContributionTrack> sorted = new ArrayList<>();
        for (MbContributionItem.ContributionTrack t : rawTracks) {
            if (t != null) sorted.add(t);
        }
        sorted.sort(Comparator.comparingInt((MbContributionItem.ContributionTrack t) -> Math.max(1, t.getDiscNo()))
            .thenComparingInt(MbContributionItem.ContributionTrack::getTrackNo));
        Map<Integer, List<MbContributionItem.ContributionTrack>> byDisc = new LinkedHashMap<>();
        for (MbContributionItem.ContributionTrack t : sorted) {
            int disc = t.getDiscNo() > 0 ? t.getDiscNo() : 1;
            byDisc.computeIfAbsent(disc, k -> new ArrayList<>()).add(t);
        }
        Map<String, String> expected = new LinkedHashMap<>();
        int mediumIdx = 0;
        for (List<MbContributionItem.ContributionTrack> discTracks : byDisc.values()) {
            for (int tIdx = 0; tIdx < discTracks.size(); tIdx++) {
                MbContributionItem.ContributionTrack tr = discTracks.get(tIdx);
                String prefix = "mediums." + mediumIdx + ".track." + tIdx;
                String title = trimToNull(tr.getTitle());
                expected.put(prefix + ".name", title != null ? title : ("Track " + (tIdx + 1)));
                int pos = tr.getTrackNo() > 0 ? tr.getTrackNo() : (tIdx + 1);
                expected.put(prefix + ".number", String.valueOf(pos));
                if (tr.getDurationMs() > 0) {
                    expected.put(prefix + ".length", String.valueOf(tr.getDurationMs()));
                }
                String recMbid = MusicBrainzSeedBuilder.seedableRecordingMbid(tr);
                if (recMbid != null) {
                    expected.put(prefix + ".recording", recMbid);
                }
            }
            mediumIdx++;
        }
        return expected;
    }

    private static void validateUrls(MbContributionItem.ReleaseDraft draft,
                                     List<MusicBrainzUrlNormalizer.NormalizedUrl> analyzedSources,
                                     List<MusicBrainzSeedBuilder.SeedField> emittedFields,
                                     int seedUrlCount,
                                     List<ValidationIssue> issues) {
        int unwrappedCount = 0;
        int droppedInvalidCount = 0;
        int usableSources = 0;
        if (analyzedSources != null) {
            for (MusicBrainzUrlNormalizer.NormalizedUrl nu : analyzedSources) {
                if (nu == null) continue;
                if (nu.unwrappedRedirect() && nu.isUsableSourceReference()) {
                    unwrappedCount++;
                }
                if (nu.classification() == MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY) {
                    droppedInvalidCount++;
                } else if (nu.isUsableSourceReference()) {
                    usableSources++;
                }
            }
        }
        if (unwrappedCount > 0) {
            issues.add(new ValidationIssue(Severity.INFO, "URLS_REDIRECT_UNWRAPPED", "urls",
                "已自动安全解包并归一化 " + unwrappedCount + " 条平台跳转链接。"));
        }
        if (droppedInvalidCount > 0) {
            issues.add(new ValidationIssue(Severity.INFO, "URLS_INVALID_REMOVED", "urls",
                "已自动移除 " + droppedInvalidCount + " 条无效或纯中间跳转链接。"));
        }
        if (usableSources == 0) {
            issues.add(new ValidationIssue(Severity.WARNING, "SOURCES_MISSING", "urls",
                "当前没有勾选可公开访问的一手来源链接，建议在 MusicBrainz 编辑说明中补充出处。"));
        } else if (seedUrlCount == 0) {
            issues.add(new ValidationIssue(Severity.WARNING, "RELEASE_EXTERNAL_URLS_EMPTY", "urls",
                "未匹配到可直接挂载到 Release 的外部商店/流媒体/数据库链接（来源仅保留在 Edit Note 中）。"));
        }

        // 核验所有输出到 Seeding 载荷中的 urls.z.url 与 urls.z.link_type 成对一致、无重复且符合平台映射规则
        if (emittedFields != null) {
            Map<Integer, String> urlByIndex = new LinkedHashMap<>();
            Map<Integer, String> linkTypeByIndex = new LinkedHashMap<>();
            for (MusicBrainzSeedBuilder.SeedField f : emittedFields) {
                if (f == null || f.name() == null) continue;
                Matcher um = URL_FIELD.matcher(f.name());
                if (um.matches()) {
                    int idx = Integer.parseInt(um.group(1));
                    if (urlByIndex.putIfAbsent(idx, f.value()) != null) {
                        issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_DUPLICATE", "urls",
                            "检测到重复外部 URL 字段键：" + f.name()));
                    }
                    continue;
                }
                Matcher lm = URL_LINK_TYPE_FIELD.matcher(f.name());
                if (lm.matches()) {
                    int idx = Integer.parseInt(lm.group(1));
                    if (linkTypeByIndex.putIfAbsent(idx, f.value()) != null) {
                        issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_LINK_TYPE_INVALID", "urls",
                            "检测到重复 Relationship Type 字段键：" + f.name()));
                    }
                }
            }
            for (Integer ltIdx : linkTypeByIndex.keySet()) {
                if (!urlByIndex.containsKey(ltIdx)) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_LINK_TYPE_INVALID", "urls",
                        "存在缺少对应 URL 的孤立 Relationship Type 字段：urls." + ltIdx + ".link_type"));
                }
            }
            Set<String> seenUrls = new LinkedHashSet<>();
            String artistHint = draft == null ? null : draft.getAlbumArtist();
            for (Map.Entry<Integer, String> e : urlByIndex.entrySet()) {
                String url = e.getValue();
                if (!MusicBrainzUrlNormalizer.isSafePublicHttpUrl(url)) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_INVALID", "urls",
                        "输出了非法的外部 URL：" + url));
                }
                if (!seenUrls.add(url)) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_DUPLICATE", "urls",
                        "检测到重复外部 URL：" + url));
                }
                String lt = linkTypeByIndex.get(e.getKey());
                if (blank(lt)) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_LINK_TYPE_INVALID", "urls",
                        "外部链接缺少对应的 MusicBrainz Relationship Type ID：" + url));
                    continue;
                }
                int id;
                try {
                    id = Integer.parseInt(lt);
                } catch (NumberFormatException ex) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_LINK_TYPE_INVALID", "urls",
                        "外部链接对应的 MusicBrainz Relationship Type ID 非数字：" + lt));
                    continue;
                }
                if (!MusicBrainzUrlNormalizer.VALID_RELEASE_URL_LINK_TYPES.contains(id)) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_LINK_TYPE_INVALID", "urls",
                        "外部链接对应的 MusicBrainz Relationship Type ID 无效：" + lt));
                    continue;
                }
                MusicBrainzUrlNormalizer.NormalizedUrl expected = MusicBrainzUrlNormalizer.normalize(url, artistHint);
                if (!expected.isSeedableExternalUrl() || !Objects.equals(expected.linkTypeId(), id)) {
                    issues.add(new ValidationIssue(Severity.BLOCKING, "SEED_URL_LINK_TYPE_INVALID", "urls",
                        "外部链接「" + url + "」的 Relationship Type ID（" + id + "）与平台规范映射不匹配。"));
                }
            }
        }
    }

    private record TerritoryEvidence(Set<String> concreteCountries, boolean hasGlobalPlatform) { }

    /** 仅统计 Release 级数字分发链接（74/75/85/980）中显式观测到的地区信号，排除单轨/艺人页、实体邮购与默认推断地区。 */
    private static TerritoryEvidence collectTerritoryEvidence(List<MusicBrainzUrlNormalizer.NormalizedUrl> analyzed) {
        Set<String> countries = new LinkedHashSet<>();
        boolean global = false;
        if (analyzed != null) {
            for (MusicBrainzUrlNormalizer.NormalizedUrl nu : analyzed) {
                if (nu == null || !nu.isSeedableExternalUrl() || nu.inferredTerritory()) continue;
                if (!DIGITAL_RELEASE_LINK_TYPES.contains(nu.linkTypeId())) continue;
                String sig = nu.territorySignal();
                if (sig == null || sig.isBlank()) continue;
                if (MusicBrainzUrlNormalizer.TERRITORY_GLOBAL_PLATFORM.equals(sig)) {
                    global = true;
                } else if (isValidMusicBrainzCountryCode(sig)) {
                    countries.add(sig.toUpperCase(Locale.ROOT));
                }
            }
        }
        return new TerritoryEvidence(countries, global);
    }

    /** 标准 GTIN-8 / UPC-A (12) / EAN-13 / GTIN-14 校验位算法。 */
    public static boolean isValidGtinCheckDigit(String digits) {
        if (digits == null || !digits.matches("^\\d{8}|\\d{12}|\\d{13}|\\d{14}$")) {
            return false;
        }
        int sum = 0;
        int len = digits.length();
        for (int i = 0; i < len - 1; i++) {
            int d = digits.charAt(len - 2 - i) - '0';
            sum += (i % 2 == 0) ? (d * 3) : d;
        }
        int check = (10 - (sum % 10)) % 10;
        return check == (digits.charAt(len - 1) - '0');
    }

    private static List<String> resolveArtistsList(List<String> structured, String display) {
        List<String> clean = new ArrayList<>();
        if (structured != null) {
            for (String s : structured) {
                String t = trimToNull(s);
                if (t != null) clean.add(t);
            }
        }
        if (clean.isEmpty()) {
            String d = trimToNull(display);
            if (d != null) clean.add(d);
        }
        return clean;
    }

    private static boolean blank(String s) {
        return s == null || s.isBlank();
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
