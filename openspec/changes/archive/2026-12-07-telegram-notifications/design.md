# Design

## Context

MusicAutoTagger 是基于 Java 17 + 嵌入式 Jetty 的后台音频自动整理服务，核心链路见 `proposal.md`：
- 自动监控入口位于 `FileMonitorService`（单消费者线程 + 重试线程，曲目间 `PROCESS_INTERVAL = 2000ms`），回调 `AudioFileProcessorService.processAudioFile(File)`。
- 专辑处理采用两阶段机制：前若干首曲目累积后由 `AlbumBatchProcessor.processPendingFilesWithAlbum(...)` 批量归档；若同专辑目录仍有后续曲目到达，则通过 `AlbumBatchProcessor.writeWithFolderLock(...)` 逐首归档。
- 异常与人工介入分支分布在 `ReviewQueueService`（`ALBUM_UNRESOLVED` / `TRACKS_MISSING` / `COVER_MISSING`）、`FailedFileHandler`（`partial` / `failed` 隔离及 LLM 自动归档）与 `FileMonitorService`（重试耗尽、`recordFileFailure`、任务 `FAULTED`）。
- 出站 HTTP 统一通过 `HttpClientFactory` 管理（自动应用 `proxy.*` 代理与代理认证），配置通过 `MusicConfig` + `ConfigFieldSpec` + `ConfigServlet` 管理（支持热生效、`********` 密钥脱敏与 `enforceSecretReentryOnUrlChange` 防密钥外泄校验）。

## Goals / Non-Goals

**Goals:**
- 提供轻量、零新第三方依赖的 `TelegramNotificationService`，直接通过 JDK `HttpClient` + `HttpClientFactory` 调用 Telegram Bot HTTP API `sendMessage`。
- 将自动监控链路的 4 类结果（整理完成、待人工确认、识别失败/隔离、运行异常）以统一、清晰的纯文本格式异步推送，文案明确区分于音乐服务器（如 `032music server`）的「入库」通知。
- 对多曲目专辑的整理完成事件实现可靠的专辑级聚合，既不逐曲刷屏，也不在正常完成后无谓久等。
- 严格隔离 Web 面板手动操作，确保人工审批、恢复、库扫补图等路径绝不误发推送。
- 完整接入现有配置热生效、密钥安全保护、i18n 与设置页 UI（含测试消息按钮）。

**Non-Goals:**
- 不实现任何 Telegram 双向交互（Webhook、`getUpdates` 长轮询、Bot 指令、Inline 按钮回调）。
- 不发送封面图片（`sendPhoto`）或附带 Web 面板跳转 URL。
- 不支持多套通知渠道抽象（如钉钉/飞书/Bark）；保持内聚简洁，避免过度设计。
- 不为通知持久化发送历史表或重试死信队列（内存有界队列 + 日志即可）。

## Decisions

### 1. 直调 Telegram Bot HTTP API，复用 `HttpClientFactory`
- **选择**：基于 `HttpClientFactory.jdkHttpClientBuilder(config, Duration.ofSeconds(15))` + Gson 构造 JSON 请求体调用 `POST <apiBaseUrl>/bot<token>/sendMessage`（`parse_mode=HTML`，发送前对所有动态文本做 HTML 实体转义 `&`, `<`, `>`，并按 Telegram 4096 字符上限安全截断）。
- **替代方案**：引入 `telegrambots` 等第三方库。
- **理由**：本项目仅需一个 `sendMessage` 接口，直调零传递依赖、可控超时与代理热签名（`HttpClientFactory.proxySignature(config)`），且符合项目轻量打包策略。
- **URL 与安全约束**：
  - 默认 `telegram.apiBaseUrl = https://api.telegram.org`。
  - 允许用户自定义反代地址（仅允许 `http` / `https` scheme，禁止在 URL 内嵌入用户信息，去除尾斜杠）；复用 `OutboundUrlValidator` 校验格式，但在 `ConfigServlet` 中接入 `enforceSecretReentryOnUrlChange(updates, "telegramApiBaseUrl", ..., "telegramBotToken", ...)`，防止更换目标域名时把已保存的 Bot Token 发送到陌生主机。
  - 日志脱敏：所有错误日志仅记录 `apiBaseUrl` 与脱敏后的状态码/Telegram `description`，绝不拼接完整请求 URL 或 Bot Token。

