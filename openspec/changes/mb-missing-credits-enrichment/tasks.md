# Tasks

## 1. MusicBrainz 远端幕后人员缺失检测与常规入库接入

- [x] 1.1 在 `MusicBrainzClient` 的 Release 详情拉取（`getFullReleaseById`）中补充 `artist-rels+recording-level-rels+work-rels+work-level-rels` 并为内嵌录音解析 `parseCreatorCredits`，同时新增共享缺失判定工具（三角色 `C`/`L`/`A` 缺任一即编码记录，复用 `CreditEvidenceVerifier.isInstrumentalTrack` 对伴奏/纯音乐豁免 `L`，齐全记为 `"NONE"`）；补充单元测试验证指纹查询、锁定 Release 与伴奏豁免场景并通过 `mvn test -Dtest=MbMissingCreditsEvaluatorTest,MusicBrainzClient*Test`
- [x] 1.2 在 `MusicMetadata` 增加独立的 `mbMissingCredits` 字段（随 `copyWithoutHeavyFields` 传递），在 `MusicBrainzClient` 解析远端关系后立即记录，并确保 `MetadataUtils.mergeMetadata` 合并本地源文件旧标签时不覆盖该远端缺失标记；在 `AudioFileProcessorService`、`AlbumBatchProcessor` 与 `LockedReleaseTrackResolver` 中打通全路径传递，补充单元测试验证「本地自带词曲编但 MB 远端缺失仍标缺」且通过 `mvn test -Dtest=MetadataUtilsTest,MbMissingCreditsIngestTest`

## 2. 处理记录持久化扩展与记录查询筛选

- [x] 2.1 在 `ProcessedRecord`、`ProcessedFolderRecord`、`ProcessedRecordQuery`、`DatabaseService`、`schema.sql` 与 `ProcessedFileLogger`（含 `RecordMigration`）中新增 `mb_release_id` 与 `mb_missing_credits` 字段：SQLite/MySQL 启动期幂等补列，文件模式向后兼容旧 6/7/8 列日志行并扩展 10 列读写，支持 `missingMbCreditsOnly` 筛选与文件夹缺失曲数聚合，新增按路径/录音 ID 更新 `mb_missing_credits` 的方法，并在 `RecoveryService`、`ReviewResolutionService`、`CoverMissingService` 与 `MusicBrainzReleaseBackfillService` 的记录回写/迁移出口完整透传两字段，确保处理记录重新识别（含暂存重识别与中转落盘）不丢标；补充覆盖 SQLite、MySQL SQL 生成、文件模式与记录迁移透传的单元测试并通过 `mvn test -Dtest=ProcessedFileLoggerTest,ProcessedRecordQueryTest,SqliteDatabaseModeTest,RecoveryRecordLineageTest`
- [x] 2.2 扩展 `ProcessedRecordService` 与 `RecordsServlet`：在列表与文件夹视图中返回 `mbMissingCredits`、`mbReleaseId`、`mbMissingCreditsCount`、`mbMissingCreditsCheckedCount` 及同 Release 活跃补录卡片 ID（`activeContributionId`），在 `/api/records/list` 与 `/api/records/export` 中支持 `missingMbCredits=1` 筛选；补充 `RecordsServletTest` 用例验证筛选、历史未检记录不误报及活跃卡片关联并通过 `mvn test -Dtest=RecordsServletTest,ProcessedRecordServiceTest`

## 3. 本地线索驱动的 LLM 幕后人员补全与人物级 MBID 解析

- [x] 3.1 扩展 `TrackCreditEnrichmentService`（Tavily 路径）与 `OnlineIdentificationService`（Native 路径），支持传入独立的 `localCreditHints`（未核验本地线索）参数——仅跳过 MB 远端已有角色，将本地线索注入查询构造与补漏规划但不绕过 `CreditEvidenceVerifier` 五态证据核验；补充单元测试验证本地线索不跳过检索、无公网证据时降级为 `not_found` 并通过 `mvn test -Dtest=TrackCreditEnrichmentServiceTest,CreditEvidenceVerifierTest`
- [x] 3.2 新增已有 Release 幕后人员补全编排服务（如 `MusicBrainzCreditsEnrichmentService`）：基于 Release MBID 实时拉取最新 MB 远端关系与曲目表、经真实路径校验读取已归档本地音频已有词曲编作为 `localCreditHints`、调用当前激活联网模式（Tavily / Native）补全缺失曲目、再调用 `OnlineEntityMbidResolver` 对联网结果与本地线索的全部创作者执行三层 Artist MBID 解析与 LLM 同名消歧；补充单元测试覆盖整专/单曲补全、MB 已齐全早停与中断取消并通过 `mvn test -Dtest=MusicBrainzCreditsEnrichmentServiceTest`
- [x] 3.3 将补全任务接入 `OnlineSearchQueueService`（新增 `Origin.MB_CREDITS_ENRICH`、按 Release/单曲防重、`SearchTask.contributionId` 回传）与 `SearchQueueServlet`（新增 `POST /api/search-queue/enqueue-mb-credits`，校验联网可用性与合法 Release MBID，缺 Release 时从已归档音频 `MUSICBRAINZ_ALBUMID` 兜底读取），并在 `ApplicationLifecycleManager` 完成依赖装配；补充队列与 Servlet 测试并通过 `mvn test -Dtest=OnlineSearchQueueServiceTest,SearchQueueServlet*Test`

