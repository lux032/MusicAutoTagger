# Proposal

## Why

当前 MusicAutoTagger 在后台自动扫描、刮削与归档音乐时，用户只能通过主动打开 Web 面板或查看日志才能知道整理是否完成，以及是否有专辑进入待人工确认队列、识别失败或出现监控异常。引入单向 Telegram Bot 消息推送后，用户可以在手机端第一时间获知后台整理进度与需要人工介入的异常，同时通过清晰区分「刮削整理」与媒体服务器（如 032music server）「入库」的措辞，避免两套通知混淆。

## What Changes

- 新增基于 Telegram Bot HTTP API 的纯单向、纯文本异步推送服务（不含交互指令、按钮回调或 Web 面板直达链接）。
- 支持 4 类后台自动监控事件的通知，并提供各自独立开关：
  1. **整理完成**（专辑自动归档按专辑聚合汇总推送，散落单曲与 LLM 自动归档单独推送，文案以 `[MusicAutoTagger]` 与「专辑整理完成 / 单曲整理完成」等措辞区分于音乐服务器入库通知）。
  2. **待人工确认**（专辑未定 `ALBUM_UNRESOLVED`、锁定专辑缺曲 `TRACKS_MISSING`、缺少封面 `COVER_MISSING`）。
  3. **识别失败 / 部分识别隔离**（移入 `failed` 或 `partial` 隔离目录）。
  4. **运行 / 重试异常**（网络重试达到上限、文件处理未预期异常、监控线程 `FAULTED`）。
- 严格限定仅后台自动监控流水线触发推送；用户在 Web 面板发起的手动操作（人工确认、恢复、手动库扫描补图等）不触发推送。
- 复用现有 `HttpClientFactory` 全局代理配置，并支持可选自定义 `API Base URL`、群组 Topic (`message_thread_id`)、静音推送 (`disable_notification`) 与随 `i18n.language` 切换中英文文案。
- 在配置系统（`MusicConfig`、`ConfigFieldSpec`、`ConfigServlet`、`config.properties.example*`）与 Web 设置页新增 Telegram 通知配置分区，支持热生效、Bot Token 密钥脱敏保护以及「发送测试消息」验证接口。

## Capabilities

### New Capabilities
- `telegram-notifications`: 后台自动音乐整理流水线的单向纯文本 Telegram Bot 通知能力，覆盖事件分类与独立开关、专辑级聚合防刷屏、手动操作静默、异步非阻塞发送与限流容错、配置热生效及密钥安全保护。

### Modified Capabilities
<!-- 无既有 capability 需求变更 -->

## Impact

- **配置与持久化**：`MusicConfig`、`ConfigFieldSpec`、`ConfigServlet`、`config.properties.example`、`config.properties.example.zh`、`messages_zh_CN.properties`、`messages_en_US.properties`。
- **核心与服务层**：新增通知服务（如 `TelegramNotificationService`）与聚合/异步派发逻辑；在 `ApplicationLifecycleManager` 注册并管理生命周期；在 `AudioFileProcessorService`、`AlbumBatchProcessor`、`ReviewQueueService`、`FailedFileHandler`、`FileMonitorService` 接入自动链路事件埋点，并在 `RecoveryService` / `ReviewResolutionService` / `CoverMissingService` 等手动路径保证静默。
- **Web API 与前端**：`WebServer` / `ConfigServlet`（或独立测试接口）新增 Telegram 测试发送接口；`src/main/resources/static/index.html` 设置页新增 Telegram 通知分区与测试按钮。
- **依赖与网络**：复用现有 JDK `HttpClient` / `HttpClientFactory` 与 Gson，不新增第三方 Telegram SDK 依赖。
