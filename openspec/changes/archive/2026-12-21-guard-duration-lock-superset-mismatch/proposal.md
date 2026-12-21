# Proposal

## Why

当前时长序列自动锁定链路仅做单向覆盖检查（本地曲目是否都能在候选版本里找到 ±5 秒内的对应轨），既没有在多样本锁定、投票覆盖固定及不可靠曲目数快速扫描中限制候选版本曲目数远超本地目录（例如本地 40 首精选集被 135 首多碟大合集靠曲目池庞大巧合覆盖而误锁），又在覆盖过滤阶段直接丢弃了仅差少数曲目的真版本竞争对手，使剩下的合集候选拿到 `+Infinity` 区分度直接自动锁定，而不是转入缺曲/人工确认队列。

## What Changes

- **新增统一的超集曲目数保护规则**：在 `DurationSequenceService` 提供统一的候选曲目数上限判定（曲目数可靠时与现有 30% 容差对齐：`local + max(2, ceil(local * 0.30))`；曲目数不可靠时设宽松但坚固的超集硬上限：`local + max(5, ceil(local * 0.50))`），禁止将本地目录自动锁定到曲目数远超本地规模的大合集。
- **全链路接入超集过滤**：在 `FolderAlbumCache`（多样本时长锁定、首曲时长锁定、投票锁定前覆盖校验）与 `QuickScanService`（快速扫描时长匹配）统一排除超集候选，使超集大合集无法参与自动锁定，也不会干扰缺曲/最接近版本判定。
- **引入跨专辑被淘汰强竞争对手歧义保护**：保留通过曲目数上限、仅因合理少数未覆盖曲目（`isPlausibleMissingTracks`）被覆盖过滤淘汰的异专辑候选，参与 `DurationSequenceService.selectBestMatchWithFolderName` 的跨专辑竞争 margin 校验（仅作竞争对手否决、不作为自动锁定胜出项），避免真专辑差几首被踢掉后让另一张合集无竞争误锁。
- **完善不可靠目录未锁定时的诊断保留**：当多样本时长匹配因曲目数不可靠无法判缺曲但已找到最接近候选时，记录 `ReviewDiagnosis.TRACK_COUNT_UNRELIABLE`，且后续投票回退因无有效样本返回 `null` 时不再用笼统的 `NO_ALBUM_INFO` 覆盖既有更精准诊断。
- **明确不在本变更范围内**：不放宽 `countUnmatchedLocalTracks == 0` 的缺曲防线，不改动 Weighted DTW 基础公式，也不修改 `FileSystemUtils` 对 `.cue + 多 .flac` 的可靠性判定。

## Capabilities

### New Capabilities
- `duration-lock-candidate-guard`: 规范基于时长序列自动锁定专辑时的超集曲目数保护、跨专辑被淘汰强竞争对手歧义保护以及受保护拦截后的诊断保留行为，防止小/中型专辑误锁到大型合集或跨专辑错误版本。

### Modified Capabilities

## Impact

- 受影响核心源码：
  - `src/main/java/com/lux032/musicautotagger/service/DurationSequenceService.java`
  - `src/main/java/com/lux032/musicautotagger/service/FolderAlbumCache.java`
  - `src/main/java/com/lux032/musicautotagger/service/QuickScanService.java`
- 受影响测试：
  - 新增 `DurationLockSupersetGuardTest`（覆盖 40 首 vs 135 首超集拦截、合理加曲豪华版放行、跨专辑被淘汰强竞争对手阻断误锁、投票覆盖校验与快速扫描超集拦截、以及 `TRACK_COUNT_UNRELIABLE` 诊断保留）
  - 回归验证既有 `FolderAlbumCacheMissingTracksTest`、`MissingTracksDetectionTest`、`DurationSequenceServiceCountryPriorityTest` 及全量 `mvn test`
- 外部接口/持久化格式：无破坏性变更；复用既有 `ReviewDiagnosis.TRACK_COUNT_UNRELIABLE` 诊断码与前端 i18n 文案。
