# Design

## Context

参见 [proposal.md](./proposal.md) 中的背景与故障现象。当前多样本延迟锁定链路跨越 `AudioFileProcessorService`、`FolderAlbumCache`、`MusicBrainzClient`、`LockedReleaseTrackResolver`、`AlbumBatchProcessor` 与 `TagWriterService`：

1. 未锁定专辑时，`AudioFileProcessorService` 以 `allowAlbumGuess = false` 调用 `MusicBrainzClient.getRecordingById(...)`，返回仅有 `recordingId`、曲名、艺人及创作人，但 `releaseId` / `releaseTrackId` / `discNo` / `trackNo` / `trackTotal` / `mediaFormat` / `releaseDate` 均为空的曲目级 `MusicMetadata`，并加入 `FolderAlbumCache.pendingFiles`。
2. 收集满样本触发时长序列锁定后，`FolderAlbumCache` 构造的 `CachedAlbumInfo` 将 `releaseDate` 硬编码为 `""`。
3. `AlbumBatchProcessor.processPendingFilesWithAlbum` 拉取 `MusicBrainzClient.ReleaseTagBundle`（不含 `releaseDate` 与 `mediaFormat`），随后在 `LockedReleaseTrackResolver` 循环里因 `md.getRecordingId()` 非空直接 `continue` 跳过。
4. `TagWriterService.processFileWithResult` 基于源文件副本写盘，对 `metadata` 中为 `null`/空的字段直接跳过不写，造成旧 `DATE`、`TRACKNUMBER`、`TRACKTOTAL` 残留，缺失 `DISCNUMBER`、`MEDIA`、`MUSICBRAINZ_RELEASETRACKID`，`TargetPathResolver` 因无 `trackNo` 省略 `disc.track` 前缀。

## Goals / Non-Goals

**Goals:**
- 保证多样本延迟锁定批量刷盘的前 N 首与锁定后逐首处理的后续文件在 `DATE`、`DISCNUMBER`、`DISCTOTAL`、`TRACKNUMBER`、`TRACKTOTAL`、`MEDIA`、`MUSICBRAINZ_RELEASETRACKID` 及文件名 `disc.track` 前缀上完全一致。
- 为锁定 Release 的 `releaseDate` 建立双保险：既在 `FolderAlbumCache` / `QuickScanService` 正确透传，又在 `MusicBrainzClient.ReleaseTagBundle` 提供权威快照兜底。
- 修正 `AlbumBatchProcessor` 对未绑定 `pendingFiles` 的曲目定位与槽位防撞号逻辑，避免破坏人工确认链路（`ReviewResolutionService`）、缺曲兜底链路（`processPendingFilesWithClosestRelease`）以及缺少封面暂缓链路（`CoverMissingService`）。

**Non-Goals:**
- 不修改时长覆盖率过滤门槛（`filterCoveringCandidates`）、DTW 评分算法或候选曲目数超集保护（留待单独变更）。
- 不修改 `.cue + 多 .flac` 的目录可靠性判定（`FileSystemUtils`）。
- 不改变「专辑未确定（`unresolvedAlbum = true`）」模式下显式清空年份与专辑级标签的行为。

## Decisions

### Decision 1: 锁定缓存全路径透传 `releaseDate`，同时以 `ReleaseTagBundle` 作为权威源
- **选择**：
  1. 在 `FolderAlbumCache` 的 `analyzeSamplesWithDurationSequence`、`determineAlbumWithDurationSequence` 构造 `CachedAlbumInfo` 时传入 `bestAlbum.getReleaseDate() != null ? bestAlbum.getReleaseDate() : ""`；同步修复同源的 `markTracksMissingFromMatch`（传 `closest.getReleaseDate()`）、`verifyCoverageBeforeLock`（优先取 `bestCovering.getReleaseDate()`，空时回退 `album.getReleaseDate()`）以及 `QuickScanService` 固定 `durationResult.getReleaseId()` 时同步 `durationResult.getReleaseDate()`。
  2. 在 `MusicBrainzClient.ReleaseTagBundle` 新增 `releaseDate` 与 `mediaFormat` 字段，在 `parseReleaseTagBundle` 中分别解析 `blankToNull(release.path("date").asText(null))` 与 `extractMediaFormat(release)`。
  3. 在 `ReleaseTagBundle.applyTo(MusicMetadata)` 中：
     - `releaseDate` 非空时设置 `metadata.setReleaseDate(releaseDate)`；
     - `mediaFormat` 仅在 `metadata.getMediaFormat() == null || metadata.getMediaFormat().isBlank()` 时填入，防止覆盖 `applyMatchedTrackMetadata` 按单曲所属 `medium` 解析出的精确格式（例如多介质混装发行）。
  4. 在 `AlbumBatchProcessor.processPendingFilesWithAlbum` 中，非 `unresolvedAlbum` 场景下若 `releaseTags` 已提供非空权威 `releaseDate`，不再被 `albumInfo.getReleaseDate()` 覆写；仅当 `releaseTags` 为空或未含日期时，回退使用 `albumInfo.getReleaseDate()`。
