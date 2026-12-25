package com.lux032.musicautotagger.service;

import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.util.AudioFileOrdering;
import org.jaudiotagger.audio.AudioFile;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 快速扫描服务 - 第一级扫描
 * 
 * 功能:
 * 1. 读取音频文件的现有标签(Artist, Album)
 * 2. 解析文件夹名称(支持常见格式如 "Artist - Album (Year)")
 * 3. 去 MusicBrainz 搜索专辑
 * 4. 使用时长序列匹配验证(匹配度 > 90% 直接完成)
 * 5. 如果失败,返回null以进入第二级指纹扫描
 */
@Slf4j
public class QuickScanService {
    
    private final MusicConfig config;
    private final MusicBrainzClient musicBrainzClient;
    private final DurationSequenceService durationSequenceService;
    private final AudioFingerprintService fingerprintService;
    private final com.lux032.musicautotagger.util.FileSystemUtils fileSystemUtils;
    
    // 文件夹时长序列缓存: 文件夹规范路径 -> 快照绑定的时长序列
    private final Map<String, CachedDurations> folderDurationCache = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CachedDurations {
        final com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot snapshot;
        final List<Integer> durations;

        CachedDurations(com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot snapshot,
                        List<Integer> durations) {
            this.snapshot = snapshot;
            this.durations = durations;
        }
    }
    
    // 文件夹名称解析正则表达式
    // 支持格式: "Artist - Album (Year)", "Artist - Album", "Album (Year)", "Album"
    private static final Pattern FOLDER_PATTERN = Pattern.compile(
        "^(?:(.+?)\\s*-\\s*)?(.+?)(?:\\s*\\(\\d{4}\\))?$"
    );
    
    // 时长匹配阈值 - 90%
    private static final double QUICK_MATCH_THRESHOLD = 0.90;
    
    public QuickScanService(MusicConfig config,
                           MusicBrainzClient musicBrainzClient,
                           DurationSequenceService durationSequenceService,
                           AudioFingerprintService fingerprintService) {
        this.config = config;
        this.musicBrainzClient = musicBrainzClient;
        this.durationSequenceService = durationSequenceService;
        this.fingerprintService = fingerprintService;
        this.fileSystemUtils = new com.lux032.musicautotagger.util.FileSystemUtils(config);
    }
    
    /**
     * 执行快速扫描
     * @param audioFile 音频文件
     * @param musicFilesInFolder 文件夹内音乐文件数量
     * @return 如果快速扫描成功返回结果,否则返回null进入第二级扫描
     */
    public QuickScanResult quickScan(File audioFile, int musicFilesInFolder) {
        return quickScan(audioFile, musicFilesInFolder, null);
    }

    /**
     * 执行快速扫描（可指定预提取的时长序列）
     * @param audioFile 音频文件
     * @param musicFilesInFolder 文件夹内音乐文件数量
     * @param folderDurations 预提取的时长序列（可为空）
     * @return 如果快速扫描成功返回结果,否则返回null进入第二级扫描
     */
    public QuickScanResult quickScan(File audioFile, int musicFilesInFolder, List<Integer> folderDurations) {
        return quickScan(audioFile, musicFilesInFolder, true, folderDurations);
    }

    /**
     * @param musicFilesCountReliable false 时，曲目数仅供日志使用，不参与候选过滤或评分
     */
    public QuickScanResult quickScan(File audioFile, int musicFilesInFolder,
                                     boolean musicFilesCountReliable, List<Integer> folderDurations) {
        return quickScan(audioFile, musicFilesInFolder, musicFilesCountReliable, folderDurations, null);
    }

    /**
     * @param folderSnapshot 当前目录的音频快照，用于防止复用陈旧的目录时长缓存
     */
    public QuickScanResult quickScan(File audioFile, int musicFilesInFolder,
                                     boolean musicFilesCountReliable, List<Integer> folderDurations,
                                     com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot folderSnapshot) {
        return quickScan(audioFile, musicFilesInFolder, musicFilesCountReliable, folderDurations, folderSnapshot, null);
    }

