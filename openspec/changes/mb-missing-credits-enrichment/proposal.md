# Proposal

## Why

目前系统的常规 MusicBrainz 识别路径在匹配到已有 Release / Recording 后会直接归档入库，但 MusicBrainz 上大量曲目（尤其是东亚、独立发行与新专辑）本身缺少作曲、作词或编曲关系；与此同时，项目已经建成的联网幕后人员补全、人物级 Artist MBID 解析与 `mb-works-helper.user.js` 关系回传底座仅挂载在「联网识别」分支中。现在需要打通「常规 MB 匹配入库无感检测 → 处理记录清晰标识与按需发起 LLM 联网补全 → 回馈工作台核对、写回本地并回传 MusicBrainz」的闭环，让已收录但幕后人员残缺的曲目也能低成本补齐本地标签并反哺社区。

## What Changes

- **常规入库零阻塞检测 MusicBrainz 远端幕后人员缺失**：
  - 在 MusicBrainz Release 权威拉取接口补充 `artist-rels+recording-level-rels+work-rels+work-level-rels`，确保指纹查询、锁定 Release 与快速扫描均能单次请求获取 MB 远端曲目级与作品级关系。
  - 在归档合并本地源文件旧标签**之前**，仅基于 MusicBrainz 远端返回的三角色（作曲、作词、编曲）判定缺失情况：缺任一角色即记录具体缺失角色集合；明确标注为伴奏/纯音乐（`Instrumental`、`Off Vocal`、`Karaoke`、伴奏等）的曲目自动豁免作词缺失。
  - 在 `processed_files` 中增量持久化 `mb_missing_credits` 与 `mb_release_id`（SQLite/MySQL 幂等在线补列、文件模式向后兼容）；升级前的历史老记录保持未检测（`NULL`），不自动扫描且不误标为缺失。
- **处理记录页标识、筛选与统一队列发起 LLM 补全**：
  - 在 [records.html](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/records.html) 的按文件夹视图与按文件视图中展示「MB 缺幕后人员」徽章（文件夹视图聚合缺失曲数如 `MB 缺幕后 3/10`，文件视图展示具体缺词/曲/编），并新增「仅看 MB 缺幕后人员」筛选开关。
  - 在文件夹行、文件行与详情弹窗中提供「LLM 补全幕后人员」操作（若同 Release 已有活跃补录卡片则直接提供前往核对的跳转入口），任务进入全局 [OnlineSearchQueueService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineSearchQueueService.java) 队列执行并复用跨页队列抽屉实时上报进度。
- **基于已知 Release 的 LLM 联网补全与人物级 MBID 解析（本地已有仅作线索）**：
  - 后台补全任务直接基于已绑定的 Release MBID 与 Recording MBID 跳过专辑级重识别：先实时拉取 MB Release 最新关系作为「已存在跳过基线」，再读取已归档本地音频的既有词曲编作为**未核验检索线索（`localCreditHints`）**提供给 LLM 检索规划与提取，使 AI 能够核查公开一手出处、补全缺失角色，并对联网提取与本地线索涉及的全部创作者统一执行人物级 MusicBrainz Artist MBID 三层解析与 LLM 同名消歧。
  - 兼容当前配置的 `tavily` 与 `native` 两种联网搜索模式，全程复用 `CreditEvidenceVerifier` 五态确定性核验护栏。
- **扩展「回馈 MB」工作台支持已有 Release 幕后人员补录闭环**：
  - 在 [MbContributionItem.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/model/MbContributionItem.java) 与 [contributions.html](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/contributions.html) 中新增 `CREDITS_ENRICHMENT`（已有 Release 幕后人员补录）卡片类型，同 Release 下的单曲/整专补全自动合并至同一张卡片，跳过新建专辑、贴链接、CAA 封面与 AcoustID 步骤，聚焦三步：
    1. **逐轨核对与微调**：对照展示 MB 已有（只读参考）、本地线索（可一键采纳）、联网证据/引文/冲突候选及手动编辑，并支持人物级 Artist MBID 改选、手填 UUID 或取消绑定；
    2. **独立原位写回本地音频**：一键将核对后的词曲编与全员对齐的 `MUSICBRAINZ_COMPOSERID`/`LYRICISTID`/`ARRANGERID` 原位写回已归档音频（受 `LibraryWriteGuard` 与备份回滚保护）；
    3. **回传 MusicBrainz 与复检消标**：复用 `MusicBrainzCreditSanitizer` 与 `mb-works-helper.user.js` 仅预填 MB 远端尚缺的新增关系供人工提交；回传后支持「重新校验 MB 幕后人员」，拉取最新远端关系并同步更新 `processed_files` 中的缺失标识。