### 2. 配置项与热生效设计
新增配置项全部支持热生效（**不加入** `ConfigServlet.RESTART_ONLY_FIELDS`），注册到 `ConfigFieldSpec`（含默认值与必要边界）：

| Properties 键 | JSON 字段 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- |
| `telegram.enabled` | `telegramEnabled` | `false` | 总开关 |
| `telegram.botToken` | `telegramBotToken` | `""` | 敏感密钥（加入 `ConfigServlet.secretFields`，返回 `********`） |
| `telegram.chatId` | `telegramChatId` | `""` | 目标 Chat ID（支持私聊/群组负数 ID / `@channel`） |
| `telegram.messageThreadId` | `telegramMessageThreadId` | `""` | 可选，超级群组 Topic 整数 ID（留空则不传） |
| `telegram.apiBaseUrl` | `telegramApiBaseUrl` | `https://api.telegram.org` | 可选自定义 Bot API 地址 |
| `telegram.disableNotification` | `telegramDisableNotification` | `false` | 静音推送 |
| `telegram.notify.success` | `telegramNotifySuccess` | `true` | 整理完成开关 |
| `telegram.notify.review` | `telegramNotifyReview` | `true` | 待人工确认开关 |
| `telegram.notify.failure` | `telegramNotifyFailure` | `true` | 识别失败 / 隔离开关 |
| `telegram.notify.error` | `telegramNotifyError` | `true` | 运行 / 重试异常开关 |

- **动态读取配置**：`TelegramNotificationService` 持有 `MusicConfig` 引用，每次入队与发送时实时读取当前开关、Token、Chat ID 与 `apiBaseUrl`，并按 `HttpClientFactory.proxySignature(config)` 缓存/重建 `HttpClient`，实现保存即生效。

### 3. 专辑整理完成聚合策略（解决 `PROCESS_INTERVAL` 拆分问题）
- **问题**：同一专辑目录在 `AlbumBatchProcessor.processPendingFilesWithAlbum` 写入前 N 首后，剩余曲目会由 `FileMonitorService` 隔 `PROCESS_INTERVAL`（2s）+ 指纹/查库耗时逐首通过 `writeWithFolderLock` 写入；同时单个专辑也可能在最后几首时才完成全部写入。
- **选择**：在 `TelegramNotificationService` 内维护 `ConcurrentHashMap<String, PendingAlbumSummary>`（键为规范化后的 `folderPath`），并配合**双触发刷新机制**：
  1. **主动完成刷新**：当一次写入完成且确认该专辑目录在监控目录中已无剩余未处理曲目（或 `FileMonitorService` 消费者检测到队列已空 / 下一个待处理文件已切换到其他目录）时，立即冲刷该目录的聚合摘要。
  2. **静默超时兜底**：每次该目录有新曲目计入时，重置其定时刷新任务（默认 25 秒，大于单曲识别 + `PROCESS_INTERVAL` 的常规间隔）；若目录后续再无新曲目到达，到期自动冲刷发送，避免悬挂。
  3. **优雅关闭冲刷**：`ApplicationLifecycleManager.shutdown()` 在停止 `FileMonitorService`、冲刷 `AlbumBatchProcessor.processAllPendingFilesBeforeShutdown()` 之后，再调用 `telegramNotificationService.shutdown()`，先将所有未发聚合摘要入队并在短超时（如 5 秒）内尽量发完后关闭执行器。
- **替代方案**：仅用 3~5 秒固定防抖窗口。
- **理由**：固定短窗口在 2s 间隔 + AcoustID/MB 网络耗时下极易把一张专辑拆成多条推送；双触发兼顾了「零多余等待」与「绝不拆包、绝不丢失」。

