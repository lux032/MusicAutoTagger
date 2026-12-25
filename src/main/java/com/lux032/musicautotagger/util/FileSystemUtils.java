package com.lux032.musicautotagger.util;

import lombok.extern.slf4j.Slf4j;
import com.lux032.musicautotagger.config.MusicConfig;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jaudiotagger.audio.AudioFileIO;
import org.jaudiotagger.tag.FieldKey;
import org.jaudiotagger.tag.Tag;

/**
 * 文件系统工具类
 * 负责文件系统相关的工具方法
 */
@Slf4j
public class FileSystemUtils {
    
    private final MusicConfig config;

    private static final Pattern LEADING_NUMBER = Pattern.compile("^\\s*(\\d+)");
    private static final Pattern DECLARED_TOTAL = Pattern.compile("/\\s*(\\d+)");
    private static final Pattern CUE_INDEX_LINE = Pattern.compile(
        "(?i)^INDEX\\s+(\\d{1,2})\\s+(\\d{1,3}):([0-5]\\d):([0-6]\\d|7[0-4])$");
    private static final Set<String> VALID_CUE_TRACK_MODES = Set.of(
        "AUDIO", "CDG", "MODE1/2048", "MODE1/2352", "MODE2/2336", "MODE2/2352", "CDI/2336", "CDI/2352");
    private static final Set<String> VALID_CUE_FILE_TYPES = Set.of(
        "WAVE", "MP3", "AIFF", "BINARY", "MOTOROLA", "FLAC");
    private static final long MAX_CUE_FILE_BYTES = 2L * 1024 * 1024;
    /**
     * 附加音频（bonus / 试听 / DJ mix 等）的命名特征。
     * 只作为 soft 信号：它也会命中合法曲名（如一首叫 Sample 的歌）
     * 和 MB 确实收录的 Bonus Disc。
     */
    private static final Pattern AUXILIARY_AUDIO = Pattern.compile(
        "(?i)(^|[\\s._\\-\\[\\]()])(bonus|sample|preview|snippet|试听|花絮|dj[\\s._-]*mix)([\\s._\\-\\[\\]()]|$)");

    /**
     * 专辑根目录 -> 最近一次的统计结果。
     * {@link #inspectMusicFilesInFolder(File)} 会递归扫目录并读取**每个**文件的标签，
     * 而它是逐文件调用的——不缓存的话一张 n 轨专辑会产生 n² 次标签读取。
     */
    private final Map<String, CachedInspection> inspectionCache = new java.util.concurrent.ConcurrentHashMap<>();

    private static final class CachedInspection {
        private final MusicFileCountResult result;
        private final FolderAudioSnapshot snapshot;
        private final long computedAt;

        CachedInspection(MusicFileCountResult result, FolderAudioSnapshot snapshot) {
            this.result = result;
            this.snapshot = snapshot;
            this.computedAt = System.currentTimeMillis();
        }
    }

    private static final class SnapshotCapture {
        final FolderAudioSnapshot snapshot;
        final List<File> audioFiles;
        final List<File> cueFiles;

        SnapshotCapture(FolderAudioSnapshot snapshot, List<File> audioFiles, List<File> cueFiles) {
            this.snapshot = snapshot;
            this.audioFiles = audioFiles;
            this.cueFiles = cueFiles;
        }
    }

    /** 目录音频快照 + 本次 stat 收集的受限音频文件列表（避免调用方再次扫盘引入竞态）。 */
    public static final class FolderAudioCapture {
        private final FolderAudioSnapshot snapshot;
        private final List<File> audioFiles;

        public FolderAudioCapture(FolderAudioSnapshot snapshot, List<File> audioFiles) {
            this.snapshot = snapshot;
            this.audioFiles = Collections.unmodifiableList(new ArrayList<>(audioFiles));
        }

        public FolderAudioSnapshot getSnapshot() { return snapshot; }
        public List<File> getAudioFiles() { return audioFiles; }
    }

    /**
     * 轻量不可变目录音频快照：仅通过文件系统 stat 构造，不读取音频标签。
     * 用于巡检缓存失效、监控目录静默稳定检测以及全链路目录缓存的快照强绑定。
     */
    public static final class FolderAudioSnapshot {
        private final String folderPath;
        private final int audioFileCount;
        private final List<String> audioEntries;
        private final Set<String> audioRelativeKeys;
        private final Map<String, String> audioEntrySignatures;
        private final List<String> cueEntries;
        private final boolean hasTempFiles;
        private final boolean hasZeroByteAudio;
        private final long latestAudioModifiedMs;

        public FolderAudioSnapshot(String folderPath,
                                   List<String> audioEntries,
                                   Set<String> audioRelativeKeys,
                                   Map<String, String> audioEntrySignatures,
                                   List<String> cueEntries,
                                   boolean hasTempFiles,
                                   boolean hasZeroByteAudio,
                                   long latestAudioModifiedMs) {
            this.folderPath = folderPath == null ? "" : folderPath;
            this.audioEntries = Collections.unmodifiableList(new ArrayList<>(audioEntries));
            this.audioFileCount = this.audioEntries.size();
            this.audioRelativeKeys = Collections.unmodifiableSet(new LinkedHashSet<>(audioRelativeKeys));
            this.audioEntrySignatures = Collections.unmodifiableMap(new LinkedHashMap<>(audioEntrySignatures));
            this.cueEntries = Collections.unmodifiableList(new ArrayList<>(cueEntries));
            this.hasTempFiles = hasTempFiles;
            this.hasZeroByteAudio = hasZeroByteAudio;
            this.latestAudioModifiedMs = latestAudioModifiedMs;
        }

        public String getFolderPath() { return folderPath; }
        public int getAudioFileCount() { return audioFileCount; }
        public List<String> getAudioEntries() { return audioEntries; }
        public Set<String> getAudioRelativeKeys() { return audioRelativeKeys; }
        /** relativeKey -> "size|lastModified" */
        public Map<String, String> getAudioEntrySignatures() { return audioEntrySignatures; }
        public List<String> getCueEntries() { return cueEntries; }
        public boolean hasTempFiles() { return hasTempFiles; }
        public boolean hasZeroByteAudio() { return hasZeroByteAudio; }
        public long getLatestAudioModifiedMs() { return latestAudioModifiedMs; }

