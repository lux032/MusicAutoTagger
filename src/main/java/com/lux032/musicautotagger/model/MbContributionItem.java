package com.lux032.musicautotagger.model;

import lombok.Data;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 待回馈 MusicBrainz 条目模型，原子持久化至 {@code mb-contributions.json}。
 */
@Data
public class MbContributionItem {

    public enum Kind {
        /** 缺失专辑/版本回馈（新建 Release / Case A 关联 / CAA / AcoustID） */
        RELEASE_SUBMISSION,
        /** 已有 MusicBrainz Release 的幕后人员补录（词曲编核对、本地写回与 Works 回传） */
        CREDITS_ENRICHMENT
    }

    public enum Status {
        /** 正在执行 MusicBrainz 存在性预检 */
        CHECKING,
        /** 命中 Case B/C，可前往 MusicBrainz Release Editor 预填提交 */
        READY_TO_SEED,
        /** 命中 Case A，MusicBrainz 已存在精确 Release，可直接关联并回填本地 MBID */
        EXISTING_MATCH,
        /** 已贴回或关联官方 Release 并完成本地标签回填，可继续上传封面/补录 Works/提交声纹 */
        LINKED,
        /** 用户确认全部回馈步骤已完成 */
        COMPLETED,
        /** 用户忽略该回馈条目 */
        DISMISSED,
        /** 预检失败（如网络/限流异常），可手动重新预检 */
        CHECK_FAILED
    }

    public enum CheckCase {
        /** Case A：精确发行版已存在于 MusicBrainz，禁止重复新建 */
        EXISTING_RELEASE,
        /** Case B：Release Group 已存在，但缺少当前发行版/地区版/加曲版 */
        MISSING_EDITION,
        /** Case C：Release Group 与 Release 均不存在，可新建专辑 */
        MISSING_RELEASE_GROUP,
        /** Case D：非官方候选或本地覆盖不完整，不自动建议上传 */
        NOT_ELIGIBLE,
        /** 存在性预检调用失败 */
        ERROR
    }

    private String id;
    /** 条目类型：旧版持久化 JSON 缺省时经 {@link #effectiveKind()} 视为 RELEASE_SUBMISSION。 */
    private Kind kind = Kind.RELEASE_SUBMISSION;
    private String reviewItemId;
    private String archivedOutputDir;
    private List<String> archivedFilePaths = new CopyOnWriteArrayList<>();
    /** 关联的处理记录主键 file_path 列表（供 CREDITS_ENRICHMENT 复检 MB 远端后同步消标）。 */
    private List<String> sourceRecordPaths = new CopyOnWriteArrayList<>();

    private Status status = Status.CHECKING;
    private CheckCase checkCase;
    private String checkCode;
    private String checkMessage;
    private long revision = 1L;
    private long checkedAt;
    private long createdAt;
    private long updatedAt;

    // 预检命中的已有 MB 实体（Case A / Case B）
    private String matchedReleaseId;
    private String matchedReleaseGroupId;
    private String matchedReleaseTitle;
    private String matchedReleaseArtist;
    private String matchedReleaseDate;
    private String matchedReleaseCountry;
    private int matchedTrackCount;
    /** Case B 下是否默认挂入已有 Release Group（用户可在微调草稿中切换为新建 RG） */
    private boolean useExistingReleaseGroup = true;
    private List<ExistingReleaseSummary> existingGroupReleases = new CopyOnWriteArrayList<>();

    // 可编辑发行草稿
    private ReleaseDraft draft = new ReleaseDraft();

    // Cover Art Archive 高画质封面信息
    private CoverInfo cover;

    // 已关联的官方 Release 与本地回填结果
    private String linkedReleaseId;
    private String linkedReleaseGroupId;
    private String linkedReleaseTitle;
    private long linkedAt;
    private int backfilledFileCount;
    private List<LinkedTrackMapping> backfilledTracks = new CopyOnWriteArrayList<>();

    // AcoustID 声纹提交状态
    private long acoustIdSubmittedAt;
    private int acoustIdSubmittedCount;
    private long acoustIdMappingVersion;
    private List<String> acoustIdSubmittedRecordingIds = new CopyOnWriteArrayList<>();
    private String acoustIdLastError;

    // CREDITS_ENRICHMENT 专属状态（与 MB 回传解耦的本地写回与远端复检状态）
    private long localCreditsWrittenAt;
    private int localCreditsWrittenCount;
    private long remoteCreditsCheckedAt;
    private int remainingMissingTrackCount;

