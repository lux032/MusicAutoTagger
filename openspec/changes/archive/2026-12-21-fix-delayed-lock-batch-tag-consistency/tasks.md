# Tasks

## 1. 修复专辑锁定缓存与快速扫描的发行日期传递

- [x] 1.1 在 `FolderAlbumCache.java` 的 `analyzeSamplesWithDurationSequence`、`determineAlbumWithDurationSequence`、`markTracksMissingFromMatch` 与 `verifyCoverageBeforeLock` 中正确透传锁定 Release 的 `releaseDate`，并同步在 `QuickScanService.java` 固定 `durationResult.getReleaseId()` 时同步 `releaseDate`；补充单元测试验证多样本延迟锁定、首曲快速锁定及投票覆盖校验后 `CachedAlbumInfo.getReleaseDate()` 为目标 Release 的官方日期
- [x] 1.2 运行 `mvn -Dtest=FolderAlbumCacheMissingTracksTest,DelayedLockBatchTagConsistencyTest test`（或对应新增单测类）验证 `FolderAlbumCache` 发行日期透传与既有缺曲判定全部通过

## 2. 补齐 `MusicBrainzClient.ReleaseTagBundle` 的发行日期与介质兜底

- [x] 2.1 在 `MusicBrainzClient.ReleaseTagBundle` 新增 `releaseDate` 与 `mediaFormat` 字段，在 `parseReleaseTagBundle(JsonNode)` 中分别解析 `date` 与主音频介质格式，并在 `applyTo(MusicMetadata)` 中权威覆盖非空 `releaseDate`、仅在曲目 `mediaFormat` 为空时兜底填充 `mediaFormat`；同时在 `LockedReleaseTrackResolver` 的 `notInRelease` 附加曲目分支清理可能残留的旧 `mediaFormat`
- [x] 2.2 在 `TagWriterServiceTest.java` 补充 `ReleaseTagBundle` 解析与应用测试（覆盖 `releaseDate` 写入、缺失 `mediaFormat` 兜底、不覆盖已有单曲 `mediaFormat`），并运行 `mvn -Dtest=TagWriterServiceTest,AlbumArtistPolicyTest test` 验证通过

## 3. 修复 `AlbumBatchProcessor.processPendingFilesWithAlbum` 的曲目绑定与两阶段防撞号解析

- [x] 3.1 在 `AlbumBatchProcessor.processPendingFilesWithAlbum` 中实现 `isBoundToLockedRelease(MusicMetadata, String)` 判定，调整 `claimedPositions` 预填充仅收集已绑定当前锁定版本的曲目位置，并改为两阶段调用 `LockedReleaseTrackResolver`（Pass 1 先解析带 `recordingId` 的未绑定文件并登记槽位，Pass 2 再解析无 `recordingId` 的未绑定文件）；同时调整 `releaseDate` 写入优先级使 `releaseTags` 权威日期优先、`albumInfo.getReleaseDate()` 兜底
- [x] 3.2 更新 `MissingTracksArchiveChainTest.java` 中 `lockReachedMidCollectionFlushesBackloggedPending` 断言（锁定版本补齐 `discNo=1` 后输出 `1.01 藍井エイル - アトック.wav`），并运行 `mvn -Dtest=MissingTracksArchiveChainTest test` 验证通过

## 4. 端到端一致性测试与全量回归验证

- [x] 4.1 新增 `DelayedLockBatchTagConsistencyTest` 覆盖完整场景：源文件带旧 `DATE=2016` / 旧 `TRACKNUMBER=01..05` / `TRACKTOTAL=20` 且无 `DISCNUMBER` → 锁定前仅带 `recordingId` 入队 → 时长序列锁定多碟 Release（`DATE=2012-09-06`、`MEDIA=CD`） → `AlbumBatchProcessor` 批量刷盘后验证全部标签（`DATE`、`DISCNUMBER`、`DISCTOTAL`、`TRACKNUMBER`、`TRACKTOTAL`、`MEDIA`、`MUSICBRAINZ_RELEASETRACKID`）及文件名 `disc.track` 前缀与锁定后单曲写出结果完全一致；同时覆盖两阶段防撞号、旧源曲号不污染槽位与已绑定文件不重复查询场景
- [x] 4.2 运行完整测试套件 `mvn test` 验证所有新增及既有单元测试全部通过

## Workflow follow-up

- 在实现完成并通过 `openspec-verify-change` 校验后，按需使用 `/openspec-archive-change` 归档本次变更并同步 `delayed-lock-batch-tagging` 规范。
- 后续另开独立变更评估并实现「防小专辑误锁大合集」的超集曲目数保护与跨候选竞争保护。
