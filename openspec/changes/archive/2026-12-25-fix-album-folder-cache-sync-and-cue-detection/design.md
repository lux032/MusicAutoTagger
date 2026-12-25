# Design

## Context

参见 [proposal.md](./proposal.md) 中的真实复现链路。源码排查确认，线上 3 次入库失败/告警由四条独立但互相放大的链路缺陷引起：

1. **目录级内存缓存分散在 6 个组件且清理口不统一**：
   - `FolderAlbumCache`（10 个状态表 + `folderPendingFiles`，且 `clearFolderCache()` 既漏清 `folderPendingFiles` 又未加锁）
   - `QuickScanService.folderDurationCache`（按 `canonicalPath` 缓存，无 TTL、无清理接口）
   - `FileSystemUtils.inspectionCache`（按 `absolutePath` 缓存 30s TTL，未绑定目录文件变化）
   - `AudioFileProcessorService.folderUnprocessedCounts`（`count >= 3` 即缓存，不随文件增长刷新）
   - `FolderNormalizationCoordinator.folderPlans`（冻结首文件扫描时的文件列表与时长序列）
   - `CoverArtService.folderCoverCache`（分别按 `parentDir` 与 `albumRoot` 缓存）
   - `ProcessedRecordService.forget()` 与 `RecoveryService.runReidentifyJob()` 完全未触发目录缓存清理，`ProcessedRecordService.reidentify()` 也仅清了前 2 项。
2. **拷贝抢跑与口径分裂**：
   - `FileMonitorService` 对新子目录仅延迟 1s 即调用 `scanExistingFiles()` 直接裸入队，对单个文件仅做 2s 单文件大小检查；
   - 首文件触发处理时 3 首快照被写入 `inspectionCache`、`folderUnprocessedCounts`、`folderPlans`、`QuickScanService.folderDurationCache` 与 `FolderAlbumCache`，后续即使 `collectAudioFilesForMarking` 已扫出 10 首，上游仍沿用 3 首旧快照。
3. **CUE 判定过于粗暴**：
   - `FileSystemUtils.doInspect()` 仅凭 `containsCueFile(scanRoot) && musicFiles.size() > 1` 即判为不可靠，未解析 `.cue` 内容，也未将 `.cue` 扫描限制在专辑范围（本目录 + 碟片子目录）。
4. **MusicBrainz 503 退避被 `Retry-After: 1` 短路**：
   - `MusicBrainzClient.retryDelayMs()` 只要见到 `retryAfter > 0` 就直接 `return Math.min(retryAfter, MAX_RETRY_DELAY_MS)`，完全跳过了指数退避；且 `executeRequest()` 重试后未刷新 `lastRequestTime`。

## Goals / Non-Goals

**Goals:**
- 建立统一的目录级缓存失效入口，确保删除处理记录、重新识别、隔离恢复重试等路径与目录状态严格一致且线程安全。
- 为专辑子目录提供低侵入、可配置的目录级静默稳定防抖（默认 `5s`），同时以轻量 `FolderAudioSnapshot` 作为兜底，实现目录音频集合变化时全链路缓存的自动失效与口径统一。
- 精准识别 cyanrip / EAC（含 noncompliant pregap）分轨 CUE 并保持曲目数可靠，同时对整轨镜像、缺失引用、异常/损坏 CUE 保守降级为不可靠。
- 修复 MusicBrainz/CAA 遇到 `HTTP 503`/`429` 伴随短 `Retry-After` 时的固定 1s 紧循环问题，采用 `MAX_RETRIES = 4` 与 `max(Retry-After, 1s<<attempt)` + 正向抖动，并同步刷新限流时间戳。

**Non-Goals:**
- 不改变 `DurationSequenceService` 的超集曲目数上限公式与 Weighted DTW 算法（继续遵守既有 `duration-lock-candidate-guard` 规范）。
- 不修改数据库表结构、Web 前端页面布局或 `CueSplitService` 单整轨切分触发条件。
- 不改变监控目录根部散落单曲的保底识别流程（散曲仍不走专辑锁定、不等待专辑目录静默窗口）。

