# Proposal

## Why

线上真实复现显示，一张 2CD 共 10 首的 FLAC 专辑（含 cyanrip 分轨 `CD1.cue` / `CD2.cue`）连续入库 3 次才成功，暴露出四类叠加缺陷：
1. **拷入中途抢跑 + 3 首旧快照未刷新**：文件在 ~10 秒内陆续拷入，`FileMonitorService` 在前 3 首刚落盘即触发处理，且 `FileSystemUtils.inspectionCache`（30s TTL）、`AudioFileProcessorService.folderUnprocessedCounts`（`count >= 3` 即缓存）、`FolderNormalizationCoordinator.Plan`、`QuickScanService.folderDurationCache` 与 `FolderAlbumCache` 未绑定目录音频快照，导致 10 首全部拷完后仍沿用 3 首快照做匹配与收尾，将 10 首正确 CD 版误排除并把目录标为「专辑未确定 / 锁定专辑缺曲」。
2. **删除处理记录未清目录级内存缓存**：通过处理记录页删除记录（`ProcessedRecordService.forget()`）及隔离目录二次重试（`RecoveryService.runReidentifyJob()`）未同步清理 `FolderAlbumCache` 等文件夹级缓存（且 `reidentify()` 也漏清了 `QuickScanService`、`FileSystemUtils`、`AudioFileProcessorService` 运行时缓存及 `folderPendingFiles`），导致重扫全部 10 首时仍命中旧的 `unresolved` / `missingTracks` / 残留样本，再度误入待确认队列。
3. **分轨 CUE 误判曲目数不可靠**：`FileSystemUtils` 仅以“目录内存在 `.cue` 且音频文件数 > 1”即一律判为曲目数不可靠，将标准分轨 CUE（cyanrip / EAC）误判为可能重复统计整轨大文件，无故禁用首曲快速锁定。
4. **MusicBrainz 503 固定 1s 连续重试导致快速扫描降级**：MusicBrainz 限流/过载返回 `HTTP 503` 携带 `Retry-After: 1` 时，`MusicBrainzClient.retryDelayMs()` 直接返回固定 1s 跳过指数退避，4 秒内连打 4 次全部撞在限流窗口内，且重试后未刷新限流时间戳。

## What Changes

- **统一全链路目录级缓存清理**：补齐 `FolderAlbumCache.clearFolderCache()` 的加锁原子性与 `folderPendingFiles` 清理，新增 `QuickScanService.clearFolderCache()` 与 `AudioFileProcessorService.clearFolderRuntimeState()`；在 `ProcessedRecordService.forget()`、`ProcessedRecordService.reidentify()`、`RecoveryService.runReidentifyJob()` 以及必要的待确认/缺封面拒绝与撤销路径中，同步清理涉及目录（含多碟 `albumRoot` 与 `parentDir` 的绝对/规范路径）的全部文件夹级内存缓存与监控防抖状态。
- **新增文件夹级稳定等待（防抖）与目录音频快照强绑定兜底**：
  - 在 `MusicConfig` / `ConfigFieldSpec` 新增 `monitor.folderStabilitySeconds`（默认 `5` 秒，范围 `0..300`，`0` 关闭），在 `FileMonitorService` 中对子目录/专辑目录采用基于墙钟静默窗口的目录级快照稳定检测（监控根散曲保持现有单文件检测不拖慢；启动/恢复对已静默老目录保持零等待快速入队）。
  - 引入轻量不可变 `FolderAudioSnapshot`，将 `FileSystemUtils.inspectionCache`、`AudioFileProcessorService.folderUnprocessedCounts`、`FolderNormalizationCoordinator.Plan`、`QuickScanService.folderDurationCache` 与 `FolderAlbumCache`（时长序列、`unresolved`、`missingTracks`、诊断、候选、样本收集器与非人工自动锁定）全部与目录音频快照绑定；目录文件集合一旦变化（如 3 首变 10 首），立即失效旧快照并以最新完整目录重新开放快速扫描与第一文件匹配，消除口径分裂。
