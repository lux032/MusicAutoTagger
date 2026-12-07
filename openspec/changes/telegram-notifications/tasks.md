# Tasks

## 1. 配置模型、持久化与多语言模板

- [x] 1.1 在 `MusicConfig`、`ConfigFieldSpec` 中新增全部 `telegram.*` 配置项（`telegram.enabled`、`telegram.botToken`、`telegram.chatId`、`telegram.messageThreadId`、`telegram.apiBaseUrl`、`telegram.disableNotification`、`telegram.notify.success`、`telegram.notify.review`、`telegram.notify.failure`、`telegram.notify.error`），并同步更新 `config.properties.example` 与 `config.properties.example.zh`，通过配置加载单元测试验证默认值与读取正确。
- [x] 1.2 在 `messages_zh_CN.properties` 与 `messages_en_US.properties` 中新增 Telegram 通知设置页文案及 4 类推送消息模板（统一携带 `[MusicAutoTagger]` 标识与「专辑整理完成 / 单曲整理完成 / 整理待确认 / 识别失败 / 监控处理异常」措辞，不含「入库成功」），通过单元测试验证中英文键完整且占位符格式化无缺失。

## 2. Telegram 异步通知服务与聚合防刷屏

- [x] 2.1 实现 `TelegramNotificationService`（复用 `HttpClientFactory` 代理与热签名、支持自定义 `apiBaseUrl`、可选 `message_thread_id` 与 `disable_notification`、HTML 实体转义与 4096 字符安全截断、URL/异常 Bot Token 脱敏），并编写基于本地模拟 HTTP 服务器的单元测试验证成功发送、自定义参数、Token 脱敏、429 `retry_after` 退避重试与 4xx 不重试行为。
- [x] 2.2 在 `TelegramNotificationService` 中实现单线程有界异步派发队列、1000ms 发送节流、短时去重缓存、手动路径静默守卫（`suppressCurrentThread()` 可重入 `ThreadLocal`）以及专辑整理完成聚合器（同目录多批/逐首写入合并、主动完成冲刷、静默超时兜底与 `shutdown()` 优雅冲刷），通过单元测试验证多阶段专辑归档仅发出 1 条汇总、静默守卫下不发消息、队列满载不抛异常且不阻塞调用线程。

## 3. 自动监控流水线埋点与手动路径静默隔离

- [x] 3.1 在 `ApplicationLifecycleManager` 中初始化并注入 `TelegramNotificationService`，确保在 `shutdown()` 阶段先停止 `FileMonitorService` 并冲刷 `AlbumBatchProcessor` 待处理文件后再优雅关闭通知服务，验证启停生命周期无资源泄漏或空指针。
- [x] 3.2 在 `AlbumBatchProcessor`、`AudioFileProcessorService`、`ReviewQueueService`、`FailedFileHandler` 与 `FileMonitorService` 接入 4 类自动监控事件埋点（包括专辑归档聚合与完成冲刷、散曲归档、LLM 自动归档、新入队待确认、整专辑/散曲隔离失败、网络重试耗尽、未预期异常与监控线程 `FAULTED`），编写单元测试覆盖各事件触发条件、开关过滤及整专辑失败仅推送 1 条。
- [x] 3.3 在所有 Web 面板手动操作入口（`ReviewResolutionService`、`RecoveryService`、`CoverMissingService` 库扫描、`CoverBackfillService`、`LyricsBackfillService`、`AlbumArtistRefreshService` 以及 `FileMonitorService.requeueFiles` 触发的重新识别路径）接入静默隔离，编写回归测试验证全开关开启时上述手动操作均不产生任何 Telegram 出站请求。

## 4. Config API 安全校验、测试发送接口与 Web 设置界面

- [x] 4.1 扩展 `ConfigServlet` 以读写并热更新全部 `telegram.*` 字段：将 `telegramBotToken` 加入 `secretFields`（读取仅返回 `********` 掩码）、校验 `telegramApiBaseUrl` 合法性并接入 `enforceSecretReentryOnUrlChange` 防密钥跨源外泄、校验 `telegramMessageThreadId` 为合法整数或空值，编写 `ConfigServlet` 单元测试覆盖掩码保存、跨源换 URL 拒绝沿用掩码及热生效。
- [x] 4.2 新增受认证与 CSRF 保护的 `POST /api/config/telegram/test` 接口（支持使用表单未保存值或同源已保存掩码 Token 即时发送 `[MusicAutoTagger]` 测试纯文本消息，错误响应与日志均脱敏），通过 Servlet 集成测试验证鉴权、CSRF、跨源掩码拦截、成功与失败返回。
- [x] 4.3 在 `src/main/resources/static/index.html` 设置页新增「通知 / Notifications」分区（总开关、Bot Token 掩码输入框、Chat ID、可选 Message Thread ID、可选 API Base URL、静音发送开关、4 类事件独立开关与「发送测试消息」按钮及反馈提示），检查前后端字段绑定、中英文切换与空值保存行为正常。

## 5. 全链路集成验证

- [x] 5.1 运行完整 Maven 测试套件（`mvn test`）并校验 OpenSpec 变更规范（`openspec validate telegram-notifications`），确认全部新增与既有测试通过且无回归。
