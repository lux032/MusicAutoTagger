# Tasks

## 1. 后端原生幕后检索进度桥接与百分比映射

- [x] 1.1 在 `OnlineIdentificationService` 中为幕后人员原生联网检索新增进度桥接（将 `NATIVE_SEARCH` / `NATIVE_RETRY` 映射为 `CREDITS_NATIVE_SEARCH` / `CREDITS_NATIVE_RETRY`），同时修复 `enrichCreditsForKnownRelease` 的 native 分支与常规识别原生定向幕后补搜处的阶段码透传/串台问题，并更新 `bridgeEnrichmentProgress` 百分比映射；验证编译通过
- [x] 1.2 在 `MusicBrainzCreditsEnrichmentService` 的 `enrichProgress` 回调中显式支持 `CREDITS_NATIVE_SEARCH` 与 `CREDITS_NATIVE_RETRY` 百分比映射，并在 `MusicBrainzCreditsEnrichmentServiceTest` 中补充原生模式进度阶段码回归单元测试（断言发出 `CREDITS_NATIVE_SEARCH` / `CREDITS_NATIVE_RETRY` 且不泄露裸 `NATIVE_SEARCH` / `NATIVE_RETRY`），运行对应 Maven 单测通过

## 2. 前端队列阶段展示与双语 i18n

- [x] 2.1 在 `src/main/resources/messages_zh_CN.properties` 与 `src/main/resources/messages_en_US.properties` 中补全 `sq.stage.CREDITS_NATIVE_SEARCH`、`sq.stage.CREDITS_NATIVE_RETRY`、`sq.stage.RUNNING` 文案，并在 `src/main/resources/static/search-queue.js` 中补全 `stageText()` 分支及 `RUNNING` 状态中性兜底（仅 `QUEUED` 时回落为「等待执行槽位」）；使用 `node --check` 校验 JS 语法并核对中英文 key 对齐

## 3. 全量相关回归验证

- [x] 3.1 运行相关 Maven 单元测试套件（`MusicBrainzCreditsEnrichmentServiceTest`、`OnlineSearchQueueServiceTest`、`OnlineEntityMbidResolverTest`、`OnlineIdentificationService*`），确认全部通过且无回归

## Workflow follow-up

- 验证变更完整性与规格一致性，同步 delta spec 至主 spec 并归档变更。