## Decisions

### Decision 1: 轻量不可变 `FolderAudioSnapshot` 作为全链路目录快照真相源
- **选择**：在 `FileSystemUtils` 中定义不可变内部类 `FolderAudioSnapshot`（由目录内按 `AudioFileOrdering` 或路径规范化排序的音频条目 `(relativePath, length, lastModified)` 列表及派生签名组成，另有 `cueSignature` 与 `hasTempFiles` 辅助字段供 `inspectionCache` 复验）。
  - 仅执行 `File.listFiles()` / `length()` / `lastModified()`（微秒级 `stat`），绝不读取音频标签，保持 `inspectionCache` 避免 $O(n^2)$ `AudioFileIO.read` 的原有性能优势。
  - `FileSystemUtils.MusicFileCountResult` 直接携带本次 `FolderAudioSnapshot` 与 `List<File> audioFiles`（不可变副本），调用方无需二次扫盘，从根源消除 `inspectMusicFilesInFolder` 与 `getRemainingUnprocessedCount` 的口径分裂。
  - `FileSystemUtils.inspectionCache` 命中条件由“仅检查 30s TTL”升级为“30s TTL 内 **且** 当前实时轻量快照（音频列表 + CUE 文件签名 + 临时文件标记）完全一致”；文件集合或 `.cue` 一旦变化立即重算。
- **备选方案**：完全取消 `inspectionCache` 每次重读全部音频标签。被否决：大型 50 首无损合辑会触发 $50 \times 50 = 2500$ 次 `AudioFileIO.read`，I/O 开销过高；快照校验只需 `stat`，兼顾零陈旧与高性能。

### Decision 2: `FolderAlbumCache.syncFolderSnapshot` 线程安全自动失效与样本保留策略
- **选择**：
  - 在 `FolderAlbumCache` 新增 `Map<String, FolderAudioSnapshot> folderSnapshots` 与 `syncFolderSnapshot(String folderPath, FolderAudioSnapshot snapshot)`。
  - 加锁顺序严格遵循既有约定 `synchronized (folderLock(folderPath))` → `synchronized (folderAlbumCache)`，杜绝死锁；`clearFolderCache(String folderPath)` 同步补齐同一加锁顺序。
  - 当 `snapshot` 与上次记录不同时：
    1. 无条件清除：`folderDurationSequences`、`unresolvedFolders`、`folderMissingTracks`、`folderDiagnoses`、`folderCandidates`、`cacheTrackCountMismatches`；
    2. 对 `folderAlbumCache`：仅当来源**不是** `CacheSource.MANUAL_CONFIRMED` 时清除自动锁定，确保人工确认锁定永不被增量文件推翻；
    3. 对 `folderSampleCollectors`：若 `folderPendingFiles` 为空则直接移除；若 `folderPendingFiles` 非空（说明本轮正在收集中且目录中途增长，例如前 2 首已入 pending、第 3 首到来时磁盘已变 10 首），则保留仍在新快照内的文件样本并更新 `totalMusicFiles` 与重置 `completed = false`，避免已入 pending 的曲目无法再次触发 `addSample` 导致样本数永远凑不满。
  - `AudioFileProcessorService.processAudioFile()` 在完成 `inspectMusicFilesInFolder()` 后（非散落单曲），先调用 `folderAlbumCache.syncFolderSnapshot(folderPath, snapshot)`，并同步刷新 `QuickScanService`（按 snapshot 校验 `folderDurationCache`）、`AudioFileProcessorService.folderUnprocessedCounts`（改存 `(snapshot, count)` 并直接基于本次 `musicFileCount.getAudioFiles()` 计算）以及 `FolderNormalizationCoordinator.Plan`（发现快照包含新文件时补齐全部盘上新文件并清空 `durationSequence`）。