    public Kind effectiveKind() {
        return kind == null ? Kind.RELEASE_SUBMISSION : kind;
    }

    public boolean isCreditsEnrichment() {
        return effectiveKind() == Kind.CREDITS_ENRICHMENT;
    }

    public void setArchivedFilePaths(List<String> archivedFilePaths) {
        this.archivedFilePaths = copyOnWrite(archivedFilePaths);
    }

    public void setSourceRecordPaths(List<String> sourceRecordPaths) {
        this.sourceRecordPaths = copyOnWrite(sourceRecordPaths);
    }

    public void setExistingGroupReleases(List<ExistingReleaseSummary> existingGroupReleases) {
        this.existingGroupReleases = copyOnWrite(existingGroupReleases);
    }

    public void setBackfilledTracks(List<LinkedTrackMapping> backfilledTracks) {
        this.backfilledTracks = copyOnWrite(backfilledTracks);
    }

    public void setAcoustIdSubmittedRecordingIds(List<String> acoustIdSubmittedRecordingIds) {
        this.acoustIdSubmittedRecordingIds = copyOnWrite(acoustIdSubmittedRecordingIds);
    }

    public void ensureThreadSafeCollections() {
        if (this.kind == null) {
            this.kind = Kind.RELEASE_SUBMISSION;
        }
        this.archivedFilePaths = copyOnWrite(this.archivedFilePaths);
        this.sourceRecordPaths = copyOnWrite(this.sourceRecordPaths);
        this.existingGroupReleases = copyOnWrite(this.existingGroupReleases);
        this.backfilledTracks = copyOnWrite(this.backfilledTracks);
        this.acoustIdSubmittedRecordingIds = copyOnWrite(this.acoustIdSubmittedRecordingIds);
        if (this.draft == null) {
            this.draft = new ReleaseDraft();
        }
        this.draft.ensureThreadSafeCollections();
    }

    public boolean isTerminal() {
        return status == Status.COMPLETED || status == Status.DISMISSED;
    }

    public boolean isActionable() {
        return status == Status.READY_TO_SEED
            || status == Status.EXISTING_MATCH
            || status == Status.LINKED
            || status == Status.CHECK_FAILED
            || status == Status.CHECKING;
    }

    @Data
    public static class ExistingReleaseSummary {
        private String releaseId;
        private String title;
        private String date;
        private String country;
        private String mediaFormat;
        private int trackCount;
        private String catalogNumber;
        private String barcode;
        private String disambiguation;
    }

    @Data
    public static class SourceUrlEntry {
        private String url;
        private String domain;
        private String title;
        /** HIGH / MEDIUM / LOW */
        private String reliability;
        private boolean included = true;
    }

    public enum LabelResolutionStatus {
        RESOLVED,
        AMBIGUOUS,
        NOT_FOUND,
        SKIPPED
    }

    public enum RecordingResolutionStatus {
        UNCHECKED,
        AUTO_MATCHED,
        MANUAL_CONFIRMED,
        /** 用户显式选择新建 Recording，重检时不再自动重新绑定。 */
        MANUAL_NEW,
        NEEDS_REVIEW,
        NOT_FOUND,
        SKIPPED
    }

    @Data
    public static class LabelCandidate {
        private String mbid;
        private String name;
        private String sortName;
        private String type;
        private String country;
        private String disambiguation;
        private Integer labelCode;
        private int score;
        private String matchReason;
    }

    @Data
    public static class LabelResolution {
        private String rawName;
        private LabelResolutionStatus status = LabelResolutionStatus.NOT_FOUND;
        private String selectedMbid;
        private String canonicalName;
        private String type;
        private String country;
        private String disambiguation;
        /** 非空表示该厂牌名称或类型可能属于版权持有者、发行商或艺人所属公司，需人工核实实际发行厂牌。 */
        private String roleWarning;
        private String reason;
        private boolean manualOverride;
        private List<LabelCandidate> candidates = new CopyOnWriteArrayList<>();

        public void setCandidates(List<LabelCandidate> candidates) {
            this.candidates = copyOnWrite(candidates);
        }

        public void ensureThreadSafeCollections() {
            this.candidates = copyOnWrite(this.candidates);
        }
    }

    @Data
    public static class RecordingCandidate {
        private String recordingId;
        private String title;
        private String disambiguation;
        private String artistDisplay;
        private long lengthMs;
        private long durationDiffMs;
        private String firstReleaseDate;
        private String sampleReleaseTitle;
        private boolean matchedByIsrc;
        private String versionCategory;
        private String reason;
    }

