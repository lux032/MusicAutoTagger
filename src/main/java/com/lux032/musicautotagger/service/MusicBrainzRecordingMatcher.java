package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.util.TrackVersionSuffixSupport;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 新建 MusicBrainz Release 前的 Recording 去重预检匹配器。
 *
 * <p>核心原则：
 * <ul>
 *   <li>综合 Artist MBID、曲名、时长、ISRC、前置音频指纹及录音版本信息进行匹配；</li>
 *   <li>严格区分原版（ORIGINAL）、Live、Remix、Instrumental/Karaoke、Remaster、Acoustic、节选（PARTIAL）及其他衍生版本，绝不跨版本误复用；</li>
 *   <li>排除视频录音（{@code video=true}）；</li>
 *   <li>允许合理的时长取整误差，但<b>绝不仅凭曲名与时长相近就自动认定为同一 Recording</b>；</li>
 *   <li>仅在经验证指纹或未截断唯一精确 ISRC + 实测时长容差内强证据下自动复用，其余同名同艺人同版本同容差候选标记为 {@code NEEDS_REVIEW} 交由人工审核确认。</li>
 * </ul>
 */
@Slf4j
public class MusicBrainzRecordingMatcher {

    /** 自动绑定（强证据：ISRC 精确命中 / 核验指纹）允许的实测时长取整误差（毫秒）。 */
    static final long STRICT_DURATION_TOLERANCE_MS = 2500L;
    /** 候选人工审核（同 Artist MBID + 同规范曲名 + 同版本）允许的实测时长误差（毫秒）。 */
    static final long REVIEW_DURATION_TOLERANCE_MS = 5000L;
    private static final int MAX_RECORDING_LOOKUPS_PER_ALBUM = 12;
    private static final int MAX_CANDIDATES_PER_TRACK = 4;