## 4. 回馈工作台 `CREDITS_ENRICHMENT` 闭环、本地安全写回与复检消标

- [x] 4.1 扩展 `MbContributionItem` 与 `MbContributionStore`：新增 `Kind`（`RELEASE_SUBMISSION` / `CREDITS_ENRICHMENT`，旧 JSON 默认向后兼容 `RELEASE_SUBMISSION`）、逐轨 MB 远端基线 / 本地线索 / `onlineCreditDetail` / `mbMissingRoles` / `entityMbidResolutions` 及同 Release 活跃卡片合并去重逻辑；扩展 `MusicBrainzCreditSanitizer.buildWorksGuide` 对 `CREDITS_ENRICHMENT` 过滤掉 MB 远端已存在关系；补充存储兼容、合并去重与增量参考卡单元测试并通过 `mvn test -Dtest=MbContributionStore*Test,MusicBrainzCreditSanitizerTest`
- [x] 4.2 扩展 `MusicBrainzContributionService` 与 `MbContributionServlet`：新增 `POST /api/mb-contributions/update-credits`（逐轨编辑、采纳本地线索/冲突项与 `entityMbidOverrides` 严格 UUID 校验）、`POST /api/mb-contributions/apply-local-credits`（`LibraryWriteGuard` + 真实路径校验 + 同目录备份回滚保护的原位词曲编与全员对齐 MBID 写回，独立于 MB 回传）及 `POST /api/mb-contributions/recheck-remote-credits`（绕过缓存重拉 MB Release 关系并同步回写 `processed_files.mb_missing_credits` 消除标识）；补充服务与 Servlet 测试并通过 `mvn test -Dtest=MusicBrainzContributionServiceTest,MbContributionServletTest`

## 5. 前端 UI 集成（处理记录页、队列抽屉与回馈工作台）与国际化

- [x] 5.1 更新 `records.html` 与 `search-queue.js`：在处理记录文件夹与文件视图展示「MB 缺幕后人员」徽章（含缺失曲数或具体角色）、新增「仅看 MB 缺幕后人员」筛选开关、提供「LLM 补全幕后人员」触发按钮与已有活跃卡片的「前往回馈 MB 核对」跳转链接，并在 `search-queue.js` 抽屉中支持 `MB_CREDITS_ENRICH` 任务阶段文案与完成后直达 `contributions.html?id=...`；在 `messages_zh_CN.properties`、`messages_en_US.properties` 与 `errors.js` 补全对应文案与错误码，验证前后端字段与静态脚本语法无误
- [x] 5.2 更新 `contributions.html`：支持按 `?id=` 定位与区分渲染 `CREDITS_ENRICHMENT` 卡片（隐藏建专辑/贴链接/封面/AcoustID 步骤），实现逐轨多源对照核对与编辑（MB 只读已有 / 本地线索一键采纳 / 联网出处引文与冲突候选一键填入 / 手动修改）、人物级 Artist MBID 状态徽章与同名候选点选/手填/取消绑定、独立的「写回本地音频标签」按钮、既有 Works 参考卡与「一键预填词曲编」回传入口及「重新校验 MB 幕后人员」消标按钮；验证 `mb-works-helper.user.js` 既有单测仍全部通过（`node --test src/test/js/mb-works-helper.test.mjs`）

## 6. 跨层联调与全量回归验证

- [x] 6.1 编写跨层端到端集成测试，验证完整链路（常规 MB 匹配入库标缺 → 处理记录筛选并投递队列 → 本地线索注入 LLM 补全与 MBID 解析生成 `CREDITS_ENRICHMENT` 卡片 → 人工微调保存与原位安全写回本地音频 → 增量 Works 参考卡生成 → 模拟 MB 远端补齐后复检消除处理记录缺失标识），并运行 `mvn test` 确认全量测试通过无回归
