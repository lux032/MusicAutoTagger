package com.lux032.musicautotagger.model;

import lombok.Data;
import java.util.List;

/**
 * 统一的音乐元数据模型类
 */
@Data
public class MusicMetadata {
    // Common fields from both services
    private String recordingId;
    private String title;
    private String artist;
    private String albumArtist;
    private String album;
    private String releaseDate;
    private String originalReleaseDate;
    private String originalYear;
    // Structured credit names, independent of the formatted display credit.
    private List<String> artists;
    private List<String> albumArtists;
    private String artistCredit;
    private String albumArtistCredit;
    private String artistId;
    private String albumArtistId;
    /** 显式清除原音频文件中残留的曲目艺人 / 专辑艺人 MBID（及无新值时对应排序名）。 */
    private boolean clearArtistId;
    private boolean clearAlbumArtistId;
    private String releaseTrackId;
    private String artistSort;
    private String albumArtistSort;
    private String releaseStatus;
    private String releaseCountry;
    private String mediaFormat;
    private String script;
    private String barcode;
    private String catalogNumber;
    private String recordLabel;
    private String isrc;
    private String discTotal;
    private String trackTotal;
    /** 专辑已锁定或明确未确定时，先删除所有专辑级标签，再写入当前非空值。 */
    private boolean clearAlbumLevelTags;
    /** MusicBrainz Release Group 主类型，统一使用小写值（album、single、ep 等）。 */
    private String releaseType;
    /** 显式删除源文件中遗留的专辑类型与合辑标志。 */
    private boolean clearReleaseType;
    /** MusicBrainz Release Group 的 secondary-types 是否包含 Compilation。 */
    private boolean compilation;
    /**
     * 显式「清空年份」标志。
     * releaseDate 为空只表示「不更新」，无法表达「删除原有年份」。
     * 专辑未确定时必须删除原文件里可能存在的旧专辑年份，否则会出现
     * 「专辑名 = 新精选集，年份 = 1998（旧专辑）」这种矛盾结果。
     */
    private boolean clearReleaseDate;
    private List<String> genres;
    private String composer;
    private String lyricist;
    private String arranger;
    private List<String> composers;
    private List<String> lyricists;
    private List<String> arrangers;
    private List<String> composerIds;
    private List<String> lyricistIds;
    private List<String> arrangerIds;
    /** 显式删除音频内既有的作曲 / 作词 / 编曲标签及其伴随复数标签与 MBID。 */
    private boolean clearComposer;
    private boolean clearLyricist;
    private boolean clearArranger;
    private String lyrics;
    /** Reliable local audio length only; never populated from MusicBrainz. */
    private Double localPreciseDuration;
    private boolean weakLyricsIdentity;
    /** Immutable provenance survives queue JSON and copies, and is checked immediately before writing. */
    private AutomaticLyrics automaticLyrics;
    public record AutomaticLyrics(String source, Long recordId, String recordingId, String title,
                                  String artist, Double duration, List<String> versions) {}

    public void discardStaleAutomaticLyrics() {
        if (automaticLyrics == null) return;
        boolean same = java.util.Objects.equals(recordingId, automaticLyrics.recordingId())
            && com.lux032.musicautotagger.service.LyricsMatcher.sameIdentity(title, artist,
                automaticLyrics.title(), automaticLyrics.artist())
            && java.util.Objects.equals(localPreciseDuration, automaticLyrics.duration());
        if (!same) { lyrics = null; automaticLyrics = null; }
    }

    private String discNo;
    private String trackNo;
    private Integer duration; // 时长（秒）
    /**
     * 附加曲目：不在所选 MusicBrainz 版本中的歌（如单曲没收录的 c/w 曲）。
     * 归入同一专辑目录、保留指纹识别的真实曲名；不写曲目号（不编造），
     * 文件名也不加曲目号前缀，并清除源文件残留的曲目号 / 碟号标签。
     */
    private boolean extraTrack;

    // Fields specific to MusicBrainzClient
    private String releaseGroupId;
    private String releaseId;  // 具体的 Release ID，用于确保版本一致性
    /**
     * MusicBrainz 远端幕后人员缺失标记（在合并本地源文件标签之前独立计算）：
     * null=未检测/非 MB 匹配；"NONE"=MB 远端完整；"C,L,A" 等=MB 远端缺失的角色集合。
     */
    private String mbMissingCredits;
    /** AcoustID 声纹库缺失标记：null=未检测/非 MB 匹配；true=已高置信匹配至 MB 录音但 AcoustID 无记录；false=AcoustID 已命中或已回传。 */
    private Boolean acoustIdMissing;
    private String coverArtUrl;
    private int score;
    private int trackCount;

    // Fields specific to TagWriterService
    private byte[] coverArtData;