- **精准区分分轨 CUE 与整轨镜像 CUE**：在 `FileSystemUtils` 中按专辑范围（根目录 + 碟片子目录）解析 `.cue` 的 `FILE` / `TRACK AUDIO` / `INDEX 01` 结构，支持 UTF-8（含 BOM）、UTF-16 BOM、Shift-JIS、GB18030、Windows-1252 多编码容错；对每个 `FILE` 仅对应单条音轨且引用目录内实际分轨音频（含 EAC noncompliant pregap 及 `.wav` -> `.flac` 同主干名）的标准分轨 CUE 保持曲目数可靠；对单 `FILE` 多轨整轨镜像、缺失/损坏/无法确认的 CUE 安全降级为不可靠。
- **优化 MusicBrainz 503/429 递增退避与重试次数**：将 `MusicBrainzClient.MAX_RETRIES` 调整为 `4`，在尊重 `Retry-After`（含秒数与 HTTP-date）的前提下计算 `max(Retry-After, backoff)`（`1s -> 2s -> 4s -> 8s`）并叠加正向小幅 jitter（上限 60s），同时在每次重试请求发出后刷新 `lastRequestTime`，避免重试刚结束下一次调用 0ms 撞上限流。

## Capabilities

### New Capabilities
- `album-folder-sync-and-cache-invalidation`: 规范监控目录专辑文件夹的静默稳定防抖准入、目录音频快照与全链路内存缓存的强绑定自动失效，以及删除处理记录/重新识别/恢复重试时的全量目录级内存缓存同步清理。
- `cue-track-count-reliability`: 规范 `FileSystemUtils` 对专辑目录中 `.cue` 文件的结构解析、多编码容错与曲目数可靠性判定，精准区分标准分轨 CUE 与整轨镜像混存或异常 CUE。
- `musicbrainz-rate-limit-retry`: 规范 `MusicBrainzClient`（及共用退避策略的 Cover Art Archive 重试）在遇到 `HTTP 503` / `429` 时的 `Retry-After` 尊重、指数退避加正向抖动、最大重试次数及限流时间戳刷新。

### Modified Capabilities

## Impact

- 受影响核心源码：
  - `src/main/java/com/lux032/musicautotagger/config/MusicConfig.java`、`ConfigFieldSpec.java`、`config.properties.example`、`config.properties.example.zh`
  - `src/main/java/com/lux032/musicautotagger/service/FileMonitorService.java`
  - `src/main/java/com/lux032/musicautotagger/service/FolderAlbumCache.java`
  - `src/main/java/com/lux032/musicautotagger/service/AudioFileProcessorService.java`
  - `src/main/java/com/lux032/musicautotagger/service/FolderNormalizationCoordinator.java`
  - `src/main/java/com/lux032/musicautotagger/service/QuickScanService.java`
  - `src/main/java/com/lux032/musicautotagger/service/ProcessedRecordService.java`
  - `src/main/java/com/lux032/musicautotagger/service/CoverArtService.java`
  - `src/main/java/com/lux032/musicautotagger/service/ReviewResolutionService.java`、`CoverMissingService.java`、`RecoveryService.java`
  - `src/main/java/com/lux032/musicautotagger/core/ApplicationLifecycleManager.java`
  - `src/main/java/com/lux032/musicautotagger/util/FileSystemUtils.java`
  - `src/main/java/com/lux032/musicautotagger/service/MusicBrainzClient.java`、`CoverArtArchiveClient.java`
- 受影响测试：
  - 扩展/新增针对目录缓存清理（`forget` / `reidentify` / `RecoveryService`）、目录稳定防抖与 3 首 -> 10 首快照失效、分轨/整轨/多编码/损坏 CUE 判定、以及 MusicBrainz 503/429 退避重试的单元测试，并回归全量 `mvn test`。
- 外部接口与配置兼容：新增可选配置 `monitor.folderStabilitySeconds`（默认 `5`），保持向后兼容，无数据库 schema 或 Web API 破坏性变更。
