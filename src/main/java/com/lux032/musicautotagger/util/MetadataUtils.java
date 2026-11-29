package com.lux032.musicautotagger.util;

import lombok.extern.slf4j.Slf4j;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.service.AudioFingerprintService;
import com.lux032.musicautotagger.service.MusicBrainzArtistCache;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 元数据工具类
 * 负责元数据的合并、转换和验证
 */
@Slf4j
public class MetadataUtils {

    private static final String[] VERSION_INDICATORS = {
        "instrumental", "inst", "karaoke", "off vocal", "offvocal",
        "live", "acoustic", "remix", "extended", "radio edit",
        "tv size", "tv ver", "movie ver", "full ver",
        "album mix", "album ver", "album version", "single mix", "single ver",
        "original mix", "remaster", "remastered", "bonus track",
        "short ver", "long ver", "edit", "demo"
    };

    private static final Pattern[] VERSION_INDICATOR_PATTERNS = compileAsciiIndicatorPatterns(VERSION_INDICATORS);

    private static final Pattern[] VERSION_QUALIFIER_ASCII_PATTERNS = compileAsciiIndicatorPatterns(new String[] {
        "instrumental", "off vocal", "off-vocal", "offvocal", "karaoke",
        "inst",
        "anime size", "tv size", "tv ver", "short ver", "movie ver",
        "remix", "acoustic", "live", "demo", "radio edit", "extended"
    });

    private static final String[] VERSION_QUALIFIER_CJK_INDICATORS = {
        "伴奏", "純音楽", "纯音乐"
    };

    private static Pattern[] compileAsciiIndicatorPatterns(String[] indicators) {
        Pattern[] patterns = new Pattern[indicators.length];
        for (int i = 0; i < indicators.length; i++) {
            patterns[i] = Pattern.compile("(?<![a-z0-9])" + Pattern.quote(indicators[i]) + "(?![a-z0-9])");
        }
        return patterns;
    }
    
    /**
     * 检查是否有完整的标签
     */
    public static boolean hasCompleteTags(MusicMetadata metadata) {
        return metadata.getTitle() != null && !metadata.getTitle().isEmpty() &&
               metadata.getArtist() != null && !metadata.getArtist().isEmpty() &&
               metadata.getAlbum() != null && !metadata.getAlbum().isEmpty();
    }
    
    /**
     * 将 AcoustID RecordingInfo 转换为 MusicBrainz MusicMetadata
     */
    public static MusicMetadata convertToMusicMetadata(AudioFingerprintService.RecordingInfo recordingInfo) {
        MusicMetadata metadata = new MusicMetadata();
        metadata.setRecordingId(recordingInfo.getRecordingId());
        metadata.setTitle(recordingInfo.getTitle());
        metadata.setArtist(recordingInfo.getArtist());
        metadata.setAlbum(recordingInfo.getAlbum());
        return metadata;
    }
    
    /**
     * 从 AcoustID 返回的多个录音中选择最佳匹配
     * 优先选择与已锁定专辑 Release Group ID 匹配的录音
     * 确保返回的录音有完整的 title 和 artist 信息
     *
     * @param recordings AcoustID 返回的录音列表
     * @param lockedReleaseGroupId 锁定的专辑 Release Group ID
     * @return 最佳匹配的录音
     */
    public static AudioFingerprintService.RecordingInfo findBestRecordingMatch(
            List<AudioFingerprintService.RecordingInfo> recordings,
            String lockedReleaseGroupId) {
        return findBestRecordingMatch(recordings, lockedReleaseGroupId, null);
    }
    
    /**
     * 从 AcoustID 返回的多个录音中选择最佳匹配
     * 优先选择与已锁定专辑 Release Group ID 匹配的录音
     * 确保返回的录音有完整的 title 和 artist 信息
     * 当有多个匹配的录音时，根据文件名进一步匹配（如区分 instrumental 版本）
     *
     * @param recordings AcoustID 返回的录音列表
     * @param lockedReleaseGroupId 锁定的专辑 Release Group ID
     * @param fileName 源文件名，用于更精确的匹配
     * @return 最佳匹配的录音
     */
    public static AudioFingerprintService.RecordingInfo findBestRecordingMatch(
            List<AudioFingerprintService.RecordingInfo> recordings,
            String lockedReleaseGroupId,
            String fileName) {

        if (lockedReleaseGroupId != null && !lockedReleaseGroupId.isEmpty()) {
            // 收集所有与锁定专辑匹配且信息完整的录音
            List<AudioFingerprintService.RecordingInfo> matchingRecordings = new java.util.ArrayList<>();
            
            for (AudioFingerprintService.RecordingInfo recording : recordings) {
                if (recording.getReleaseGroups() != null && isRecordingComplete(recording)) {
                    for (AudioFingerprintService.ReleaseGroupInfo rg : recording.getReleaseGroups()) {
                        if (lockedReleaseGroupId.equals(rg.getId())) {
                            matchingRecordings.add(recording);
                            break;
                        }
                    }
                }
            }
            
            if (!matchingRecordings.isEmpty()) {
                // 如果只有一个匹配，直接返回
                if (matchingRecordings.size() == 1) {
                    AudioFingerprintService.RecordingInfo match = matchingRecordings.get(0);
                    log.info("找到与锁定专辑匹配的录音: {} - {}",
                        match.getArtist(), match.getTitle());
                    return match;
                }
                
                // 有多个匹配，根据文件名进行更精确的匹配
                log.info("找到 {} 个与锁定专辑匹配的录音，进行更精确的匹配...", matchingRecordings.size());
                AudioFingerprintService.RecordingInfo bestMatch = selectBestMatchByFileName(matchingRecordings, fileName);
                log.info("根据文件名匹配选择录音: {} - {}",
                    bestMatch.getArtist(), bestMatch.getTitle());
                return bestMatch;
            }
            
            log.warn("未找到与锁定专辑 Release Group ID {} 匹配的录音，将使用最佳匹配", lockedReleaseGroupId);
        }

        // 如果没有锁定专辑或未找到匹配，返回第一个信息完整的录音
        for (AudioFingerprintService.RecordingInfo recording : recordings) {
            if (isRecordingComplete(recording)) {
                return recording;
            }
        }
        
        // 保底：如果所有录音都不完整，返回第一个
        log.warn("所有录音信息都不完整，使用第一个录音");
        return recordings.get(0);
    }
    