    /**
     * @param folderSnapshot      当前目录的音频快照，用于防止复用陈旧的目录时长缓存
     * @param inspectedAudioFiles 与 folderSnapshot 同步采集的音频文件列表（非空时直接基于该集合提取时长，避免二次扫盘产生口径分裂）
     */
    public QuickScanResult quickScan(File audioFile, int musicFilesInFolder,
                                     boolean musicFilesCountReliable, List<Integer> folderDurations,
                                     com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot folderSnapshot,
                                     List<File> inspectedAudioFiles) {
        log.info("========================================");
        log.info("开始第一级快速扫描: {}", audioFile.getName());
        log.info("========================================");
        
        try {
            // 1. 收集专辑信息(从标签和文件夹名)
            AlbumSearchInfo searchInfo = collectAlbumInfo(audioFile);
            
            if (searchInfo == null || !searchInfo.isValid()) {
                log.info("未能从标签或文件夹提取专辑信息,跳过快速扫描");
                return null;
            }
            
            log.info("提取到专辑信息 - Artist: {}, Album: {}", 
                searchInfo.getArtist(), searchInfo.getAlbum());
            
            // 2. 在 MusicBrainz 搜索专辑
            List<MusicMetadata> searchResults =
                searchByAlbumInfo(searchInfo);
            
            if (searchResults == null || searchResults.isEmpty()) {
                log.info("MusicBrainz 未找到匹配专辑,进入第二级扫描");
                return null;
            }
            
            log.info("找到 {} 个候选专辑", searchResults.size());
            
            // 3. 提取文件夹时长序列（如有预提取则直接使用）
            List<Integer> durationsToUse = folderDurations;
            if (durationsToUse == null || durationsToUse.isEmpty()) {
                durationsToUse = extractFolderDurations(audioFile.getParentFile(), folderSnapshot, inspectedAudioFiles);
            } else {
                cacheFolderDurations(audioFile.getParentFile(), durationsToUse, folderSnapshot);
            }
            
            if (durationsToUse == null || durationsToUse.isEmpty()) {
                log.warn("无法提取文件夹时长序列,进入第二级扫描");
                return null;
            }
            
            log.info("文件夹时长序列: {}首", durationsToUse.size());
            
            // 4. 为每个候选专辑获取时长序列并匹配
            File parentDir = audioFile.getParentFile();
            File albumRootDir = parentDir != null ? getAlbumRootDirectory(parentDir) : null;
            File nameDir = albumRootDir != null ? albumRootDir : parentDir;
            String folderName = nameDir != null ? nameDir.getName() : "";

            QuickScanResult bestMatch = findBestMatchByDuration(
                searchResults, durationsToUse, musicFilesInFolder, musicFilesCountReliable, folderName
            );
            
            if (bestMatch != null && bestMatch.getSimilarity() >= QUICK_MATCH_THRESHOLD) {
                log.info("========================================");
                log.info("✓ 快速扫描成功! 相似度: {}%",
                    String.format("%.2f", bestMatch.getSimilarity() * 100));
                log.info("专辑: {} - {}", 
                    bestMatch.getMetadata().getAlbumArtist(), 
                    bestMatch.getMetadata().getAlbum());
                log.info("========================================");
                return bestMatch;
            } else {
                log.info("时长匹配度未达标({}%), 进入第二级扫描", 
                    bestMatch != null ? String.format("%.2f", bestMatch.getSimilarity() * 100) : "0");
                return null;
            }
            
        } catch (Exception e) {
            log.warn("快速扫描过程出错,进入第二级扫描: {}", e.getMessage());
            return null;
        }
    }

