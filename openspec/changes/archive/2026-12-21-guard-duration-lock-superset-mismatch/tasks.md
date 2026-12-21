# Tasks

## 1. 在 `DurationSequenceService` 实现超集曲目数门禁与被淘汰竞争对手 margin 校验

- [x] 1.1 在 `DurationSequenceService.java` 新增静态方法 `maxAllowedCandidateTrackCount(int, boolean)` 与 `isExcessiveSuperset(int, int, boolean)`（可靠目录允许 `+max(2, ceil(local * 0.30))`，不可靠目录允许 `+max(5, ceil(local * 0.50))`），并抽取单候选评分辅助方法以提供 4 参重载 `selectBestMatchWithFolderName(folderDurations, candidates, excludedRivals, folderName)`（`excludedRivals` 仅参与跨专辑 margin 竞争、不作为胜出候选、不影响同专辑组内豪华版自动锁定）；在 `DurationLockSupersetGuardTest` 补充单元测试覆盖上述规则与边界值
- [x] 1.2 运行 `mvn -Dtest=DurationLockSupersetGuardTest,DurationSequenceServiceCountryPriorityTest,MissingTracksDetectionTest test` 验证新增门禁与既有地区优先级/缺曲检测单测全部通过

## 2. 在 `FolderAlbumCache` 与 `QuickScanService` 接入超集保护与诊断保留

- [x] 2.1 在 `FolderAlbumCache.java` 的 `analyzeSamplesWithDurationSequence`、`determineAlbumWithDurationSequence` 与 `verifyCoverageBeforeLock` 中接入 `isExcessiveSuperset` 过滤，将未超超集上限且 `isPlausibleMissingTracks` 的未覆盖候选作为 `excludedRivals` 传入 `selectBestMatchWithFolderName`，并在 `covering.isEmpty()` 且 `!musicFilesCountReliable` 时基于 `sizeEligibleCandidates` 记录 `ReviewDiagnosis.TRACK_COUNT_UNRELIABLE`；同时在 `analyzeSamplesWithVoting` 中仅于无既有诊断时才记录 `NO_ALBUM_INFO`，并在成功锁定时清理旧诊断
- [x] 2.2 在 `QuickScanService.java` 的 `findBestMatchByDuration` 中接入 `DurationSequenceService.isExcessiveSuperset(...)`（覆盖 `musicFilesCountReliable == false` 路径，同时保留可靠曲目数下原有 ±20% 差异校验），在 `DurationLockSupersetGuardTest` 补充 `FolderAlbumCache`（40 首 vs 135 首、`TRACK_COUNT_UNRELIABLE` 诊断保留、40 首真版本阻断 50 首合集、同专辑组豪华版不误拦、投票覆盖校验拒锁超集）与 `QuickScanService` 超集拦截单测，并运行 `mvn -Dtest=DurationLockSupersetGuardTest,FolderAlbumCacheMissingTracksTest test` 验证通过

## 3. 全量测试回归验证

- [x] 3.1 运行完整测试套件 `mvn test` 验证与 `fix-delayed-lock-batch-tag-consistency` 叠加后的全部单元测试（含新建与既有回归测试）全部通过

## Workflow follow-up

- 完成实机测试验证后，对 `fix-delayed-lock-batch-tag-consistency` 与 `guard-duration-lock-superset-mismatch` 分别执行 `/openspec-verify-change` 与 `/openspec-archive-change`。