    private static final Pattern REMASTER_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])remaster(?:ed)?(?![a-z0-9])|リマスター");
    private static final Pattern REMIX_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:remix|re-mix|club\\s+mix|dub\\s+mix|vip\\s+mix)(?![a-z0-9])|リミックス");
    private static final Pattern ACOUSTIC_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:acoustic|unplugged)(?![a-z0-9])|アコースティック");
    private static final Pattern LIVE_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:live|concert|tour)(?![a-z0-9])|ライブ|ライヴ");
    private static final Pattern PARTIAL_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:tv[\\s\\u3000]*size|tv[\\s\\u3000]*ver\\.?|anime[\\s\\u3000]*size|short[\\s\\u3000]*ver\\.?|short[\\s\\u3000]*edit|movie[\\s\\u3000]*size|game[\\s\\u3000]*size|radio[\\s\\u3000]*edit)(?![a-z0-9])");
    private static final Pattern ALTERNATE_QUALIFIER_PATTERN = Pattern.compile(
        "(?i)(?<![a-z0-9])(?:demo|alternate|alt\\.?\\s*take|extended|ballad|reprise|arrangement|arr\\.?|dub|mix|edit|version|ver\\.?)(?![a-z0-9])|リアレンジ|アレンジ|バージョン");
    /** 仅提取标题尾部括号内的限定词，避免将歌名本体（如 "Live Forever"）误判为版本标签。 */
    private static final Pattern TRAILING_BRACKET_SEGMENT = Pattern.compile(
        "(?:[\\s\\u3000]*(?:\\(([^()]{1,80})\\)|\uFF08([^\uFF08\uFF09]{1,80})\uFF09|\\[([^\\[\\]]{1,80})\\]|\u3010([^\u3010\u3011]{1,80})\u3011))[\\s\\u3000]*$");
    /** 保留全部 Unicode 字母（含西里尔、阿拉伯、希腊、重音拉丁及 CJK）与十进制数字。 */
    private static final Pattern NON_LETTER_OR_DIGIT = Pattern.compile("[^\\p{L}\\p{Nd}]+");

    private final MusicBrainzClient mbClient;

    public MusicBrainzRecordingMatcher(MusicBrainzClient mbClient) {
        this.mbClient = mbClient;
    }

    public enum VersionCategory {
        ORIGINAL,
        KARAOKE,
        INSTRUMENTAL,
        LIVE,
        REMIX,
        REMASTER,
        ACOUSTIC,
        PARTIAL,
        ALTERNATE
    }

    /**
     * 对草稿中的曲目执行有界预算的 Recording 去重预检（不覆盖用户已手工确认或明确选择新建的决定）。
     */
    public void matchDraftTracks(MbContributionItem.ReleaseDraft draft) throws IOException, InterruptedException {
        if (draft == null || draft.getTracks() == null || draft.getTracks().isEmpty()) {
            return;
        }
        int lookupsUsed = 0;
        for (MbContributionItem.ContributionTrack track : draft.getTracks()) {
            if (track == null) continue;
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException("cancelled");
            }
            // 已由人工确认的 Recording MBID 直接保留
            if (track.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED
                    && MusicBrainzArtistCache.normalizeValidMbid(track.getExistingRecordingId()) != null) {
                continue;
            }
            // 用户已显式选择「新建 Recording」的决策在后续重检中必须保留
            if (track.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_NEW) {
                track.setExistingRecordingId(null);
                continue;
            }
            if (mbClient == null) {
                // 无法向远端核验任何未确认指纹或自动绑定
                if ("FINGERPRINT".equalsIgnoreCase(track.getExistingRecordingSource())) {
                    track.setExistingRecordingId(null);
                    track.setExistingRecordingSource(null);
                }
                track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                continue;
            }
            if (track.getTitle() == null || track.getTitle().isBlank()) {
                track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                continue;
            }

            List<String> targetArtistNames = resolveTrackArtistNames(track, draft);
            List<String> targetArtistMbids = resolveTrackArtistMbids(targetArtistNames, draft.getEntityMbids());
            String primaryArtistMbid = targetArtistMbids.isEmpty() ? null : targetArtistMbids.get(0);
            String primaryArtistName = targetArtistNames.isEmpty() ? null : targetArtistNames.get(0);
            String cleanIsrc = MusicBrainzClient.normalizeIsrcCode(track.getIsrc());

            // 1. 若存在未手工确认的前置指纹 / 遗留 Recording MBID，先向 MusicBrainz 核验其真实属性
            String existingRec = MusicBrainzArtistCache.normalizeValidMbid(track.getExistingRecordingId());
            MbContributionItem.RecordingCandidate verifiedFallbackCandidate = null;
            if (existingRec != null) {
                boolean isFingerprint = "FINGERPRINT".equalsIgnoreCase(track.getExistingRecordingSource());
                if (lookupsUsed >= MAX_RECORDING_LOOKUPS_PER_ALBUM) {
                    if (isFingerprint) {
                        track.setExistingRecordingId(null);
                        track.setExistingRecordingSource(null);
                    }
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                    continue;
                }
                lookupsUsed++;
                try {
                    MusicBrainzClient.RecordingSearchHit verified = mbClient.getRecordingSummaryById(existingRec).orElse(null);
                    FingerprintVerifyOutcome outcome = verifyPreexistingRecording(
                        track, targetArtistNames, targetArtistMbids, cleanIsrc, verified, isFingerprint);
                    if (outcome.autoConfirmed()) {
                        track.setExistingRecordingId(verified.recordingId());
                        track.setExistingRecordingSource("FINGERPRINT");
                        track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED);
                        track.setRecordingCandidates(List.of(outcome.candidate()));
                        continue;
                    }
                    // 未通过强核验（含旧自动绑定或指纹版本/艺人/时长存疑）：先清空自动绑定，留待本次完整检索评估
                    track.setExistingRecordingId(null);
                    track.setExistingRecordingSource(null);
                    verifiedFallbackCandidate = outcome.candidate();
                } catch (InterruptedException ie) {
                    throw ie;
                } catch (IOException e) {
                    log.debug("核验既有 Recording MBID 失败 ({}): {}", existingRec, e.getMessage());
                    if (isFingerprint) {
                        track.setExistingRecordingId(null);
                        track.setExistingRecordingSource(null);
                    }
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                    continue;
                }
            }

            if (lookupsUsed >= MAX_RECORDING_LOOKUPS_PER_ALBUM) {
                if (verifiedFallbackCandidate != null) {
                    track.setRecordingCandidates(List.of(verifiedFallbackCandidate));
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW);
                } else {
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                }
                continue;
            }

            // 无 ISRC 且无已验证 Artist MBID 时，为避免大范围低精度同名碰撞，仅跳过自动查重（保持高准确率）
            if (cleanIsrc == null && primaryArtistMbid == null) {
                if (verifiedFallbackCandidate != null) {
                    track.setRecordingCandidates(List.of(verifiedFallbackCandidate));
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW);
                } else {
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                    track.setRecordingCandidates(List.of());
                }
                continue;
            }

            lookupsUsed++;
            MusicBrainzClient.RecordingSearchPage page;
            try {
                page = mbClient.searchRecordingsPage(track.getTitle(), primaryArtistName, primaryArtistMbid, cleanIsrc, 10);
                // 若按 ISRC 查无结果且存在 Artist MBID，则在预算内按曲名 + Artist MBID 补充检索先行配信候选
                if ((page == null || page.hits().isEmpty()) && cleanIsrc != null && primaryArtistMbid != null
                        && lookupsUsed < MAX_RECORDING_LOOKUPS_PER_ALBUM) {
                    lookupsUsed++;
                    page = mbClient.searchRecordingsPage(track.getTitle(), primaryArtistName, primaryArtistMbid, null, 10);
                }
            } catch (InterruptedException ie) {
                throw ie;
            } catch (IOException e) {
                log.debug("Recording 去重预检失败 ({}): {}", track.getTitle(), e.getMessage());
                if (verifiedFallbackCandidate != null) {
                    track.setRecordingCandidates(List.of(verifiedFallbackCandidate));
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW);
                } else {
                    track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
                }
                continue;
            }

            List<MusicBrainzClient.RecordingSearchHit> hits = page == null ? List.of() : page.hits();
            boolean truncated = page != null && page.isTruncated();
            applyEvaluation(track, targetArtistNames, targetArtistMbids, cleanIsrc, hits, truncated);

            // 若常规搜索未给出自动绑定，但前置核验保留了可人工审核的候选，则合入候选列表
            if (verifiedFallbackCandidate != null
                    && track.getRecordingResolutionStatus() != MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED) {
                List<MbContributionItem.RecordingCandidate> merged = new ArrayList<>();
                merged.add(verifiedFallbackCandidate);
                if (track.getRecordingCandidates() != null) {
                    for (MbContributionItem.RecordingCandidate c : track.getRecordingCandidates()) {
                        if (c != null && !verifiedFallbackCandidate.getRecordingId().equals(c.getRecordingId())) {
                            merged.add(c);
                        }
                    }
                }
                if (merged.size() > MAX_CANDIDATES_PER_TRACK) {
                    merged = new ArrayList<>(merged.subList(0, MAX_CANDIDATES_PER_TRACK));
                }
                track.setRecordingCandidates(merged);
                track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW);
            }
        }
    }

    private record FingerprintVerifyOutcome(boolean autoConfirmed, MbContributionItem.RecordingCandidate candidate) { }

    private static FingerprintVerifyOutcome verifyPreexistingRecording(
            MbContributionItem.ContributionTrack track,
            List<String> targetArtistNames,
            List<String> targetArtistMbids,
            String cleanIsrc,
            MusicBrainzClient.RecordingSearchHit hit,
            boolean isFingerprint) {
        if (hit == null || hit.recordingId() == null || hit.video()) {
            return new FingerprintVerifyOutcome(false, null);
        }
        EnumSet<VersionCategory> targetQualifiers = classifyVersionQualifiers(track.getTitle(), null);
        EnumSet<VersionCategory> hitQualifiers = classifyVersionQualifiers(hit.title(), hit.disambiguation());
        if (!targetQualifiers.equals(hitQualifiers)) {
            return new FingerprintVerifyOutcome(false, null);
        }
        boolean artistMbidMatched = matchesArtistMbids(targetArtistMbids, hit.artistMbids());
        boolean artistNameMatched = matchesArtistNames(targetArtistNames, hit.artistNames(), hit.artistDisplay());
        if (!targetArtistMbids.isEmpty() && !artistMbidMatched) {
            return new FingerprintVerifyOutcome(false, null);
        }
        if (targetArtistMbids.isEmpty() && !artistNameMatched) {
            return new FingerprintVerifyOutcome(false, null);
        }
        long targetDurationMs = track.getDurationMs() > 0 ? track.getDurationMs() : track.getPlatformDurationMs();
        long diffMs = (targetDurationMs > 0 && hit.lengthMs() > 0)
            ? Math.abs(targetDurationMs - hit.lengthMs()) : -1L;
        if (diffMs >= 0 && diffMs > REVIEW_DURATION_TOLERANCE_MS) {
            return new FingerprintVerifyOutcome(false, null);
        }

        boolean isrcMatched = cleanIsrc != null && hit.isrcs() != null && hit.isrcs().contains(cleanIsrc);
        String targetTitleNorm = normalizeTitleKey(track.getTitle());
        String hitTitleNorm = normalizeTitleKey(hit.title());
        boolean titleExact = !targetTitleNorm.isEmpty() && targetTitleNorm.equals(hitTitleNorm);
        VersionCategory primaryVersion = primaryCategory(hitQualifiers);

        if (isFingerprint && diffMs >= 0 && diffMs <= STRICT_DURATION_TOLERANCE_MS && (isrcMatched || titleExact)) {
            String reason = "音频指纹核验通过 · " + buildMatchReason(isrcMatched, artistMbidMatched, diffMs, titleExact, false);
            return new FingerprintVerifyOutcome(true, toCandidate(hit, diffMs, isrcMatched, primaryVersion, reason));
        }

        // 指纹或遗留 ID 通过了艺人/版本/非视频校验，但缺少实测时长或曲名不完全一致 -> 降级为人工审核候选
        if (diffMs >= 0 && diffMs <= REVIEW_DURATION_TOLERANCE_MS) {
            String prefix = isFingerprint ? "音频指纹候选（请人工复核） · " : "既有 Recording 候选（请人工复核） · ";
            String reason = prefix + buildMatchReason(isrcMatched, artistMbidMatched, diffMs, titleExact, false);
            return new FingerprintVerifyOutcome(false, toCandidate(hit, diffMs, isrcMatched, primaryVersion, reason));
        }
        return new FingerprintVerifyOutcome(false, null);
    }

    /** 评估单首曲目的 Recording 检索候选（未截断便捷重载）。 */
    static void applyEvaluation(MbContributionItem.ContributionTrack track,
                                List<String> targetArtistNames,
                                List<String> targetArtistMbids,
                                String cleanIsrc,
                                List<MusicBrainzClient.RecordingSearchHit> hits) {
        applyEvaluation(track, targetArtistNames, targetArtistMbids, cleanIsrc, hits, false);
    }

    /** 评估单首曲目的 Recording 检索候选（纯函数，便于严格回归测试）。 */
    static void applyEvaluation(MbContributionItem.ContributionTrack track,
                                List<String> targetArtistNames,
                                List<String> targetArtistMbids,
                                String cleanIsrc,
                                List<MusicBrainzClient.RecordingSearchHit> hits,
                                boolean resultTruncated) {
        if (hits == null || hits.isEmpty()) {
            track.setRecordingCandidates(List.of());
            clearAutomaticBinding(track);
            if (track.getRecordingResolutionStatus() != MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED
                    && track.getRecordingResolutionStatus() != MbContributionItem.RecordingResolutionStatus.MANUAL_NEW) {
                track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NOT_FOUND);
            }
            return;
        }

        EnumSet<VersionCategory> targetQualifiers = classifyVersionQualifiers(track.getTitle(), null);
        String targetTitleNorm = normalizeTitleKey(track.getTitle());
        long targetDurationMs = track.getDurationMs() > 0 ? track.getDurationMs() : track.getPlatformDurationMs();

        List<MbContributionItem.RecordingCandidate> isrcExactMatches = new ArrayList<>();
        List<MbContributionItem.RecordingCandidate> reviewCandidates = new ArrayList<>();
        Set<String> seenRecIds = new LinkedHashSet<>();

        for (MusicBrainzClient.RecordingSearchHit hit : hits) {
            if (hit == null || hit.recordingId() == null || !seenRecIds.add(hit.recordingId())) continue;
            // 1. 严格排除视频录音
            if (hit.video()) continue;

            // 2. 严格版本隔离：完整比较限定词集合（原版/Live/Remix/Instrumental/Karaoke/Remaster/Acoustic/Partial/Alternate 不可互配）
            EnumSet<VersionCategory> hitQualifiers = classifyVersionQualifiers(hit.title(), hit.disambiguation());
            if (!targetQualifiers.equals(hitQualifiers)) {
                continue;
            }

            // 3. 艺人匹配校验
            boolean artistMbidMatched = matchesArtistMbids(targetArtistMbids, hit.artistMbids());
            boolean artistNameMatched = matchesArtistNames(targetArtistNames, hit.artistNames(), hit.artistDisplay());
            if (!targetArtistMbids.isEmpty() && !artistMbidMatched) {
                continue;
            }
            if (targetArtistMbids.isEmpty() && !artistNameMatched) {
                continue;
            }

            // 4. 曲名与 ISRC 核验
            boolean isrcMatched = cleanIsrc != null && hit.isrcs() != null && hit.isrcs().contains(cleanIsrc);
            String hitTitleNorm = normalizeTitleKey(hit.title());
            boolean titleExact = !targetTitleNorm.isEmpty() && targetTitleNorm.equals(hitTitleNorm);
            if (!isrcMatched && !titleExact) {
                continue;
            }

            // 5. 时长取整容差校验：未知时长不视作“在容差内”
            long diffMs = (targetDurationMs > 0 && hit.lengthMs() > 0)
                ? Math.abs(targetDurationMs - hit.lengthMs()) : -1L;
            if (diffMs >= 0 && diffMs > REVIEW_DURATION_TOLERANCE_MS) {
                continue;
            }

            VersionCategory primaryVersion = primaryCategory(hitQualifiers);
            boolean withinStrictDuration = diffMs >= 0 && diffMs <= STRICT_DURATION_TOLERANCE_MS;
            boolean withinReviewDuration = diffMs >= 0 && diffMs <= REVIEW_DURATION_TOLERANCE_MS;

            MbContributionItem.RecordingCandidate cand = toCandidate(hit, diffMs, isrcMatched, primaryVersion,
                buildMatchReason(isrcMatched, artistMbidMatched, diffMs, titleExact, resultTruncated && isrcMatched));

            if (isrcMatched && artistMbidMatched && withinStrictDuration) {
                isrcExactMatches.add(cand);
            } else if (isrcMatched) {
                // ISRC 命中但缺少实测时长、超出严格容差或缺少 Artist MBID -> 仅入人工审核候选
                reviewCandidates.add(cand);
            } else if (artistMbidMatched && titleExact && withinReviewDuration) {
                // 非 ISRC 仅在具备实测时长且落入审核容差内时纳入候选，绝不自动强绑
                reviewCandidates.add(cand);
            }
        }

        // 高准确率原则：仅当结果未分页截断且存在唯一精确 ISRC + Artist MBID + 同版本 + 实测严格时长容差命中时自动绑定
        if (!resultTruncated && isrcExactMatches.size() == 1 && reviewCandidates.isEmpty()) {
            MbContributionItem.RecordingCandidate best = isrcExactMatches.get(0);
            track.setExistingRecordingId(best.getRecordingId());
            track.setExistingRecordingSource("ISRC_EXACT");
            track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED);
            track.setRecordingCandidates(List.of(best));
            return;
        }

        // 完成重检后若未能确认唯一强绑定，清除可能过时的旧自动绑定
        clearAutomaticBinding(track);

        List<MbContributionItem.RecordingCandidate> combined = new ArrayList<>();
        combined.addAll(isrcExactMatches);
        combined.addAll(reviewCandidates);
        if (combined.size() > MAX_CANDIDATES_PER_TRACK) {
            combined = new ArrayList<>(combined.subList(0, MAX_CANDIDATES_PER_TRACK));
        }

        track.setRecordingCandidates(combined);
        if (!combined.isEmpty()) {
            // 仅凭曲名与时长相近、结果被分页截断或存在多个候选时绝不自动强绑，保留给人工审核确认
            track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW);
        } else if (track.getRecordingResolutionStatus() != MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED
                && track.getRecordingResolutionStatus() != MbContributionItem.RecordingResolutionStatus.MANUAL_NEW) {
            track.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NOT_FOUND);
        }
    }

    private static void clearAutomaticBinding(MbContributionItem.ContributionTrack track) {
        if (track.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_CONFIRMED
                || track.getRecordingResolutionStatus() == MbContributionItem.RecordingResolutionStatus.MANUAL_NEW) {
            return;
        }
        track.setExistingRecordingId(null);
        track.setExistingRecordingSource(null);
    }

    /** 严格分类曲目标题后缀与 MB disambiguation 所代表的主录音版本类型。 */
    public static VersionCategory classifyVersion(String title, String disambiguation) {
        return primaryCategory(classifyVersionQualifiers(title, disambiguation));
    }

    /**
     * 分别从标题后缀与 MusicBrainz disambiguation 提取完整版本限定词集合；
     * 绝不扫描歌名本体（避免把 "Live Forever" 等正常歌名误判为 LIVE 版本）。
     */
    static EnumSet<VersionCategory> classifyVersionQualifiers(String title, String disambiguation) {
        EnumSet<VersionCategory> out = EnumSet.noneOf(VersionCategory.class);
        String trimmedTitle = title == null ? "" : title.strip();

        // 1. 标题独立卡拉 OK / 纯器乐短语与结构化剥离后缀
        TrackVersionSuffixSupport.ParsedVersion parsed = TrackVersionSuffixSupport.analyze(trimmedTitle);
        StringBuilder qualifierText = new StringBuilder();
        if (parsed.hasDerivativeSuffix()) {
            String base = parsed.strippedBaseTitle();
            if (trimmedTitle.startsWith(base) && trimmedTitle.length() > base.length()) {
                qualifierText.append(' ').append(trimmedTitle.substring(base.length()));
            }
            for (TrackVersionSuffixSupport.VersionKind kind : parsed.matchedKinds()) {
                switch (kind) {
                    case KARAOKE -> out.add(VersionCategory.KARAOKE);
                    case INSTRUMENTAL -> out.add(VersionCategory.INSTRUMENTAL);
                    case LIVE -> out.add(VersionCategory.LIVE);
                    case PARTIAL -> out.add(VersionCategory.PARTIAL);
                    case OTHER -> out.add(VersionCategory.ALTERNATE);
                    case NONE -> { }
                }
            }
        } else {
            // 未剥离常规版本后缀时，仍识别裸卡拉 OK / 伴奏标题（如 "Original Karaoke"、"Instrumental"）
            if (TrackVersionSuffixSupport.isExplicitKaraokeTitle(trimmedTitle)) {
                out.add(VersionCategory.KARAOKE);
            } else if (TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle(trimmedTitle)) {
                out.add(VersionCategory.INSTRUMENTAL);
            }
        }

        // 2. 检查标题末尾未归入 OTHER_VERSION_PATTERN 的括号后缀（如 "(Unplugged)"、"(Tour 2025)"、"(リマスター)"）
        String remaining = parsed.hasDerivativeSuffix() ? parsed.strippedBaseTitle() : trimmedTitle;
        for (int pass = 0; pass < 3 && remaining != null && !remaining.isEmpty(); pass++) {
            Matcher bm = TRAILING_BRACKET_SEGMENT.matcher(remaining);
            if (!bm.find()) {
                break;
            }
            String inner = firstNonNullGroup(bm, 1, 2, 3, 4);
            if (inner == null || inner.isBlank()) {
                break;
            }
            if (hasAnyVersionKeyword(inner)) {
                qualifierText.append(' ').append(inner);
                remaining = remaining.substring(0, bm.start()).strip();
            } else {
                break;
            }
        }

        // 3. MusicBrainz disambiguation 整体作为版本限定词来源
        if (disambiguation != null && !disambiguation.isBlank()) {
            qualifierText.append(' ').append(disambiguation.strip());
        }

        String q = qualifierText.toString().trim();
        if (!q.isEmpty()) {
            if (TrackVersionSuffixSupport.isExplicitKaraokeTitle(q)) {
                out.add(VersionCategory.KARAOKE);
            } else if (TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle(q)) {
                out.add(VersionCategory.INSTRUMENTAL);
            }
            if (REMIX_PATTERN.matcher(q).find()) {
                out.add(VersionCategory.REMIX);
            }
            if (REMASTER_PATTERN.matcher(q).find()) {
                out.add(VersionCategory.REMASTER);
            }
            if (LIVE_PATTERN.matcher(q).find()) {
                out.add(VersionCategory.LIVE);
            }
            if (ACOUSTIC_PATTERN.matcher(q).find()) {
                out.add(VersionCategory.ACOUSTIC);
            }
            if (PARTIAL_PATTERN.matcher(q).find()) {
                out.add(VersionCategory.PARTIAL);
            }
            // 若已归类到更具体的 REMIX/REMASTER/ACOUSTIC/LIVE/PARTIAL/KARAOKE/INSTRUMENTAL，
            // 仅当限定词不包含更具体标签时保留 ALTERNATE，或当 disambiguation 明确带 demo/alternate/extended 等
            if (out.isEmpty() && ALTERNATE_QUALIFIER_PATTERN.matcher(q).find()) {
                out.add(VersionCategory.ALTERNATE);
            }
        }

        // 若 TrackVersionSuffixSupport 将 REMIX/REMASTER/ACOUSTIC 标记为 OTHER（ALTERNATE），则去掉冗余的泛化 ALTERNATE
        if (out.contains(VersionCategory.ALTERNATE) && (out.contains(VersionCategory.REMIX)
                || out.contains(VersionCategory.REMASTER) || out.contains(VersionCategory.ACOUSTIC))) {
            out.remove(VersionCategory.ALTERNATE);
        }
        if (out.isEmpty()) {
            out.add(VersionCategory.ORIGINAL);
        }
        return out;
    }

    private static boolean hasAnyVersionKeyword(String text) {
        return REMIX_PATTERN.matcher(text).find()
            || REMASTER_PATTERN.matcher(text).find()
            || LIVE_PATTERN.matcher(text).find()
            || ACOUSTIC_PATTERN.matcher(text).find()
            || PARTIAL_PATTERN.matcher(text).find()
            || TrackVersionSuffixSupport.isExplicitKaraokeTitle(text)
            || TrackVersionSuffixSupport.isInstrumentalOrKaraokeTitle(text);
    }

    private static String firstNonNullGroup(Matcher m, int... groups) {
        for (int g : groups) {
            String val = m.group(g);
            if (val != null) return val;
        }
        return null;
    }

    private static VersionCategory primaryCategory(EnumSet<VersionCategory> qualifiers) {
        if (qualifiers == null || qualifiers.isEmpty()) return VersionCategory.ORIGINAL;
        if (qualifiers.contains(VersionCategory.KARAOKE)) return VersionCategory.KARAOKE;
        if (qualifiers.contains(VersionCategory.INSTRUMENTAL)) return VersionCategory.INSTRUMENTAL;
        if (qualifiers.contains(VersionCategory.REMIX)) return VersionCategory.REMIX;
        if (qualifiers.contains(VersionCategory.REMASTER)) return VersionCategory.REMASTER;
        if (qualifiers.contains(VersionCategory.LIVE)) return VersionCategory.LIVE;
        if (qualifiers.contains(VersionCategory.ACOUSTIC)) return VersionCategory.ACOUSTIC;
        if (qualifiers.contains(VersionCategory.PARTIAL)) return VersionCategory.PARTIAL;
        if (qualifiers.contains(VersionCategory.ALTERNATE)) return VersionCategory.ALTERNATE;
        return VersionCategory.ORIGINAL;
    }

    private static boolean matchesArtistMbids(List<String> targetMbids, List<String> hitMbids) {
        if (targetMbids == null || targetMbids.isEmpty() || hitMbids == null || hitMbids.isEmpty()) {
            return false;
        }
        // 成员数量须一致，避免独唱录音错配到合作曲目（或反之）
        if (targetMbids.size() != hitMbids.size()) {
            return false;
        }
        Set<String> targetSet = new LinkedHashSet<>(targetMbids);
        Set<String> hitSet = new LinkedHashSet<>(hitMbids);
        return targetSet.equals(hitSet);
    }

    private static boolean matchesArtistNames(List<String> targetNames, List<String> hitNames, String hitDisplay) {
        if (targetNames == null || targetNames.isEmpty()) return false;
        if (hitNames != null && hitNames.size() == targetNames.size()) {
            boolean allEq = true;
            for (int i = 0; i < targetNames.size(); i++) {
                if (!normalizeTitleKey(targetNames.get(i)).equals(normalizeTitleKey(hitNames.get(i)))) {
                    allEq = false;
                    break;
                }
            }
            if (allEq) return true;
        }
        if (targetNames.size() == 1 && hitDisplay != null && !hitDisplay.isBlank()) {
            return normalizeTitleKey(targetNames.get(0)).equals(normalizeTitleKey(hitDisplay));
        }
        return false;
    }

    private static List<String> resolveTrackArtistNames(MbContributionItem.ContributionTrack track,
                                                        MbContributionItem.ReleaseDraft draft) {
        List<String> out = new ArrayList<>();
        if (track.getArtists() != null && !track.getArtists().isEmpty()) {
            for (String a : track.getArtists()) {
                if (a != null && !a.isBlank()) out.add(a.trim());
            }
        } else if (track.getArtist() != null && !track.getArtist().isBlank()) {
            out.add(track.getArtist().trim());
        } else if (draft.getAlbumArtists() != null && !draft.getAlbumArtists().isEmpty()) {
            for (String a : draft.getAlbumArtists()) {
                if (a != null && !a.isBlank()) out.add(a.trim());
            }
        } else if (draft.getAlbumArtist() != null && !draft.getAlbumArtist().isBlank()) {
            out.add(draft.getAlbumArtist().trim());
        }
        return out;
    }

    private static List<String> resolveTrackArtistMbids(List<String> artistNames,
                                                        Map<String, MbContributionItem.EntityMbidRef> entityMbids) {
        if (artistNames == null || artistNames.isEmpty() || entityMbids == null || entityMbids.isEmpty()) {
            return List.of();
        }
        List<String> mbids = new ArrayList<>();
        for (String name : artistNames) {
            MbContributionItem.EntityMbidRef ref = entityMbids.get(MusicBrainzArtistCache.normalizePersonKey(name));
            String valid = ref == null ? null : MusicBrainzArtistCache.normalizeValidMbid(ref.getMbid());
            if (valid == null) {
                return List.of();
            }
            mbids.add(valid);
        }
        return mbids;
    }

    private static MbContributionItem.RecordingCandidate toCandidate(MusicBrainzClient.RecordingSearchHit hit,
                                                                     long diffMs,
                                                                     boolean isrcMatched,
                                                                     VersionCategory version,
                                                                     String reason) {
        MbContributionItem.RecordingCandidate c = new MbContributionItem.RecordingCandidate();
        c.setRecordingId(hit.recordingId());
        c.setTitle(hit.title());
        c.setDisambiguation(hit.disambiguation());
        c.setArtistDisplay(hit.artistDisplay());
        c.setLengthMs(hit.lengthMs());
        c.setDurationDiffMs(diffMs);
        c.setFirstReleaseDate(hit.firstReleaseDate());
        if (hit.releases() != null && !hit.releases().isEmpty()) {
            MusicBrainzClient.RecordingReleaseSummary firstRel = hit.releases().get(0);
            c.setSampleReleaseTitle(firstRel.title());
        }
        c.setMatchedByIsrc(isrcMatched);
        c.setVersionCategory(version.name());
        c.setReason(reason);
        return c;
    }

    private static String buildMatchReason(boolean isrcMatched, boolean artistMbidMatched, long diffMs,
                                           boolean titleExact, boolean truncated) {
        List<String> parts = new ArrayList<>();
        if (isrcMatched) parts.add("ISRC 精确命中");
        if (artistMbidMatched) parts.add("Artist MBID 一致");
        parts.add(titleExact ? "曲名与版本一致" : "版本一致");
        if (diffMs >= 0) {
            parts.add(String.format(Locale.ROOT, "时长差 %.1fs", diffMs / 1000.0));
        } else {
            parts.add("时长未知，需人工确认");
        }
        if (truncated) {
            parts.add("结果已分页截断，请人工复核");
        }
        return String.join(" · ", parts);
    }

    static String normalizeTitleKey(String raw) {
        if (raw == null) return "";
        String nfkc = Normalizer.normalize(raw, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT).trim();
        return NON_LETTER_OR_DIGIT.matcher(nfkc).replaceAll("");
    }
}