    private void cacheFolderDurations(File folder, List<Integer> durations,
                                      com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot snapshot) {
        if (durations == null || durations.isEmpty()) {
            return;
        }
        try {
            File albumRootDir = getAlbumRootDirectory(folder);
            String folderPath;
            try {
                folderPath = albumRootDir.getCanonicalPath();
            } catch (java.io.IOException e) {
                folderPath = albumRootDir.getAbsolutePath();
            }
            com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot effectiveSnapshot =
                snapshot != null ? snapshot : fileSystemUtils.captureFolderAudioSnapshot(albumRootDir, false);
            folderDurationCache.put(folderPath, new CachedDurations(effectiveSnapshot, durations));
        } catch (Exception e) {
            log.debug("缓存时长序列失败: {}", e.getMessage());
        }
    }

    /**
     * 清除指定目录（及其对应专辑根目录）的快速扫描时长序列缓存。
     * 同时清理原路径、绝对路径与规范路径键，避免路径形态差异导致漏清。
     */
    public void clearFolderCache(String folderPath) {
        if (folderPath == null || folderPath.isBlank()) {
            return;
        }
        folderDurationCache.remove(folderPath);
        File dir = new File(folderPath);
        folderDurationCache.remove(dir.getAbsolutePath());
        try {
            folderDurationCache.remove(dir.getCanonicalPath());
        } catch (java.io.IOException ignored) {
        }
        File albumRootDir = getAlbumRootDirectory(dir);
        if (albumRootDir != null) {
            folderDurationCache.remove(albumRootDir.getAbsolutePath());
            try {
                folderDurationCache.remove(albumRootDir.getCanonicalPath());
            } catch (java.io.IOException ignored) {
            }
        }
    }
    
    /**
     * 收集专辑信息(从标签和文件夹名)
     */
    private AlbumSearchInfo collectAlbumInfo(File audioFile) {
        String artist = null;
        String album = null;
        
        // 优先从音频标签读取
        try {
            AudioFile af = AudioFileIO.read(audioFile);
            Tag tag = af.getTag();
            
            if (tag != null) {
                artist = tag.getFirst(FieldKey.ARTIST);
                album = tag.getFirst(FieldKey.ALBUM);
                
                // 如果没有 ARTIST,尝试 ALBUM_ARTIST
                if (artist == null || artist.trim().isEmpty()) {
                    artist = tag.getFirst(FieldKey.ALBUM_ARTIST);
                }
                
                log.debug("从标签读取 - Artist: {}, Album: {}", artist, album);
            }
        } catch (Exception e) {
            log.debug("读取标签失败: {}", e.getMessage());
        }
        
        // 如果标签中没有完整信息,尝试从文件夹名解析（多碟子目录优先使用专辑根目录名，避免把 "Disc 1" 当专辑名）
        if ((artist == null || artist.trim().isEmpty()) || 
            (album == null || album.trim().isEmpty())) {
            
            File parentDir = audioFile.getParentFile();
            File albumRootDir = getAlbumRootDirectory(parentDir);
            String folderName = (albumRootDir != null ? albumRootDir : parentDir).getName();
            Matcher matcher = FOLDER_PATTERN.matcher(folderName);
            
            if (matcher.matches()) {
                String parsedArtist = matcher.group(1);
                String parsedAlbum = matcher.group(2);
                
                if (artist == null || artist.trim().isEmpty()) {
                    artist = parsedArtist != null ? parsedArtist.trim() : null;
                }
                if (album == null || album.trim().isEmpty()) {
                    album = parsedAlbum != null ? parsedAlbum.trim() : null;
                }
                
                log.debug("从文件夹名解析 - Artist: {}, Album: {}", artist, album);
            }
        }
        
        if (album != null && !album.trim().isEmpty()) {
            return new AlbumSearchInfo(artist, album);
        }
        
        return null;
    }
    
    /**
     * 在 MusicBrainz 搜索专辑
     */
    private List<MusicMetadata> searchByAlbumInfo(AlbumSearchInfo searchInfo) {
        try {
            // 使用 MusicBrainz 的搜索 API
            // 注意: 这需要在 MusicBrainzClient 中添加搜索方法
            return musicBrainzClient.searchAlbum(
                searchInfo.getAlbum(), 
                searchInfo.getArtist()
            );
        } catch (Exception e) {
            log.warn("搜索专辑失败: {}", e.getMessage());
            return null;
        }
    }
    