    @Data
    public static class FieldConflictNote {
        private String field;
        private String summary;
        private String adoptedValue;
        private String rationale;
    }

    @Data
    public static class EntityMbidRef {
        private String mbid;
        private String displayName;
        private String canonicalName;
        private String sortName;
        private String disambiguation;
        private String source;
    }

    @Data
    public static class ContributionTrack {
        private int discNo = 1;
        private int trackNo;
        private String title;
        private String artist;
        private List<String> artists = new CopyOnWriteArrayList<>();
        /** 毫秒级曲目时长，<=0 表示未知 */
        private long durationMs;
        /** 平台/线上来源原始毫秒时长（与本地实测时长并存以便对比合理误差，不相互无意义覆盖） */
        private long platformDurationMs;
        /** LOCAL_PRECISE / ONLINE / UNKNOWN */
        private String durationSource;
        /** 本地音频读取到的标准 ISRC（可选，仅用于 Recording 精确匹配） */
        private String isrc;
        /** 对应已归档本地音频路径（未匹配时为空） */
        private String localFilePath;
        private double matchedConfidence;
        /** 已确认复用的合法 Recording MBID（仅高置信指纹、精确 ISRC 或人工确认后填充） */
        private String existingRecordingId;
        /** existingRecordingId 来源：FINGERPRINT / ISRC_EXACT / MANUAL */
        private String existingRecordingSource;
        /** Recording 去重预检状态 */
        private RecordingResolutionStatus recordingResolutionStatus;
        /** Recording 去重候选项（无法可靠自动确认的先行配信/已有录音，供人工审核选择） */
        private List<RecordingCandidate> recordingCandidates = new CopyOnWriteArrayList<>();

        private List<String> composers = new CopyOnWriteArrayList<>();
        private List<String> lyricists = new CopyOnWriteArrayList<>();
        private List<String> arrangers = new CopyOnWriteArrayList<>();

        /** MANUAL / MUSICBRAINZ / LOCAL / ONLINE_VERIFIED / ONLINE_PROBABLE / NONE */
        private String composerSource;
        private String lyricistSource;
        private String arrangerSource;

        private List<String> creditEvidenceUrls = new CopyOnWriteArrayList<>();
        private List<String> creditEvidenceQuotes = new CopyOnWriteArrayList<>();
        private List<String> composerEvidenceUrls = new CopyOnWriteArrayList<>();
        private List<String> composerEvidenceQuotes = new CopyOnWriteArrayList<>();
        private List<String> lyricistEvidenceUrls = new CopyOnWriteArrayList<>();
        private List<String> lyricistEvidenceQuotes = new CopyOnWriteArrayList<>();
        private List<String> arrangerEvidenceUrls = new CopyOnWriteArrayList<>();
        private List<String> arrangerEvidenceQuotes = new CopyOnWriteArrayList<>();

        // CREDITS_ENRICHMENT 逐轨多源对照数据
        /** 对应 processed_files.file_path（便于复检时精准同步消标）。 */
        private String sourceRecordPath;
        /** MusicBrainz 远端已有的词/曲/编（只读基线，不覆盖且在 Works 预填时过滤去重）。 */
        private List<String> mbExistingComposers = new CopyOnWriteArrayList<>();
        private List<String> mbExistingLyricists = new CopyOnWriteArrayList<>();
        private List<String> mbExistingArrangers = new CopyOnWriteArrayList<>();
        /** 本地音频文件既有词/曲/编（仅作 AI 检索线索与人工采纳候选，不直接标为 verified）。 */
        private List<String> localHintComposers = new CopyOnWriteArrayList<>();
        private List<String> localHintLyricists = new CopyOnWriteArrayList<>();
        private List<String> localHintArrangers = new CopyOnWriteArrayList<>();
        /** 完整五态核验明细（含 verified/probable/conflict、冲突 candidates 与引文）。 */
        private ReviewItem.TrackCreditDetail onlineCreditDetail;
        /** MusicBrainz 远端当前缺失角色编码（"NONE" 或 "C,L,A" 等）。 */
        private String mbMissingRoles;
        /** 是否已执行过 LLM 联网补全（单曲补全合并到整专卡片时区分未检索音轨）。 */
        private boolean enriched;
        /** MusicBrainz 远端该录音是否已存在 performance -> Work 关联（null 表示旧数据未记录）。 */
        private Boolean mbHasWorkLink;
        /** 用户在工作台手工清空某角色（用于本地写回显式清除标签）。 */
        private boolean clearComposer;
        private boolean clearLyricist;
        private boolean clearArranger;