    /**
     * 根据文件名从多个匹配的录音中选择最佳匹配
     * 优先级：
     * 1. 文件名直接包含曲目标题（高权重）
     * 2. 版本标识符匹配（instrumental、live、remix等）
     * 3. 如果都无法区分，返回第一个
     */
    private static AudioFingerprintService.RecordingInfo selectBestMatchByFileName(
            List<AudioFingerprintService.RecordingInfo> recordings,
            String fileName) {
        
        if (fileName == null || fileName.isEmpty() || recordings.size() == 1) {
            return recordings.get(0);
        }
        
        // 从文件名中提取核心标题（去掉编号前缀和扩展名）
        String fileNameCore = extractTitleFromFileName(fileName);
        String fileNameCoreLower = fileNameCore.toLowerCase(Locale.ROOT);
        String fileNameNormalized = Normalizer.normalize(fileName, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        
        log.info("文件名匹配分析 - 原始文件名: '{}', 提取的标题: '{}'", fileName, fileNameCore);
        
        // 检查文件名中包含哪些版本标识符（按词边界匹配，避免 Alive/Demon/Instead/Credit 等误命中）
        List<String> fileNameIndicators = new java.util.ArrayList<>();
        for (int i = 0; i < VERSION_INDICATORS.length; i++) {
            if (VERSION_INDICATOR_PATTERNS[i].matcher(fileNameNormalized).find()) {
                fileNameIndicators.add(VERSION_INDICATORS[i]);
            }
        }
        
        // 计算每个录音的匹配分数
        AudioFingerprintService.RecordingInfo bestMatch = null;
        int bestScore = Integer.MIN_VALUE;
        
        for (AudioFingerprintService.RecordingInfo recording : recordings) {
            String title = recording.getTitle();
            String titleLower = title.toLowerCase(Locale.ROOT);
            String titleNormalized = Normalizer.normalize(title, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
            int score = 0;
            
            // ===== 关键修复：文件名与曲目标题的直接匹配（高权重）=====
            // 计算标题相似度
            double titleSimilarity = calculateTitleSimilarity(fileNameCore, title);
            
            if (titleSimilarity >= 0.8) {
                // 高度匹配（80%以上相似度）
                score += 500;
                log.info("录音 '{}' 与文件名高度匹配 (相似度: {}%) (+500)",
                    title, String.format("%.1f", titleSimilarity * 100));
            } else if (titleSimilarity >= 0.5) {
                // 中度匹配（50%-80%相似度）
                score += 200;
                log.info("录音 '{}' 与文件名中度匹配 (相似度: {}%) (+200)",
                    title, String.format("%.1f", titleSimilarity * 100));
            } else if (fileNameCoreLower.contains(titleLower) || titleLower.contains(fileNameCoreLower)) {
                // 包含关系
                score += 300;
                log.info("录音 '{}' 与文件名存在包含关系 (+300)", title);
            }
            
            // ===== 版本标识符匹配 =====
            // 检查录音标题中包含哪些版本标识符
            List<String> titleIndicators = new java.util.ArrayList<>();
            for (int i = 0; i < VERSION_INDICATORS.length; i++) {
                if (VERSION_INDICATOR_PATTERNS[i].matcher(titleNormalized).find()) {
                    titleIndicators.add(VERSION_INDICATORS[i]);
                }
            }
            
            // 计算版本标识符分数：
            // +100 分：文件名和标题中都有相同的版本标识符
            // -100 分：文件名没有但标题有某个版本标识符
            // -50 分：文件名有但标题没有某个版本标识符
            
            for (String indicator : fileNameIndicators) {
                if (titleIndicators.contains(indicator)) {
                    score += 100; // 文件名和标题都有
                    log.debug("录音 '{}' 匹配版本标识符 '{}' (+100)", title, indicator);
                } else {
                    score -= 50; // 文件名有但标题没有
                    log.debug("录音 '{}' 缺少版本标识符 '{}' (-50)", title, indicator);
                }
            }
            
            for (String indicator : titleIndicators) {
                if (!fileNameIndicators.contains(indicator)) {
                    score -= 100; // 标题有但文件名没有（惩罚更重）
                    log.debug("录音 '{}' 多余版本标识符 '{}' (-100)", title, indicator);
                }
            }
            
            // 如果文件名和标题都没有任何版本标识符，给予一些基础分
            if (fileNameIndicators.isEmpty() && titleIndicators.isEmpty()) {
                score += 10;
            }
            
            log.debug("录音 '{}' 最终匹配分数: {}", title, score);
            
            if (score > bestScore) {
                bestScore = score;
                bestMatch = recording;
            }
        }
        
        if (bestMatch != null) {
            log.info("版本匹配分析完成 - 最佳匹配: '{}' (分数: {})", bestMatch.getTitle(), bestScore);
            return bestMatch;
        }
        
        // 如果无法确定，返回第一个
        return recordings.get(0);
    }
    
    /**
     * 从文件名中提取核心标题
     * 例如：
     * "2.01 恋愛マスターのセリちん.flac" -> "恋愛マスターのセリちん"
     * "01. Song Title.mp3" -> "Song Title"
     * "Artist - Title.flac" -> "Title"
     */
    private static String extractTitleFromFileName(String fileName) {
        if (fileName == null || fileName.isEmpty()) {
            return "";
        }
        
        // Unicode 规范化（NFC 形式）- 解决日语等字符的编码差异问题
        fileName = Normalizer.normalize(fileName, Normalizer.Form.NFC);
        
        // 去掉扩展名
        int lastDotIndex = fileName.lastIndexOf('.');
        String nameWithoutExt = lastDotIndex > 0 ? fileName.substring(0, lastDotIndex) : fileName;
        
        // 去掉编号前缀（如 "2.01 ", "01. ", "01 - " 等格式）
        // 匹配模式：数字（可能包含点分隔的多级编号）+ 分隔符（空格、点+空格、横杠等）
        String result = nameWithoutExt.replaceFirst("^\\d+(\\.\\d+)?[.\\s\\-]+", "");
        
        // 如果包含 " - "，可能是 "Artist - Title" 格式，取后半部分
        if (result.contains(" - ")) {
            String[] parts = result.split(" - ", 2);
            if (parts.length == 2) {
                result = parts[1];
            }
        }
        
        return result.trim();
    }
    
    /**
     * 计算两个标题的相似度（0.0 - 1.0）
     * 使用简单的字符匹配算法
     */
    private static double calculateTitleSimilarity(String title1, String title2) {
        if (title1 == null || title2 == null || title1.isEmpty() || title2.isEmpty()) {
            return 0.0;
        }
        
        // Unicode 规范化（NFC 形式）- 解决日语等字符的编码差异问题
        // 例如：デ 可能是预组合形式 U+30C7 或分解形式 U+30C6 + U+3099
        String s1 = Normalizer.normalize(title1, Normalizer.Form.NFC).toLowerCase().replaceAll("\\s+", " ").trim();
        String s2 = Normalizer.normalize(title2, Normalizer.Form.NFC).toLowerCase().replaceAll("\\s+", " ").trim();
        
        // 完全相等
        if (s1.equals(s2)) {
            return 1.0;
        }
        
        // 计算 Jaccard 相似度（基于字符）
        // 对于日文等语言，使用字符级别的匹配更合适
        java.util.Set<Character> set1 = new java.util.HashSet<>();
        java.util.Set<Character> set2 = new java.util.HashSet<>();
        
        for (char c : s1.toCharArray()) {
            if (!Character.isWhitespace(c)) {
                set1.add(c);
            }
        }
        for (char c : s2.toCharArray()) {
            if (!Character.isWhitespace(c)) {
                set2.add(c);
            }
        }
        
        // 计算交集大小
        java.util.Set<Character> intersection = new java.util.HashSet<>(set1);
        intersection.retainAll(set2);
        
        // 计算并集大小
        java.util.Set<Character> union = new java.util.HashSet<>(set1);
        union.addAll(set2);
        
        if (union.isEmpty()) {
            return 0.0;
        }
        
        return (double) intersection.size() / union.size();
    }
    
    /**
     * 检查录音信息是否完整（有 title 和 artist）
     */
    public static boolean isRecordingComplete(AudioFingerprintService.RecordingInfo recording) {
        return recording.getTitle() != null && !recording.getTitle().isEmpty() &&
               recording.getArtist() != null && !recording.getArtist().isEmpty();
    }

    /**
     * 合并元数据：保留源文件中已有的标签信息
     *
     * 策略：
     * - 歌曲名、专辑名、专辑艺术家：使用新识别的数据（来自快速扫描或指纹识别）
     * - 作曲家、作词家、编曲、风格：优先使用新识别的数据；歌词始终源文件优先
     *
     * @param sourceMetadata 源文件已有的元数据
     * @param newMetadata 新识别的元数据
     * @return 合并后的元数据
     */
    public static MusicMetadata mergeMetadata(MusicMetadata sourceMetadata, MusicMetadata newMetadata) {
        if (sourceMetadata == null) {
            return newMetadata;
        }

        if (newMetadata == null) {
            return sourceMetadata;
        }

        // 创建结果对象，基于新识别的元数据
        MusicMetadata merged = newMetadata;

        // AcoustID/Chromaprint 很容易把伴奏、off-vocal、karaoke 等版本识别成
        // 时长几乎相同的原唱 Recording。此时不能让识别结果抹掉源文件中明确的版本后缀，
        // 也不能把第 5/6 首伴奏强制改成同长度的第 1/2 首原唱。
        boolean sourceHasVersionQualifier = hasVersionQualifier(sourceMetadata.getTitle());
        boolean identifiedHasVersionQualifier = hasVersionQualifier(merged.getTitle());
        if (sourceHasVersionQualifier && !identifiedHasVersionQualifier) {
            log.warn("指纹结果缺少源文件中的版本标识，保留源标题和曲序: {} (识别为: {})",
                sourceMetadata.getTitle(), merged.getTitle());
            merged.setTitle(sourceMetadata.getTitle());
            merged.setMbMissingCredits(
                MbMissingCreditsEvaluator.applyInstrumentalExemption(merged.getMbMissingCredits(), merged.getTitle()));
            if (sourceMetadata.getTrackNo() != null && !sourceMetadata.getTrackNo().isEmpty()) {
                merged.setTrackNo(sourceMetadata.getTrackNo());
            }
            if (sourceMetadata.getDiscNo() != null && !sourceMetadata.getDiscNo().isEmpty()) {
                merged.setDiscNo(sourceMetadata.getDiscNo());
            }
        }

        copyCreatorCreditsIfMissing(sourceMetadata, merged, true);

        // 已有歌词始终优先，不用自动检索结果覆盖
        if (!isBlank(sourceMetadata.getLyrics())) {
            log.info("保留源文件的歌词信息");
            merged.setLyrics(sourceMetadata.getLyrics());
            merged.setAutomaticLyrics(sourceMetadata.getAutomaticLyrics());
            merged.setLocalPreciseDuration(sourceMetadata.getLocalPreciseDuration());
        }

        // 保留源文件中的风格信息（如果新数据没有）
        if ((merged.getGenres() == null || merged.getGenres().isEmpty()) &&
            (sourceMetadata.getGenres() != null && !sourceMetadata.getGenres().isEmpty())) {
            log.info("保留源文件的风格信息: {}", sourceMetadata.getGenres());
            merged.setGenres(sourceMetadata.getGenres());
        }

        return merged;
    }

    /**
     * 将曲目级创作信息（作曲 / 作词 / 编曲 / 歌词 / 流派）从 {@code from} 补到 {@code target} 中缺失的字段。
     *
     * Release 详情接口不包含曲目级 artist-rels / work-rels，按锁定专辑强制匹配得到的元数据
     * 在这些字段上必然为空；直接用它替换 Recording 查询结果会把已查出的创作人信息冲掉。
     * target 中已有的非空值始终优先。
     *
     * @return target 本身（便于链式赋值）；target 为 null 时返回 null
     */
    public static MusicMetadata preserveTrackCredits(MusicMetadata from, MusicMetadata target) {
        if (from == null || target == null) {
            return target;
        }
        copyCreatorCreditsIfMissing(from, target, false);
        if (isBlank(target.getLyrics()) && !isBlank(from.getLyrics())) {
            target.setLyrics(from.getLyrics());
            target.setAutomaticLyrics(from.getAutomaticLyrics());
            target.setLocalPreciseDuration(from.getLocalPreciseDuration());
        }
        if ((target.getGenres() == null || target.getGenres().isEmpty())
            && from.getGenres() != null && !from.getGenres().isEmpty()) {
            target.setGenres(from.getGenres());
        }
        if (target.getMbMissingCredits() == null && from.getMbMissingCredits() != null) {
            target.setMbMissingCredits(
                MbMissingCreditsEvaluator.applyInstrumentalExemption(from.getMbMissingCredits(), target.getTitle()));
        }
        if (target.getAcoustIdMissing() == null && from.getAcoustIdMissing() != null) {
            target.setAcoustIdMissing(from.getAcoustIdMissing());
        }
        return target;
    }

    /**
     * 用 {@code from}（如 MusicBrainz 识别结果）中非空的曲目级创作信息（作曲 / 作词 / 编曲 / 歌词 / 流派）
     * 覆盖 {@code target}；from 中为空的字段保留 target 原值（如源文件标签）。
     * 只修改 target，不会改动 from。
     *
     * @return target 本身；target 为 null 时返回 null
     */
    public static MusicMetadata overlayTrackCredits(MusicMetadata from, MusicMetadata target) {
        if (from == null || target == null) {
            return target;
        }
        if (!isBlank(from.getComposer())) {
            copyComposer(from, target);
        }
        if (!isBlank(from.getLyricist())) {
            copyLyricist(from, target);
        }
        if (!isBlank(from.getArranger())) {
            copyArranger(from, target);
        }
        if (isBlank(target.getLyrics()) && !isBlank(from.getLyrics())) {
            target.setLyrics(from.getLyrics());
            target.setAutomaticLyrics(from.getAutomaticLyrics());
            target.setLocalPreciseDuration(from.getLocalPreciseDuration());
        }
        if (from.getGenres() != null && !from.getGenres().isEmpty()) {
            target.setGenres(from.getGenres());
        }
        if (target.getMbMissingCredits() == null && from.getMbMissingCredits() != null) {
            target.setMbMissingCredits(
                MbMissingCreditsEvaluator.applyInstrumentalExemption(from.getMbMissingCredits(), target.getTitle()));
        }
        if (target.getAcoustIdMissing() == null && from.getAcoustIdMissing() != null) {
            target.setAcoustIdMissing(from.getAcoustIdMissing());
        }
        return target;
    }

    private static final Set<String> SENTINEL_RECORDING_IDS = Set.of(
        "ONLINE_SEARCH", "LOCAL_TAGS", "FAILED", "REVIEW_REJECTED"
    );

    public enum CreditSource {
        MANUAL, MUSICBRAINZ, LOCAL, ONLINE, NONE
    }

    public record ResolvedCreditRole(
        CreditSource source,
        String display,
        List<String> names,
        List<String> mbids,
        boolean clear
    ) {
        public static ResolvedCreditRole empty() {
            return new ResolvedCreditRole(CreditSource.NONE, null, List.of(), null, false);
        }

        public static ResolvedCreditRole cleared() {
            return new ResolvedCreditRole(CreditSource.MANUAL, null, List.of(), null, true);
        }
    }

    public record ResolvedTrackCredits(
        ResolvedCreditRole composer,
        ResolvedCreditRole lyricist,
        ResolvedCreditRole arranger
    ) {}

    /** 单个人物生效的 MusicBrainz Artist MBID 与排序名。 */
    public record EffectiveEntityMbid(String mbid, String sortName) {}

    /**
     * 合并候选预解析表（仅 {@code RESOLVED} 状态）与人工提交的 {@code entityMbidOverrides}。
     * 覆盖值为空串 {@code ""} 表示显式取消绑定，会移除预解析结果。
     */
    public static Map<String, EffectiveEntityMbid> buildEffectiveEntityMbids(
            Map<String, ReviewItem.EntityMbidResolution> resolvedMap,
            Map<String, String> overrides) {
        Map<String, EffectiveEntityMbid> effective = new LinkedHashMap<>();
        if (resolvedMap != null) {
            for (Map.Entry<String, ReviewItem.EntityMbidResolution> entry : resolvedMap.entrySet()) {
                ReviewItem.EntityMbidResolution res = entry.getValue();
                if (res == null || res.getStatus() != ReviewItem.EntityMbidStatus.RESOLVED) {
                    continue;
                }
                String validMbid = MusicBrainzArtistCache.normalizeValidMbid(res.getSelectedMbid());
                if (validMbid == null) {
                    continue;
                }
                String key = MusicBrainzArtistCache.normalizePersonKey(
                    !isBlank(res.getNormalizedKey()) ? res.getNormalizedKey()
                        : (!isBlank(res.getDisplayName()) ? res.getDisplayName() : entry.getKey()));
                if (!key.isEmpty()) {
                    String sortName = isBlank(res.getSelectedSortName()) ? null : res.getSelectedSortName().trim();
                    effective.put(key, new EffectiveEntityMbid(validMbid, sortName));
                }
            }
        }
        if (overrides != null) {
            for (Map.Entry<String, String> entry : overrides.entrySet()) {
                String key = MusicBrainzArtistCache.normalizePersonKey(entry.getKey());
                if (key.isEmpty()) {
                    continue;
                }
                String rawVal = entry.getValue();
                if (rawVal == null || rawVal.isBlank()) {
                    effective.remove(key);
                    continue;
                }
                String validMbid = MusicBrainzArtistCache.normalizeValidMbid(rawVal);
                if (validMbid == null) {
                    effective.remove(key);
                    continue;
                }
                String sortName = findCandidateSortName(resolvedMap, key, validMbid);
                effective.put(key, new EffectiveEntityMbid(validMbid, sortName));
            }
        }
        return effective;
    }

    private static String findCandidateSortName(Map<String, ReviewItem.EntityMbidResolution> resolvedMap,
                                                String normalizedKey, String validMbid) {
        if (resolvedMap == null || normalizedKey == null || validMbid == null) {
            return null;
        }
        ReviewItem.EntityMbidResolution res = resolvedMap.get(normalizedKey);
        if (res == null) {
            for (ReviewItem.EntityMbidResolution r : resolvedMap.values()) {
                if (r != null && normalizedKey.equals(MusicBrainzArtistCache.normalizePersonKey(
                        !isBlank(r.getNormalizedKey()) ? r.getNormalizedKey() : r.getDisplayName()))) {
                    res = r;
                    break;
                }
            }
        }
        if (res == null) {
            return null;
        }
        if (validMbid.equalsIgnoreCase(res.getSelectedMbid()) && !isBlank(res.getSelectedSortName())) {
            return res.getSelectedSortName().trim();
        }
        if (res.getCandidates() != null) {
            for (ReviewItem.EntityMbidCandidate c : res.getCandidates()) {
                if (c != null && validMbid.equalsIgnoreCase(c.getMbid()) && !isBlank(c.getSortName())) {
                    return c.getSortName().trim();
                }
            }
        }
        return null;
    }

    /**
     * 按“全有或全无（All-or-Nothing）”规则为有序人名列表组装严格位置对齐且无重复的 MBID 列表。
     * 任一成员无合法 UUID 或存在重复 UUID 时返回 {@code null}，防止一维列表错位。
     */
    public static List<String> resolveAlignedEntityMbids(List<String> names,
                                                         Map<String, EffectiveEntityMbid> effectiveMbids) {
        if (names == null || names.isEmpty() || effectiveMbids == null || effectiveMbids.isEmpty()) {
            return null;
        }
        List<String> ids = new ArrayList<>(names.size());
        Set<String> seen = new LinkedHashSet<>();
        for (String name : names) {
            String key = MusicBrainzArtistCache.normalizePersonKey(name);
            if (key.isEmpty()) {
                return null;
            }
            EffectiveEntityMbid hit = effectiveMbids.get(key);
            if (hit == null || hit.mbid() == null || !seen.add(hit.mbid())) {
                return null;
            }
            ids.add(hit.mbid());
        }
        return ids.size() == names.size() ? List.copyOf(ids) : null;
    }

    /** 仅当有序人名列表全部成员均存在非空排序名时返回分号拼接排序名，否则返回 null。 */
    public static String resolveAlignedArtistSort(List<String> names,
                                                  Map<String, EffectiveEntityMbid> effectiveMbids) {
        if (names == null || names.isEmpty() || effectiveMbids == null || effectiveMbids.isEmpty()) {
            return null;
        }
        List<String> sorts = new ArrayList<>(names.size());
        for (String name : names) {
            String key = MusicBrainzArtistCache.normalizePersonKey(name);
            EffectiveEntityMbid hit = effectiveMbids.get(key);
            if (hit == null || isBlank(hit.sortName())) {
                return null;
            }
            sorts.add(hit.sortName().trim());
        }
        return sorts.size() == names.size() ? String.join("; ", sorts) : null;
    }

    /**
     * 判断元数据是否携带真实的 MusicBrainz recordingId（排除各类内部哨兵值）。
     */
    public static boolean hasMusicBrainzRecordingId(MusicMetadata metadata) {
        if (metadata == null || isBlank(metadata.getRecordingId())) {
            return false;
        }
        return !SENTINEL_RECORDING_IDS.contains(metadata.getRecordingId().trim());
    }

    /**
     * 仅叠加队列中除作曲/作词/编曲之外的曲目级辅助信息（歌词、流派），供联网归档配合结构化幕后人员解析使用。
     */
    public static MusicMetadata overlayNonCreatorTrackMetadata(MusicMetadata from, MusicMetadata target) {
        if (from == null || target == null) {
            return target;
        }
        if (isBlank(target.getLyrics()) && !isBlank(from.getLyrics())) {
            target.setLyrics(from.getLyrics());
            target.setAutomaticLyrics(from.getAutomaticLyrics());
            target.setLocalPreciseDuration(from.getLocalPreciseDuration());
        }
        if (from.getGenres() != null && !from.getGenres().isEmpty()) {
            target.setGenres(List.copyOf(from.getGenres()));
        }
        return target;
    }

    /**
     * 从队列持久化的曲目元数据中分离出真正来自 MusicBrainz（而非从原本地文件原样复制）的作曲/作词/编曲字段。
     */
    public static MusicMetadata extractQueuedMusicBrainzCredits(MusicMetadata queued, MusicMetadata local) {
        if (queued == null) {
            return null;
        }
        boolean mbIdentity = hasMusicBrainzRecordingId(queued);
        MusicMetadata extracted = new MusicMetadata();
        boolean any = false;
        if (isQueuedRoleFromMusicBrainz(mbIdentity,
                queued.getComposer(), queued.getComposerIds(),
                local == null ? null : local.getComposer(),
                local == null ? null : local.getComposerIds())) {
            copyComposer(queued, extracted);
            any = true;
        }
        if (isQueuedRoleFromMusicBrainz(mbIdentity,
                queued.getLyricist(), queued.getLyricistIds(),
                local == null ? null : local.getLyricist(),
                local == null ? null : local.getLyricistIds())) {
            copyLyricist(queued, extracted);
            any = true;
        }
        if (isQueuedRoleFromMusicBrainz(mbIdentity,
                queued.getArranger(), queued.getArrangerIds(),
                local == null ? null : local.getArranger(),
                local == null ? null : local.getArrangerIds())) {
            copyArranger(queued, extracted);
            any = true;
        }
        return any ? extracted : null;
    }

    private static boolean isQueuedRoleFromMusicBrainz(boolean mbIdentity,
                                                       String queuedDisplay, List<String> queuedIds,
                                                       String localDisplay, List<String> localIds) {
        if (isBlank(queuedDisplay)) {
            return false;
        }
        boolean hasQueuedIds = queuedIds != null && !queuedIds.isEmpty();
        if (mbIdentity && hasQueuedIds) {
            return true;
        }
        if (isBlank(localDisplay)) {
            return true;
        }
        if (!queuedDisplay.trim().equals(localDisplay.trim())) {
            return true;
        }
        return hasQueuedIds && !Objects.equals(queuedIds, localIds);
    }

    /**
     * 按确定优先级逐字段（作曲 / 作词 / 编曲独立）解析联网归档时的最终幕后人员：
     * 手动编辑 > MusicBrainz 指纹结果 > 本地文件已有标签 > 联网提取（仅高置信度匹配且核验准入）。
     */
    public static ResolvedTrackCredits resolveOnlineTrackCredits(
            ReviewItem.TrackCreditsOverride manualOverride,
            MusicMetadata musicBrainz,
            MusicMetadata local,
            ReviewItem.OnlineTrack onlineTrack,
            boolean onlineConfident) {
        return resolveOnlineTrackCredits(manualOverride, musicBrainz, local, onlineTrack, onlineConfident, true);
    }

    /**
     * 按确定优先级逐字段（作曲 / 作词 / 编曲独立）解析联网归档时的最终幕后人员，
     * 并严格按字段级核验状态执行准入：仅 {@code VERIFIED} 或（启用 {@code applyProbable} 时的）{@code PROBABLE}
     * 允许自动写入；{@code CONFLICT} / {@code NOT_FOUND} / {@code NOT_SEARCHED} 绝不自动采用。
     */
    public static ResolvedTrackCredits resolveOnlineTrackCredits(
            ReviewItem.TrackCreditsOverride manualOverride,
            MusicMetadata musicBrainz,
            MusicMetadata local,
            ReviewItem.OnlineTrack onlineTrack,
            boolean onlineConfident,
            boolean applyProbable) {
        return resolveOnlineTrackCredits(manualOverride, musicBrainz, local, onlineTrack, onlineConfident,
            applyProbable, null, Set.of());
    }

    /**
     * 按确定优先级逐字段（作曲 / 作词 / 编曲独立）解析联网归档时的最终幕后人员与严格对齐的 MBID。
     */
    public static ResolvedTrackCredits resolveOnlineTrackCredits(
            ReviewItem.TrackCreditsOverride manualOverride,
            MusicMetadata musicBrainz,
            MusicMetadata local,
            ReviewItem.OnlineTrack onlineTrack,
            boolean onlineConfident,
            boolean applyProbable,
            Map<String, EffectiveEntityMbid> effectiveEntityMbids,
            Set<String> explicitlyUnboundKeys) {
        Set<String> unbound = explicitlyUnboundKeys == null ? Set.of() : explicitlyUnboundKeys;
        ResolvedCreditRole composer = resolveRole(
            manualOverride == null ? null : manualOverride.getComposers(),
            musicBrainz == null ? null : musicBrainz.getComposer(),
            musicBrainz == null ? null : musicBrainz.getComposers(),
            musicBrainz == null ? null : musicBrainz.getComposerIds(),
            local == null ? null : local.getComposer(),
            local == null ? null : local.getComposers(),
            local == null ? null : local.getComposerIds(),
            extractAdmittedOnlineNames(onlineTrack, "composers", applyProbable),
            onlineConfident,
            effectiveEntityMbids,
            unbound
        );
        ResolvedCreditRole lyricist = resolveRole(
            manualOverride == null ? null : manualOverride.getLyricists(),
            musicBrainz == null ? null : musicBrainz.getLyricist(),
            musicBrainz == null ? null : musicBrainz.getLyricists(),
            musicBrainz == null ? null : musicBrainz.getLyricistIds(),
            local == null ? null : local.getLyricist(),
            local == null ? null : local.getLyricists(),
            local == null ? null : local.getLyricistIds(),
            extractAdmittedOnlineNames(onlineTrack, "lyricists", applyProbable),
            onlineConfident,
            effectiveEntityMbids,
            unbound
        );
        ResolvedCreditRole arranger = resolveRole(
            manualOverride == null ? null : manualOverride.getArrangers(),
            musicBrainz == null ? null : musicBrainz.getArranger(),
            musicBrainz == null ? null : musicBrainz.getArrangers(),
            musicBrainz == null ? null : musicBrainz.getArrangerIds(),
            local == null ? null : local.getArranger(),
            local == null ? null : local.getArrangers(),
            local == null ? null : local.getArrangerIds(),
            extractAdmittedOnlineNames(onlineTrack, "arrangers", applyProbable),
            onlineConfident,
            effectiveEntityMbids,
            unbound
        );
        return new ResolvedTrackCredits(composer, lyricist, arranger);
    }

    public static List<String> extractAdmittedOnlineNames(ReviewItem.OnlineTrack onlineTrack,
                                                           String role, boolean applyProbable) {
        if (onlineTrack == null) {
            return List.of();
        }
        ReviewItem.TrackCreditDetail detail = onlineTrack.getCreditDetail();
        if (detail != null) {
            ReviewItem.CreditFieldResult field = switch (role) {
                case "composers" -> detail.getComposers();
                case "lyricists" -> detail.getLyricists();
                case "arrangers" -> detail.getArrangers();
                default -> null;
            };
            if (field == null || field.getStatus() == null || field.getNames() == null || field.getNames().isEmpty()) {
                return List.of();
            }
            if (field.getStatus() == ReviewItem.CreditStatus.VERIFIED) {
                return cleanDistinctCreditNames(field.getNames());
            }
            if (applyProbable && field.getStatus() == ReviewItem.CreditStatus.PROBABLE) {
                return cleanDistinctCreditNames(field.getNames());
            }
            return List.of();
        }
        // 历史队列条目缺少 creditDetail：保持向后兼容，直接回退读取扁平数组
        return switch (role) {
            case "composers" -> onlineTrack.getComposers();
            case "lyricists" -> onlineTrack.getLyricists();
            case "arrangers" -> onlineTrack.getArrangers();
            default -> List.of();
        };
    }

    private static ResolvedCreditRole resolveRole(
            List<String> manualNames,
            String mbDisplay, List<String> mbNames, List<String> mbIds,
            String localDisplay, List<String> localNames, List<String> localIds,
            List<String> onlineNames, boolean onlineConfident,
            Map<String, EffectiveEntityMbid> effectiveEntityMbids,
            Set<String> explicitlyUnboundKeys) {
        if (manualNames != null) {
            List<String> cleaned = cleanDistinctCreditNames(manualNames);
            if (cleaned.isEmpty()) {
                return ResolvedCreditRole.cleared();
            }
            List<String> alignedIds = resolveAlignedEntityMbids(cleaned, effectiveEntityMbids);
            return new ResolvedCreditRole(CreditSource.MANUAL, String.join(", ", cleaned), cleaned, alignedIds, false);
        }
        if (!isBlank(mbDisplay) || (mbNames != null && !mbNames.isEmpty())) {
            return buildMetadataRole(CreditSource.MUSICBRAINZ, mbDisplay, mbNames, mbIds);
        }
        if (!isBlank(localDisplay) || (localNames != null && !localNames.isEmpty())) {
            ResolvedCreditRole base = buildMetadataRole(CreditSource.LOCAL, localDisplay, localNames, localIds);
            List<String> effectiveNames = !base.names().isEmpty()
                ? base.names()
                : (!isBlank(base.display()) && !ArtistCreditSupport.looksComposite(base.display())
                    ? List.of(base.display()) : List.of());
            boolean anyUnbound = effectiveNames.stream()
                .map(MusicBrainzArtistCache::normalizePersonKey)
                .anyMatch(explicitlyUnboundKeys::contains);
            if (anyUnbound) {
                return new ResolvedCreditRole(CreditSource.LOCAL, base.display(), base.names(), null, false);
            }
            if ((base.mbids() == null || base.mbids().isEmpty()) && !effectiveNames.isEmpty()) {
                List<String> alignedIds = resolveAlignedEntityMbids(effectiveNames, effectiveEntityMbids);
                if (alignedIds != null) {
                    return new ResolvedCreditRole(CreditSource.LOCAL, base.display(), base.names(), alignedIds, false);
                }
            }
            return base;
        }
        if (onlineConfident && onlineNames != null && !onlineNames.isEmpty()) {
            List<String> cleaned = cleanDistinctCreditNames(onlineNames);
            if (!cleaned.isEmpty()) {
                List<String> alignedIds = resolveAlignedEntityMbids(cleaned, effectiveEntityMbids);
                return new ResolvedCreditRole(CreditSource.ONLINE, String.join(", ", cleaned), cleaned, alignedIds, false);
            }
        }
        return ResolvedCreditRole.empty();
    }

    private static ResolvedCreditRole buildMetadataRole(CreditSource source,
                                                        String display, List<String> names, List<String> ids) {
        List<String> cleanedNames = cleanDistinctCreditNames(names);
        String effectiveDisplay = !isBlank(display)
            ? display.trim()
            : (cleanedNames.isEmpty() ? null : String.join(", ", cleanedNames));
        if (isBlank(effectiveDisplay)) {
            return ResolvedCreditRole.empty();
        }
        List<String> effectiveIds = ids == null || ids.isEmpty() ? null : List.copyOf(ids);
        return new ResolvedCreditRole(source, effectiveDisplay, cleanedNames, effectiveIds, false);
    }

    public static List<String> cleanDistinctCreditNames(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> dedup = new LinkedHashSet<>();
        for (String name : raw) {
            if (name != null) {
                String trimmed = name.trim();
                if (!trimmed.isEmpty()) {
                    dedup.add(trimmed);
                }
            }
        }
        return dedup.isEmpty() ? List.of() : List.copyOf(dedup);
    }

    /**
     * 将解析好的幕后人员结果写入目标 {@link MusicMetadata}（含显式清空标志与 MBID 对齐处理）。
     */
    public static MusicMetadata applyResolvedTrackCredits(ResolvedTrackCredits resolved, MusicMetadata target) {
        if (resolved == null || target == null) {
            return target;
        }
        applyResolvedComposer(resolved.composer(), target);
        applyResolvedLyricist(resolved.lyricist(), target);
        applyResolvedArranger(resolved.arranger(), target);
        return target;
    }

    private static void applyResolvedComposer(ResolvedCreditRole role, MusicMetadata target) {
        if (role == null || role.source() == CreditSource.NONE) {
            return;
        }
        if (role.clear()) {
            target.setComposer(null);
            target.setComposers(null);
            target.setComposerIds(null);
            target.setClearComposer(true);
            return;
        }
        target.setClearComposer(false);
        target.setComposer(role.display());
        target.setComposers(role.names().isEmpty() ? null : List.copyOf(role.names()));
        target.setComposerIds(role.mbids() == null ? null : List.copyOf(role.mbids()));
    }

    private static void applyResolvedLyricist(ResolvedCreditRole role, MusicMetadata target) {
        if (role == null || role.source() == CreditSource.NONE) {
            return;
        }
        if (role.clear()) {
            target.setLyricist(null);
            target.setLyricists(null);
            target.setLyricistIds(null);
            target.setClearLyricist(true);
            return;
        }
        target.setClearLyricist(false);
        target.setLyricist(role.display());
        target.setLyricists(role.names().isEmpty() ? null : List.copyOf(role.names()));
        target.setLyricistIds(role.mbids() == null ? null : List.copyOf(role.mbids()));
    }

    private static void applyResolvedArranger(ResolvedCreditRole role, MusicMetadata target) {
        if (role == null || role.source() == CreditSource.NONE) {
            return;
        }
        if (role.clear()) {
            target.setArranger(null);
            target.setArrangers(null);
            target.setArrangerIds(null);
            target.setClearArranger(true);
            return;
        }
        target.setClearArranger(false);
        target.setArranger(role.display());
        target.setArrangers(role.names().isEmpty() ? null : List.copyOf(role.names()));
        target.setArrangerIds(role.mbids() == null ? null : List.copyOf(role.mbids()));
    }

    private static void copyCreatorCreditsIfMissing(MusicMetadata from, MusicMetadata target, boolean logPreserve) {
        if (isBlank(target.getComposer()) && !isBlank(from.getComposer())) {
            if (logPreserve) log.info("保留源文件的作曲家信息: {}", from.getComposer());
            copyComposer(from, target);
        }
        if (isBlank(target.getLyricist()) && !isBlank(from.getLyricist())) {
            if (logPreserve) log.info("保留源文件的作词家信息: {}", from.getLyricist());
            copyLyricist(from, target);
        }
        if (isBlank(target.getArranger()) && !isBlank(from.getArranger())) {
            if (logPreserve) log.info("保留源文件的编曲信息: {}", from.getArranger());
            copyArranger(from, target);
        }
    }

    private static void copyComposer(MusicMetadata from, MusicMetadata target) {
        target.setComposer(from.getComposer());
        target.setComposers(from.getComposers() == null ? null : java.util.List.copyOf(from.getComposers()));
        target.setComposerIds(from.getComposerIds() == null ? null : java.util.List.copyOf(from.getComposerIds()));
    }

    private static void copyLyricist(MusicMetadata from, MusicMetadata target) {
        target.setLyricist(from.getLyricist());
        target.setLyricists(from.getLyricists() == null ? null : java.util.List.copyOf(from.getLyricists()));
        target.setLyricistIds(from.getLyricistIds() == null ? null : java.util.List.copyOf(from.getLyricistIds()));
    }

    private static void copyArranger(MusicMetadata from, MusicMetadata target) {
        target.setArranger(from.getArranger());
        target.setArrangers(from.getArrangers() == null ? null : java.util.List.copyOf(from.getArrangers()));
        target.setArrangerIds(from.getArrangerIds() == null ? null : java.util.List.copyOf(from.getArrangerIds()));
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * 判断标题/文件名是否明确表示特殊版本。
     * 这些版本经常与原唱共享近似指纹，必须作为高优先级的本地证据保留。
     */
    public static boolean hasVersionQualifier(String value) {
        if (value == null || value.trim().isEmpty()) {
            return false;
        }
        String normalized = Normalizer.normalize(value, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT);
        for (String indicator : VERSION_QUALIFIER_CJK_INDICATORS) {
            if (normalized.contains(indicator)) {
                return true;
            }
        }
        for (Pattern pattern : VERSION_QUALIFIER_ASCII_PATTERNS) {
            if (pattern.matcher(normalized).find()) {
                return true;
            }
        }
        return false;
    }
    
    /**
     * 创建基于快速扫描结果的元数据
     * 当AcoustID未关联到详细录音信息但快速扫描已锁定专辑时使用
     */
    public static MusicMetadata createMetadataFromQuickScan(
            MusicMetadata sourceTagsForFallback,
            String lockedAlbumTitle,
            String lockedAlbumArtist,
            String lockedReleaseGroupId,
            String lockedReleaseDate,
            String fileName) {
        
        MusicMetadata detailedMetadata = new MusicMetadata();

        // 优先使用源文件的标签信息
        String titleToUse;
        String artistToUse;

        if (sourceTagsForFallback != null &&
            sourceTagsForFallback.getTitle() != null &&
            !sourceTagsForFallback.getTitle().isEmpty()) {
            // 使用源文件的标题
            titleToUse = sourceTagsForFallback.getTitle();
            log.info("使用源文件标签中的标题: {}", titleToUse);
        } else {
            // 使用文件名作为标题（去掉扩展名）
            int lastDotIndex = fileName.lastIndexOf('.');
            titleToUse = (lastDotIndex > 0) ? fileName.substring(0, lastDotIndex) : fileName;
            log.info("使用文件名作为标题（已去除扩展名）: {}", titleToUse);
        }

        if (sourceTagsForFallback != null &&
            sourceTagsForFallback.getArtist() != null &&
            !sourceTagsForFallback.getArtist().isEmpty()) {
            // 使用源文件的艺术家
            artistToUse = sourceTagsForFallback.getArtist();
            log.info("使用源文件标签中的艺术家: {}", artistToUse);
        } else {
            // 使用锁定的专辑艺术家
            artistToUse = lockedAlbumArtist;
            log.info("使用锁定的专辑艺术家: {}", artistToUse);
        }

        detailedMetadata.setWeakLyricsIdentity(sourceTagsForFallback == null
            || isBlank(sourceTagsForFallback.getTitle()) || isBlank(sourceTagsForFallback.getArtist()));
        detailedMetadata.setTitle(titleToUse);
        detailedMetadata.setArtist(artistToUse);
        if (sourceTagsForFallback != null && java.util.Objects.equals(artistToUse, sourceTagsForFallback.getArtist())
                && sourceTagsForFallback.getArtists() != null && !sourceTagsForFallback.getArtists().isEmpty()) {
            detailedMetadata.setArtists(java.util.List.copyOf(sourceTagsForFallback.getArtists()));
            detailedMetadata.setArtistCredit(sourceTagsForFallback.getArtistCredit());
        }
        detailedMetadata.setAlbumArtist(lockedAlbumArtist);
        detailedMetadata.setAlbum(lockedAlbumTitle);
        detailedMetadata.setReleaseGroupId(lockedReleaseGroupId);
        detailedMetadata.setReleaseDate(lockedReleaseDate);

        // 同时保留源文件的其他标签信息（作曲、作词、歌词、风格等）
        if (sourceTagsForFallback != null) {
            copyCreatorCreditsIfMissing(sourceTagsForFallback, detailedMetadata, false);
            if (sourceTagsForFallback.getLyrics() != null && !sourceTagsForFallback.getLyrics().isEmpty()) {
                detailedMetadata.setLyrics(sourceTagsForFallback.getLyrics());
            }
            if (sourceTagsForFallback.getGenres() != null && !sourceTagsForFallback.getGenres().isEmpty()) {
                detailedMetadata.setGenres(sourceTagsForFallback.getGenres());
            }
            if (sourceTagsForFallback.getDiscNo() != null && !sourceTagsForFallback.getDiscNo().isEmpty()) {
                detailedMetadata.setDiscNo(sourceTagsForFallback.getDiscNo());
            }
            if (sourceTagsForFallback.getTrackNo() != null && !sourceTagsForFallback.getTrackNo().isEmpty()) {
                detailedMetadata.setTrackNo(sourceTagsForFallback.getTrackNo());
            }
        }
        
        return detailedMetadata;
    }
    
    /**
     * 应用锁定的专辑信息到元数据
     */
    public static void applyLockedAlbumInfo(MusicMetadata metadata, 
                                             String lockedAlbumTitle, 
                                             String lockedAlbumArtist,
                                             String lockedReleaseGroupId,
                                             String lockedReleaseDate) {
        if (lockedAlbumTitle != null) {
            log.info("应用锁定的专辑信息: {}", lockedAlbumTitle);
            metadata.setAlbum(lockedAlbumTitle);
            metadata.setAlbumArtist(lockedAlbumArtist);
            metadata.setReleaseGroupId(lockedReleaseGroupId);
            if (lockedReleaseDate != null && !lockedReleaseDate.isEmpty()) {
                metadata.setReleaseDate(lockedReleaseDate);
            }
        }
    }
}