### 4. 自动链路埋点与手动操作静默隔离
- **选择**：采用「**显式静默上下文（ThreadLocal Guard）+ 入口过滤**」双保险，沿用 `FailedFileHandler.suppressLlmAutoArchive()` 的既有代码风格：
  - 提供 `TelegramNotificationService.suppressCurrentThread()` 返回 `AutoCloseable`（支持嵌套计数）。
  - 所有 Web 面板手动入口（`ReviewResolutionService` 的确认/未收录归档/选图补全、`RecoveryService` 的单目录与批量重试/联网确认/本地归档、`CoverMissingService` 的库内扫描与补图、`CoverBackfillService`、`LyricsBackfillService`、`AlbumArtistRefreshService`）在执行核心逻辑前包一层 `suppressCurrentThread()`；同时 `ReviewQueueService.enqueueLibraryMissingCover` 与 `enqueueRecoveryFolder` 自身也明确标记为非自动监控来源，不触发通知。
  - **额外注意「处理记录页 -> 重新识别（`requeueFiles`）」**：`requeueFiles` 是把文件重新放回 `FileMonitorService` 队列异步处理，本质上是用户在面板触发的重新识别，但执行发生在监控消费线程；如果不标记则会在后台跑完后推送。为遵循「手动触发不推送」，可在 `FileMonitorService` 对 `requeueFiles` 入队的路径记录一个轻量 `manualRequeuedPaths` 集合（消费该文件时放入 `suppressCurrentThread()` 并移除），确保手动重新识别同样静默。
- **自动链路埋点汇总**：
  1. **整理完成 (`notifyOnSuccess`)**：
     - `AlbumBatchProcessor.processPendingFilesWithAlbum(...)`：记录本批成功/失败曲目数、专辑名、艺人、来源（MusicBrainz / 合成归档）到专辑聚合器。
     - `AudioFileProcessorService` 中 `writeWithFolderLock(...)` 成功/失败时：计入同一 `folderPath` 的专辑聚合器。
     - `AudioFileProcessorService` 散落单曲直接归档成功时：直接发送单曲整理完成通知。
     - `FailedFileHandler` 中 LLM 自动归档成功（`PartialHandlingResult.ARCHIVED`）时：按专辑或散曲发送整理完成通知（标注来源为「LLM 自动归档」）。
  2. **待人工确认 (`notifyOnReview`)**：
     - `ReviewQueueService` 中 `enqueue(...)`（`ALBUM_UNRESOLVED`）、`enqueueMissingTracks(...)`（`TRACKS_MISSING`）、`enqueueMissingCover(...)`（`STAGED_IMPORT` 模式的 `COVER_MISSING`），仅在**新创建或实质性升级为 `PENDING_REVIEW`**（非重复刷新已有待确认条目）时触发通知，避免重复扫描刷屏。
  3. **识别失败 / 隔离 (`notifyOnFailure`)**：
     - `FailedFileHandler.handleAlbumFileFailed(...)`：在整张专辑完成 `partial` 或 `failed` 处置后发送 1 条专辑级通知（若 `PartialHandlingResult.ARCHIVED` 则已在成功分支发送整理完成，不重复发失败）。
     - `FailedFileHandler.handleLooseFileFailed(...)`：同理按 `STORED` (`partial`) / `FAILED` 发送 1 条单曲通知。
     - `FileMonitorService.moveToFailedDirectory(...)`（重试耗尽兜底移入失败目录）：纳入运行异常或失败通知（仅发一条，不重复）。
  4. **运行 / 重试异常 (`notifyOnError`)**：
     - `FileMonitorService` 重试次数达到上限（`retryCount >= maxFileRetries`）、`recordFileFailure(file, runtimeException)` 未预期异常、以及 `submitTask` 捕获到任务进入 `FAULTED` 状态时发送异常通知（并对相同目录/同类异常做短时去重冷却，防止异常风暴）。