        public void setArtists(List<String> artists) { this.artists = copyOnWrite(artists); }
        public void setComposers(List<String> composers) { this.composers = copyOnWrite(composers); }
        public void setLyricists(List<String> lyricists) { this.lyricists = copyOnWrite(lyricists); }
        public void setArrangers(List<String> arrangers) { this.arrangers = copyOnWrite(arrangers); }
        public void setCreditEvidenceUrls(List<String> urls) { this.creditEvidenceUrls = copyOnWrite(urls); }
        public void setCreditEvidenceQuotes(List<String> quotes) { this.creditEvidenceQuotes = copyOnWrite(quotes); }
        public void setComposerEvidenceUrls(List<String> urls) { this.composerEvidenceUrls = copyOnWrite(urls); }
        public void setComposerEvidenceQuotes(List<String> quotes) { this.composerEvidenceQuotes = copyOnWrite(quotes); }
        public void setLyricistEvidenceUrls(List<String> urls) { this.lyricistEvidenceUrls = copyOnWrite(urls); }
        public void setLyricistEvidenceQuotes(List<String> quotes) { this.lyricistEvidenceQuotes = copyOnWrite(quotes); }
        public void setArrangerEvidenceUrls(List<String> urls) { this.arrangerEvidenceUrls = copyOnWrite(urls); }
        public void setArrangerEvidenceQuotes(List<String> quotes) { this.arrangerEvidenceQuotes = copyOnWrite(quotes); }
        public void setMbExistingComposers(List<String> list) { this.mbExistingComposers = copyOnWrite(list); }
        public void setMbExistingLyricists(List<String> list) { this.mbExistingLyricists = copyOnWrite(list); }
        public void setMbExistingArrangers(List<String> list) { this.mbExistingArrangers = copyOnWrite(list); }
        public void setLocalHintComposers(List<String> list) { this.localHintComposers = copyOnWrite(list); }
        public void setLocalHintLyricists(List<String> list) { this.localHintLyricists = copyOnWrite(list); }
        public void setLocalHintArrangers(List<String> list) { this.localHintArrangers = copyOnWrite(list); }
        public void setRecordingCandidates(List<RecordingCandidate> list) { this.recordingCandidates = copyOnWrite(list); }

        public void ensureThreadSafeCollections() {
            this.artists = copyOnWrite(this.artists);
            this.recordingCandidates = copyOnWrite(this.recordingCandidates);
            this.composers = copyOnWrite(this.composers);
            this.lyricists = copyOnWrite(this.lyricists);
            this.arrangers = copyOnWrite(this.arrangers);
            this.creditEvidenceUrls = copyOnWrite(this.creditEvidenceUrls);
            this.creditEvidenceQuotes = copyOnWrite(this.creditEvidenceQuotes);
            this.composerEvidenceUrls = copyOnWrite(this.composerEvidenceUrls);
            this.composerEvidenceQuotes = copyOnWrite(this.composerEvidenceQuotes);
            this.lyricistEvidenceUrls = copyOnWrite(this.lyricistEvidenceUrls);
            this.lyricistEvidenceQuotes = copyOnWrite(this.lyricistEvidenceQuotes);
            this.arrangerEvidenceUrls = copyOnWrite(this.arrangerEvidenceUrls);
            this.arrangerEvidenceQuotes = copyOnWrite(this.arrangerEvidenceQuotes);
            this.mbExistingComposers = copyOnWrite(this.mbExistingComposers);
            this.mbExistingLyricists = copyOnWrite(this.mbExistingLyricists);
            this.mbExistingArrangers = copyOnWrite(this.mbExistingArrangers);
            this.localHintComposers = copyOnWrite(this.localHintComposers);
            this.localHintLyricists = copyOnWrite(this.localHintLyricists);
            this.localHintArrangers = copyOnWrite(this.localHintArrangers);
        }
    }