    /**
     * 提取文件夹内所有音频文件的时长序列
     * 支持递归扫描子文件夹（如 CD1, CD2 等多CD专辑结构）
     *
     * 使用缓存机制，避免重复提取同一文件夹的时长序列
     *
     * 规则：音频所在目录（Disc/CD 子目录上升一级）为专辑根目录，扫描其自身及碟片子目录下的音频文件
     */
    private List<Integer> extractFolderDurations(
            File folder,
            com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot providedSnapshot,
            List<File> inspectedAudioFiles) {
        try {
            // 获取专辑根目录
            File albumRootDir = getAlbumRootDirectory(folder);
            
            // 使用专辑根目录作为缓存键
            String folderPath;
            try {
                folderPath = albumRootDir.getCanonicalPath();
            } catch (java.io.IOException e) {
                folderPath = albumRootDir.getAbsolutePath();
            }
            
            com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot currentSnapshot =
                providedSnapshot != null ? providedSnapshot : fileSystemUtils.captureFolderAudioSnapshot(albumRootDir, false);

            // 检查缓存：仅当目录音频快照一致时复用，防止文件增删后沿用旧时长序列
            CachedDurations cached = folderDurationCache.get(folderPath);
            if (cached != null
                && cached.durations != null
                && !cached.durations.isEmpty()
                && java.util.Objects.equals(cached.snapshot, currentSnapshot)) {
                log.debug("使用专辑时长序列缓存: {} ({}首)", albumRootDir.getName(), cached.durations.size());
                return cached.durations;
            }
            
            List<File> audioFiles;
            com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot snapshotForCache = currentSnapshot;
            boolean verifySnapshotAfterExtract = false;
            if (inspectedAudioFiles != null && !inspectedAudioFiles.isEmpty()) {
                // 直接沿用巡检阶段与 folderSnapshot 同步采集的文件列表，杜绝二次扫盘导致曲目数与时长序列口径不一致
                audioFiles = new ArrayList<>(inspectedAudioFiles);
                AudioFileOrdering.sort(audioFiles);
            } else {
                // 兼容未传入 inspectedAudioFiles 的历史调用方：采集快照+受限文件并在提取后校验目录未发生并发变更
                log.debug("递归扫描专辑根目录: {}", albumRootDir.getName());
                com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioCapture capture =
                    fileSystemUtils.captureFolderAudio(albumRootDir, false);
                audioFiles = new ArrayList<>(capture.getAudioFiles());
                AudioFileOrdering.sort(audioFiles);
                snapshotForCache = capture.getSnapshot();
                verifySnapshotAfterExtract = true;
            }
            
            if (audioFiles.isEmpty()) {
                return null;
            }
            
            log.debug("在专辑文件夹 {} 中找到 {} 个音频文件",
                albumRootDir.getName(), audioFiles.size());
            
            // 提取时长序列
            List<Integer> durations = fingerprintService.extractDurationSequence(audioFiles);
            
            // 缓存结果（与对应目录快照强绑定；未传入 inspectedAudioFiles 时校验扫描期间目录未变化）
            if (durations != null && !durations.isEmpty()) {
                boolean safeToCache = true;
                if (verifySnapshotAfterExtract) {
                    com.lux032.musicautotagger.util.FileSystemUtils.FolderAudioSnapshot afterSnapshot =
                        fileSystemUtils.captureFolderAudioSnapshot(albumRootDir, false);
                    safeToCache = java.util.Objects.equals(afterSnapshot, snapshotForCache);
                    if (providedSnapshot != null && !java.util.Objects.equals(providedSnapshot, snapshotForCache)) {
                        log.debug("快速扫描提取时长期间目录快照已变化（{} -> {} 首），按最新快照缓存结果",
                            providedSnapshot.getAudioFileCount(), snapshotForCache.getAudioFileCount());
                    }
                }
                if (safeToCache && snapshotForCache != null) {
                    folderDurationCache.put(folderPath, new CachedDurations(snapshotForCache, durations));
                    log.debug("已缓存专辑时长序列: {} ({}首)", albumRootDir.getName(), durations.size());
                }
            }
            
            return durations;
            
        } catch (Exception e) {
            log.warn("提取文件夹时长序列失败: {}", e.getMessage());
            return null;
        }
    }
    