    /**
     * 复制除封面二进制之外的全部字段，供人工审核队列安全持久化。
     */
    public MusicMetadata copyWithoutHeavyFields() {
        MusicMetadata copy = new MusicMetadata();
        copy.recordingId = recordingId;
        copy.title = title;
        copy.artist = artist;
        copy.albumArtist = albumArtist;
        copy.album = album;
        copy.releaseDate = releaseDate;
        copy.originalReleaseDate = originalReleaseDate;
        copy.originalYear = originalYear;
        copy.artists = artists == null ? null : List.copyOf(artists);
        copy.albumArtists = albumArtists == null ? null : List.copyOf(albumArtists);
        copy.artistCredit = artistCredit;
        copy.albumArtistCredit = albumArtistCredit;
        copy.artistId = artistId;
        copy.albumArtistId = albumArtistId;
        copy.clearArtistId = clearArtistId;
        copy.clearAlbumArtistId = clearAlbumArtistId;
        copy.releaseTrackId = releaseTrackId;
        copy.artistSort = artistSort;
        copy.albumArtistSort = albumArtistSort;
        copy.releaseStatus = releaseStatus;
        copy.releaseCountry = releaseCountry;
        copy.mediaFormat = mediaFormat;
        copy.script = script;
        copy.barcode = barcode;
        copy.catalogNumber = catalogNumber;
        copy.recordLabel = recordLabel;
        copy.isrc = isrc;
        copy.discTotal = discTotal;
        copy.trackTotal = trackTotal;
        copy.clearAlbumLevelTags = clearAlbumLevelTags;
        copy.releaseType = releaseType;
        copy.clearReleaseType = clearReleaseType;
        copy.compilation = compilation;
        copy.clearReleaseDate = clearReleaseDate;
        copy.genres = genres == null ? null : List.copyOf(genres);
        copy.composer = composer;
        copy.lyricist = lyricist;
        copy.arranger = arranger;
        copy.composers = composers == null ? null : List.copyOf(composers);
        copy.lyricists = lyricists == null ? null : List.copyOf(lyricists);
        copy.arrangers = arrangers == null ? null : List.copyOf(arrangers);
        copy.composerIds = composerIds == null ? null : List.copyOf(composerIds);
        copy.lyricistIds = lyricistIds == null ? null : List.copyOf(lyricistIds);
        copy.arrangerIds = arrangerIds == null ? null : List.copyOf(arrangerIds);
        copy.clearComposer = clearComposer;
        copy.clearLyricist = clearLyricist;
        copy.clearArranger = clearArranger;
        copy.lyrics = lyrics;
        copy.localPreciseDuration = localPreciseDuration;
        copy.weakLyricsIdentity = weakLyricsIdentity;
        copy.automaticLyrics = automaticLyrics;
        copy.discNo = discNo;
        copy.trackNo = trackNo;
        copy.duration = duration;
        copy.extraTrack = extraTrack;
        copy.releaseGroupId = releaseGroupId;
        copy.releaseId = releaseId;
        copy.mbMissingCredits = mbMissingCredits;
        copy.acoustIdMissing = acoustIdMissing;
        copy.coverArtUrl = coverArtUrl;
        copy.score = score;
        copy.trackCount = trackCount;
        return copy;
    }

    /**
     * 深拷贝全部字段（包含封面二进制数据），避免下游原地修改共享元数据对象。
     */
    public MusicMetadata copy() {
        MusicMetadata copy = copyWithoutHeavyFields();
        copy.coverArtData = coverArtData == null ? null : coverArtData.clone();
        return copy;
    }

    public void setComposer(String composer) {
        if (!java.util.Objects.equals(this.composer, composer)) {
            this.composers = null;
            this.composerIds = null;
        }
        this.composer = composer;
    }

    public void setLyricist(String lyricist) {
        if (!java.util.Objects.equals(this.lyricist, lyricist)) {
            this.lyricists = null;
            this.lyricistIds = null;
        }
        this.lyricist = lyricist;
    }

    public void setArranger(String arranger) {
        if (!java.util.Objects.equals(this.arranger, arranger)) {
            this.arrangers = null;
            this.arrangerIds = null;
        }
        this.arranger = arranger;
    }

    public void setArtist(String artist) {
        if (!java.util.Objects.equals(this.artist, artist)) {
            this.artists = null;
            this.artistCredit = null;
        }
        this.artist = artist;
    }

    /** Album policy is applied by the caller, not inferred from punctuation. */
    public void setAlbumArtist(String albumArtist) {
        if (!java.util.Objects.equals(this.albumArtist, albumArtist)) {
            this.albumArtists = null;
            this.albumArtistCredit = null;
        }
        this.albumArtist = albumArtist;
    }

    /**
     * @deprecated 使用 AlbumArtistPolicy.fallbackUnknown；此方法仅保留空值兼容兜底。
     */
    @Deprecated
    public static String normalizeAlbumArtist(String albumArtist) {
        if (albumArtist == null || albumArtist.trim().isEmpty()
            || "Unknown Artist".equalsIgnoreCase(albumArtist.trim())
            || "Unknown".equalsIgnoreCase(albumArtist.trim())) {
            return "Various Artists";
        }
        return albumArtist.trim();
    }

    @Override
    public String toString() {
        return String.format("MusicMetadata{title='%s', artist='%s', albumArtist='%s', album='%s', score=%d}",
            title, artist, albumArtist, album, score);
    }
}
