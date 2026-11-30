# Tasks

## 1. 统一伴奏与衍生版本后缀解析工具

- [x] 1.1 在 `com.lux032.musicautotagger.util` 新增 `TrackVersionSuffixSupport` 工具，支持迭代剥离括号、连字符包裹（`-instrumental-`）、波浪号、全角方括号、分隔符尾部后缀及多层叠加后缀，并输出版本类别（`KARAOKE` / `INSTRUMENTAL` / `LIVE` / `PARTIAL` / `OTHER` / `NONE`）与非版本括号防误杀保护，同时补充单元测试覆盖常见日英中后缀及 `Song (Midnight)`、`Rock - Roll` 等反例并验证 `mvn test -Dtest=TrackVersionSuffixSupportTest` 通过
- [x] 1.2 让 `MusicBrainzSeedBuilder` 与 `CreditEvidenceVerifier` 复用统一的伴奏识别规则（兼容既有 `off-vocal`、`offvocal`、`-instrumental-`、`less vocal`、`without vocal`、`伴奏` 等写法），运行 `mvn test -Dtest=MusicBrainzSeedBuilderTest,CreditEvidenceVerifierTest,MbMissingCreditsEvaluatorTest` 验证全部通过

## 2. 后端 Works 补录参考卡与工作台提示增强

- [x] 2.1 扩展 `MusicBrainzCreditSanitizer.TrackWorksGuide` 与 `buildWorksGuide()`：两遍扫描同专辑曲目计算主曲复用目标（`workReuseTarget`）、建议演奏属性（`suggestedPerformanceAttribute`）、伴奏录音关联标志（`suggestKaraokeRecordingLink`）与孤立伴奏警示标志（`standaloneInstrumental`），并在 `CREDITS_ENRICHMENT` 中仅缺伴奏 Work 关联时保持 `hasAnyCredits`/预填可用；补充 `MusicBrainzCreditSanitizerTest` 覆盖同专配对伴奏、非括号 `-instrumental-`、孤立伴奏与 `CREDITS_ENRICHMENT` 场景并验证 `mvn test -Dtest=MusicBrainzCreditSanitizerTest` 通过
- [x] 2.2 更新 `src/main/resources/static/contributions.html` 与中英双语资源文件（`messages_zh_CN.properties`、`messages_en_US.properties`）：在 Works 参考卡展示「复用 X-Y 主曲 Work（`karaoke recording of`）」徽章与孤立伴奏警示，并在 `buildWorksHelperPayload()` 中保持 `v: 1` 向后兼容透传新增配对/属性字段；运行 `mvn test -Dtest=MbContributionServletTest,I18nServletTest` 验证接口与双语文案完整无缺

## 3. 配套浏览器用户脚本升级（`mb-works-helper.user.js` v1.2.0）

- [x] 3.1 升级 `src/main/resources/static/mb-works-helper.user.js`（`@version 1.2.0`）的后缀剥离、版本分类与基准轨匹配逻辑：对齐后端非括号/多层后缀规则，支持从 `payload.tracks` 及兜底扫描当前页面 `state.mediums` 定位主曲，并在孤立伴奏且无已有 Work 时默认置为 `SKIP` 且展示警示徽章；在 `src/test/js/mb-works-helper.test.mjs` 新增对应测试并运行 `node --test src/test/js/mb-works-helper.test.mjs` 验证通过
- [x] 3.2 在 `mb-works-helper.user.js` 中支持通过 `MB.linkedEntities.link_attribute_type` 与 `MB.tree.fromDistinctAscArray` 为 `REUSE` 的 `recording -> work` 演奏关系写入 `karaoke` / `instrumental` / `live` / `partial` 属性，提供每轨属性下拉切换；同时支持对配对伴奏默认勾选并写入 `recording -> recording` 的 `karaoke` 关系（`entity0` 为原版人声录音、`entity1` 为伴奏录音），实现既有关系与轮内去重、支持零新增词曲仅挂 Work/伴奏录音关系的独立执行，绝不篡改已有关系或自动提交；在 `src/test/js/mb-works-helper.test.mjs` 新增 `karaoke` 属性、`karaoke version of` 录音关系、去重、单轨取消与零 `POST` 断言测试并验证 `node --test src/test/js/mb-works-helper.test.mjs` 通过

## 4. MusicBrainz 远端关系拉回作词人过滤闭环

- [x] 4.1 更新 `MusicBrainzClient.extractCreatorCredits()`（含单曲 `parseCreatorCredits` 与整专 `getFullReleaseWithTracklist` 路径）：当 `recording -> work` 关系携带 `karaoke` 或 `instrumental` 属性，或曲目标题标识为伴奏/纯音乐时，保留 Work 级 `composer`（包含 `writer` 的作曲侧）与 `arranger` 提取并跳过 Work 级 `lyricist` 及其 MBID 继承；在 `MusicBrainzClientCreatorCreditsTest` 新增 `karaoke`/`instrumental` 属性、共享 Work 含 `writer` 与 `-instrumental-` 标题测试用例并验证 `mvn test -Dtest=MusicBrainzClientCreatorCreditsTest,MbMissingCreditsIngestTest,MbMissingCreditsEndToEndTest` 通过

## 5. 跨模块回归验证

- [x] 5.1 运行完整后端单元测试（`mvn test`）与用户脚本测试（`node --test src/test/js/mb-works-helper.test.mjs`），确认全部测试通过且无回归