    /**
     * 收集单层文件夹中的音频文件（不递归）
     */
    private List<File> collectAudioFilesSingleLevel(File folder) {
        List<File> audioFiles = new ArrayList<>();
        
        File[] files = folder.listFiles();
        if (files == null) {
            return audioFiles;
        }
        
        for (File file : files) {
            if (file.isFile() && isAudioFile(file)) {
                audioFiles.add(file);
            }
        }
        
        AudioFileOrdering.sort(audioFiles);
        
        return audioFiles;
    }
    
    /**
     * 递归收集文件夹及其子文件夹中的所有音频文件
     * 文件按完整路径排序，确保多CD专辑的正确顺序
     *
     * @param folder 要扫描的文件夹
     * @return 排序后的音频文件列表
     */
    private List<File> collectAudioFilesRecursively(File folder) {
        List<File> audioFiles = new ArrayList<>();
        collectAudioFilesRecursively(folder, audioFiles, false);
        
        // 优先使用标签曲序；无标签时数字感知地处理 CD1/CD10 与文件名前缀。
        AudioFileOrdering.sort(audioFiles);
        
        return audioFiles;
    }
    
    /**
     * 递归收集音频文件的辅助方法
     */
    private void collectAudioFilesRecursively(File folder, List<File> result, boolean insideDiscFolder) {
        if (!folder.isDirectory()) {
            return;
        }
        
        File[] files = folder.listFiles();
        if (files == null) {
            return;
        }
        
        for (File file : files) {
            if (file.isDirectory()) {
                // 只递归进入碟片子目录（Disc 1 / CD2 …），其他子目录是独立的专辑
                if (insideDiscFolder || com.lux032.musicautotagger.util.FileSystemUtils.isDiscFolderName(file.getName())) {
                    collectAudioFilesRecursively(file, result, true);
                }
            } else if (isAudioFile(file)) {
                // 添加音频文件
                result.add(file);
            }
        }
    }
    
    /**
     * 判断文件是否为支持的音频格式
     */
    private boolean isAudioFile(File file) {
        return fileSystemUtils.isMusicFile(file);
    }
    
    /**
     * 获取专辑根目录（与 FileSystemUtils 共用同一规则，保证各处文件夹缓存键一致）。
     * 音频所在目录即专辑根；仅 Disc/CD 子目录上升一级。
     */
    private File getAlbumRootDirectory(File folder) {
        return com.lux032.musicautotagger.util.FileSystemUtils.resolveAlbumRootForFolder(
            folder, config.getMonitorDirectory());
    }
    
