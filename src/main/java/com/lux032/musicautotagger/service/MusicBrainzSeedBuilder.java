package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.util.TrackVersionSuffixSupport;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MusicBrainz 官方 Release Editor Seeding（{@code POST https://musicbrainz.org/release/add}）表单载荷构造器。
 *
 * <p>严格遵循官方文档与 {@code metabrainz/musicbrainz-server} 参数规范：
 * {@code name}、{@code comment}、{@code release_group}、{@code type}、{@code status}、{@code packaging}、
 * {@code language}、{@code script}、{@code barcode}、{@code events.0.*}、{@code labels.i.mbid/name/catalog_number}、
 * {@code artist_credit.names.i.*}、{@code mediums.m.format}、{@code mediums.m.track.t.*}、
 * {@code urls.u.url}、{@code urls.u.link_type}、{@code edit_note}。
 */
public final class MusicBrainzSeedBuilder {

    public static final String RELEASE_ADD_URL = "https://musicbrainz.org/release/add";
    private static final int MAX_SEED_URLS = 10;
    private static final int MAX_EDIT_NOTE_SOURCES = 25;
    private static final Pattern ISO_DATE = Pattern.compile("^(\\d{4})(?:-(\\d{1,2})(?:-(\\d{1,2}))?)?$");
    private static final Pattern DELIMITED_DATE = Pattern.compile("^(\\d{4})[/.](\\d{1,2})(?:[/.](\\d{1,2}))?$");
    private static final Pattern CJK_DATE = Pattern.compile("^(\\d{4})年(?:(\\d{1,2})月(?:(\\d{1,2})日?)?)?$");
    private static final Pattern STRICT_ISO_TIMESTAMP = Pattern.compile(
        "^(\\d{4}-\\d{2}-\\d{2})[T ](\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,9})?)?)(Z|[+-]\\d{2}:?\\d{2})?$");
    private static final Set<String> VALID_PRIMARY_TYPES = Set.of("album", "single", "ep", "broadcast", "other");
    private static final Pattern GENERIC_FORMAT_DISAMBIGUATION = Pattern.compile(
        "(?i)^(?:(?:japanese|english|korean|chinese|mandarin|cantonese|taiwanese|hong\\s+kong|us|uk|jp|kr|cn|eu|global|worldwide|international|domestic|overseas)\\s+){0,2}"
            + "(?:(?:digital|web|streaming|download|cd|vinyl|lp|cassette)\\s+){0,2}"
            + "(?:single|ep|mini[-\\s]?album|album|release|edition)$");
    private static final Pattern COMPOSITE_LABEL_SPLIT = Pattern.compile("\\s+[/|]\\s+");

    private MusicBrainzSeedBuilder() { }

    public record SeedField(String name, String value) { }

    public record SeedPayload(
        boolean seedable,
        String blockedReason,
        String actionUrl,
        List<SeedField> fields,
        String editNote,
        List<String> warnings,
        MusicBrainzPreSubmitValidator.ValidationReport validation
    ) {
        public SeedPayload(boolean seedable,
                           String blockedReason,
                           String actionUrl,
                           List<SeedField> fields,
                           String editNote,
                           List<String> warnings) {
            this(seedable, blockedReason, actionUrl, fields, editNote, warnings,
                MusicBrainzPreSubmitValidator.ValidationReport.of(List.of()));
        }
    }

    public static SeedPayload build(MbContributionItem item) {
        if (item == null || item.getDraft() == null) {
            return blocked("mb.contribution.seed.missing.draft",
                List.of(new MusicBrainzPreSubmitValidator.ValidationIssue(
                    MusicBrainzPreSubmitValidator.Severity.BLOCKING, "DRAFT_MISSING", "draft", "缺少发行草稿数据")));
        }
        if (item.isTerminal()) {
            return blocked("mb.contribution.seed.terminal", List.of());
        }
        if (item.getCheckCase() == MbContributionItem.CheckCase.EXISTING_RELEASE
                || item.getStatus() == MbContributionItem.Status.EXISTING_MATCH) {
            return blocked("mb.contribution.seed.existing.release",
                List.of(new MusicBrainzPreSubmitValidator.ValidationIssue(
                    MusicBrainzPreSubmitValidator.Severity.BLOCKING, "EXISTING_RELEASE_DUPLICATE", "release",
                    "MusicBrainz 已存在精确匹配的 Release，禁止重复新建；请直接关联并回填本地标签。")));
        }
        if (item.getStatus() == MbContributionItem.Status.LINKED) {
            return blocked("mb.contribution.seed.already.linked", List.of());
        }
        if (item.getStatus() == MbContributionItem.Status.CHECKING) {
            return blocked("mb.contribution.seed.checking", List.of());
        }
        if (item.getStatus() == MbContributionItem.Status.CHECK_FAILED
                || item.getCheckCase() == MbContributionItem.CheckCase.ERROR) {
            return blocked("mb.contribution.seed.check.failed", List.of());
        }
        if (item.getStatus() != MbContributionItem.Status.READY_TO_SEED
                || (item.getCheckCase() != MbContributionItem.CheckCase.MISSING_EDITION
                    && item.getCheckCase() != MbContributionItem.CheckCase.MISSING_RELEASE_GROUP)) {
            return blocked("mb.contribution.seed.not.eligible", List.of());
        }

        MbContributionItem.ReleaseDraft draft = item.getDraft();
        String ineligibleReason = MusicBrainzExistenceChecker.evaluateCaseDIneligibility(draft);
        if (ineligibleReason != null) {
            return blocked("mb.contribution.seed.not.eligible",
                List.of(new MusicBrainzPreSubmitValidator.ValidationIssue(
                    MusicBrainzPreSubmitValidator.Severity.BLOCKING, "CASE_D_INELIGIBLE", "draft", ineligibleReason)));
        }

        List<SeedField> fields = new ArrayList<>();

        addField(fields, "name", draft.getTitle());

        String rgMbid = (item.getCheckCase() == MbContributionItem.CheckCase.MISSING_EDITION
                && item.isUseExistingReleaseGroup())
            ? MusicBrainzArtistCache.normalizeValidMbid(item.getMatchedReleaseGroupId())
            : null;
        String seedComment = trimToNull(draft.getComment());
        // Case B（同组缺版本）即使未自动挂入已有 RG 也保留版本消歧；仅全新独立 RG 隐藏纯格式通用消歧词
        if (item.getCheckCase() != MbContributionItem.CheckCase.MISSING_EDITION
                && rgMbid == null
                && isGenericFormatDisambiguation(seedComment)) {
            seedComment = null;
        }
        addField(fields, "comment", seedComment);
        if (rgMbid != null) {
            addField(fields, "release_group", rgMbid);
        } else {
            String primaryType = normalizePrimaryType(draft.getReleaseType(), draft);
            if (primaryType != null) {
                addField(fields, "type", primaryType);
            }
        }

        addField(fields, "status", "official");
        String mediaFormat = normalizeMediaFormat(draft.getMediaFormat());
        if ("Digital Media".equalsIgnoreCase(mediaFormat)) {
            addField(fields, "packaging", "None");
        }

        String language = trimToNull(draft.getLanguage());
        String script = trimToNull(draft.getScript());
        if (language == null && script == null && shouldInferJapaneseReleaseLanguage(draft)) {
            language = "jpn";
            script = "Jpan";
        }
        addField(fields, "language", language);
        addField(fields, "script", script);

        String barcode = MusicBrainzClient.normalizeBarcodeDigits(draft.getBarcode());
        if (barcode != null) {
            addField(fields, "barcode", barcode);
        }

        // Release event (normalized date + country)
        appendReleaseEvent(fields, draft.getReleaseDate(), draft.getCountry());

        // Label(s) + catalog number：优先使用已核验/人工确认的 Label MBID（labels.i.mbid），避免创建重复厂牌
        List<String> labels = splitCompositeLabels(draft.getLabel());
        Map<String, MbContributionItem.LabelResolution> labelResByNorm = indexLabelResolutions(draft.getLabelResolutions());
        for (int lIdx = 0; lIdx < labels.size(); lIdx++) {
            String rawLabel = labels.get(lIdx);
            MbContributionItem.LabelResolution lr = labelResByNorm.get(
                MusicBrainzLabelResolver.normalizeForComparison(rawLabel));
            String labelMbid = (lr != null
                && (lr.getStatus() == MbContributionItem.LabelResolutionStatus.RESOLVED || lr.isManualOverride()))
                ? MusicBrainzArtistCache.normalizeValidMbid(lr.getSelectedMbid())
                : null;
            if (labelMbid != null) {
                addField(fields, "labels." + lIdx + ".mbid", labelMbid);
            } else {
                addField(fields, "labels." + lIdx + ".name", rawLabel);
            }
        }
        String unattachedCatalogNumber = null;
        if (labels.size() <= 1) {
            addField(fields, "labels.0.catalog_number", draft.getCatalogNumber());
        } else if (trimToNull(draft.getCatalogNumber()) != null) {
            unattachedCatalogNumber = draft.getCatalogNumber().trim();
        }

        // Release-level artist credit
        List<String> albumArtists = resolveArtistsList(draft.getAlbumArtists(), draft.getAlbumArtist());
        appendArtistCredit(fields, "artist_credit", albumArtists, draft.getAlbumArtist(), draft.getEntityMbids());

        // Mediums & full official tracklist
        List<MbContributionItem.ContributionTrack> tracks = draft.getTracks() == null
            ? List.of() : new ArrayList<>(draft.getTracks());
        tracks.sort(Comparator.comparingInt((MbContributionItem.ContributionTrack t) -> Math.max(1, t.getDiscNo()))
            .thenComparingInt(MbContributionItem.ContributionTrack::getTrackNo));

        Map<Integer, List<MbContributionItem.ContributionTrack>> byDisc = new LinkedHashMap<>();
        for (MbContributionItem.ContributionTrack t : tracks) {
            if (t == null) continue;
            int disc = t.getDiscNo() > 0 ? t.getDiscNo() : 1;
            byDisc.computeIfAbsent(disc, k -> new ArrayList<>()).add(t);
        }

        int localPreciseDurationCount = 0;
        int mediumIdx = 0;
        for (Map.Entry<Integer, List<MbContributionItem.ContributionTrack>> entry : byDisc.entrySet()) {
            String mediumPrefix = "mediums." + mediumIdx;
            if (mediaFormat != null) {
                addField(fields, mediumPrefix + ".format", mediaFormat);
            }
            List<MbContributionItem.ContributionTrack> discTracks = entry.getValue();
            for (int tIdx = 0; tIdx < discTracks.size(); tIdx++) {
                MbContributionItem.ContributionTrack tr = discTracks.get(tIdx);
                String trPrefix = mediumPrefix + ".track." + tIdx;
                String trTitle = trimToNull(tr.getTitle());
                addField(fields, trPrefix + ".name", trTitle != null ? trTitle : ("Track " + (tIdx + 1)));
                int pos = tr.getTrackNo() > 0 ? tr.getTrackNo() : (tIdx + 1);
                addField(fields, trPrefix + ".number", String.valueOf(pos));
                if (tr.getDurationMs() > 0) {
                    addField(fields, trPrefix + ".length", String.valueOf(tr.getDurationMs()));
                }
                if (tr.getLocalFilePath() != null && !tr.getLocalFilePath().isBlank()
                        && "LOCAL_PRECISE".equalsIgnoreCase(tr.getDurationSource())) {
                    localPreciseDurationCount++;
                }
                String recMbid = seedableRecordingMbid(tr);
                if (recMbid != null) {
                    addField(fields, trPrefix + ".recording", recMbid);
                }
                List<String> trackArtists = resolveArtistsList(tr.getArtists(), tr.getArtist());
                if (!trackArtists.isEmpty()) {
                    appendArtistCredit(fields, trPrefix + ".artist_credit", trackArtists, tr.getArtist(), draft.getEntityMbids());
                }
            }
            mediumIdx++;
        }

        // External authoritative URLs: 先归一化与按权威优先级排序去重，再把合法 Release-URL 连同经核验的 link_type 写入 urls.*
        SourceAnalysisResult sourceAnalysis = analyzeAndPrioritizeSources(draft.getSourceUrls(), draft.getAlbumArtist());
        int uIdx = 0;
        for (CanonicalSource src : sourceAnalysis.usableSources()) {
            if (!src.normalized().isSeedableExternalUrl()) {
                continue;
            }
            addField(fields, "urls." + uIdx + ".url", src.normalized().canonicalUrl());
            addField(fields, "urls." + uIdx + ".link_type", String.valueOf(src.normalized().linkTypeId()));
            uIdx++;
            if (uIdx >= MAX_SEED_URLS) {
                break;
            }
        }

        List<MbContributionItem.FieldConflictNote> effectiveConflicts = collectEffectiveConflictNotes(draft, tracks);
        String editNote = buildEditNote(
            sourceAnalysis.usableSources(),
            effectiveConflicts,
            localPreciseDurationCount,
            tracks.size(),
            unattachedCatalogNumber,
            draft.isDraftReviewedByUser());
        addField(fields, "edit_note", editNote);

        // 提交前统一校验（区分 BLOCKING / WARNING / INFO）
        MusicBrainzPreSubmitValidator.ValidationReport report = MusicBrainzPreSubmitValidator.validate(
            item, fields, sourceAnalysis.allAnalyzed(), uIdx, unattachedCatalogNumber != null);
        if (!report.validForSeed()) {
            return new SeedPayload(false, "mb.contribution.seed.validation.blocked", RELEASE_ADD_URL,
                List.of(), editNote, report.warningMessages(), report);
        }

        return new SeedPayload(true, null, RELEASE_ADD_URL, List.copyOf(fields), editNote,
            report.warningMessages(), report);
    }

    /** 仅当 Recording MBID 合法且不是未核验指纹或用户明确选择新建时才允许写入 mediums.m.track.t.recording。 */
    static String seedableRecordingMbid(MbContributionItem.ContributionTrack track) {
        if (track == null) return null;
        if (track.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_NEW) {
            return null;
        }
        String valid = MusicBrainzArtistCache.normalizeValidMbid(track.getExistingRecordingId());
        if (valid == null) return null;
        if ("FINGERPRINT".equalsIgnoreCase(track.getExistingRecordingSource())
                && track.getRecordingResolutionStatus() != MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED
                && track.getRecordingResolutionStatus() != MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED) {
            return null;
        }
        return valid;
    }

    private static List<MbContributionItem.FieldConflictNote> collectEffectiveConflictNotes(
            MbContributionItem.ReleaseDraft draft,
            List<MbContributionItem.ContributionTrack> sortedTracks) {
        List<MbContributionItem.FieldConflictNote> out = new ArrayList<>();
        Set<String> existingKeys = new LinkedHashSet<>();
        if (draft != null && draft.getConflictNotes() != null) {
            for (MbContributionItem.FieldConflictNote n : draft.getConflictNotes()) {
                if (n != null && trimToNull(n.getSummary()) != null) {
                    out.add(n);
                    existingKeys.add((n.getField() == null ? "" : n.getField().trim().toLowerCase(Locale.ROOT))
                        + "|" + n.getSummary().trim());
                }
            }
        }
        if (sortedTracks != null) {
            for (MbContributionItem.ContributionTrack tr : sortedTracks) {
                if (tr == null) continue;
                if (tr.getDurationMs() > 0 && tr.getPlatformDurationMs() > 0
                        && "LOCAL_PRECISE".equalsIgnoreCase(tr.getDurationSource())) {
                    long diff = Math.abs(tr.getDurationMs() - tr.getPlatformDurationMs());
                    if (diff > MusicBrainzPreSubmitValidator.DURATION_DISCREPANCY_WARN_MS) {
                        int disc = tr.getDiscNo() > 0 ? tr.getDiscNo() : 1;
                        String title = trimToNull(tr.getTitle()) != null ? tr.getTitle().trim() : ("Track " + tr.getTrackNo());
                        String field = "track." + disc + "-" + tr.getTrackNo() + ".duration";
                        String summary = String.format(Locale.ROOT,
                            "Track %d-%d \"%s\": local audio %.1fs vs platform %.1fs (diff %.1fs)",
                            disc, tr.getTrackNo(), title,
                            tr.getDurationMs() / 1000.0, tr.getPlatformDurationMs() / 1000.0, diff / 1000.0);
                        String key = field.toLowerCase(Locale.ROOT) + "|" + summary;
                        if (existingKeys.add(key)) {
                            MbContributionItem.FieldConflictNote note = new MbContributionItem.FieldConflictNote();
                            note.setField(field);
                            note.setSummary(summary);
                            note.setAdoptedValue(String.format(Locale.ROOT, "%.1fs (local audio)", tr.getDurationMs() / 1000.0));
                            note.setRationale("local audio measurement preserved; verify edition/track match before submitting");
                            out.add(note);
                        }
                    }
                }
            }
        }
        return out;
    }

    private static SeedPayload blocked(String reason, List<MusicBrainzPreSubmitValidator.ValidationIssue> issues) {
        List<MusicBrainzPreSubmitValidator.ValidationIssue> effective = new ArrayList<>();
        boolean hasBlocking = false;
        if (issues != null) {
            for (MusicBrainzPreSubmitValidator.ValidationIssue issue : issues) {
                if (issue != null) {
                    effective.add(issue);
                    if (issue.severity() == MusicBrainzPreSubmitValidator.Severity.BLOCKING) {
                        hasBlocking = true;
                    }
                }
            }
        }
        if (!hasBlocking) {
            effective.add(new MusicBrainzPreSubmitValidator.ValidationIssue(
                MusicBrainzPreSubmitValidator.Severity.BLOCKING,
                "SEED_BLOCKED",
                "status",
                reason != null ? reason : "mb.contribution.seed.not.eligible"));
        }
        MusicBrainzPreSubmitValidator.ValidationReport report = MusicBrainzPreSubmitValidator.ValidationReport.of(effective);
        return new SeedPayload(false, reason, RELEASE_ADD_URL, List.of(), "", report.warningMessages(), report);
    }

    private record CanonicalSource(MusicBrainzUrlNormalizer.NormalizedUrl normalized, String title, int originalIndex) { }

    private record SourceAnalysisResult(
        List<MusicBrainzUrlNormalizer.NormalizedUrl> allAnalyzed,
        List<CanonicalSource> usableSources
    ) { }

    /**
     * 规范化无歧义的发行日期格式为标准 ISO 部分/完整日期（{@code YYYY} / {@code YYYY-MM} / {@code YYYY-MM-DD}）
     * 并执行真实历法校验；无法无歧义解析或日历非法（如 2026-02-31）返回 {@code null}。
     */
    public static String normalizeReleaseDate(String rawDate) {
        String date = trimToNull(rawDate);
        if (date == null) return null;

        Matcher ts = STRICT_ISO_TIMESTAMP.matcher(date);
        if (ts.matches()) {
            String datePart = ts.group(1);
            String timePart = ts.group(2);
            String offsetPart = ts.group(3);
            try {
                LocalDate parsedDate;
                if (offsetPart != null && !offsetPart.isEmpty()) {
                    String normalizedOffset = offsetPart;
                    if (!"Z".equals(offsetPart) && offsetPart.length() == 5) {
                        normalizedOffset = offsetPart.substring(0, 3) + ":" + offsetPart.substring(3);
                    }
                    parsedDate = OffsetDateTime.parse(datePart + "T" + timePart + normalizedOffset).toLocalDate();
                } else {
                    parsedDate = LocalDateTime.parse(datePart + "T" + timePart).toLocalDate();
                }
                int year = parsedDate.getYear();
                if (year < 1000 || year > 2100) return null;
                return parsedDate.format(DateTimeFormatter.ISO_LOCAL_DATE);
            } catch (DateTimeException e) {
                return null;
            }
        }

        Matcher m = ISO_DATE.matcher(date);
        if (!m.matches()) {
            m = DELIMITED_DATE.matcher(date);
        }
        if (!m.matches()) {
            m = CJK_DATE.matcher(date);
        }
        if (!m.matches()) {
            return null;
        }
        int year = Integer.parseInt(m.group(1));
        if (year < 1000 || year > 2100) return null;
        if (m.group(2) == null) {
            return String.format(Locale.ROOT, "%04d", year);
        }
        int month = Integer.parseInt(m.group(2));
        if (month < 1 || month > 12) return null;
        if (m.group(3) == null) {
            return String.format(Locale.ROOT, "%04d-%02d", year, month);
        }
        int day = Integer.parseInt(m.group(3));
        try {
            LocalDate.of(year, month, day);
            return String.format(Locale.ROOT, "%04d-%02d-%02d", year, month, day);
        } catch (DateTimeException e) {
            return null;
        }
    }

    /** 校验真实历法日期（接受无歧义分隔符日期，拒绝如 2026-02-31 的非法日期）。 */
    public static boolean isValidPartialIsoDate(String rawDate) {
        String date = trimToNull(rawDate);
        if (date == null) return true;
        return normalizeReleaseDate(date) != null;
    }

    private static void appendReleaseEvent(List<SeedField> fields, String rawDate, String rawCountry) {
        String normalized = normalizeReleaseDate(rawDate);
        if (normalized != null) {
            Matcher m = ISO_DATE.matcher(normalized);
            if (m.matches()) {
                addField(fields, "events.0.date.year", m.group(1));
                if (m.group(2) != null) {
                    addField(fields, "events.0.date.month", String.valueOf(Integer.parseInt(m.group(2))));
                }
                if (m.group(3) != null) {
                    addField(fields, "events.0.date.day", String.valueOf(Integer.parseInt(m.group(3))));
                }
            }
        }
        String country = trimToNull(rawCountry);
        if (country != null) {
            String upper = country.toUpperCase(Locale.ROOT);
            if (MusicBrainzPreSubmitValidator.isValidMusicBrainzCountryCode(upper)) {
                addField(fields, "events.0.country", upper);
            }
        }
    }

    private static Map<String, MbContributionItem.LabelResolution> indexLabelResolutions(
            List<MbContributionItem.LabelResolution> resolutions) {
        Map<String, MbContributionItem.LabelResolution> map = new LinkedHashMap<>();
        if (resolutions == null) return map;
        for (MbContributionItem.LabelResolution lr : resolutions) {
            if (lr != null && lr.getRawName() != null && !lr.getRawName().isBlank()) {
                map.putIfAbsent(MusicBrainzLabelResolver.normalizeForComparison(lr.getRawName()), lr);
            }
        }
        return map;
    }

    private static void appendArtistCredit(List<SeedField> fields,
                                           String prefix,
                                           List<String> artists,
                                           String displayString,
                                           Map<String, MbContributionItem.EntityMbidRef> entityMbids) {
        if (artists == null || artists.isEmpty()) {
            return;
        }
        List<String> joinPhrases = inferJoinPhrases(artists, displayString);
        for (int i = 0; i < artists.size(); i++) {
            String name = trimToNull(artists.get(i));
            if (name == null) continue;
            String base = prefix + ".names." + i;
            String mbid = null;
            if (entityMbids != null) {
                MbContributionItem.EntityMbidRef ref = entityMbids.get(MusicBrainzArtistCache.normalizePersonKey(name));
                if (ref != null) {
                    mbid = MusicBrainzArtistCache.normalizeValidMbid(ref.getMbid());
                }
            }
            if (mbid != null) {
                addField(fields, base + ".mbid", mbid);
                addField(fields, base + ".name", name);
            } else {
                addField(fields, base + ".artist.name", name);
                addField(fields, base + ".name", name);
            }
            if (i < artists.size() - 1) {
                String jp = i < joinPhrases.size() ? joinPhrases.get(i) : ", ";
                // MusicBrainz join_phrase 必须保留前后空格（例如 ", "、" & "），严禁 trim
                if (jp != null && !jp.isEmpty()) {
                    fields.add(new SeedField(base + ".join_phrase", jp));
                }
            }
        }
    }

    static List<String> inferJoinPhrases(List<String> artists, String displayString) {
        if (artists == null || artists.size() <= 1) {
            return List.of();
        }
        int gaps = artists.size() - 1;
        List<String> inferred = new ArrayList<>(gaps);
        String display = trimToNull(displayString);
        if (display != null) {
            int cursor = 0;
            boolean ok = true;
            for (int i = 0; i < artists.size(); i++) {
                String name = artists.get(i);
                int idx = display.indexOf(name, cursor);
                if (idx < 0) {
                    ok = false;
                    break;
                }
                if (i > 0) {
                    String gap = display.substring(cursor, idx);
                    inferred.add(gap.isEmpty() ? ", " : gap);
                }
                cursor = idx + name.length();
            }
            if (ok && inferred.size() == gaps) {
                return inferred;
            }
        }
        List<String> fallback = new ArrayList<>(gaps);
        for (int i = 0; i < gaps; i++) {
            fallback.add(i == gaps - 1 ? " & " : ", ");
        }
        return fallback;
    }

    private static SourceAnalysisResult analyzeAndPrioritizeSources(List<MbContributionItem.SourceUrlEntry> raw,
                                                                    String artistHint) {
        List<MusicBrainzUrlNormalizer.NormalizedUrl> allAnalyzed = new ArrayList<>();
        List<CanonicalSource> usable = new ArrayList<>();
        if (raw == null) {
            return new SourceAnalysisResult(allAnalyzed, usable);
        }
        Set<String> seenCanonical = new LinkedHashSet<>();
        int idx = 0;
        for (MbContributionItem.SourceUrlEntry entry : raw) {
            if (entry == null || !entry.isIncluded() || entry.getUrl() == null || entry.getUrl().isBlank()) {
                continue;
            }
            if (!"HIGH".equalsIgnoreCase(entry.getReliability()) && !"MEDIUM".equalsIgnoreCase(entry.getReliability())) {
                continue;
            }
            MusicBrainzUrlNormalizer.NormalizedUrl nu = MusicBrainzUrlNormalizer.normalize(entry.getUrl(), artistHint);
            allAnalyzed.add(nu);
            if (!nu.isUsableSourceReference()) {
                continue;
            }
            if (seenCanonical.add(nu.canonicalUrl())) {
                usable.add(new CanonicalSource(nu, trimToNull(entry.getTitle()), idx++));
            }
        }
        usable.sort(Comparator.comparingInt((CanonicalSource c) -> c.normalized().sourcePriority())
            .thenComparingInt(CanonicalSource::originalIndex));
        if (usable.size() > MAX_EDIT_NOTE_SOURCES) {
            usable = new ArrayList<>(usable.subList(0, MAX_EDIT_NOTE_SOURCES));
        }
        return new SourceAnalysisResult(allAnalyzed, usable);
    }

    /** 规范化并校验公网 HTTP/HTTPS URL（安全解包同源跳转并剥离追踪参数，拒绝内网/私网/凭证/非标端口）。 */
    public static String canonicalSafePublicHttpUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        MusicBrainzUrlNormalizer.NormalizedUrl nu = MusicBrainzUrlNormalizer.normalize(rawUrl, null);
        return nu.isUsableSourceReference() ? nu.canonicalUrl() : null;
    }

    static boolean isSafePublicHttpUrl(String url) {
        return MusicBrainzUrlNormalizer.isSafePublicHttpUrl(url);
    }

    private static String buildEditNote(List<CanonicalSource> sources,
                                        List<MbContributionItem.FieldConflictNote> conflicts,
                                        int localPreciseCount,
                                        int totalTracks,
                                        String unattachedCatalogNumber,
                                        boolean draftReviewedByUser) {
        StringBuilder sb = new StringBuilder();
        sb.append("Sources:\n");
        if (sources.isEmpty()) {
            sb.append("- (Please add primary official source URLs before submitting)\n");
        } else {
            for (CanonicalSource s : sources) {
                sb.append("- ").append(s.normalized().canonicalUrl());
                if (s.title() != null) {
                    sb.append(" (").append(s.title()).append(")");
                }
                sb.append('\n');
            }
        }
        if (unattachedCatalogNumber != null && !unattachedCatalogNumber.isBlank()) {
            sb.append("\nCatalog number (verify label assignment): ").append(unattachedCatalogNumber).append('\n');
        }
        if (conflicts != null && !conflicts.isEmpty()) {
            boolean headerWritten = false;
            for (MbContributionItem.FieldConflictNote note : conflicts) {
                if (note == null || trimToNull(note.getSummary()) == null) continue;
                if (!headerWritten) {
                    sb.append("\nSource discrepancies & rationale:\n");
                    headerWritten = true;
                }
                sb.append("- ");
                if (trimToNull(note.getField()) != null) {
                    sb.append('[').append(note.getField().trim()).append("] ");
                }
                sb.append(note.getSummary().trim());
                if (trimToNull(note.getAdoptedValue()) != null) {
                    sb.append(" -> adopted: ").append(note.getAdoptedValue().trim());
                }
                if (trimToNull(note.getRationale()) != null) {
                    sb.append(" (").append(note.getRationale().trim()).append(')');
                }
                sb.append('\n');
            }
        }
        if (localPreciseCount > 0) {
            sb.append("\nTrack lengths for ").append(localPreciseCount).append('/').append(totalTracks)
              .append(" track(s) measured from local audio files.\n");
        }
        if (draftReviewedByUser) {
            sb.append("\nMetadata draft prepared by MusicAutoTagger and adjusted in workbench; verify all fields before submitting.");
        } else {
            sb.append("\nMetadata draft generated by MusicAutoTagger from the sources above; please verify entities, dates, territories, and links before submitting.");
        }
        return sb.toString();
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

    private static String normalizePrimaryType(String raw, MbContributionItem.ReleaseDraft draft) {
        String t = trimToNull(raw);
        if (t != null) {
            String lower = t.toLowerCase(Locale.ROOT);
            if (VALID_PRIMARY_TYPES.contains(lower)) {
                return lower;
            }
        }
        String comment = draft.getComment() == null ? "" : draft.getComment().toLowerCase(Locale.ROOT);
        if (comment.contains("single") || (draft.getTracks() != null && draft.getTracks().size() <= 2)) {
            return "single";
        }
        if (comment.contains("ep") || (draft.getTracks() != null && draft.getTracks().size() <= 6)) {
            return "ep";
        }
        return "album";
    }

    static String normalizeMediaFormat(String raw) {
        String t = trimToNull(raw);
        if (t == null) return null;
        String lower = t.toLowerCase(Locale.ROOT);
        if (lower.contains("digital") || lower.equals("web") || lower.equals("download") || lower.equals("streaming")) {
            return "Digital Media";
        }
        if (lower.equals("cd")) return "CD";
        return t;
    }

    /** 判断是否为仅描述国家/格式/发行类型的通用消歧词（新建独立 RG 时按 MB 规范应留空）。 */
    static boolean isGenericFormatDisambiguation(String comment) {
        String t = trimToNull(comment);
        return t != null && GENERIC_FORMAT_DISAMBIGUATION.matcher(t).matches();
    }

    /** 判断 URL 是否为非 Release 级的单曲/歌词/辅助链接（保留在 edit_note 佐证，不塞入 Release 级外部链接）。 */
    public static boolean isTrackOrLyricsOnlyUrl(String url) {
        if (url == null || url.isBlank()) return false;
        MusicBrainzUrlNormalizer.NormalizedUrl nu = MusicBrainzUrlNormalizer.normalize(url, null);
        return !nu.isSeedableExternalUrl();
    }

    /** 将 "HAO Music / Studio LaRa" 等带空格分隔符的拼接厂牌拆分为多条独立厂牌（最多 5 条）。 */
    static List<String> splitCompositeLabels(String rawLabel) {
        String t = trimToNull(rawLabel);
        if (t == null) return List.of();
        String[] parts = COMPOSITE_LABEL_SPLIT.split(t);
        List<String> out = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String part : parts) {
            String clean = trimToNull(part);
            if (clean != null && seen.add(clean.toLowerCase(Locale.ROOT))) {
                out.add(clean);
                if (out.size() >= 5) break;
            }
        }
        return out;
    }

    /**
     * 按单曲歌词证据保守推断 Work 歌词语言（仅非纯器乐且有本轨日文歌词证据时返回 {@code jpn}，其余留空避免误写器乐或混语曲目）。
     */
    public static String inferTrackLyricsLanguage(MbContributionItem.ContributionTrack track) {
        if (track == null) return null;
        String title = track.getTitle() == null ? "" : track.getTitle();
        if (TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle(title)) {
            return null;
        }
        boolean hasLyricist = track.getLyricists() != null && !track.getLyricists().isEmpty()
            && MusicBrainzCreditSanitizer.isAdmissibleCreditSource(track.getLyricistSource());
        if (!hasLyricist) {
            return null;
        }
        if (containsJapaneseKana(title)) {
            return "jpn";
        }
        if (track.getLyricistEvidenceQuotes() != null) {
            for (String q : track.getLyricistEvidenceQuotes()) {
                if (containsJapaneseKana(q)) {
                    return "jpn";
                }
            }
        }
        if (track.getLyricistEvidenceUrls() != null) {
            for (String u : track.getLyricistEvidenceUrls()) {
                if (u != null && (u.contains("uta-net.com") || u.contains("utamap.com")
                        || u.contains("j-lyric.net") || u.contains("utaten.com") || u.contains("kashinavi.com"))) {
                    return "jpn";
                }
            }
        }
        return null;
    }

    /** Release 级日文语言/文字保守推断：专辑标题含假名，或多数曲目含假名，或 JP 发行且至少一首曲目含假名。 */
    private static boolean shouldInferJapaneseReleaseLanguage(MbContributionItem.ReleaseDraft draft) {
        if (draft == null) return false;
        if (containsJapaneseKana(draft.getTitle())) return true;
        List<MbContributionItem.ContributionTrack> tracks = draft.getTracks();
        if (tracks == null || tracks.isEmpty()) return false;
        int total = 0;
        int kanaTracks = 0;
        for (MbContributionItem.ContributionTrack tr : tracks) {
            if (tr == null || trimToNull(tr.getTitle()) == null) continue;
            total++;
            if (containsJapaneseKana(tr.getTitle())) {
                kanaTracks++;
            }
        }
        if (kanaTracks == 0 || total == 0) return false;
        if ("JP".equalsIgnoreCase(trimToNull(draft.getCountry()))) {
            return true;
        }
        return kanaTracks * 2 >= total;
    }

    private static boolean containsJapaneseKana(String text) {
        if (text == null) return false;
        for (int i = 0; i < text.length(); i++) {
            Character.UnicodeBlock b = Character.UnicodeBlock.of(text.charAt(i));
            if (b == Character.UnicodeBlock.HIRAGANA || b == Character.UnicodeBlock.KATAKANA) {
                return true;
            }
        }
        return false;
    }

    private static void addField(List<SeedField> fields, String name, String value) {
        String v = trimToNull(value);
        if (v != null) {
            fields.add(new SeedField(name, v));
        }
    }

    private static String trimToNull(String s) {
        return s == null || s.isBlank() ? null : s.trim();
    }
}