- **备选方案**：快照变化时一并丢弃 `folderPendingFiles` 并重新入队。被否决：pending 中文件的单曲 AcoustID/MusicBrainz 识别结果本身准确且昂贵，丢弃会导致重复网络查询甚至丢失已进入处理循环的前几首；保留 pending 并放行后续曲目触发 QuickScan/首曲匹配后由 `writeWithFolderLock` 统一对齐刷盘更高效且符合 `delayed-lock-batch-tagging` 规范。

### Decision 3: 统一目录级缓存清理入口与全入口覆盖
- **选择**：
  - `FolderAlbumCache.clearFolderCache(String folderPath)` 在 `folderLock -> folderAlbumCache` 内清理包括 `folderSnapshots` 在内的全部目录状态，并新增 `clearFolderCacheAndPending(String folderPath)` 或在统一协调方法中先调用 `albumBatchProcessor.discardPendingFiles(folderPath)`（负责删除归一化临时文件）再调用 `folderAlbumCache.clearFolderCache(folderPath)`。
  - `QuickScanService` 新增 `clearFolderCache(String folderPath)`，内部同时清除 `folderPath` 原值及 `canonicalPath`。
  - `AudioFileProcessorService` 新增 `clearFolderRuntimeState(String folderPath)`，清理 `folderUnprocessedCounts` 与 `normalizationCoordinator.cleanupPlan(folderPath)`。
  - `FileMonitorService` 新增 `clearDebounceForPaths(Collection<String> paths)`，清除 `processedFiles` 中对应绝对/规范路径的 5s 防抖记录。
  - 在 `ProcessedRecordService` 中注入可选的 `Consumer<Collection<File>> folderCacheInvalidator`（或直接 setter 注入 `QuickScanService`、`AudioFileProcessorService`、`AlbumBatchProcessor`；在 `ApplicationLifecycleManager` 统一装配），抽取 `invalidateFolderCaches(Collection<ProcessedRecord> targets)`：
    - 对目标记录收集非监控根散曲对应的 `{albumRoot, parentDir}` 的 `absolutePath` 与 `canonicalPath`，一次性清理上述全部 6 处缓存与监控防抖；
    - 同时服务 `ProcessedRecordService.forget()` 与 `ProcessedRecordService.reidentify()`（不再有行为分裂）。
  - 在 `RecoveryService.runReidentifyJob()` 移除旧处理记录之后、`processRecoveryFile()` 之前，调用同一套清理逻辑清理 `processingTarget` 的全部目录级缓存。
  - 在 `CoverMissingService.reject()` 清理残留的 `missingCoverFolders` / `pendingFiles`；在 `ReviewResolutionService.unreject()` 清理可能残留的 `failureHandoffFolders` / `folderUnprocessedCounts`。
- **注意构造器兼容性**：保留 `ProcessedRecordService` 既有构造器签名，通过 setter（或默认组合回调）注入新增协作对象，避免破坏现有单测构造调用。