## Capabilities

### New Capabilities
- `mb-missing-credits-detection`: 规范常规 MusicBrainz 匹配入库时的远端幕后人员缺失零阻塞检测（作曲/作词/编曲三角色缺任一即标、伴奏豁免作词、合并本地标签前判定、历史未检记录不误标）、三存储模式持久化与文件夹聚合，以及在处理记录页展示缺失标识、筛选与经统一搜索队列按需发起补全的可观测行为。

### Modified Capabilities
- `musicbrainz-contribution`: 扩展 MusicBrainz 回馈工作台以支持针对已有 Release 的幕后人员补录（`CREDITS_ENRICHMENT`）条目类型，涵盖以本地已有幕后人员作为检索线索的 LLM 联网补全与人物级 Artist MBID 解析、逐轨核对与微调、独立原位写回本地音频标签、仅预填缺失关系的 Works Helper 回传，以及回传后复检 MB 并同步消除处理记录缺失标识的闭环行为。

## Impact

- **数据模型与持久化**：[MusicMetadata.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/model/MusicMetadata.java)、[ProcessedRecord.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/model/ProcessedRecord.java)、[ProcessedFolderRecord.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/model/ProcessedFolderRecord.java)、[ProcessedFileLogger.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/ProcessedFileLogger.java)、[DatabaseService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/DatabaseService.java)、`schema.sql`（`processed_files` 新增可空列 `mb_missing_credits` 与 `mb_release_id`，启动期幂等补列）；[MbContributionItem.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/model/MbContributionItem.java) 与 [MbContributionStore.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MbContributionStore.java)（向后兼容旧版 `mb-contributions.json`）。
- **核心识别与补全服务**：[MusicBrainzClient.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MusicBrainzClient.java)、[AudioFileProcessorService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/AudioFileProcessorService.java)、[AlbumBatchProcessor.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/AlbumBatchProcessor.java)、[LockedReleaseTrackResolver.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/LockedReleaseTrackResolver.java)、[TrackCreditEnrichmentService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/llm/TrackCreditEnrichmentService.java)、[OnlineIdentificationService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineIdentificationService.java)、[OnlineEntityMbidResolver.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineEntityMbidResolver.java)、[OnlineSearchQueueService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/OnlineSearchQueueService.java)、[MusicBrainzContributionService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MusicBrainzContributionService.java)、[MusicBrainzCreditSanitizer.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/MusicBrainzCreditSanitizer.java) 及新增的幕后人员补全/本地写回编排服务。
- **Web API 与前端页面**：[RecordsServlet.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/web/RecordsServlet.java)、[ProcessedRecordQuery.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/ProcessedRecordQuery.java)、[ProcessedRecordService.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/service/ProcessedRecordService.java)、[SearchQueueServlet.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/web/SearchQueueServlet.java)、[MbContributionServlet.java](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/java/com/lux032/musicautotagger/web/MbContributionServlet.java)、[records.html](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/records.html)、[contributions.html](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/contributions.html)、[search-queue.js](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/search-queue.js) 与中英文 i18n 资源。
- **非目标（明确排除）**：
  - 不对升级前已归档的历史处理记录提供全库回扫任务；
  - 不在常规入库阶段自动调用 LLM 或外部搜索补全幕后人员；
  - 不引入作曲、作词、编曲之外的角色（如 Producer、Mixing/Mastering Engineer）作为缺失判定或自动回传项；
  - 不通过后端凭据静默向 MusicBrainz 提交关系编辑，始终由用户在浏览器通过 Works Helper 人工核对并点击 `Enter edit`。
