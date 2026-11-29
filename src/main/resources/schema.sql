-- ========================================
-- 音乐文件处理记录数据库表结构
-- ========================================

-- 创建数据库（如果不存在）
CREATE DATABASE IF NOT EXISTS music_demo 
DEFAULT CHARACTER SET utf8mb4 
DEFAULT COLLATE utf8mb4_unicode_ci;

USE music_demo;

-- 已处理文件记录表
CREATE TABLE IF NOT EXISTS processed_files (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    file_hash VARCHAR(64) NOT NULL COMMENT '文件哈希值（MD5，用于检测内容重复）',
    file_name VARCHAR(500) NOT NULL COMMENT '文件名',
    file_path VARCHAR(768) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL UNIQUE COMMENT '文件完整路径（二进制排序规则区分大小写，768 字符满足 InnoDB 3072B 索引上限）',
    file_size BIGINT NOT NULL COMMENT '文件大小（字节）',
    processed_time DATETIME NOT NULL COMMENT '处理时间',
    recording_id VARCHAR(100) COMMENT 'MusicBrainz录音ID',
    artist VARCHAR(500) COMMENT '艺术家',
    title VARCHAR(500) COMMENT '曲目标题',
    album VARCHAR(500) COMMENT '专辑名称',
    release_group_id VARCHAR(100) COMMENT 'MusicBrainz Release Group ID（封面缓存的 key，仪表板缩略图用）',
    target_file_path VARCHAR(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '归档目标文件绝对路径（仪表板内嵌封面兜底用）',
    folder_path VARCHAR(768) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '专辑根目录路径（文件夹视图 SQL 分页索引）',
    mb_release_id VARCHAR(100) NULL COMMENT 'MusicBrainz Release MBID',
    mb_missing_credits VARCHAR(16) NULL COMMENT 'MusicBrainz 远端幕后人员缺失标记（NULL=未检测, NONE=完整, C/L/A 逗号组合=缺失角色）',
    acoustid_missing TINYINT NULL COMMENT 'AcoustID 声纹缺失标记（NULL=未检测, 1=缺声纹待提交, 0=已命中或已提交）',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '记录创建时间',
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '记录更新时间',
    INDEX idx_file_hash (file_hash),
    INDEX idx_processed_time (processed_time),
    INDEX idx_recording_id (recording_id),
    INDEX idx_folder_path (folder_path),
    INDEX idx_artist (artist(255)),
    INDEX idx_title (title(255)),
    INDEX idx_album (album(255))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='已处理音乐文件记录表（按文件路径去重，允许同一首歌在不同位置被处理）';

-- 老库补列（程序启动时也会自动尝试执行一次，这里只是手动补执行的备份方案）
-- ALTER TABLE processed_files ADD COLUMN release_group_id VARCHAR(100) NULL COMMENT 'MusicBrainz Release Group ID';
-- ALTER TABLE processed_files ADD COLUMN target_file_path VARCHAR(1000) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '归档目标文件绝对路径';
-- ALTER TABLE processed_files ADD COLUMN folder_path VARCHAR(768) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NULL COMMENT '专辑根目录路径';
-- CREATE INDEX idx_folder_path ON processed_files (folder_path);

-- 创建视图：最近24小时处理的文件
CREATE OR REPLACE VIEW recent_processed_files AS
SELECT 
    id,
    file_name,
    artist,
    title,
    album,
    processed_time
FROM processed_files
WHERE processed_time >= DATE_SUB(NOW(), INTERVAL 24 HOUR)
ORDER BY processed_time DESC;

-- 创建视图：处理统计
CREATE OR REPLACE VIEW processing_statistics AS
SELECT 
    COUNT(*) AS total_files,
    COUNT(DISTINCT artist) AS unique_artists,
    COUNT(DISTINCT album) AS unique_albums,
    SUM(file_size) AS total_size_bytes,
    MIN(processed_time) AS first_processed,
    MAX(processed_time) AS last_processed
FROM processed_files;

-- 封面缓存表
CREATE TABLE IF NOT EXISTS cover_art_cache (
    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '自增主键',
    url_hash VARCHAR(64) NOT NULL UNIQUE COMMENT '封面URL的MD5哈希值',
    cover_url VARCHAR(2000) NOT NULL COMMENT '封面URL',
    cache_file_path VARCHAR(1000) NOT NULL COMMENT '缓存文件路径',
    file_size BIGINT NOT NULL COMMENT '文件大小（字节）',
    cached_time DATETIME NOT NULL COMMENT '缓存时间',
    created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP COMMENT '记录创建时间',
    updated_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '记录更新时间',
    INDEX idx_url_hash (url_hash),
    INDEX idx_cached_time (cached_time)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='封面图片缓存表';

-- 创建视图：缓存统计
CREATE OR REPLACE VIEW cover_cache_statistics AS
SELECT
    COUNT(*) AS total_cached,
    SUM(file_size) AS total_size_bytes,
    MIN(cached_time) AS oldest_cache,
    MAX(cached_time) AS newest_cache
FROM cover_art_cache;

-- MusicBrainz 艺人实体缓存表（被动沉淀常规识别及联网核验通过的 Artist MBID）
CREATE TABLE IF NOT EXISTS mb_artist_cache (
    mbid VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY COMMENT 'MusicBrainz Artist MBID (lowercase UUID)',
    name VARCHAR(500) NOT NULL COMMENT 'MusicBrainz 官方主名',
    sort_name VARCHAR(500) NULL COMMENT 'MusicBrainz 排序名',
    disambiguation VARCHAR(500) NULL COMMENT 'MusicBrainz 消歧备注',
    country VARCHAR(32) NULL COMMENT '国家/地区代码',
    artist_type VARCHAR(64) NULL COMMENT '实体类型（Person/Group/Character 等）',
    aliases_json TEXT NULL COMMENT '已知别名列表 JSON',
    source VARCHAR(32) NULL COMMENT '缓存来源标记',
    updated_at BIGINT NOT NULL COMMENT '最近更新时间戳（毫秒）'
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci COMMENT='MusicBrainz 艺人实体缓存表';

-- MusicBrainz 艺人规范化人名索引表（支持 O(1) 名称反查与同名多实体冲突检测）
CREATE TABLE IF NOT EXISTS mb_artist_name_index (
    normalized_name VARCHAR(255) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT 'NFKC 归一化小写的艺名/别名（超长键以 #sha256: 摘要索引）',
    mbid VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL COMMENT 'MusicBrainz Artist MBID',
    match_kind VARCHAR(32) NOT NULL COMMENT '索引类型（PRIMARY/ALIAS/CREDITED/HOMONYM_CANDIDATE）',
    updated_at BIGINT NOT NULL COMMENT '最近更新时间戳（毫秒）',
    PRIMARY KEY (normalized_name, mbid),
    INDEX idx_mb_artist_name_mbid (mbid)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin COMMENT='MusicBrainz 艺人名称反查与同名冲突索引表';