    @Data
    public static class ReleaseDraft {
        private String title;
        private String comment;
        private String albumArtist;
        private List<String> albumArtists = new CopyOnWriteArrayList<>();
        private String releaseDate;
        private String country;
        private String releaseType;
        private String mediaFormat;
        private String label;
        private String catalogNumber;
        private String barcode;
        private String language;
        private String script;
        private boolean officialCandidate;
        private double trackCoverage;
        private List<SourceUrlEntry> sourceUrls = new CopyOnWriteArrayList<>();
        private List<ContributionTrack> tracks = new CopyOnWriteArrayList<>();
        /** 规范化人名键 -> 已核验/人工选定的实体 MBID 引用 */
        private Map<String, EntityMbidRef> entityMbids = new ConcurrentHashMap<>();
        /** 规范化人名键 -> 完整三层解析明细（含 AMBIGUOUS 同名候选、UNRESOLVED 与人工覆盖状态） */
        private Map<String, ReviewItem.EntityMbidResolution> entityMbidResolutions = new ConcurrentHashMap<>();
        /** 厂牌实体解析结果（按拆分后的厂牌顺序保存，支持已有 MBID 复用与歧义候选人工确认） */
        private List<LabelResolution> labelResolutions = new CopyOnWriteArrayList<>();
        /** 跨数据源冲突及采用依据记录（用于前端审阅与 Edit Note 如实说明） */
        private List<FieldConflictNote> conflictNotes = new CopyOnWriteArrayList<>();
        /** 用户是否已在工作台实际保存审阅过该草稿（Edit Note 仅如实反映执行状态，绝不伪称已审阅） */
        private boolean draftReviewedByUser;

        public void setAlbumArtists(List<String> albumArtists) { this.albumArtists = copyOnWrite(albumArtists); }
        public void setSourceUrls(List<SourceUrlEntry> sourceUrls) { this.sourceUrls = copyOnWrite(sourceUrls); }
        public void setTracks(List<ContributionTrack> tracks) { this.tracks = copyOnWrite(tracks); }
        public void setEntityMbids(Map<String, EntityMbidRef> entityMbids) { this.entityMbids = concurrentMap(entityMbids); }
        public void setEntityMbidResolutions(Map<String, ReviewItem.EntityMbidResolution> map) {
            this.entityMbidResolutions = concurrentMap(map);
        }
        public void setLabelResolutions(List<LabelResolution> list) { this.labelResolutions = copyOnWrite(list); }
        public void setConflictNotes(List<FieldConflictNote> list) { this.conflictNotes = copyOnWrite(list); }

        public void ensureThreadSafeCollections() {
            this.albumArtists = copyOnWrite(this.albumArtists);
            this.sourceUrls = copyOnWrite(this.sourceUrls);
            this.tracks = copyOnWrite(this.tracks);
            for (ContributionTrack t : this.tracks) {
                if (t != null) t.ensureThreadSafeCollections();
            }
            this.entityMbids = concurrentMap(this.entityMbids);
            this.entityMbidResolutions = concurrentMap(this.entityMbidResolutions);
            this.labelResolutions = copyOnWrite(this.labelResolutions);
            for (LabelResolution lr : this.labelResolutions) {
                if (lr != null) lr.ensureThreadSafeCollections();
            }
            this.conflictNotes = copyOnWrite(this.conflictNotes);
        }
    }

    @Data
    public static class CoverInfo {
        private String origin;
        private String publicUrl;
        private String originPageUrl;
        /** 仅保存纯文件名（不含任何目录分隔符），解析时严格限定在 mb-contribution-covers/ 根目录内 */
        private String localBackupFileName;
        private String mime;
        private int width;
        private int height;
        private long bytes;
    }

    @Data
    public static class LinkedTrackMapping {
        private String localFilePath;
        private String trackId;
        private String recordingId;
        private int discNo;
        private int trackNo;
        private String title;
        private long durationMs;
    }

    private static <T> List<T> copyOnWrite(List<T> source) {
        if (source == null) {
            return new CopyOnWriteArrayList<>();
        }
        List<T> filtered = new ArrayList<>(source.size());
        for (T item : source) {
            if (item != null) {
                filtered.add(item);
            }
        }
        return new CopyOnWriteArrayList<>(filtered);
    }

    private static <K, V> Map<K, V> concurrentMap(Map<K, V> source) {
        Map<K, V> map = new ConcurrentHashMap<>();
        if (source != null) {
            for (Map.Entry<K, V> e : source.entrySet()) {
                if (e.getKey() != null && e.getValue() != null) {
                    map.put(e.getKey(), e.getValue());
                }
            }
        }
        return map;
    }

    public static Map<String, Object> emptyStats() {
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("checking", 0);
        stats.put("readyToSeed", 0);
        stats.put("existingMatch", 0);
        stats.put("linked", 0);
        stats.put("completed", 0);
        stats.put("dismissed", 0);
        stats.put("checkFailed", 0);
        stats.put("creditsEnrichment", 0);
        stats.put("actionable", 0);
        stats.put("total", 0);
        return stats;
    }
}