### Decision 4: `FileMonitorService` 文件夹级静默稳定追踪器
- **选择**：
  - 在 `MusicConfig` 新增 `folderStabilitySeconds`（`monitor.folderStabilitySeconds`，默认 `5`，并在 `ConfigFieldSpec` 注册区间 `[0, 300]`、`requiresRestart=false`；同步更新 `config.properties.example` 与 `config.properties.example.zh`）。
  - 在 `FileMonitorService` 新增 `Map<String, PendingFolderState> pendingStableFolders = new ConcurrentHashMap<>()`，按 `albumRootDir`（复用 `FileSystemUtils.getAlbumRootDirectory`，把 `CD1`/`Disc 1` 归一到同一专辑根）追踪：
    - `lastSnapshot`（由目录内音频文件相对路径/大小/mtime + 临时文件标记构成）
    - `firstSeenAt`、`lastChangedAt`（单调 `System.nanoTime()`）
  - 触发规则：
    1. **监控根部散落单文件**（`fileSystemUtils.isLooseFileInMonitorRoot(file)`）：完全沿用现有单文件 `scheduleFileStabilityCheck`，零额外延迟。
    2. **WatchService 捕获新子目录 `ENTRY_CREATE` 或专辑子目录内文件 `ENTRY_CREATE`/`ENTRY_MODIFY`**：当 `config.getFolderStabilitySeconds() > 0` 时，不再 1s 后直接裸扫入队，而是调用 `scheduleFolderStabilityCheck(albumRoot)`；每 `1s` 轮询一次目录快照：
       - 若快照与上次不同、或仍有下载临时文件、或存在 `size == 0` 音频文件 → 更新 `lastChangedAt` 并继续等待；
       - 若快照连续 `folderStabilitySeconds` 墙钟无变化、且无临时文件、且全部音频 `size > 0` → 认为目录已稳定，移除追踪条目并按 `AudioFileOrdering` 顺序将目录内所有未处理音频一次性入队（经 `activeQueuedPaths` 去重）；
       - 若持续变动超过最大等待上限（`max(60s, folderStabilitySeconds * 6)`，上限 `300s`），记录告警并按当前稳定文件放行或停止忙等（若有新事件仍可再次触发）。
    3. **启动 / `resume()` 的 `scanExistingFiles(monitorRoot)`**：对每个专辑目录，若 `folderStabilitySeconds > 0` 且检测到目录存在临时文件、0 字节文件或任一音频文件 `lastModified` 距当前不足 `folderStabilitySeconds` 秒，则转交 `scheduleFolderStabilityCheck(albumRoot)`；否则（已静默老目录）直接按原路径零等待入队。
    4. **`requeueFiles()`**（手动重新识别）：直接入队，不经目录静默等待。
- **备选方案**：在 `AudioFileProcessorService` 消费线程里 `Thread.sleep` 等待稳定。被否决：会阻塞唯一消费者线程拖垮其他已就绪专辑的处理，且文件已经进入队列无法保证按整夹最新顺序入队；放在 `FileMonitorService` 的非阻塞 `fileCheckExecutorService` 定时池里实现更合理。

### Decision 5: `FileSystemUtils` 分轨 CUE 结构解析与多编码策略
- **选择**：
  - 将 `containsCueFile(scanRoot)` 替换为专辑作用域内的 `collectCueFiles(File directory, List<File> result, boolean insideDiscFolder)`（与 `collectAlbumAudioFiles` 一致，仅进本目录与碟片子目录）及 `evaluateCueReliability(File scanRoot, List<File> musicFiles)`。
  - 解码策略 `readCueLinesWithBestCharset(Path cuePath, File cueDir)`：
    1. 读取原始字节（限制单 `.cue` 文件上限如 2 MiB，防异常大文件）；
    2. 若带 UTF-16LE/BE BOM 按对应编码解码；
    3. 否则先用严格 `StandardCharsets.UTF_8`（`CodingErrorAction.REPORT`）解码，成功则去 UTF-8 BOM 直接使用；
    4. UTF-8 失败时依次用严格解码器尝试 `Shift_JIS`、`GB18030`、`Windows-1252`；若有多个字符集均能无错解码，按解析出的 `FILE` 名称在 `cueDir` 中的命中文件数打分，选命中最多者（同分优先 `Shift_JIS` / `GB18030`）。
  - 结构解析规则：
    - 追踪 `currentFile`（最近一条 `FILE` 指令解析出的引用路径，兼容引号内含空格与无引号写法）、`currentTrack`（仅当 `TRACK <nn> AUDIO` 生效；遇到非 `AUDIO` 如 `MODE1/2352` 置空）以及 `currentTrackOwnerFile`；
    - 遇到 `TRACK <nn> AUDIO`：先提交上一条未遇 `INDEX 01` 的待决音轨（若存在，归属至其声明时的 `FILE`），记录本轨 `declaredFile = currentFile`、`hasIndex01 = false`；
    - 遇到 `INDEX 01`：若当前存在有效 `AUDIO` 轨，立刻将其正式归属到**当前的 `currentFile`**（完美兼容 EAC noncompliant：前一个 `FILE` 末尾的 `TRACK N+1` + `INDEX 00` 不会算到前一个 `FILE`，而是等切到新 `FILE` 遇到 `INDEX 01` 时归属到新 `FILE`！）；
    - 解析结束后提交最后一条尚无 `INDEX 01` 的待决音轨。
  - 可靠性判定：
    - 任一 `.cue` 解析失败、总音频轨数为 0、或存在音频轨无归属 `FILE` → 返回不可靠；
    - 任一规范化 `FILE` 拥有 `>= 2` 条音频轨 → 返回不可靠（涵盖整轨大文件+分轨混存、多碟双整轨镜像）；
    - 每个拥有音频轨的 `FILE` 均恰好拥有 `1` 条音频轨，且能在 `cueDir`（规范路径不越出 `scanRoot`）中唯一解析到一个实际音频文件（先按精确文件名/相对路径大小写无关匹配；再回退到同目录唯一同主干名的受支持音频文件，兼容 `.wav` → `.flac`）；全部满足则该 `.cue` 判定为安全分轨 CUE。

