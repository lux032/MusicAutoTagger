# Design

## Context

参见 `proposal.md`。`NativeWebSearchClient` 在调用模型原生联网端点与重试时固定回调底层阶段名 `"NATIVE_SEARCH"` 与 `"NATIVE_RETRY"`。常规识别的第 1/2 轮通过 `OnlineIdentificationService.bridgeClientProgress()` 将其转换为 `ROUND1_NATIVE_SEARCH` / `ROUND2_NATIVE_SEARCH` 等业务阶段码；但在 `enrichCreditsForKnownRelease()` 的 native 分支中直接透传了 `progress` 监听器，导致裸 `"NATIVE_SEARCH"` / `"NATIVE_RETRY"` 流入 `MusicBrainzCreditsEnrichmentService` 与前端 `search-queue.js`，双双命中 `default`。

## Goals / Non-Goals

**Goals:**
- 为幕后人员原生联网检索与重试建立明确的业务阶段码 `CREDITS_NATIVE_SEARCH` 与 `CREDITS_NATIVE_RETRY`，贯通后端进度桥接、百分比映射与前端双语渲染。
- 同步修正 `OnlineIdentificationService` 常规识别中原生模式定向幕后人员补搜的阶段码映射，不再被覆盖成 `ROUND2_NATIVE_SEARCH`。
- 修正前端 `search-queue.js` 中 `stageText()` 的 `default` 兜底行为，消除「运行中任务显示等待执行槽位」这类状态矛盾。

**Non-Goals:**
- 不改变原生模型联网的提示词、提取核验规则或重试策略。
- 不调整搜索队列的并发模型、接口契约或数据库持久化字段。

## Decisions

1. **新增幕后专属原生阶段码，而非让前端直接兼容裸 `NATIVE_SEARCH`**
   - **选择**：在 `OnlineIdentificationService` 中将原生客户端针对幕后补全回调的 `"NATIVE_SEARCH"` / `"NATIVE_RETRY"` 统一桥接为 `"CREDITS_NATIVE_SEARCH"` / `"CREDITS_NATIVE_RETRY"`。
   - **理由**：与既有 `ROUND1_NATIVE_SEARCH` / `ROUND2_NATIVE_SEARCH` 及 `CREDITS_ALBUM_SEARCH` / `CREDITS_VERIFYING` 命名体系保持一致，前后端均可清晰区分当前执行的是「专辑识别」还是「幕后人员检索」，避免前端再去猜测上下文。
   - **替代方案**：直接在 `search-queue.js` 中为裸 `NATIVE_SEARCH` 加 `case`。放弃原因：无法区分调用上下文，且 `MusicBrainzCreditsEnrichmentService` 的百分比映射仍会落入 `default`。

2. **前端 `stageText()` 按任务状态区分兜底文案**
   - **选择**：显式添加 `case 'QUEUED': return t('sq.stage.QUEUED');`；在 `default` 分支中，若 `task.status === 'RUNNING'` 返回新增的通用运行提示 `sq.stage.RUNNING`（如“正在处理中…” / “Processing…”），仅在非运行状态才回落到 `sq.stage.QUEUED`。
   - **理由**：防御性设计，确保今后即便新增后端阶段码而前端暂未覆盖，也不会给用户制造“运行中却卡在等槽位”的错觉。

## Risks / Trade-offs

- **[Risk] 浏览器缓存旧版 `search-queue.js`** → 项目静态资源通过常规刷新或版本策略加载，且后端即使发出 `CREDITS_NATIVE_SEARCH` 也不会破坏旧接口结构；升级后刷新页面即可生效。
- **[Risk] `CREDITS_NATIVE_RETRY` 复用 `citationsCount` 字段传递 `attempt` 次数** → 与 `ROUND1_NATIVE_RETRY` / `ROUND2_NATIVE_RETRY`（见 `NativeWebSearchClient.notifyProgress` 与 `search-queue.js:121,128`）完全一致，零新增字段成本。
