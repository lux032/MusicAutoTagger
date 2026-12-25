# Tasks

## 1. [P0] 统一目录级缓存失效与删除记录/重试入口同步清理

- [x] 1.1 在 `FolderAlbumCache.clearFolderCache()` 中按 `folderLock(folderPath) -> folderAlbumCache` 锁序实现线程安全全量清理（含新增快照表），补充 `QuickScanService.clearFolderCache()`、`AudioFileProcessorService.clearFolderRuntimeState()` 与 `FileMonitorService.clearDebounceForPaths()`，并验证编译通过。
- [x] 1.2 在 `ProcessedRecordService` 中抽取统一目录级缓存清理方法（覆盖多碟 `albumRoot` 与 `parentDir` 的绝对路径和规范路径、排除监控根散曲误清根目录），同时接入 `forget()` 与 `reidentify()`；在 `ApplicationLifecycleManager` 完成新协作者装配；同步补齐 `RecoveryService.runReidentifyJob()`、`CoverMissingService.reject()` 与 `ReviewResolutionService.unreject()` 的必要目录状态清理。验证：`ProcessedRecordServiceTest` 及新增测试通过，确认 `forget()` 后 `FolderAlbumCache`（含 `unresolved`/`missingTracks`/样本/时长）、`CoverArtService`、`QuickScanService`、`FileSystemUtils` 与 `AudioFileProcessorService` 缓存全量清零且重扫可重新匹配锁定。

## 2. [P0] 文件夹级稳定防抖与目录音频快照强绑定兜底

- [x] 2.1 在 `MusicConfig`、`ConfigFieldSpec`、`config.properties.example` 与 `config.properties.example.zh` 中新增 `monitor.folderStabilitySeconds`（默认 `5`，范围 `0..300`），并验证配置加载与边界校验单测通过。
- [x] 2.2 在 `FileSystemUtils` 引入不可变轻量 `FolderAudioSnapshot` 并随 `MusicFileCountResult` 返回当前音频文件列表，升级 `inspectionCache` 为“TTL + 快照一致”双校验，使目录文件增删或 `.cue` 变更立即失效旧巡检缓存。验证：单测覆盖 3 首增至 10 首后 30 秒内再次调用 `inspectMusicFilesInFolder()` 立即返回 10 首。
- [x] 2.3 在 `FolderAlbumCache` 新增 `syncFolderSnapshot(folderPath, snapshot)`（保留 `MANUAL_CONFIRMED` 人工锁定；快照变化时自动失效时长序列、`unresolved`、`missingTracks`、诊断、候选、非人工自动锁定并按 pending 状态安全更新或清理样本收集器），并在 `AudioFileProcessorService`、`QuickScanService` 与 `FolderNormalizationCoordinator` 全面接入快照绑定，消除 3 首旧快照与 10 首实时扫盘的口径分裂。验证：新增快照变化单测覆盖目录从 3 首增至 10 首后旧 3 首快照、`unresolved`/`missingTracks` 与时长序列自动失效，10 首候选专辑正常匹配锁定且人工锁定不被破坏。
- [x] 2.4 在 `FileMonitorService` 实现按专辑根目录聚合的目录级墙钟静默稳定等待（监控根散曲保持原有单文件稳定检测不拖慢；启动/恢复对已静默老目录保持零等待快速入队；保留历史 `mtime` 的分批拷入同样受墙钟静默保护）。验证：新增/扩展 `FileMonitorServiceConsumerTest` 覆盖持续拷入期间不提前入队、静默后按序整体入队及监控根散曲零额外延迟。

## 3. [P1] 精准区分分轨 CUE 与整轨镜像 CUE

- [x] 3.1 在 `FileSystemUtils` 中将 `containsCueFile` 替换为专辑作用域（根目录 + 碟片子目录）的 `.cue` 结构化解析与可靠性评估：实现多编码容错读取（UTF-8/BOM、UTF-16 BOM、Shift_JIS、GB18030、Windows-1252 及目录文件名命中择优），按 `INDEX 01`（无则回退 `TRACK`）归属 `FILE` 并跳过非 `AUDIO` 数据轨，放行标准分轨 CUE（含 cyanrip 多碟、EAC noncompliant pregap、`.wav` -> `.flac` 唯一同主干匹配），继续将整轨多轨镜像、双整轨镜像、缺失引用及损坏/空 CUE 保守判为不可靠。验证：在 `FileSystemUtilsAlbumRootTest` 或独立 CUE 单测中覆盖上述全部正向与异常场景并通过。

## 4. [P2] MusicBrainz 503/429 递增退避、抖动与重试次数优化

- [x] 4.1 在 `MusicBrainzClient` 中将 `MAX_RETRIES` 调整为 `4`，在 `retryAfterMillis()` 补充 RFC 7231 HTTP-date 解析，重构 `retryDelayMs()` 对带 `Retry-After` 的 503/429 取 `max(Retry-After, 1s * 2^(attempt - 1))` 并叠加正向随机抖动（上限 `60s`），同时在 `executeRequest()` 每次重试发出后刷新 `lastRequestTime` 并优化退避日志小数秒输出。验证：新增 `MusicBrainzClient` 重试退避单测覆盖 `Retry-After: 1` 递增退避（`>=1s -> >=2s -> >=4s -> >=8s` + 抖动）、`Retry-After: 15` 严格尊重响应头、无 `Retry-After` 退避、第 4 次重试成功及重试后限流时间戳刷新。

## 5. 全量回归验证

- [x] 5.1 运行完整项目测试套件 `mvn test`（及如有前端/JS 测试一并确认），核实所有新增与既有测试全部通过且无回归告警。
