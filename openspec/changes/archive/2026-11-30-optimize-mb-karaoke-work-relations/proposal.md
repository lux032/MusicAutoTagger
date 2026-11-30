# Proposal

## Why

向 MusicBrainz 回传曲目级 Works 与词曲编关系时，对于常见歌曲的伴奏版本（例如 `キセキ色 -instrumental-`、`曲名 -off vocal-`、`曲名 (Original Karaoke)`），按 MusicBrainz 官方规范（STYLE-2096）不应为伴奏单独创建新的 Work，而应与带人声原曲指向同一个 Work，并在 `recording -> work`（`performance`）关系上标记 `karaoke` 属性（页面显示为 `karaoke recording of`），同时在同专辑存在原版人声录音时补充 `recording -> recording` 的 `karaoke version of` 关系。

当前实现存在五处断层：油猴脚本 `ALT_VERSION_SUFFIX_RE` 仅识别圆/方括号后缀而漏掉 `-instrumental-` 等常见非括号写法导致批量新建重复 Work；复用 Work 时硬编码空属性从未写入 `karaoke` / `instrumental`；未提供 `recording -> recording` 的 `karaoke` 关系预填；后端 Works 补录参考卡与前端工作台未透出同曲复用与孤立伴奏防误建指引；且当伴奏正确挂回原曲 Work 后，后端 `MusicBrainzClient` 拉回远端关系时会把原曲 Work 的 `lyricist` 一并继承到伴奏音轨，破坏与本地伴奏不写作词人规则的一致性。

## What Changes

- 统一扩展衍生版本与伴奏后缀剥离及版本类型分类规则（Java 后端与浏览器用户脚本口径一致），覆盖括号、连字符包裹（`-instrumental-`）、波浪号、全角方括号、尾部 `- /` 分隔以及多层叠加后缀，并区分 `karaoke`、`instrumental`、`live`、`partial` 与其它衍生版本。
- 增强后端 `MusicBrainzCreditSanitizer.buildWorksGuide()`、Web 工作台 Works 补录参考卡与填充包载荷：自动识别同专辑主曲配对并展示「复用 X-Y Work（`karaoke recording of`）」提示，在 `CREDITS_ENRICHMENT` 场景下支持仅缺伴奏 Work 关联的条目正常发起预填，并对同专辑无原曲的孤立伴奏给出防误建提示。
- 升级配套用户脚本 `mb-works-helper.user.js`：
  - 配对基准轨时除扫描 `payload.tracks` 外兜底扫描当前 MB 页面 `state.mediums` 音轨；
  - 复用 Work 时通过 `MB.tree.fromDistinctAscArray` 写入 `performance` 关系属性（配对伴奏默认 `karaoke`，并支持单轨在 `karaoke` / `instrumental` / `live` / `partial` / 无属性间切换）；
  - 对配对成功的 `karaoke` 伴奏轨默认勾选并支持写入 `recording -> recording` 的 `karaoke`（`karaoke version of`）关系（自动去重且可在面板单轨取消，绝不篡改已有关系或自动提交）；
  - 对同专辑找不到原版人声轨的孤立伴奏/卡拉 OK 曲目默认置为 `SKIP` 并标黄提醒，避免自动创建带 `-instrumental-` 等后缀的新 Work。
- 优化 `MusicBrainzClient` 远端关系解析：当 `recording -> work` 关系携带 `karaoke` / `instrumental` 属性或曲目标题属于伴奏/纯音乐时，从 Work 关系中继续继承作曲（含 `writer` 的作曲侧）与编曲，但跳过继承 Work 级 `lyricist`（及其作词 MBID），保持与伴奏豁免作词规则闭环一致。
- 补充 Java 单元测试与 `mb-works-helper.test.mjs` 前端脚本自动化回归测试，并更新中英双语 i18n 文案。

## Capabilities

### New Capabilities
<!-- 本次变更聚焦于深化既有 MusicBrainz 回馈与远端关系解析能力，不新增独立能力边界。 -->

### Modified Capabilities
- `musicbrainz-contribution`: 扩展 Works 幕后人员补录参考卡、填充包与配套用户脚本规范，覆盖非括号/多层衍生后缀识别、伴奏复用原曲 Work 并写入 `karaoke`（及可选 `instrumental`/`live`/`partial`）演奏属性、可选 `recording -> recording` `karaoke version of` 关系预填、孤立伴奏防误建 Work 保护以及 `CREDITS_ENRICHMENT` 独立挂 Work 场景。
- `mb-missing-credits-detection`: 明确 MusicBrainz 远端关系解析在面对指向共享人声 Work 的 `karaoke` / `instrumental` 伴奏录音时的行为：保留作曲与编曲提取并跳过 Work 级作词人继承，确保远端缺失判定与本地入库标签保持一致。

## Impact

- **Backend Java**：`MusicBrainzCreditSanitizer`、`MusicBrainzSeedBuilder`（伴奏后缀工具统一）、`MusicBrainzClient`、`CreditEvidenceVerifier`（复用统一伴奏识别规则）、`MbMissingCreditsEvaluator`。
- **Frontend & Userscript**：`src/main/resources/static/contributions.html`、`src/main/resources/static/mb-works-helper.user.js`、`src/main/resources/messages_zh_CN.properties`、`src/main/resources/messages_en_US.properties`。
- **Tests**：`MusicBrainzCreditSanitizerTest`、`MusicBrainzClientCreatorCreditsTest`、`MusicBrainzSeedBuilderTest`、`src/test/js/mb-works-helper.test.mjs`。
- **Compatibility**：无数据库 Schema 变更；Works 填充包保持 `v: 1` 向后兼容（新增字段均为可选）；所有 MB 关系写入仍严格停留在浏览器编辑态，绝不自动提交。