- **备选方案与取舍**：
  - *仅修 `FolderAlbumCache`*：其他构造 `CachedAlbumInfo` 忘记传 `releaseDate` 的路径（如历史持久化或人工调用）仍可能残留源文件旧年份，缺少权威兜底。
  - *在 `ReleaseTagBundle.applyTo` 中无条件覆盖 `mediaFormat`*：会破坏 `buildTrackMetadataFromRelease` 先写具体碟片格式再调 `bundle.applyTo` 的顺序，在 CD + Digital/SACD 混装发行上误改单曲介质。因此采用「仅空值兜底」策略；并在 `LockedReleaseTrackResolver` 的 `notInRelease`（附加曲目）分支同步清空可能来自源文件的旧 `mediaFormat`，使附加曲目也能干净获得锁定版本的主音频格式。

### Decision 2: 以「是否已完整绑定当前锁定 Release」替代 `recordingId != null` 跳过条件，并采用两阶段解析
- **选择**：在 `AlbumBatchProcessor.processPendingFilesWithAlbum` 引入辅助判定 `isBoundToLockedRelease(MusicMetadata md, String lockedReleaseId)`：
  - 若 `md == null` 或 `!lockedReleaseId.equals(md.getReleaseId())`，返回 `false`；
  - 若 `md.isExtraTrack()`，返回 `true`（已经针对该锁定版本完成判定）；
  - 否则要求 `discNo`、`trackNo`、`releaseTrackId` 均非空才视为已完整绑定（与 `spec.md` 一致，不因缺少 `recordingId` 而丢弃已有版本定位）。
  - **槽位收集与两阶段解析**：
    1. 仅对满足 `isBoundToLockedRelease(md, lockedReleaseId)` 且非 `extraTrack`、具备非空 `trackNo` 的文件预填充 `claimedPositions`。
    2. **Pass 1**：遍历所有 `!isBoundToLockedRelease` 且 `recordingId` 非空（包含来自旧版本的 `extraTrack`）的待处理文件，调用 `LockedReleaseTrackResolver.resolve(...)` 绑定到锁定版本，若解析成功或原条目已属于 `lockedReleaseId` 且具备非空 `trackNo` 则写入 `claimedPositions`。
    3. **Pass 2**：遍历剩余 `!isBoundToLockedRelease`（无 `recordingId`，包含来自旧版本的 `extraTrack`）的待处理文件，携带已更新的 `claimedPositions` 调用 `LockedReleaseTrackResolver.resolve(...)` 并登记槽位。
- **备选方案与取舍**：
  - *只按 `md.getReleaseId() == null` 触发解析*：若文件在早期通过其他途径携带了不同 `releaseId`，或只填了 `releaseId` 却缺 `discNo`/`trackNo`/`releaseTrackId`（如 `getFullReleaseById` 曾失败），会漏补齐。
  - *单轮遍历所有未绑定文件*：若列表中无 `recordingId` 的文件排在带 `recordingId` 的文件前面且二者时长相近（例如伴奏/未识别轨与原唱），无 `recordingId` 文件的 `DURATION_ONLY` 匹配可能抢占已识别曲目的槽位。两阶段顺序彻底消除这种顺序敏感冲突。
  - *在 `processPendingFilesWithAlbum` 内遇到 `notInRelease` 时中断整批并改标缺曲*：与 `CoverMissingService`、`ReviewResolutionService`、`processPendingFilesWithClosestRelease` 共用此方法的语义冲突；沿用 `LockedReleaseTrackResolver` 既有的 `extraTrack` 语义（清空旧 `track/disc/releaseTrackId/mediaFormat`）可保持批处理入口行为一致，并确保附加曲目同样获得锁定版本的专辑级 `DATE` 与 `MEDIA` 而不会拆分专辑。

## Risks / Trade-offs

- **[既有测试断言受 Bug #3 旧行为耦合]** → `MissingTracksArchiveChainTest.lockReachedMidCollectionFlushesBackloggedPending` 构造的待处理文件带 `recordingId="rec-atok"` 但无 `releaseId`/`discNo`，修复后将正确从锁定版本解析出 `discNo="1"`，文件名由 `01. 藍井エイル - アトック.wav` 变为 `1.01 藍井エイル - アトック.wav`（与同测试类另一用例一致）。需同步更新该断言并验证全部既有单测通过。
- **[批量刷盘对未绑定带 `recordingId` 文件调用 `LockedReleaseTrackResolver` 的网络开销]** → `MusicBrainzClient.getFullReleaseById(releaseId)` 已有按 `releaseId` 隔离的 TTL 缓存，且前一步 `fetchReleaseTagBundle(releaseId)` 已将该完整 Release JSON 预热进缓存；因此前 N 首在批量刷盘时执行 `LockedReleaseTrackResolver` 全部命中内存缓存，**零额外 HTTP 请求**。
- **[测试桩 `MusicBrainzClient` 未覆写 `getFullReleaseById` 或返回 `null` 时]** → 当 `musicBrainzClient == null` 或 `matchTrackInRelease` 返回 `UNAVAILABLE` 时，`LockedReleaseTrackResolver` 原样返回 `base` 副本，不会清空已有字段，兼容无网络桩测试（如 `CoverMissingWorkflowTest`、`P1Task1CorePipelineRegressionTest`）。