### Decision 6: `MusicBrainzClient` 503/429 递增退避 + 正向 Jitter + 限流时间刷新
- **选择**：
  - 将 `MAX_RETRIES` 从 `3` 提升为 `4`（最多 5 次请求尝试，对应退避基数 `1s -> 2s -> 4s -> 8s`）。
  - `retryAfterMillis(HttpResponse)` 除正整数秒数外，增加 RFC 7231 HTTP-date 回退解析（`DateTimeFormatter.RFC_1123_DATE_TIME`）。
  - 新增包级可测试方法 `retryDelayMs(Exception e, int attempt, long jitterMs)`（默认 `retryDelayMs(e, attempt)` 生成 `[100, 400]` ms 随机正向抖动）：
    - 当 `e instanceof RetryableHttpException` 且 `retryAfter > 0`：
      - `long backoff = 1000L << Math.min(Math.max(0, attempt - 1), 8);`（`1s / 2s / 4s / 8s`）
      - `long base = Math.max(retryAfter, backoff);`
      - `return Math.min(base + Math.max(0L, jitterMs), MAX_RETRY_DELAY_MS);`
    - 否则（无 `Retry-After` 的 5xx/429 或网络 I/O 异常）：
      - 沿用原有 `RETRY_DELAY_MS << Math.min(Math.max(0, attempt - 1), 8)`（`10s / 20s / 40s / 60s`）+ 正向抖动，封顶 `MAX_RETRY_DELAY_MS`。
  - 新增 `recordRequestTimestamp()` 同步更新 `lastRequestTime = System.currentTimeMillis()`，在 `executeRequest` 每次 HTTP 请求发出/返回后调用，确保重试后的紧邻请求遵守 `REQUEST_INTERVAL`（1s）。
  - 日志格式改为保留 1 位小数秒（如 `1.2秒后重试`），方便线上观测退避与抖动生效情况。

## Risks / Trade-offs

- **[目录静默等待 5 秒会轻微增加新专辑首次开始处理的延迟]** → 默认 5 秒对整专入库体感几乎无感，且散落单曲与启动/恢复扫描已静默目录均为 0 额外延迟；可通过 `monitor.folderStabilitySeconds=0` 随时关闭。
- **[单次请求 503 最大重试从 3 增至 4，极端持续故障时单次失败耗时增加约 8 秒]** → 正常瞬时限流多在第 2~3 次重试（~3~7s）即恢复，大幅降低 QuickScan 降级率；且 `attemptBudgetGate` 与线程中断检查仍完全生效，不会突破在线解析预算或阻塞关闭。
- **[分轨 CUE 若引用了不同扩展名且目录内恰有同名 `.flac` 与 `.mp3` 两个文件]** → 同主干名回退仅在**唯一匹配**时放行，存在多个同主干音频文件时按歧义保守降级为不可靠，绝不放过重复副本。
- **[`forget()` 清理目录缓存时可能与正在处理同目录的消费线程并发]** → 严格遵守 `folderLock(folderPath) -> folderAlbumCache` 锁序并先丢弃 pending 再清缓存；监控正常处于暂停或处理完成态时无冲突，即使并发也能保证状态原子一致而不死锁。