        /** 判断指定相对路径音频在当前快照中是否仍存在且大小与修改时间未变。 */
        public boolean matchesAudioEntry(String relativeKey, long length, long lastModified) {
            if (relativeKey == null) return false;
            String expected = audioEntrySignatures.get(relativeKey);
            return expected != null && expected.equals(length + "|" + lastModified);
        }

        /** 仅比较音频文件集合（不含 .cue 或临时文件）是否一致。 */
        public boolean hasSameAudioFiles(FolderAudioSnapshot other) {
            return other != null && audioEntries.equals(other.audioEntries);
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof FolderAudioSnapshot that)) return false;
            return hasTempFiles == that.hasTempFiles
                && audioEntries.equals(that.audioEntries)
                && cueEntries.equals(that.cueEntries);
        }

        @Override
        public int hashCode() {
            return Objects.hash(audioEntries, cueEntries, hasTempFiles);
        }

        @Override
        public String toString() {
            return "FolderAudioSnapshot{count=" + audioFileCount
                + ", cues=" + cueEntries.size()
                + ", temp=" + hasTempFiles + "}";
        }
    }

    /** 目录内容可能边下载边处理，缓存只保持短时间，避免锁死早期的不完整快照。 */
    private static final long INSPECTION_CACHE_TTL_MS = 30_000;

    public FileSystemUtils(MusicConfig config) {
        this.config = config;
    }

    /** 专辑处理完成 / 失败收尾时调用，丢弃该目录的统计缓存。 */
    public void invalidateInspection(String folderPath) {
        if (folderPath != null) {
            inspectionCache.remove(folderPath);
        }
    }
    
    /**
     * 检查文件夹是否包含临时文件(下载未完成)
     * 常见下载工具临时文件扩展名:
     * - qBittorrent: .!qB (旧版本使用 .!qb)
     * - Transmission: .part
     * - uTorrent/BitTorrent: .ut!
     * - Chrome/Firefox: .crdownload, .tmp
     */
    public boolean hasTempFilesInFolder(File audioFile) {
        File parentDir = audioFile.getParentFile();
        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory()) {
            return false;
        }
        
        File[] files = parentDir.listFiles();
        if (files == null) {
            return false;
        }
        
        // 临时文件扩展名列表
        String[] tempExtensions = {".!qb", ".!qB", ".part", ".ut!", ".crdownload", ".tmp", ".download"};
        
        for (File file : files) {
            if (!file.isFile()) {
                continue;
            }
            
            String fileName = file.getName().toLowerCase();
            for (String tempExt : tempExtensions) {
                if (fileName.endsWith(tempExt.toLowerCase())) {
                    log.info("检测到临时文件: {}", file.getName());
                    return true;
                }
            }
        }
        
        return false;
    }
    
    /**
     * 统计文件所在文件夹内的音乐文件数量（智能递归，支持多CD专辑）
     *
     * 逻辑:
     * - 如果父文件夹是监控目录本身，只统计当前层级（避免混入其他专辑）
     * - 如果父文件夹是多CD专辑的子文件夹（如 Disc 1, CD1），向上获取专辑根目录
     * - 如果父文件夹是专辑根目录，递归统计（支持多CD专辑）
     */
    public int countMusicFilesInFolder(File audioFile) {
        return inspectMusicFilesInFolder(audioFile).getCount();
    }

    /**
     * 统计音乐文件，并同时判断这个数字能否代表一张完整、单一的专辑。
     * 不可靠时调用方仍可将 count 用于队列/样本规模控制，但不得用于候选发行版评分或硬门槛。
     */
    public MusicFileCountResult inspectMusicFilesInFolder(File audioFile) {
        return inspectMusicFilesInFolder(audioFile, null);
    }

    /** 恢复任务可显式固定 Album Root，避免按 monitorDirectory 重新推导。 */
    public MusicFileCountResult inspectMusicFilesInFolder(File audioFile, File explicitAlbumRoot) {
        File parentDir = audioFile.getParentFile();
        if (parentDir == null || !parentDir.exists() || !parentDir.isDirectory()) {
            return new MusicFileCountResult(1, false,
                Collections.singletonList("无法确定文件所在目录"), Collections.emptyList());
        }

        boolean looseFile = explicitAlbumRoot == null && isLooseFileInMonitorRoot(audioFile);
        File scanRoot = explicitAlbumRoot != null ? explicitAlbumRoot
            : (looseFile ? parentDir : getAlbumRootDirectory(audioFile));

        SnapshotCapture capture = captureSnapshotInternal(scanRoot, looseFile);
        String cacheKey = scanRoot.getAbsolutePath();
        CachedInspection cached = inspectionCache.get(cacheKey);
        if (cached != null
            && System.currentTimeMillis() - cached.computedAt < INSPECTION_CACHE_TTL_MS
            && Objects.equals(cached.snapshot, capture.snapshot)) {
            return cached.result;
        }

        MusicFileCountResult result = doInspect(scanRoot, looseFile, capture);
        inspectionCache.put(cacheKey, new CachedInspection(result, capture.snapshot));
        return result;
    }

    /** 捕获专辑目录（或散曲根）的轻量音频快照（仅 stat，不读标签）。 */
    public FolderAudioSnapshot captureFolderAudioSnapshot(File scanRoot, boolean looseFile) {
        return captureSnapshotInternal(scanRoot, looseFile).snapshot;
    }

    /** 同时捕获轻量音频快照与受限范围内的音频文件列表。 */
    public FolderAudioCapture captureFolderAudio(File scanRoot, boolean looseFile) {
        SnapshotCapture capture = captureSnapshotInternal(scanRoot, looseFile);
        return new FolderAudioCapture(capture.snapshot, capture.audioFiles);
    }

    private SnapshotCapture captureSnapshotInternal(File scanRoot, boolean looseFile) {
        List<File> musicFiles = new ArrayList<>();
        List<File> cueFiles = new ArrayList<>();
        boolean[] hasTemp = {false};
        Path scanRootReal = resolveRealPathStrict(scanRoot);
        if (scanRoot != null && scanRoot.isDirectory() && scanRootReal != null) {
            if (looseFile) {
                File[] files = scanRoot.listFiles();
                if (files != null) {
                    for (File file : files) {
                        if (!file.isFile() || !isContainedRealPath(file, scanRootReal)) continue;
                        if (isTempDownloadFileName(file.getName())) {
                            hasTemp[0] = true;
                        } else if (isMusicFile(file)) {
                            musicFiles.add(file);
                        } else if (file.getName().toLowerCase(Locale.ROOT).endsWith(".cue")) {
                            cueFiles.add(file);
                        }
                    }
                }
            } else {
                Set<Path> visitedDirs = new HashSet<>();
                visitedDirs.add(scanRootReal);
                collectAlbumScopeEntries(scanRoot, scanRootReal, visitedDirs, musicFiles, cueFiles, hasTemp, false);
            }
        }

        Path rootPath = scanRoot == null ? null : scanRoot.toPath().toAbsolutePath().normalize();
        record StatEntry(File file, String relativeKey, String entrySig, String fullSignature, long length, long modified) {}

        List<StatEntry> audioStats = new ArrayList<>(musicFiles.size());
        boolean hasZeroByte = false;
        long latestModified = 0L;
        for (File f : musicFiles) {
            String rel = relativeKeyOf(rootPath, f);
            long len = f.length();
            long mod = f.lastModified();
            if (len <= 0L) hasZeroByte = true;
            if (mod > latestModified) latestModified = mod;
            String entrySig = len + "|" + mod;
            audioStats.add(new StatEntry(f, rel, entrySig, rel + "|" + entrySig, len, mod));
        }
        audioStats.sort(Comparator.comparing(StatEntry::relativeKey));

        List<File> orderedAudio = new ArrayList<>(audioStats.size());
        List<String> audioEntries = new ArrayList<>(audioStats.size());
        Set<String> audioRelativeKeys = new LinkedHashSet<>(audioStats.size());
        Map<String, String> audioEntrySignatures = new LinkedHashMap<>(audioStats.size());
        for (StatEntry entry : audioStats) {
            orderedAudio.add(entry.file());
            audioEntries.add(entry.fullSignature());
            audioRelativeKeys.add(entry.relativeKey());
            audioEntrySignatures.put(entry.relativeKey(), entry.entrySig());
        }

        List<StatEntry> cueStats = new ArrayList<>(cueFiles.size());
        for (File f : cueFiles) {
            String rel = relativeKeyOf(rootPath, f);
            String entrySig = f.length() + "|" + f.lastModified();
            cueStats.add(new StatEntry(f, rel, entrySig, rel + "|" + entrySig, f.length(), f.lastModified()));
        }
        cueStats.sort(Comparator.comparing(StatEntry::relativeKey));
        List<File> orderedCues = new ArrayList<>(cueStats.size());
        List<String> cueEntries = new ArrayList<>(cueStats.size());
        for (StatEntry entry : cueStats) {
            orderedCues.add(entry.file());
            cueEntries.add(entry.fullSignature());
        }

        FolderAudioSnapshot snapshot = new FolderAudioSnapshot(
            scanRoot == null ? "" : scanRoot.getAbsolutePath(),
            audioEntries,
            audioRelativeKeys,
            audioEntrySignatures,
            cueEntries,
            hasTemp[0],
            hasZeroByte,
            latestModified
        );
        return new SnapshotCapture(snapshot, orderedAudio, orderedCues);
    }

    private void collectAlbumScopeEntries(File directory, Path scanRootReal, Set<Path> visitedDirs,
                                          List<File> audioFiles, List<File> cueFiles,
                                          boolean[] hasTemp, boolean insideDiscFolder) {
        if (!directory.isDirectory()) {
            return;
        }
        File[] files = directory.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            Path path = file.toPath();
            if (Files.isDirectory(path)) {
                if (!insideDiscFolder && !isDiscFolderName(file.getName())) {
                    continue;
                }
                // 拒绝越界目录符号链接及循环/分叉重复遍历
                if (Files.isSymbolicLink(path)) {
                    log.debug("跳过目录符号链接: {}", file);
                    continue;
                }
                Path childReal = resolveRealPathStrict(file);
                if (childReal == null || !childReal.startsWith(scanRootReal) || !visitedDirs.add(childReal)) {
                    log.debug("跳过越界或已访问子目录: {}", file);
                    continue;
                }
                collectAlbumScopeEntries(file, scanRootReal, visitedDirs, audioFiles, cueFiles, hasTemp, true);
            } else if (Files.isRegularFile(path)) {
                if (!isContainedRealPath(file, scanRootReal)) {
                    log.debug("跳过越界文件符号链接: {}", file);
                    continue;
                }
                String name = file.getName();
                if (isTempDownloadFileName(name)) {
                    hasTemp[0] = true;
                } else if (isMusicFile(file)) {
                    audioFiles.add(file);
                } else if (name.toLowerCase(Locale.ROOT).endsWith(".cue")) {
                    cueFiles.add(file);
                }
            }
        }
    }

    private static Path resolveRealPathStrict(File file) {
        if (file == null) {
            return null;
        }
        try {
            return file.toPath().toRealPath();
        } catch (IOException e) {
            return null;
        }
    }

    private static boolean isContainedRealPath(File file, Path scanRootReal) {
        if (file == null || scanRootReal == null) {
            return false;
        }
        Path real = resolveRealPathStrict(file);
        return real != null && real.startsWith(scanRootReal);
    }

    public static boolean isTempDownloadFileName(String name) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.endsWith(".!qb") || lower.endsWith(".part") || lower.endsWith(".ut!")
            || lower.endsWith(".crdownload") || lower.endsWith(".tmp") || lower.endsWith(".download");
    }

    private static String relativeKeyOf(Path rootPath, File file) {
        if (rootPath != null) {
            try {
                return rootPath.relativize(file.toPath().toAbsolutePath().normalize())
                    .toString().replace('\\', '/');
            } catch (IllegalArgumentException ignored) {
            }
        }
        return file.getAbsolutePath().replace('\\', '/');
    }

    private MusicFileCountResult doInspect(File scanRoot, boolean looseFile, SnapshotCapture capture) {
        List<File> musicFiles = capture.audioFiles;

        int count = Math.max(1, musicFiles.size());

        // hard：这个数字肯定不代表一张专辑的曲目数，完全不能参与专辑匹配。
        List<String> hardReasons = new ArrayList<>();
        // soft：可能不准，但误判率也高。只用于禁用「第一文件立即锁定」等激进优化，
        // 不应导致整张专辑拿不到任何专辑信息。
        List<String> softReasons = new ArrayList<>();

        if (musicFiles.isEmpty()) hardReasons.add("目录扫描未找到音乐文件");
        if (looseFile && musicFiles.size() > 1) hardReasons.add("监控目录根部混有多个散落音乐文件");
        if (capture.snapshot.hasTempFiles()) hardReasons.add("目录中存在下载临时文件（目录尚未完整）");
        if (!capture.cueFiles.isEmpty() && musicFiles.size() > 1) {
            String cueHardReason = evaluateCueReliability(scanRoot, capture.cueFiles, musicFiles);
            if (cueHardReason != null) {
                hardReasons.add(cueHardReason);
            }
        }

        for (File file : musicFiles) {
            String relative = scanRoot.toPath().relativize(file.toPath()).toString();
            if (AUXILIARY_AUDIO.matcher(relative).find()) {
                softReasons.add("存在疑似 bonus/试听/DJ mix 的命名（也可能只是歌名包含该词）");
                break;
            }
        }

        Set<String> albumNames = new HashSet<>();
        Map<Integer, Set<Integer>> tracksByDisc = new HashMap<>();
        Map<Integer, Integer> declaredTotalsByDisc = new HashMap<>();
        int filesWithReadableTags = 0;
        boolean anyDiscTagPresent = false;
        for (File file : musicFiles) {
            try {
                Tag tag = AudioFileIO.read(file).getTag();
                if (tag == null) continue;
                filesWithReadableTags++;
                String album = tag.getFirst(FieldKey.ALBUM);
                if (album != null && !album.trim().isEmpty() && !"unknown album".equalsIgnoreCase(album.trim())) {
                    albumNames.add(album.trim().toLowerCase(Locale.ROOT));
                }
                String discValue = tag.getFirst(FieldKey.DISC_NO);
                if (discValue != null && !discValue.isBlank()) anyDiscTagPresent = true;
                int disc = parseLeadingNumber(discValue, 1);
                String trackValue = tag.getFirst(FieldKey.TRACK);
                int track = parseLeadingNumber(trackValue, 0);
                if (track > 0) tracksByDisc.computeIfAbsent(disc, k -> new HashSet<>()).add(track);
                int declaredTotal = parseDeclaredTotal(trackValue);
                if (declaredTotal > 0) declaredTotalsByDisc.merge(disc, declaredTotal, Math::max);
            } catch (Exception e) {
                log.debug("检查曲目数可靠性时无法读取标签: {} - {}", file.getName(), e.getMessage());
            }
        }

        if (albumNames.size() > 1) hardReasons.add("音频标签包含多个不同专辑名");

        // 曲号缺口检测只在「所有文件都能读出标签」时才成立。
        // 否则一个读失败的文件就会制造出一个假缺口。
        // 同理，多碟专辑若普遍缺 DISC_NO，所有曲号会被挤到 disc=1 并互相覆盖，统计无意义。
        boolean trackNumbersTrustworthy = filesWithReadableTags == musicFiles.size()
            && (anyDiscTagPresent || tracksByDisc.size() <= 1);
        if (trackNumbersTrustworthy) {
            for (Map.Entry<Integer, Set<Integer>> entry : tracksByDisc.entrySet()) {
                Set<Integer> tracks = entry.getValue();
                int maxTrack = tracks.stream().mapToInt(Integer::intValue).max().orElse(0);
                if (maxTrack > tracks.size()) {
                    hardReasons.add("碟 " + entry.getKey() + " 的曲号存在缺口，可能只下载了专辑子集");
                    break;
                }
                Integer declaredTotal = declaredTotalsByDisc.get(entry.getKey());
                if (declaredTotal != null && declaredTotal != tracks.size()) {
                    hardReasons.add("碟 " + entry.getKey() + " 的标签总曲目数与实际文件数不一致");
                    break;
                }
            }
        } else if (!tracksByDisc.isEmpty()) {
            softReasons.add("部分文件标签不可读或缺少碟号，无法校验曲号完整性");
        }

        boolean reliable = hardReasons.isEmpty();
        if (reliable && softReasons.isEmpty()) {
            log.info("{} 中共有 {} 个音乐文件，曲目数输入判定为可靠", scanRoot.getName(), count);
        } else if (reliable) {
            log.info("{} 中共有 {} 个音乐文件，曲目数可用但存在存疑信号（仅禁用快速锁定）: {}",
                scanRoot.getName(), count, String.join("；", softReasons));
        } else {
            log.warn("{} 中共有 {} 个音乐文件，但曲目数输入不可靠: {}",
                scanRoot.getName(), count, String.join("；", hardReasons));
        }
        return new MusicFileCountResult(count, reliable, hardReasons, softReasons, capture.snapshot, musicFiles);
    }

    /**
     * 评估专辑范围内全部 .cue 文件是否会导致重复统计整轨大文件。
     *
     * <p>基于本次快照已验证在专辑边界内的音频文件建立内存索引（拒绝越界软链与非专辑子目录），
     * 按解析后的规范音频身份统计每个物理音频文件拥有的音频轨数（以 INDEX 01 所在 FILE 为主归属，
     * 兼容 EAC noncompliant pregap），严格拒绝畸形指令与歧义匹配。</p>
     *
     * @return null 表示确认为标准分轨 CUE；非 null 为应加入 hardReasons 的不可靠原因
     */
    private String evaluateCueReliability(File scanRoot, List<File> cueFiles, List<File> scopedAudioFiles) {
        Path scanRootReal = resolveRealPathStrict(scanRoot);
        if (scanRootReal == null) {
            return "专辑根目录无法解析，无法安全确认 CUE 曲目数";
        }
        AlbumAudioIndex audioIndex = AlbumAudioIndex.build(scanRootReal, scopedAudioFiles);
        for (File cueFile : cueFiles) {
            Path cueReal = resolveRealPathStrict(cueFile);
            if (cueReal == null || !cueReal.startsWith(scanRootReal)) {
                return "CUE 文件路径越界或无法解析（" + cueFile.getName() + "），无法安全确认曲目数";
            }
            Path cueParentReal = cueReal.getParent();
            if (cueParentReal == null || !cueParentReal.startsWith(scanRootReal)) {
                return "CUE 文件目录无效，无法安全确认曲目数";
            }
            String cueDirRel = scanRootReal.relativize(cueParentReal).toString().replace('\\', '/');
            List<String> lines = readCueLinesForReliability(cueFile, cueDirRel, audioIndex);
            if (lines == null || lines.isEmpty()) {
                return "CUE 文件无法读取或编码/内容异常（" + cueFile.getName() + "），无法安全确认是否存在整轨重复统计";
            }
            CueStructure structure = parseCueStructure(lines);
            if (structure.malformed || structure.totalAudioTracks <= 0
                || structure.trackWithoutFile || structure.audioTrackFileRefs.isEmpty()) {
                return "CUE 文件缺少有效的 FILE/TRACK 结构或存在畸形指令（" + cueFile.getName() + "），无法安全确认曲目数";
            }
            // 先解析为唯一规范音频身份再按身份汇总轨数，防止 Album.flac / ./Album.flac / ALBUM.FLAC / Album.wav 拆分绕过
            Map<String, Integer> tracksByResolvedIdentity = new LinkedHashMap<>();
            for (String rawRef : structure.audioTrackFileRefs) {
                String resolvedId = audioIndex.resolveUnique(cueDirRel, rawRef);
                if (resolvedId == null) {
                    return "CUE 引用的音频文件无法在专辑范围内唯一匹配（" + cueFile.getName() + "），可能存在整轨或越界引用";
                }
                int count = tracksByResolvedIdentity.merge(resolvedId, 1, Integer::sum);
                if (count >= 2) {
                    return "CUE 与多个音频文件并存且包含多轨整轨镜像引用（" + cueFile.getName() + "），可能重复统计源大文件";
                }
            }
        }
        return null;
    }

    /** 专辑作用域音频索引：严格限定于本次快照已验证真实路径 containment 的音频文件，支持大小写无关相对路径及目录+主干名唯一匹配。 */
    private static final class AlbumAudioIndex {
        private static final String AMBIGUOUS = "\0AMBIGUOUS\0";
        private final Map<String, String> byLowerRelPath;
        private final Map<String, String> byLowerDirAndStem;

        private AlbumAudioIndex(Map<String, String> byLowerRelPath, Map<String, String> byLowerDirAndStem) {
            this.byLowerRelPath = byLowerRelPath;
            this.byLowerDirAndStem = byLowerDirAndStem;
        }

        static AlbumAudioIndex build(Path scanRootReal, List<File> scopedAudioFiles) {
            Map<String, String> byRel = new HashMap<>();
            Map<String, String> byDirStem = new HashMap<>();
            for (File f : scopedAudioFiles) {
                Path real = resolveRealPathStrict(f);
                if (real == null || !real.startsWith(scanRootReal)) {
                    continue;
                }
                String rel = scanRootReal.relativize(real).toString().replace('\\', '/');
                String identity = real.toString();
                String lowerRel = rel.toLowerCase(Locale.ROOT);
                byRel.merge(lowerRel, identity, (oldV, newV) -> oldV.equals(newV) ? oldV : AMBIGUOUS);

                int slash = rel.lastIndexOf('/');
                String parentLower = (slash >= 0 ? rel.substring(0, slash) : "").toLowerCase(Locale.ROOT);
                String name = slash >= 0 ? rel.substring(slash + 1) : rel;
                String stemLower = fileStem(name).toLowerCase(Locale.ROOT);
                if (!stemLower.isEmpty()) {
                    String dirStemKey = parentLower + "\0" + stemLower;
                    byDirStem.merge(dirStemKey, identity, (oldV, newV) -> oldV.equals(newV) ? oldV : AMBIGUOUS);
                }
            }
            return new AlbumAudioIndex(byRel, byDirStem);
        }

        String resolveUnique(String cueDirRel, String rawRef) {
            if (rawRef == null || rawRef.isBlank()) {
                return null;
            }
            String normalizedRaw = rawRef.replace('\\', '/').trim();
            if (normalizedRaw.startsWith("/") || normalizedRaw.matches("^[A-Za-z]:.*")) {
                return null;
            }
            Path combined;
            try {
                Path refPath = Path.of(normalizedRaw);
                if (refPath.isAbsolute()) {
                    return null;
                }
                combined = (cueDirRel == null || cueDirRel.isEmpty())
                    ? refPath.normalize()
                    : Path.of(cueDirRel).resolve(refPath).normalize();
            } catch (InvalidPathException e) {
                return null;
            }
            if (combined.isAbsolute()) {
                return null;
            }
            String rel = combined.toString().replace('\\', '/');
            if (rel.isEmpty() || rel.equals("..") || rel.startsWith("../") || rel.contains("/../")) {
                return null;
            }
            String lowerRel = rel.toLowerCase(Locale.ROOT);
            String exact = byLowerRelPath.get(lowerRel);
            if (exact != null) {
                return AMBIGUOUS.equals(exact) ? null : exact;
            }
            int slash = lowerRel.lastIndexOf('/');
            String parentLower = slash >= 0 ? lowerRel.substring(0, slash) : "";
            String fileName = slash >= 0 ? lowerRel.substring(slash + 1) : lowerRel;
            String stemLower = fileStem(fileName);
            if (stemLower.isEmpty()) {
                return null;
            }
            String byStem = byLowerDirAndStem.get(parentLower + "\0" + stemLower);
            return (byStem == null || AMBIGUOUS.equals(byStem)) ? null : byStem;
        }
    }

    private static final class CueStructure {
        final List<String> audioTrackFileRefs = new ArrayList<>();
        int totalAudioTracks = 0;
        boolean trackWithoutFile = false;
        boolean malformed = false;
    }

    private static CueStructure parseCueStructure(List<String> lines) {
        CueStructure result = new CueStructure();
        String currentFile = null;
        boolean inAudioTrack = false;
        String pendingDeclaredFile = null;
        boolean currentTrackAssigned = false;

        for (String rawLine : lines) {
            if (rawLine == null) {
                continue;
            }
            String line = rawLine.trim();
            if (!line.isEmpty() && line.charAt(0) == '\uFEFF') {
                line = line.substring(1).trim();
            }
            if (line.isEmpty()) {
                continue;
            }
            String upper = line.toUpperCase(Locale.ROOT);
            if (upper.startsWith("FILE ") || upper.startsWith("FILE\t") || upper.equals("FILE")) {
                String parsedRef = extractCueFileReference(line);
                if (parsedRef == null) {
                    result.malformed = true;
                    return result;
                }
                currentFile = parsedRef;
            } else if (upper.startsWith("TRACK ") || upper.startsWith("TRACK\t") || upper.equals("TRACK")) {
                if (inAudioTrack && !currentTrackAssigned) {
                    assignCueTrackOwner(result, pendingDeclaredFile);
                }
                String[] parts = line.split("\\s+");
                if (parts.length != 3 || !isValidCueTrackNumber(parts[1])) {
                    result.malformed = true;
                    return result;
                }
                String mode = parts[2].toUpperCase(Locale.ROOT);
                if (!VALID_CUE_TRACK_MODES.contains(mode)) {
                    result.malformed = true;
                    return result;
                }
                if ("AUDIO".equals(mode)) {
                    inAudioTrack = true;
                    pendingDeclaredFile = currentFile;
                    currentTrackAssigned = false;
                    result.totalAudioTracks++;
                } else {
                    // 合法的 CD-Extra 数据轨（如 MODE1/2352）
                    inAudioTrack = false;
                    pendingDeclaredFile = null;
                    currentTrackAssigned = false;
                }
            } else if (upper.startsWith("INDEX ") || upper.startsWith("INDEX\t") || upper.equals("INDEX")) {
                Matcher indexMatcher = CUE_INDEX_LINE.matcher(line);
                if (!indexMatcher.matches()) {
                    result.malformed = true;
                    return result;
                }
                int indexNo = Integer.parseInt(indexMatcher.group(1));
                if (indexNo == 1 && inAudioTrack) {
                    if (currentTrackAssigned) {
                        // 同一条音轨内重复出现 INDEX 01 属于结构异常
                        result.malformed = true;
                        return result;
                    }
                    assignCueTrackOwner(result, currentFile);
                    currentTrackAssigned = true;
                }
            }
        }
        if (inAudioTrack && !currentTrackAssigned) {
            assignCueTrackOwner(result, pendingDeclaredFile);
        }
        return result;
    }

    private static boolean isValidCueTrackNumber(String raw) {
        if (raw == null || raw.isEmpty() || raw.length() > 2) {
            return false;
        }
        for (int i = 0; i < raw.length(); i++) {
            if (!Character.isDigit(raw.charAt(i))) {
                return false;
            }
        }
        int num = Integer.parseInt(raw);
        return num >= 1 && num <= 99;
    }

    private static void assignCueTrackOwner(CueStructure result, String fileRef) {
        if (fileRef == null || fileRef.isBlank()) {
            result.trackWithoutFile = true;
            return;
        }
        result.audioTrackFileRefs.add(fileRef);
    }

    private static String extractCueFileReference(String line) {
        String rest = line.length() > 4 ? line.substring(4).trim() : "";
        if (rest.isEmpty()) {
            return null;
        }
        String fileRef;
        String tail;
        if (rest.startsWith("\"")) {
            int close = rest.indexOf('"', 1);
            if (close <= 1) {
                return null; // 未闭合引号或空文件名
            }
            fileRef = rest.substring(1, close);
            tail = rest.substring(close + 1).trim();
        } else {
            String[] parts = rest.split("\\s+");
            if (parts.length < 2) {
                return null;
            }
            fileRef = parts[0];
            tail = parts[1];
            if (parts.length > 2) {
                return null;
            }
        }
        if (tail.isEmpty() || !VALID_CUE_FILE_TYPES.contains(tail.toUpperCase(Locale.ROOT))) {
            return null;
        }
        return normalizeCueRef(fileRef);
    }

    private static String normalizeCueRef(String raw) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        return trimmed.isEmpty() ? null : trimmed.replace('\\', '/');
    }

    private List<String> readCueLinesForReliability(File cueFile, String cueDirRel, AlbumAudioIndex audioIndex) {
        byte[] bytes = readBoundedBytes(cueFile, MAX_CUE_FILE_BYTES);
        if (bytes == null || bytes.length == 0) {
            return null;
        }

        // 1) BOM 检测（UTF-8 / UTF-16LE / UTF-16BE）
        if (bytes.length >= 3 && (bytes[0] & 0xFF) == 0xEF && (bytes[1] & 0xFF) == 0xBB && (bytes[2] & 0xFF) == 0xBF) {
            return decodeStrict(bytes, 3, bytes.length - 3, StandardCharsets.UTF_8);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xFE) {
            return decodeStrict(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16LE);
        }
        if (bytes.length >= 2 && (bytes[0] & 0xFF) == 0xFE && (bytes[1] & 0xFF) == 0xFF) {
            return decodeStrict(bytes, 2, bytes.length - 2, StandardCharsets.UTF_16BE);
        }

        // 2) 严格 UTF-8
        List<String> utf8 = decodeStrict(bytes, 0, bytes.length, StandardCharsets.UTF_8);
        if (utf8 != null) {
            return utf8;
        }

        // 3) 非 UTF-8 多编码回退：基于专辑音频索引择优，零额外磁盘 stat
        List<String> bestLines = null;
        int bestMatches = -1;
        for (String charsetName : List.of("Shift_JIS", "GB18030", "Windows-1252")) {
            if (!Charset.isSupported(charsetName)) {
                continue;
            }
            List<String> decoded = decodeStrict(bytes, 0, bytes.length, Charset.forName(charsetName));
            if (decoded == null) {
                continue;
            }
            CueStructure probe = parseCueStructure(decoded);
            if (probe.malformed) {
                continue;
            }
            int matches = 0;
            for (String ref : probe.audioTrackFileRefs) {
                if (audioIndex.resolveUnique(cueDirRel, ref) != null) {
                    matches++;
                }
            }
            if (matches > bestMatches) {
                bestMatches = matches;
                bestLines = decoded;
            }
        }
        return bestLines;
    }

    /** 单流有界读取（最多 maxBytes 字节），避免先查 size 再全读之间的文件增长竞态。 */
    private static byte[] readBoundedBytes(File file, long maxBytes) {
        try (java.io.InputStream in = Files.newInputStream(file.toPath());
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            long total = 0L;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    return null;
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } catch (IOException e) {
            log.debug("读取 CUE 文件失败: {} - {}", file.getName(), e.getMessage());
            return null;
        }
    }

    private static List<String> decodeStrict(byte[] bytes, int offset, int length, Charset charset) {
        CharsetDecoder decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT);
        try {
            String text = decoder.decode(ByteBuffer.wrap(bytes, offset, length)).toString();
            if (text.indexOf('\u0000') >= 0) {
                return null; // 含 NUL 字节说明疑似二进制损坏文件
            }
            String[] split = text.split("\\r?\\n");
            return Arrays.asList(split);
        } catch (CharacterCodingException e) {
            return null;
        }
    }

    private static String fileStem(String fileName) {
        if (fileName == null) {
            return "";
        }
        int dot = fileName.lastIndexOf('.');
        return dot > 0 ? fileName.substring(0, dot) : fileName;
    }

    private int parseLeadingNumber(String value, int fallback) {
        if (value == null) return fallback;
        Matcher matcher = LEADING_NUMBER.matcher(value);
        if (!matcher.find()) return fallback;
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return fallback;   // 超长数字串
        }
    }

    private int parseDeclaredTotal(String value) {
        if (value == null) return 0;
        Matcher matcher = DECLARED_TOTAL.matcher(value);
        if (!matcher.find()) return 0;
        try {
            return Integer.parseInt(matcher.group(1));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * 目录音乐文件统计结果及其可信度。
     *
     * <ul>
     *   <li>{@link #isReliable()} == false（存在 hard reason）：这个数字肯定不是一张专辑的曲目数，
     *       不得参与候选发行版评分或硬门槛。</li>
     *   <li>{@link #hasSoftConcerns()} == true：数字可能不准但误判率也高，
     *       仅用于禁用「第一文件立即锁定整个文件夹」这类激进优化。</li>
     * </ul>
     */
    public static final class MusicFileCountResult {
        private final int count;
        private final boolean reliable;
        private final List<String> reasons;
        private final List<String> softReasons;
        private final FolderAudioSnapshot snapshot;
        private final List<File> audioFiles;

        public MusicFileCountResult(int count, boolean reliable, List<String> reasons, List<String> softReasons) {
            this(count, reliable, reasons, softReasons, null, Collections.emptyList());
        }

        public MusicFileCountResult(int count, boolean reliable, List<String> reasons, List<String> softReasons,
                                    FolderAudioSnapshot snapshot, List<File> audioFiles) {
            this.count = count;
            this.reliable = reliable;
            this.reasons = Collections.unmodifiableList(new ArrayList<>(reasons));
            this.softReasons = Collections.unmodifiableList(new ArrayList<>(softReasons));
            this.snapshot = snapshot;
            this.audioFiles = audioFiles == null
                ? Collections.emptyList()
                : Collections.unmodifiableList(new ArrayList<>(audioFiles));
        }

        public int getCount() { return count; }
        /** 不存在 hard reason，曲目数可用于专辑匹配 */
        public boolean isReliable() { return reliable; }
        public List<String> getReasons() { return reasons; }
        public List<String> getSoftReasons() { return softReasons; }
        public FolderAudioSnapshot getSnapshot() { return snapshot; }
        public List<File> getAudioFiles() { return audioFiles; }
        public boolean hasSoftConcerns() { return !softReasons.isEmpty(); }
        /** 是否允许用第一首文件就锁定整个文件夹（需要最强的输入保证） */
        public boolean isSafeForFastLock() { return reliable && softReasons.isEmpty(); }
    }
    
    /**
     * 碟片子目录命名：Disc 1 / CD2 / Disk-3 / DISC.1 / CD 1 - Bonus / Disc 2 [Live] 等。
     */
    private static final Pattern DISC_FOLDER = Pattern.compile(
        "(?i)^\\s*(disc|disk|cd)[\\s._\\-#]*\\d{1,3}(\\s*([\\-:：_.]|[(\\[（【]).*)?\\s*$");

    /** 目录名是否为多碟专辑的碟片子目录 */
    public static boolean isDiscFolderName(String folderName) {
        return folderName != null && DISC_FOLDER.matcher(folderName).matches();
    }

    /**
     * 获取音频文件所属的专辑根目录。
     * 规则见 {@link #resolveAlbumRootForFolder(File, String)}。
     */
    public File getAlbumRootDirectory(File audioFile) {
        return resolveAlbumRootForFolder(audioFile.getParentFile(), config.getMonitorDirectory());
    }

    /**
     * 由音频所在目录推导专辑根目录。
     *
     * <p>规则：</p>
     * <ul>
     *   <li>音频所在目录本身就是专辑根目录；</li>
     *   <li>若它是碟片子目录（Disc 1 / CD2 …），上升一级到专辑目录；</li>
     *   <li>永远不会越过监控目录（碟片目录直接位于监控目录下时，碟片目录即专辑根）。</li>
     * </ul>
     *
     * <p>旧实现把「监控目录的第一级子目录」当作专辑根。对于
     * {@code 监控目录/艺术家/专辑/xx.flac} 这种结构，会把同一艺术家下的所有专辑
     * 视作同一文件夹，导致专辑锁定、封面缓存、时长序列在不同专辑之间串用。</p>
     *
     * @param folder     音频文件所在目录
     * @param monitorDir 监控目录（可为 null，此时不做越界保护）
     */
    public static File resolveAlbumRootForFolder(File folder, String monitorDir) {
        if (folder == null) {
            return null;
        }
        if (!isDiscFolderName(folder.getName())) {
            return folder;
        }
        File parent = folder.getParentFile();
        if (parent == null) {
            return folder;
        }
        if (monitorDir != null && !monitorDir.isBlank()) {
            try {
                String monitorPath = new File(monitorDir).getCanonicalPath();
                String parentPath = parent.getCanonicalPath();
                // 父目录是监控目录本身（或在其之外）时，不能上升
                if (parentPath.equals(monitorPath)
                    || !parentPath.startsWith(monitorPath + File.separator)) {
                    return folder;
                }
            } catch (IOException e) {
                log.warn("获取专辑根目录失败: {}", e.getMessage());
                return folder;
            }
        }
        return parent;
    }
    
    /**
     * 递归统计文件夹及其子文件夹中的音乐文件数量
     */
    public int countMusicFilesRecursively(File directory) {
        if (!directory.isDirectory()) {
            return 0;
        }
        
        File[] files = directory.listFiles();
        if (files == null) {
            return 0;
        }
        
        int count = 0;
        for (File file : files) {
            if (file.isDirectory()) {
                // 递归统计子文件夹
                count += countMusicFilesRecursively(file);
            } else if (file.isFile() && isMusicFile(file)) {
                count++;
            }
        }
        
        return count;
    }
    
    private static final Set<String> DEFAULT_AUDIO_EXTENSIONS = Set.of(
        "mp3", "flac", "m4a", "ogg", "wav", "mp4"
    );

    /**
     * 未持有 {@link MusicConfig} 时的兜底音频扩展名判断（大小写无关，使用 Locale.ROOT）。
     */
    public static boolean isDefaultAudioFile(File file) {
        if (file == null) {
            return false;
        }
        String name = file.getName();
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return false;
        }
        return DEFAULT_AUDIO_EXTENSIONS.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /**
     * 判断是否为音乐文件
     */
    public boolean isMusicFile(File file) {
        if (file == null) {
            return false;
        }
        String[] supportedFormats = config != null ? config.getSupportedFormats() : null;
        if (supportedFormats == null || supportedFormats.length == 0) {
            return isDefaultAudioFile(file);
        }
        String fileName = file.getName().toLowerCase(Locale.ROOT);
        for (String format : supportedFormats) {
            if (format == null) {
                continue;
            }
            String normalized = format.trim().toLowerCase(Locale.ROOT);
            while (normalized.startsWith(".")) {
                normalized = normalized.substring(1);
            }
            if (!normalized.isEmpty() && fileName.endsWith("." + normalized)) {
                return true;
            }
        }
        return false;
    }
    
    /**
     * 检测是否为散落在监控目录根目录的文件
     * 用于保底处理机制
     */
    public boolean isLooseFileInMonitorRoot(File audioFile) {
        File parentDir = audioFile.getParentFile();
        if (parentDir == null) {
            return false;
        }
        
        // 获取监控目录的规范路径
        String monitorDirPath;
        try {
            monitorDirPath = new File(config.getMonitorDirectory()).getCanonicalPath();
        } catch (IOException e) {
            monitorDirPath = config.getMonitorDirectory();
        }
        
        // 获取父文件夹的规范路径
        String parentDirPath;
        try {
            parentDirPath = parentDir.getCanonicalPath();
        } catch (IOException e) {
            parentDirPath = parentDir.getAbsolutePath();
        }
        
        // 只要父文件夹就是监控目录根目录,就认为是散落文件
        return parentDirPath.equals(monitorDirPath);
    }
    
    /**
     * 收集专辑根目录下属于这张专辑的音频文件：
     * 根目录自身的文件 + 碟片子目录（Disc 1 / CD2 …）内的文件。
     *
     * <p>不会进入其他子目录：若专辑根目录下还有非碟片子目录（例如艺术家目录里
     * 同时放着单曲和若干专辑子目录），这些子目录会被当作独立的专辑根处理，
     * 不能混进本专辑的曲目数 / 时长序列。</p>
     */
    public void collectAudioFilesForMarking(File directory, java.util.List<File> result) {
        Path rootReal = resolveRealPathStrict(directory);
        if (rootReal == null) {
            return;
        }
        Set<Path> visitedDirs = new HashSet<>();
        visitedDirs.add(rootReal);
        collectAlbumAudioFiles(directory, rootReal, visitedDirs, result, false);
    }

    private void collectAlbumAudioFiles(File directory, Path rootReal, Set<Path> visitedDirs,
                                        java.util.List<File> result, boolean insideDiscFolder) {
        if (!directory.isDirectory()) {
            return;
        }
        
        File[] files = directory.listFiles();
        if (files == null) {
            return;
        }
        
        for (File file : files) {
            Path path = file.toPath();
            if (Files.isDirectory(path)) {
                // 只进入碟片子目录；碟片目录内部则完整递归，且拒绝目录符号链接和循环遍历
                if (!insideDiscFolder && !isDiscFolderName(file.getName())) {
                    continue;
                }
                if (Files.isSymbolicLink(path)) {
                    continue;
                }
                Path childReal = resolveRealPathStrict(file);
                if (childReal == null || !childReal.startsWith(rootReal) || !visitedDirs.add(childReal)) {
                    continue;
                }
                collectAlbumAudioFiles(file, rootReal, visitedDirs, result, true);
            } else if (Files.isRegularFile(path) && isMusicFile(file) && isContainedRealPath(file, rootReal)) {
                // 添加音频文件
                result.add(file);
            }
        }
    }
    
    /**
     * 递归复制目录及其所有内容
     * @return int[2] - [复制成功数, 跳过数]
     */
    public int[] copyDirectoryRecursively(Path source, Path target) throws IOException {
        return copyDirectoryRecursively(source, target, (file, copy) -> { });
    }

    public int[] copyDirectoryRecursively(Path source, Path target,
                                          java.util.function.BiConsumer<Path, Path> onCopied) throws IOException {
        try (var libraryWrite = com.lux032.musicautotagger.service.LibraryWriteGuard.acquire()) {
            int[] counts = new int[2]; // [copiedCount, skippedCount]

            Files.walkFileTree(source, new SimpleFileVisitor<Path>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    Path targetDir = target.resolve(source.relativize(dir));
                    try {
                        Files.createDirectories(targetDir);
                    } catch (IOException e) {
                        log.warn("无法创建目录: {} - {}", targetDir, e.getMessage());
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    Path targetFile = target.resolve(source.relativize(file));
                    try {
                        Files.copy(file, targetFile, StandardCopyOption.REPLACE_EXISTING);
                        onCopied.accept(file, targetFile);
                        counts[0]++; // copiedCount
                        log.debug("已复制: {}", file.getFileName());
                    } catch (IOException e) {
                        log.warn("复制文件失败: {} - {}", file.getFileName(), e.getMessage());
                        counts[1]++; // skippedCount
                    }
                    return FileVisitResult.CONTINUE;
                }
            });

            return counts;

        }
    }
    
    /**
     * 获取相对于监控目录的相对路径
     */
    public String getRelativePath(File file) throws IOException {
        if (file == null) {
            return "";
        }
        String monitorDir = config != null ? config.getMonitorDirectory() : null;
        if (monitorDir == null || monitorDir.isBlank()) {
            return file.getName();
        }
        String monitorDirPath = new File(monitorDir).getCanonicalPath();
        String filePath = file.getCanonicalPath();

        if (filePath.equals(monitorDirPath)) {
            return "";
        }
        String prefix = monitorDirPath.endsWith(File.separator)
            ? monitorDirPath : monitorDirPath + File.separator;
        if (filePath.startsWith(prefix)) {
            return filePath.substring(prefix.length());
        }

        // 如果无法获取相对路径，返回文件名
        return file.getName();
    }
}
