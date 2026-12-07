# Proposal

## Why

在「原生模型联网 (`native`)」模式下执行 MusicBrainz 幕后人员补全 (`MB_CREDITS_ENRICH`) 时，后端将 `NativeWebSearchClient` 发出的原始阶段码 `NATIVE_SEARCH` / `NATIVE_RETRY` 未经映射直接透传给任务进度监听器和前端，导致进度百分比落入默认 `45%`、前端 `stageText()` 落入 `default` 并误渲染为「等待执行槽位」。用户在抽屉中会看到任务明明处于「正在搜索 1/1」且已运行数十秒，却一直显示「等待执行槽位 45%」，随后突然跳到完成，造成任务卡死的错觉。

## What Changes

- 为幕后人员原生模型联网检索新增专用阶段码映射：`NATIVE_SEARCH` → `CREDITS_NATIVE_SEARCH`、`NATIVE_RETRY` → `CREDITS_NATIVE_RETRY`，避免底层原始阶段码直接泄露到任务快照。
- 修复 `OnlineIdentificationService.enrichCreditsForKnownRelease` 的原生模式进度桥接，以及常规联网识别中原生模式定向补搜幕后人员时的阶段码桥接（避免被覆盖为 `ROUND2_NATIVE_SEARCH`）。
- 在 `MusicBrainzCreditsEnrichmentService` 与 `OnlineIdentificationService` 的进度百分比映射中显式支持 `CREDITS_NATIVE_SEARCH` 与 `CREDITS_NATIVE_RETRY`。
- 在前端 `search-queue.js` 中补全 `CREDITS_NATIVE_SEARCH` / `CREDITS_NATIVE_RETRY` 的文案渲染与中英双语 i18n 文案，并修正 `stageText()` 的 `default` 兜底逻辑：仅在任务确实处于排队状态时显示「等待执行槽位」，`RUNNING` 状态下遇到未知阶段码时回落为中性运行提示。
- 补充原生模式幕后人员补全进度阶段码的回归单元测试。

## Capabilities

### New Capabilities

### Modified Capabilities
- `mb-missing-credits-detection`: 明确统一搜索队列在 Tavily 与原生模型联网两种模式下执行幕后人员补全时，均须上报可识别的幕后检索阶段进度并准确渲染当前阶段文案，运行中任务不得误显示为「等待执行槽位」。

## Impact

- 后端服务：`OnlineIdentificationService.java`、`MusicBrainzCreditsEnrichmentService.java`
- 前端与国际化：`src/main/resources/static/search-queue.js`、`src/main/resources/messages_zh_CN.properties`、`src/main/resources/messages_en_US.properties`
- 测试：`MusicBrainzCreditsEnrichmentServiceTest.java`（及/或 `OnlineIdentificationService` 对应单测）
- 无数据库结构变更、无破坏性 API 变更。
