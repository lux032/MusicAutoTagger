# Design

## Context

参见 [proposal.md](file:///home/ubuntu/ds-workspace/MusicAutoTagger/openspec/changes/mb-missing-credits-enrichment/proposal.md) 中的动机说明。本设计依托以下既有系统约束与可复用底座：

- **常规入库路径**：[AudioFileProcessorService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/AudioFileProcessorService.java)、[AlbumBatchProcessor.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/AlbumBatchProcessor.java) 与 [LockedReleaseTrackResolver.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/LockedReleaseTrackResolver.java) 负责 MusicBrainz 匹配归档，并在写盘前调用 `MetadataUtils.mergeMetadata(sourceMetadata, detailedMetadata)` 合并本地源文件既有标签。
- **处理记录三模式存储**：[ProcessedFileLogger.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/ProcessedFileLogger.java) 同时支持 SQLite、MySQL（通过启动期幂等 `ensure*Column()` 自动补列）与文件日志模式（`|` 分隔列，按列长度向后兼容），并由 [ProcessedRecordService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/ProcessedRecordService.java) 聚合为文件夹/文件双视图。
- **可复用的联网补全与回传底座**：
  - 幕后人员联网补全与确定性五态核验：[TrackCreditEnrichmentService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/llm/TrackCreditEnrichmentService.java)（Tavily）、[OnlineIdentificationService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineIdentificationService.java)（Native 定向补漏）与 [CreditEvidenceVerifier.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/llm/CreditEvidenceVerifier.java)（含伴奏/纯音乐识别模式 `INSTRUMENTAL_PATTERN`）；
  - 人物级 Artist MBID 三层解析与 LLM 同名消歧：[OnlineEntityMbidResolver.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineEntityMbidResolver.java)；
  - 统一异步 LLM 搜索队列与跨页抽屉：[OnlineSearchQueueService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineSearchQueueService.java)、[SearchQueueServlet.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/web/SearchQueueServlet.java) 与 [search-queue.js](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/search-queue.js)（[records.html](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/records.html) 已引入）；
  - 回馈队列、安全回填与用户脚本：[MbContributionStore.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MbContributionStore.java)、[MusicBrainzCreditSanitizer.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MusicBrainzCreditSanitizer.java)、[LibraryWriteGuard.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/LibraryWriteGuard.java) 与 [mb-works-helper.user.js](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/mb-works-helper.user.js)。

## Goals / Non-Goals

**Goals:**
- 在常规 MusicBrainz 识别归档中实现零阻塞、零额外 LLM 消耗的远端幕后人员缺失检测，且精准区分「MB 远端缺少」与「本地已有」。
- 通过 `processed_files` 增量扩展实现 SQLite、MySQL、文件模式一致的持久化与文件夹级聚合，并对升级前历史记录保持零误报。
- 在处理记录页与统一搜索队列之间建立流畅的按需补全入口，复用既有幕后人员核验、人物级 MBID 解析与 `mb-works-helper.user.js` 回传基础设施，避免重复造轮子。
- 将「已有 Release 幕后人员补录」作为一等条目类型融入 [contributions.html](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/contributions.html)，实现「核对/编辑 → 独立写回本地 → 回传 MB → 复检消标」闭环。

**Non-Goals:**
- 不为历史已入库老记录构建后台全库扫描器（历史 `NULL` 记录视为未检测，不自动回扫）。
- 不更改现有 `RELEASE_SUBMISSION`（联网缺失专辑新建/回填/CAA/AcoustID）流程的任何既有语义。
- 不修改 [mb-works-helper.user.js](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/mb-works-helper.user.js) 的人工复核提交安全边界（依然绝不自动提交编辑表单）。

## Decisions

### 1. MusicBrainz 远端缺失检测时机与编码设计

- **选择**：
  1. 在 [MusicBrainzClient.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MusicBrainzClient.java) 的 `getFullReleaseById()` 请求参数中补充 `artist-rels+recording-level-rels+work-rels+work-level-rels`（与单曲 `getRecordingDetails()` 对齐），并在解析 Release 内嵌 Recording 时同样调用 `parseCreatorCredits()`。
  2. 新增共享工具方法（如 `MbMissingCreditsEvaluator`），复用 [CreditEvidenceVerifier.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/llm/CreditEvidenceVerifier.java) 的 `isInstrumentalTrack(title, null)` 规则：
     - 仅当曲目具备合法非零 MusicBrainz Recording UUID 且确实经过 MB 远端关系解析时执行判定；
     - 检查 MB 远端作曲（`C`）、作词（`L`，伴奏/纯音乐豁免）、编曲（`A`），按固定顺序编码为紧凑字符串：全齐时写入 `"NONE"`，缺失时写入逗号分隔子集（如 `"C,L,A"`、`"L,A"`、`"A"`）；未检测或非 MB 匹配时保持 `null`。
  3. 在 [MusicMetadata.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/model/MusicMetadata.java) 增加独立的 `mbMissingCredits` 字段，于 `MusicBrainzClient` 解析 MB 远端关系完毕时立即计算并赋值；`MetadataUtils.mergeMetadata(sourceMetadata, detailedMetadata)` **保留**该字段不被本地源文件标签改写。
- **替代方案与取舍**：
  - *替代方案：归档后再读磁盘音频标签判断缺失* → 会把本地自带词曲编但 MB 远端缺失的歌曲误判为「不缺」，违背「检测 MB 数据本身不全」的目标。
  - *替代方案：入库时单独逐轨再调一次 `/ws/2/recording/{id}`* → 破坏 1 req/s 限流效率；采用 Release 单次 `recording-level-rels+work-rels+work-level-rels+artist-rels` 兼顾了锁定专辑/快速扫描路径与吞吐性能。

### 2. `processed_files` 增量存储与三模式兼容

- **选择**：
  - 在 `processed_files` 表新增两列可空字段：
    - `mb_release_id VARCHAR(100) NULL`（记录归档时锁定的官方 Release MBID；缺失时运行期仍可从目标音频 `MUSICBRAINZ_ALBUMID` 兜底读取）
    - `mb_missing_credits VARCHAR(16) NULL`（`NULL` = 历史未检/非 MB；`"NONE"` = MB 远端完整；`"C"` / `"C,L,A"` 等 = 具体缺失角色）
  - SQLite 与 MySQL 复用 [ProcessedFileLogger.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/ProcessedFileLogger.java) 现有的启动期幂等 `ensure*Column()` 自动补列模式，并同步更新 `schema.sql` 与 `DatabaseService` 建表 SQL。
  - 文件模式将日志行格式从 8 列扩展至 10 列（第 9 列 `mbReleaseId`、第 10 列 `mbMissingCredits`），解析方按列长度向后兼容（旧 6/7/8 列日志行读出为 `null`，即未检测）。
  - `ProcessedRecordQuery` 新增布尔筛选字段 `missingMbCreditsOnly`，SQL 过滤条件统一为 `mb_missing_credits IS NOT NULL AND mb_missing_credits <> '' AND mb_missing_credits <> 'NONE'`（且同时要求状态为 `SUCCESS`）；`ProcessedFolderRecord` 新增 `mbMissingCreditsCount`（缺失曲数）、`mbMissingCreditsCheckedCount`（已检测成功曲数）、`primaryReleaseId` 及 `activeContributionId`（关联活跃补录卡片 ID）。
  - **记录迁移全路径透传**：`ProcessedFileLogger.RecordMigration` 及 `RecoveryService`（`finalizeCommittedRecords` / `finalizeCommittedRecoveryRecords` / `recordRecoveredArchiveFile`）、`ReviewResolutionService`、`CoverMissingService`、`MusicBrainzReleaseBackfillService` 在将临时记录或隔离记录回写为正式记录时，MUST 原样透传或按最新 MB 远端关系写入 `mbReleaseId` 与 `mbMissingCredits`，确保「处理记录页触发重新识别（含暂存重识别）」「待确认/缺封面中转」及「贴回 Release 链接回填」均不会丢失缺失标识。
- **替代方案与取舍**：
  - *替代方案：新建独立的 `mb_credit_status` 关联表* → 在文件模式下需要额外维护一份同步映射，且文件夹视图 SQL 分页需要多表 `LEFT JOIN`；在 `processed_files` 上增加两个轻量可空列与既有 `release_group_id` / `folder_path` 演进模式完全一致，SQL 聚合零额外 join。

### 3. 本地已有幕后人员作为 `localCreditHints` 线索（而非跳过基线）

- **选择**：
  - 扩展 [TrackCreditEnrichmentService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/llm/TrackCreditEnrichmentService.java) 与 [OnlineIdentificationService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineIdentificationService.java) 的 Native 定向词曲编检索，新增可选参数 `Map<String, MusicMetadata> localCreditHintsByKey`：
    - `existingBaseCredits` 仅传入 **MusicBrainz 远端已有的** 词/曲/编（MB 已有即跳过检索，不浪费额度）；
    - `localCreditHints` 传入本地音频已有的词/曲/编，在 Stage 1 查询构造、提取提示词与 Stage 2 补漏规划状态中显式标注为 **`UNVERIFIED_LOCAL_TAG_HINTS`**——要求 LLM 将其作为查询线索寻找公开权威出处与原文引文，**严禁**将线索本身当作来源证据或跳过核验；
    - 经过 `CreditEvidenceVerifier` 五态核验后，如果公网找到了可验证出处，字段状态按常规进入 `verified`/`probable`；如果公网未查到，该字段联网状态保持 `not_found`，同时本地线索独立保存在卡片的 `localHint*` 字段中供人工在 UI 选择是否采纳。
  - 随后调用 [OnlineEntityMbidResolver.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineEntityMbidResolver.java) 执行三层 Artist MBID 解析与 LLM 同名消歧：收集的目标人名集合同时覆盖 **联网核验/推测/冲突候选中的创作者** 与 **本地线索中的创作者**，确保无论用户最终采用联网结果还是本地线索，都已提前匹配好 MB Artist ID 或列出同名消歧候选。
- **替代方案与取舍**：
  - *替代方案：直接信任本地标签跳过搜索、只查 Artist MBID* → 无法为 MusicBrainz Edit Note 提供公开可核验的一手出处 URL（容易被 MB 社区投票否决），且无法纠正本地错误/不完整的标签。将本地作为线索喂给 AI 兼顾了检索命中率、社区证据合规性与 MBID 精准消歧。

### 4. 任务调度接入统一搜索队列 `OnlineSearchQueueService`

- **选择**：
  - 在 [OnlineSearchQueueService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineSearchQueueService.java) 新增 `Origin.MB_CREDITS_ENRICH` 与入队方法 `enqueueMbCreditsEnrich(MbCreditsEnrichRequest)`，在 [SearchQueueServlet.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/web/SearchQueueServlet.java) 新增 `POST /api/search-queue/enqueue-mb-credits`（支持传入 `folderPath` 整专触发，或 `filePath` 单曲触发）。
  - `SearchTask` 补充 `contributionId` 字段，任务完成后填入目标 `CREDITS_ENRICHMENT` 卡片 ID；[search-queue.js](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/search-queue.js) 在任务完成项中识别 `contributionId` 并提供「前往回馈 MB 核对」直达按钮（跳转到 `contributions.html?id=<contributionId>`）。
  - 去重键按 `releaseId`（整专）或 `releaseId + recordingId`（单曲）防重复入队；在开始执行前若记录无 `mbReleaseId`，尝试从目标已归档音频 `MUSICBRAINZ_ALBUMID` 兜底读取（经真实路径防逃逸校验），仍缺失则拒绝入队返回 `400 mb.credits.release.missing`。
- **替代方案与取舍**：
  - *替代方案：在 `MusicBrainzContributionService` 里另起一套独立线程池与进度轮询* → 与现有 `search-queue.js` 割裂、无法统一控制 LLM 并发上限。复用到 `OnlineSearchQueueService` 让并发上限、取消、重试与全局抽屉体验完全一致。

### 5. `MbContributionItem` 扩展为双模式与工作台精简闭环

- **选择**：
  - [MbContributionItem.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/model/MbContributionItem.java) 新增：
    - `Kind` 枚举：`RELEASE_SUBMISSION`（默认，兼容全部旧 JSON）与 `CREDITS_ENRICHMENT`；
    - 顶层状态补充：`localCreditsWrittenAt`、`localCreditsWrittenCount`、`remoteCreditsCheckedAt`、`remainingMissingTrackCount`、`sourceRecordPaths`；
    - `ContributionTrack` 补充：`mbExistingComposers/Lyricists/Arrangers`（MB 远端只读基线）、`localHintComposers/Lyricists/Arrangers`（本地线索）、`onlineCreditDetail`（复用 `ReviewItem.TrackCreditDetail`，完整保留 `verified`/`probable`/`conflict`/引文/冲突候选）、`mbMissingRoles`、`enriched`；
    - `ReleaseDraft` 补充：`entityMbidResolutions`（`Map<String, ReviewItem.EntityMbidResolution>`，完整保留 `RESOLVED`/`AMBIGUOUS` 竞争候选/`UNRESOLVED`，与生效映射 `entityMbids` 并存）。
  - [MbContributionStore.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MbContributionStore.java) 新增 `findActiveCreditsEnrichmentByReleaseId(releaseId, archivedOutputDir)`：同 Release 下的单曲/整专补全合并写入同一张活跃卡片（保留其他未重跑曲目的已有补全与人工编辑，仅覆盖本次检索曲目的最新结果与 MB 远端基线）。
  - 新增/扩展 [MbContributionServlet.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/web/MbContributionServlet.java) 端点（均受 CSRF 与待初始化守卫保护）：
    - `POST /api/mb-contributions/update-credits`：保存逐轨幕后人员人工编辑（或采纳本地线索/冲突候选/显式清空）及 `entityMbidOverrides`（严格校验合法非零 UUID，非法返回 HTTP 400）；
    - `POST /api/mb-contributions/apply-local-credits`：在 `LibraryWriteGuard` 锁与同目录临时备份回滚保护下，原位将确认后的词曲编与全员对齐的 `MUSICBRAINZ_COMPOSERID`/`LYRICISTID`/`ARRANGERID` 写回已归档音频（绝不覆盖 Release/Recording/Artist MBID、封面、歌词，且不改写处理记录血缘）；
    - `POST /api/mb-contributions/recheck-remote-credits`：实时拉取 MB Release 最新关系（绕过内存缓存），更新卡片每轨 `mbExisting*` 与 `mbMissingRoles`，并同步回写 `processed_files` 中关联 `sourceRecordPaths`（按 `recordingId` / `filePath` 精确对应）的 `mb_missing_credits`。
  - [MusicBrainzCreditSanitizer.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MusicBrainzCreditSanitizer.java) 的 `buildWorksGuide(item)` 针对 `CREDITS_ENRICHMENT` 条目执行增量过滤：对比 `mbExistingComposers/Lyricists/Arrangers`（按 MBID 或规范化人名去重），仅输出 MB 远端尚缺的新增关系，继续无缝对接 [mb-works-helper.user.js](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/mb-works-helper.user.js)（脚本自身也会再次基于 MB 编辑器实时状态查重，形成双重防重）。

## Risks / Trade-offs

- **[大合辑 Release 响应体积增大]** `getFullReleaseById()` 补充 `artist-rels+recording-level-rels+work-rels+work-level-rels` 后，百轨大型交响乐/合辑的 JSON 响应会变大 → MusicBrainz Picard 生产环境长期使用该组合，且本地已有 `fullReleaseCache` 缓存；同时在解析阶段仅提取 `COMPOSER`/`LYRICIST`/`ARRANGER` 三类关系并丢弃无关乐器/演奏者关系，内存驻留可控。
- **[MB 远端数据变化与处理记录缓存漂移]** 曲目入库后可能被社区其他编辑者在 MB 上补齐，此时处理记录仍显示「缺幕后」 → 发起 LLM 补全前和卡片内「重新校验 MB」都会强制绕过缓存实时拉取 MB 最新关系，并立即同步回写 `processed_files` 修正标识；若发现远端已全齐则直接消除标识、跳过无谓的 LLM 检索。
- **[并发写入与磁盘文件缺失/移位]** 用户点击「写回本地音频标签」时，归档文件可能已被移走或正在被监控线程访问 → 复用 [MusicBrainzReleaseBackfillService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MusicBrainzReleaseBackfillService.java) 既有的 `resolveRealFileUnderOutputRoot`（`toRealPath()` + `NOFOLLOW_LINKS` 防符号链接逃逸）、`LibraryWriteGuard` 全局库写锁以及同目录临时备份 + 失败全量回滚机制。
- **[本地线索导致 LLM 幻觉或伪造出处]** 把本地标签姓名给 LLM 时，模型可能直接把本地姓名原样输出并编造出处 → 严格复用 [CreditEvidenceVerifier.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/llm/CreditEvidenceVerifier.java) 的会话真实引用池校验与网页正文归一化子串匹配，任何无真实网页证据的声称都会被代码级核验器降级为 `not_found`，绝不会伪装成 `verified`。
- **[处理记录文件夹视图 SQL 性能]** 文件夹视图新增缺失统计与筛选可能影响大表查询 → `mb_missing_credits` 在 `processed_files` 内联存储，与现有 `folder_path` 索引配合单表聚合即可完成筛选与计数，无需额外表连接。

## Migration Plan

- **数据库平滑升级**：服务启动时 `ProcessedFileLogger` 自动幂等执行 `ALTER TABLE processed_files ADD COLUMN mb_release_id / mb_missing_credits`（已有则跳过）；升级前既有行两列均为 `NULL`（视为未检测，不误标缺失，无需停机或手工迁移）。
- **文件模式平滑升级**：读取旧 6/7/8 列日志行自动补 `null`；新记录按 10 列写入，向下兼容既有读取逻辑。
- **回馈存储平滑升级**：`mb-contributions.json` 中既有条目缺省 `kind` 字段在反序列化后默认按 `RELEASE_SUBMISSION` 处理；新增字段均为可选可空，支持无缝回滚或保留旧条目。
- **前端与用户脚本兼容**：[mb-works-helper.user.js](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/mb-works-helper.user.js) 现有 `v=1` 填充包协议完全兼容 `CREDITS_ENRICHMENT` 卡片（`releaseId` + `recordingId` + 去所属括号的创作者与 Edit Note），用户无需重新安装脚本即可直接回传。
