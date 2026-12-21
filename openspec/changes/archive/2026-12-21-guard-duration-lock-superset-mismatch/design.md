# Design

## Context

参见 [proposal.md](./proposal.md) 中的问题背景。当前自动锁定链路在面对「本地 40 首精选集 + `.cue`（导致 `musicFilesCountReliable = false`）+ MusicBrainz 同时存在 40 首真版本（3 首时长差 > 5s）与 135 首 5CD 大合集」场景时，存在三个叠加缺口：

1. `FolderAlbumCache.filterCoveringCandidates` 与 `verifyCoverageBeforeLock` 仅检查 `countUnmatchedLocalTracks == 0`（单向 `local ⊆ release`），没有限制 `candidate.effectiveTrackCount()` 远大于 `folderDurations.size()`；`QuickScanService.findBestMatchByDuration` 在 `musicFilesCountReliable == false` 时也完全跳过了曲目数差异校验。
2. `FolderAlbumCache.analyzeSamplesWithDurationSequence` 与 `determineAlbumWithDurationSequence` 在调用 `selectBestMatchWithFolderName` 前将所有未完全覆盖的候选直接丢弃，导致 40 首真版本无法参与跨专辑 `margin` 校验，残存的异专辑合集拿到 `rivalScore = -Infinity`（`margin = +Infinity`）无竞争胜出。
3. 当多样本时长匹配无覆盖候选且 `musicFilesCountReliable == false` 时，回退到 `analyzeSamplesWithVoting` 后因样本无专辑字段（`allowAlbumGuess = false`）写入 `ReviewDiagnosis.NO_ALBUM_INFO`，掩盖了「已找到最接近候选，但曲目数不可靠且存在少量未覆盖曲目」的真实原因。

## Goals / Non-Goals

**Goals:**
- 在 `DurationSequenceService` 提供单一真相源的超集曲目数上限与跨专辑被淘汰强竞争对手 margin 校验能力，供 `FolderAlbumCache` 与 `QuickScanService` 复用。
- 在不破坏既有缺曲防线（`countUnmatchedLocalTracks == 0`）与正常加曲/豪华版匹配的前提下，彻底阻断小/中型专辑误锁到大型合集或被异专辑次优合集截胡。
- 保留面向待人工确认队列的精准结构化诊断（`ReviewDiagnosis.TRACK_COUNT_UNRELIABLE`）。

**Non-Goals:**
- 不放宽 `COVERAGE_TOLERANCE_SECONDS = 5` 或 `unmatched == 0` 规则，避免将真缺曲专辑误放行自动锁定。
- 不修改 `calculateSimilarityWeightedDTW` 数学公式，避免影响已校准的 `0.75 / 0.85 / 0.90` 相似度门槛及既有测试。
- 不修改 `FileSystemUtils` 对 `.cue + 多 .flac` 目录的可靠性判定逻辑。

## Decisions

### Decision 1: 在 `DurationSequenceService` 定义统一的双档超集上限
- **选择**：新增静态方法 `maxAllowedCandidateTrackCount(int localTrackCount, boolean musicFilesCountReliable)` 与 `isExcessiveSuperset(int localTrackCount, int candidateTrackCount, boolean musicFilesCountReliable)`：
  - `musicFilesCountReliable == true`：允许最多多出 `max(2, ceil(localTrackCount * 0.30))` 首（与 `FolderAlbumCache.TRACK_COUNT_TOLERANCE = 0.30` 完全一致，消除「先锁进缓存、3 首后又被 `getFolderAlbum` 丢弃」的自相矛盾）。
  - `musicFilesCountReliable == false`：允许最多多出 `max(5, ceil(localTrackCount * 0.50))` 首（40 首允许上限 60 首，135 首稳妥拦截；同时对小规模 EP/单曲如 2 首允许到 7 首，避免误伤局部缺失目录）。
  - 当 `localTrackCount <= 0` 或 `candidateTrackCount <= 0` 时返回 `false`（信息不足不误拦）。
- **应用点**：
  1. `FolderAlbumCache.analyzeSamplesWithDurationSequence` 与 `determineAlbumWithDurationSequence`：先按 `!isExcessiveSuperset(folderDurations.size(), candidate.effectiveTrackCount(), musicFilesCountReliable)` 筛出 `sizeEligibleCandidates`，再从中拆出 `covering`（`unmatched == 0`）与 `excludedPlausibleRivals`（`0 < unmatched` 且 `isPlausibleMissingTracks(localCount, unmatched)`）。当 `covering` 为空时，最接近版本 / 缺曲判定也基于 `sizeEligibleCandidates` 而非全量 `candidates`，防止 135 首大合集干扰最接近版本识别。
  2. `FolderAlbumCache.verifyCoverageBeforeLock`：遍历 Release Group 下版本时，在跳过无时长版本之前先按已知曲目数执行 `isExcessiveSuperset` 门禁（区分「缺时长证据」与「已知超集淘汰」）；同时验证传入的已有 `releaseId` 本身是否通过校验，若其为超集或未通过覆盖则改固定到通过校验的 `bestCovering` 并同步曲目数与发行日期，绝不原样放行未通过校验的超集版本。
  3. `QuickScanService.findBestMatchByDuration`：将 `effectiveCandidateTrackCount = Math.max(durationResult.getTrackCount(), albumDurations.size())` 统一同步回 `candidate` 并同时用于 `isExcessiveSuperset` 与可靠曲目数 ±20% 门禁；且按 Release Group 去重评估全部候选（不再在检查竞争对手前提前返回），将被覆盖过滤淘汰的合理跨专辑候选纳入 `selectBestMatchWithFolderName` 的跨专辑 `margin` 校验，再以原始 DTW 相似度执行 `>= 0.90` 快速锁定门槛。