    /**
     * 根据时长序列找到最佳匹配。
     * 同时应用超集曲目数保护与被淘汰跨专辑强竞争对手 margin 校验，
     * 避免异专辑合集在真版本因少量曲目未覆盖被淘汰后通过快速扫描无竞争误锁。
     */
    private QuickScanResult findBestMatchByDuration(
            List<MusicMetadata> candidates,
            List<Integer> folderDurations,
            int musicFilesInFolder,
            boolean musicFilesCountReliable,
            String folderName) {

        List<DurationSequenceService.AlbumDurationInfo> coveringInfos = new ArrayList<>();
        List<DurationSequenceService.AlbumDurationInfo> excludedRivalInfos = new ArrayList<>();
        Map<DurationSequenceService.AlbumDurationInfo, MusicMetadata> metadataByCandidate =
            new java.util.IdentityHashMap<>();
        java.util.Set<String> seenReleaseGroups = new java.util.HashSet<>();

        int localCount = folderDurations.size();
        int maxAllowed = DurationSequenceService.maxAllowedCandidateTrackCount(localCount, musicFilesCountReliable);

        for (MusicMetadata candidate : candidates) {
            try {
                String releaseGroupId = candidate.getReleaseGroupId();
                if (releaseGroupId == null || releaseGroupId.isEmpty()) {
                    log.debug("候选专辑 {} 没有 Release Group ID，跳过", candidate.getAlbum());
                    continue;
                }
                if (!seenReleaseGroups.add(releaseGroupId)) {
                    log.debug("候选专辑 {} (Release Group {}) 已评估，跳过重复搜索项",
                        candidate.getAlbum(), releaseGroupId);
                    continue;
                }

                // 获取专辑时长序列
                MusicBrainzClient.AlbumDurationResult durationResult =
                    musicBrainzClient.getAlbumDurationSequence(releaseGroupId);
                if (durationResult == null) {
                    log.debug("候选专辑 {} 未返回时长结果，跳过", candidate.getAlbum());
                    continue;
                }
                List<Integer> albumDurations = durationResult.getDurations();

                // 快速扫描实际已经选中了一个具体 Release；把它带回上层，避免后续仅凭
                // Release Group + 单曲时长再次选版/选曲。伴奏与原唱等长时，这一点尤其重要。
                boolean releaseChanged = false;
                if (durationResult.getReleaseId() != null && !durationResult.getReleaseId().isEmpty()) {
                    releaseChanged = !durationResult.getReleaseId().equals(candidate.getReleaseId());
                    candidate.setReleaseId(durationResult.getReleaseId());
                    if (durationResult.getReleaseDate() != null && !durationResult.getReleaseDate().isBlank()) {
                        candidate.setReleaseDate(durationResult.getReleaseDate());
                    } else if (releaseChanged) {
                        candidate.setReleaseDate(null);
                    }
                }
                int durationCount = albumDurations != null ? albumDurations.size() : 0;
                int effectiveCandidateTrackCount = Math.max(durationResult.getTrackCount(), durationCount);
                if (effectiveCandidateTrackCount <= 0 && !releaseChanged) {
                    effectiveCandidateTrackCount = candidate.getTrackCount();
                }
                if (effectiveCandidateTrackCount > 0) {
                    candidate.setTrackCount(effectiveCandidateTrackCount);
                } else if (releaseChanged) {
                    candidate.setTrackCount(0);
                }

                if (albumDurations == null || albumDurations.isEmpty()) {
                    log.debug("候选专辑 {} 没有时长数据，跳过", candidate.getAlbum());
                    continue;
                }

                // 超集曲目数保护：即使曲目数输入不可靠，也不得将小/中型目录快速锁定到曲目数远超本地的大合集
                if (DurationSequenceService.isExcessiveSuperset(
                        localCount, effectiveCandidateTrackCount, musicFilesCountReliable)) {
                    log.info("候选专辑 {} ({}首) 曲目数远超本地 {} 首（允许上限 {} 首），跳过快速锁定",
                        candidate.getAlbum(), effectiveCandidateTrackCount, localCount, maxAllowed);
                    continue;
                }

                String candidateTitle = (durationResult.getReleaseTitle() != null && !durationResult.getReleaseTitle().isBlank())
                    ? durationResult.getReleaseTitle() : candidate.getAlbum();
                String candidateArtist = (durationResult.getAlbumArtist() != null && !durationResult.getAlbumArtist().isBlank())
                    ? durationResult.getAlbumArtist() : candidate.getAlbumArtist();
                DurationSequenceService.AlbumDurationInfo durationInfo =
                    new DurationSequenceService.AlbumDurationInfo(
                        releaseGroupId,
                        candidate.getReleaseId(),
                        candidateTitle,
                        candidateArtist,
                        albumDurations,
                        durationResult.getMediaFormat(),
                        durationResult.getReleaseType() != null ? durationResult.getReleaseType() : candidate.getReleaseType(),
                        durationResult.isCompilation() || candidate.isCompilation());
                durationInfo.setReleaseTrackCount(effectiveCandidateTrackCount);
                durationInfo.setReleaseCountry(durationResult.getReleaseCountry());
                durationInfo.setReleaseDate(candidate.getReleaseDate());

                // 一对一覆盖检查：DTW 容忍多出来的曲目（63 首对 5 首的单曲实测也有 96.7%），
                // 本地有曲目不在这个版本里时不能靠快速扫描锁定；但未覆盖数处于合理范围时，
                // 保留为被淘汰的跨专辑强竞争候选参与 margin 校验。
                int unmatched = DurationSequenceService.countUnmatchedLocalTracks(
                    folderDurations, albumDurations, durationResult.getTrackCount());
                if (unmatched > 0) {
                    log.info("候选专辑 {} ({}首) 无法覆盖本地 {} 首中的 {} 首，跳过快速锁定",
                        candidate.getAlbum(), effectiveCandidateTrackCount, localCount, unmatched);
                    if (DurationSequenceService.isPlausibleMissingTracks(localCount, unmatched)) {
                        excludedRivalInfos.add(durationInfo);
                    }
                    continue;
                }

                if (musicFilesCountReliable && effectiveCandidateTrackCount > 0 &&
                    Math.abs(effectiveCandidateTrackCount - musicFilesInFolder) >
                        Math.max(2, (int) Math.ceil(musicFilesInFolder * 0.20))) {
                    log.debug("候选专辑 {} 的曲目数({})与可靠文件数({})差异过大，跳过快速锁定",
                        candidate.getAlbum(), effectiveCandidateTrackCount, musicFilesInFolder);
                    excludedRivalInfos.add(durationInfo);
                    continue;
                }

                coveringInfos.add(durationInfo);
                metadataByCandidate.put(durationInfo, candidate);
            } catch (Exception e) {
                log.warn("检查候选专辑失败: {} - {}",
                    candidate.getAlbum(), e.getMessage());
            }
        }

        if (coveringInfos.isEmpty()) {
            return null;
        }

        DurationSequenceService.AlbumMatchResult matchResult =
            durationSequenceService.selectBestMatchWithFolderName(
                folderDurations, coveringInfos, excludedRivalInfos, folderName);
        if (matchResult == null) {
            log.info("快速扫描存在跨专辑竞争歧义或未达相似度门槛，交由第二级指纹扫描确认");
            return null;
        }

        MusicMetadata winner = metadataByCandidate.get(matchResult.getAlbumInfo());
        if (winner == null) {
            return null;
        }

        double rawDurationSimilarity = matchResult.getDurationSimilarity();
        log.info("候选专辑: {} - {} (原始时长相似度: {}%, 综合得分: {})",
            winner.getAlbumArtist(), winner.getAlbum(),
            String.format("%.2f", rawDurationSimilarity * 100),
            String.format("%.2f", matchResult.getSimilarity()));

        return new QuickScanResult(winner, rawDurationSimilarity);
    }
    
    // ==================== 数据类 ====================
    
    /**
     * 专辑搜索信息
     */
    @Data
    private static class AlbumSearchInfo {
        private final String artist;
        private final String album;
        
        public AlbumSearchInfo(String artist, String album) {
            this.artist = artist;
            this.album = album;
        }
        
        public boolean isValid() {
            return album != null && !album.trim().isEmpty();
        }
    }
    
    /**
     * 快速扫描结果
     */
    @Data
    public static class QuickScanResult {
        private final MusicMetadata metadata;
        private final double similarity;
        
        public QuickScanResult(MusicMetadata metadata, double similarity) {
            this.metadata = metadata;
            this.similarity = similarity;
        }
        
        public boolean isHighConfidence() {
            return similarity >= QUICK_MATCH_THRESHOLD;
        }
    }
}
