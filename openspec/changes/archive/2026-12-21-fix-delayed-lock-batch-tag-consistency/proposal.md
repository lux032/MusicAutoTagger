# Proposal

## Why

当目录因曲目数输入不可靠（例如 `.cue` 与多个 `.flac` 并存）禁用第一首快速锁定、转而走「多样本延迟锁定专辑 + `AlbumBatchProcessor` 批量刷盘待处理文件（`pendingFiles`）」链路时，锁定前入队的前 N 首文件与锁定后逐首处理的其余文件会写出两套不一致的标签与文件名：前 N 首残留源文件旧年份 `DATE`、残留旧 `TRACKNUMBER` / `TRACKTOTAL`、缺失 `DISCNUMBER` / `MEDIA` / `MUSICBRAINZ_RELEASETRACKID`，且输出文件名缺少 `disc.track` 前缀。下游音乐服务器按目录/专辑/专辑艺人/发行年份分组时会把同一张专辑拆成两张。

## What Changes

- **修复专辑锁定缓存丢失 `releaseDate`**：在 `FolderAlbumCache.analyzeSamplesWithDurationSequence`、`determineAlbumWithDurationSequence`（以及同源的 `markTracksMissingFromMatch`、`verifyCoverageBeforeLock` 和 `QuickScanService` 选版固定路径）中正确传递锁定 Release 的 `releaseDate`，不再写入空字符串 `""`。
- **补齐 `MusicBrainzClient.ReleaseTagBundle` 的权威发行日期与介质兜底**：在 `ReleaseTagBundle` 中解析并应用锁定 Release 的 `releaseDate`（权威覆盖）以及专辑级主音频格式 `mediaFormat`（仅当曲目级 `mediaFormat` 为空时兜底，不覆盖多介质发行中单曲所属介质的精确格式）；在 `AlbumBatchProcessor` 中优先以 `ReleaseTagBundle` 的权威 `releaseDate` 写入，并以 `CachedAlbumInfo.releaseDate` 作为无网络/空快照时的兜底。
- **修复 `AlbumBatchProcessor.processPendingFilesWithAlbum` 跳过已带 `recordingId` 但未绑定锁定 Release 文件的缺陷**：
  - 将跳过条件从「`recordingId` 非空」改为「已完整绑定到当前锁定 `releaseId`（或已作为该版本的附加曲目处理）」。
  - 预填充防撞号集合 `claimedPositions` 时仅纳入已绑定到当前锁定 `releaseId` 的曲目位置，避免未绑定文件残留的旧源曲号污染槽位。
  - 采用两阶段解析顺序：先对携带 `recordingId` 的未绑定待处理文件调用 `LockedReleaseTrackResolver`（强身份匹配）并登记占用槽位，再对无 `recordingId` 的未绑定文件做时长兜底解析，避免无身份曲目抢占已识别曲目位置。
- **补充回归测试**：新增延迟锁定批量刷盘一致性单元测试（涵盖旧 `DATE`/旧 `TRACKNUMBER` 源文件、锁定前仅带 `recordingId` 入队、时长序列锁定、批量刷盘与锁定后单曲结果全字段一致），并同步更新既有单测 `MissingTracksArchiveChainTest` 中因旧跳过行为缺失碟号前缀的断言。
- **明确不在本变更范围内**：时长覆盖率过滤、候选曲目数差异保护（如 40 首本地目录误锁 135 首大合集）以及 `.cue` + 多 `.flac` 目录可靠性细分将另开独立变更评估与实现。

## Capabilities

### New Capabilities
- `delayed-lock-batch-tagging`: 规范多样本延迟锁定专辑与批量刷盘待处理文件链路中，锁定 Release 发行日期传递、权威专辑级标签快照应用以及未绑定待处理曲目向锁定 Release 对齐解析的一致性行为。

### Modified Capabilities

## Impact

- 受影响核心源码：
  - `src/main/java/com/lux032/musicautotagger/service/FolderAlbumCache.java`
  - `src/main/java/com/lux032/musicautotagger/service/QuickScanService.java`
  - `src/main/java/com/lux032/musicautotagger/service/MusicBrainzClient.java`
  - `src/main/java/com/lux032/musicautotagger/service/AlbumBatchProcessor.java`
  - `src/main/java/com/lux032/musicautotagger/service/LockedReleaseTrackResolver.java`（如附加曲目需同步清理可能残留的 `mediaFormat`）
- 受影响测试：
  - 新增延迟锁定批量刷盘一致性测试（覆盖 `FolderAlbumCache` + `MusicBrainzClient.ReleaseTagBundle` + `AlbumBatchProcessor` + `TagWriterService` 完整链路）
  - 更新 `src/test/java/com/lux032/musicautotagger/service/MissingTracksArchiveChainTest.java` 与 `src/test/java/com/lux032/musicautotagger/service/TagWriterServiceTest.java`
- 外部接口/持久化格式：无破坏性变更；`CachedAlbumInfo` 与 `ReleaseTagBundle` 均保持向后兼容。