- **备选方案与取舍**：
  - *修改 Weighted DTW 公式引入长度比惩罚*：会系统性改变所有非等长版本的 DTW 得分，可能破坏既有 0.75/0.85/0.90 阈值和豪华版匹配；采用显式超集曲目数门禁更透明、可观测且零漂移。
  - *仅在 `musicFilesCountReliable == true` 时检查曲目数*：无法解决 `.cue + 多 .flac` 目录（`reliable == false`）的线上真实误锁。

### Decision 2: 抽取 `DurationSequenceService` 单候选打分并支持被淘汰强竞争对手参与 margin 校验
- **选择**：在 `DurationSequenceService` 中将 `selectBestMatchWithFolderName` 内的单候选评分逻辑（排除视频、DTW、名称相似度与高匹配加分、媒体格式加减分、原始 DTW 硬门槛 `MIN_DURATION_SIMILARITY`）抽取为内部辅助方法，并提供重载：
  ```java
  public AlbumMatchResult selectBestMatchWithFolderName(
      List<Integer> folderDurations,
      List<AlbumDurationInfo> candidates,
      List<AlbumDurationInfo> excludedRivals,
      String folderName)
  ```
  - `bestMatch` 与 Stage 2 `refineWithinWinningReleaseGroup` **仅从 `candidates`（覆盖且非超集）中选出**，确保被淘汰的候选永不被自动锁定。
  - 跨专辑 `bestRivalScore` 合并扫描 `eligibleScores`（来自 `candidates`）与 `excludedRivalScores`（来自 `excludedRivals` 中通过 `MIN_DURATION_SIMILARITY` 的非视频异专辑候选）；在计算 `excludedRivals` 得分前先按同一 Release Group 等价规则跳过与 `bestCandidate` 同组的版本，避免对同组再版做无意义的 DTW 与名称计算。
  - 原 3 参重载委托给 4 参重载并传入 `Collections.emptyList()`，完全向后兼容。
- **备选方案与取舍**：
  - *不设 `isPlausibleMissingTracks` 过滤、把全部未覆盖候选都当作 rival*：5 首单曲虽然可能被 DTW 评到较高分，但它并不真正匹配 40 首专辑；只将「未超超集上限且 `isPlausibleMissingTracks(localCount, unmatched)` 为真」的候选作为 `excludedRivals`，既挡住 40 首真专辑 vs 50 首误合集的抢锁，又不会被无关单曲误杀。
  - *注意 `determineAlbumWithDurationSequence`（第一首快速通道）*：快速通道同样使用 `sizeEligibleCandidates` 与 `excludedRivals`；因快速通道不判缺曲，只需在 `covering` 为空或被竞争对手阻断时返回 `null`，平滑退回多样本流程。

### Decision 3: 多样本时长匹配无覆盖且曲目数不可靠时记录 `TRACK_COUNT_UNRELIABLE` 且不被 `NO_ALBUM_INFO` 覆盖
- **选择**：
  - 在 `FolderAlbumCache.analyzeSamplesWithDurationSequence` 中，当 `covering.isEmpty()` 时：
    - `musicFilesCountReliable == true`：继续通过 `selectBestMatchWithFolderName(folderDurations, partition.sizeEligible(), folderName)` 保持自动锁定/缺曲定性的跨专辑歧义否决，仅在无歧义且满足 `isPlausibleMissingTracks` 时调用 `markTracksMissingFromMatch(...)` 并返回 `null`；
    - `musicFilesCountReliable == false`：通过 `DurationSequenceService.findClosestCandidateForDiagnosis(folderDurations, partition.excludedPlausibleRivals(), folderName)` 独立于跨专辑自动锁定 margin 挑选满足 `MIN_DURATION_SIMILARITY` 的最接近合理候选并记录 `ReviewDiagnosis.of(ReviewDiagnosis.TRACK_COUNT_UNRELIABLE)`（附带 `albumTitle`、`unmatched`、`total`），确保即使两个合理候选分差接近也不会退化成笼统的 `NO_ALBUM_INFO`。
  - 在 `FolderAlbumCache.analyzeSamplesWithVoting` 中，当 `validSamples.isEmpty()` 时，仅当 `getFolderDiagnosis(folderPath) == null` 才写入 `ReviewDiagnosis.NO_ALBUM_INFO`，避免擦除前置时长分析刚刚记录的更精准诊断。
  - 同时，若当次 `analyzeSamplesWithDurationSequence` 因「全部候选均被超集排除」或「跨专辑竞争歧义」未锁定，记录简洁日志便于排障；在成功锁定时清理旧诊断（可选，待确认队列只会在未锁定时读取诊断）。

## Risks / Trade-offs

- **[用户仅下载某多碟专辑的少量单碟子集（例如 40 首 2CD 只下了 20 首）]** → 20 首对 40 首（`40 > 20 + 10 = 30`）将不再自动锁定，而是进入待人工确认队列由用户选定版本。这是有意的保守取舍：宁可对残缺半张专辑交由人工确认，也不把 40 首精选集误锁进 135 首大合集。
- **[同一目录后续样本新增了真正的匹配版本]** → `TRACK_COUNT_UNRELIABLE` 仅记录诊断、不设置 `unresolvedFolders`，后续样本若带入能完全覆盖且未超超集上限的正确 Release Group 仍可正常完成自动锁定。
- **[快速扫描在可靠曲目数下原有 ±20% 双向差异约束]** → 保留原有 `musicFilesCountReliable` 下的 `±max(2, ceil(n * 0.20))` 检查（比 30% 更严格，适用于快速扫描高置信场景），在此基础上为 `reliable == false` 补充 `isExcessiveSuperset` 保护，不削弱现有快速扫描门禁。