### 5. 异步队列、限流与去重保护
- 使用单线程 `ScheduledExecutorService`（daemon 线程，命名 `telegram-notifier`）负责聚合定时冲刷与顺序 HTTP 发送，配套有界待发队列（上限如 100 条，满载时丢弃最旧的非异常消息并打 `WARN` 日志，防止长时间断网导致 OOM）。
- 发送间隔保底 1000ms（贴合 Telegram 单聊 1 msg/sec 建议阈值，群组场景亦安全）。
- 瞬态失败（网络 IO 异常、HTTP 5xx）最多退避重试 2 次；HTTP 429 解析响应 JSON 中 `parameters.retry_after`（钳制到 `[1, 60]` 秒）后重试最多 2 次；HTTP 400/401/403/404 等配置类错误不重试，直接记录脱敏告警日志。
- 针对待确认与异常通知维护轻量短时去重缓存（例如 5 分钟内相同 `dedupKey` 不重复推送）。

### 6. 测试发送接口与前端设置页
- 在 `ConfigServlet` 或新增轻量路由 `POST /api/config/telegram/test`（挂在 `WebServer` 的认证 + CSRF 保护链之下，即使在首次初始化后正常模式随时可用）：
  - 接受当前表单中的配置参数（`telegramBotToken`、`telegramChatId`、`telegramMessageThreadId`、`telegramApiBaseUrl`、`telegramDisableNotification`），允许用户**未保存前直接测试**。
  - 若请求中 `telegramBotToken` 为掩码 `********`，仅当请求的 `telegramApiBaseUrl` 与已保存配置同源（`OutboundUrlValidator.sameOrigin`）时回填内存中已保存的明文 Token；否则返回 400 要求重填 Token，与保存接口保持一致的安全边界。
  - 同步调用一次单发测试（超时 15 秒，不进入后台聚合队列），返回 `{ ok: true/false, message: "..." }`，错误信息经脱敏后直接展示在设置页。
- 前端 [index.html](file:///home/ubuntu/ds-workspace/MusicAutoTagger/src/main/resources/static/index.html) 设置页新增独立 Tab（如「通知 / Notifications」），提供：
  - 总开关、Bot Token（密码框 + 掩码提示）、Chat ID、可选 Message Thread ID、可选 API Base URL、静音推送开关；
  - 4 类事件独立开关（附简明中文/英文说明）；
  - 「发送测试消息」按钮与内联状态反馈区；
  - 所有新增 UI 文案与推送消息模板统一纳入 `messages_zh_CN.properties` 与 `messages_en_US.properties`。

## Risks / Trade-offs

- **[聚合窗口与目录切换边界]** → 若监控目录同时交错扫描多个目录或外部拷贝较慢，25 秒静默兜底仍可能把同一张专辑的慢速拷贝拆成两段。Mitigation：`FileMonitorService` 扫描天然按文件夹分组顺序入队，且 `hasTempFilesInFolder` 会挡住未下载完的目录；25 秒兜底配合「目录全部曲目已完成即刻冲刷」已覆盖绝大多数场景。
- **[Telegram 4096 字符长度与 HTML 特殊字符]** → 专辑名或异常消息可能包含 `<`、`>`、`&` 导致 `parse_mode=HTML` 报 400。Mitigation：所有动态字段统一经过严格 HTML 转义，整条消息超过 3800 字符时安全截断并附省略号，测试覆盖含特殊字符的专辑名与文件名。
- **[Bot Token 在异常堆栈或代理日志中泄露]** → JDK `HttpClient` 异常信息有时会携带请求 URI。Mitigation：构造异常摘要与告警日志时对所有匹配 `/bot[^/\s]+/` 的片段统一替换为 `/bot***REDACTED***/`，绝不直接把完整 URI 打进日志或返回前端。
- **[重启/首次启动待命模式]** → 在 `first-run-setup` 待命模式下业务服务尚未激活，不应触发业务推送，但 `ConfigServlet` 已可用。Mitigation：`TelegramNotificationService` 随 `ApplicationLifecycleManager.initializeServices()` 初始化与注入；测试接口使用独立无状态发送方法，不依赖文件监控是否已激活。

## Migration Plan

- 纯增量配置与功能，默认 `telegram.enabled=false`，对现有用户零行为变化。
- 升级后老配置文件缺少 `telegram.*` 键时全部回退默认值，向后完全兼容。
- 如需回滚，关闭 `telegram.enabled` 或移除相关配置键即可，不涉及数据库 Schema 变更。
