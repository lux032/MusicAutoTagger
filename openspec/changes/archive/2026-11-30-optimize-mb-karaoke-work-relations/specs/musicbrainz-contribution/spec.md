# Spec Delta

## ADDED Requirements

### Requirement: 伴奏与衍生版本复用原曲 Work 并标注演奏属性与录音关系
系统 SHALL 统一识别带括号、连字符包裹、波浪号、全角方括号、分隔符后缀及多层叠加写法的伴奏与衍生版本曲目（如 `-instrumental-`、`-off vocal-`、`～instrumental～`、`【instrumental】`、`(Original Karaoke)`、`（カラオケ）`、`(TV Size) -instrumental-` 等）；当同专辑存在对应原版主曲时，Works 补录参考卡与配套浏览器用户脚本 MUST 将伴奏曲目默认规划为复用原曲 Work 而非单独创建带后缀的新 Work，在 `recording -> work` 演奏关系上附加对应属性，并支持为配对伴奏同步建立 `recording -> recording` 的伴奏录音关系。

#### Scenario: 同专辑存在原版人声曲时伴奏自动复用主曲 Work 并标注 karaoke 属性
- **WHEN** 某张专辑同时包含主曲（例如 `キセキ色`）与伴奏版本（例如 `キセキ色 -instrumental-`、`キセキ色 -off vocal-` 或 `キセキ色 (Original Karaoke)`），用户在回馈工作台查看 Works 补录参考卡或通过配套用户脚本载入填充包
- **THEN** Works 补录参考卡明确提示该伴奏轨应复用对应原版主曲的 Work 并标记为 `karaoke recording of`，不再将其呈现为需要独立新建的同名伴奏 Work
- **AND** 配套用户脚本默认将该伴奏轨设为复用原版主曲 Work，取消该伴奏轨重复的 Work 级作曲/作词勾选（保留 Recording 级编曲勾选），在写入 `recording -> work` 关系时附带 `karaoke` 演奏属性，绝不新建带 `-instrumental-` 等后缀的重复 Work

#### Scenario: 配对伴奏支持同步建立 recording-recording 的 karaoke 关系并自动去重
- **WHEN** 某首伴奏曲目在同专辑成功配对到对应原版人声曲目，且在配套用户脚本中保留默认的伴奏录音关系勾选
- **THEN** 写入编辑器时系统同时新增一条 `recording -> recording` 的 `karaoke` 关系（原版人声 Recording 为源端、伴奏 Recording 为目标端，呈现为 `karaoke version of`）
- **AND** 用户可在单轨面板取消该勾选以仅关联 Work；若当前编辑器中已存在相同录音对的 `karaoke` 关系，系统自动跳过而不重复写入，且绝不篡改已有关系

#### Scenario: 衍生版本支持按类型预设并人工切换演奏关系属性
- **WHEN** 曲目标题属于非伴奏类衍生版本（例如 `Piano ver.` / `Orchestral ver.` 等纯器乐改编、`Live` 现场版、`TV Size` / `Short Ver.` 节选版）或用户希望覆写默认属性
- **THEN** 配套用户脚本按后缀类型给出对应的默认演奏属性（纯器乐改编为 `instrumental`、现场版为 `live`、节选版为 `partial`、常规混音/重编版本默认无属性），并在单轨面板提供属性切换控件允许用户在 `无属性`、`karaoke`、`instrumental`、`live`、`partial` 之间调整

#### Scenario: 同专辑无原版主曲的孤立伴奏曲目不自动新建带后缀 Work
- **WHEN** 某首伴奏、Off Vocal 或 Karaoke 曲目所在专辑及当前 MusicBrainz 关系编辑页均不存在对应的原版主曲（例如纯伴奏单曲或特典伴奏盘），且该录音尚未关联已有 Work
- **THEN** Works 补录参考卡与配套用户脚本均展示明确警示，提示用户关联 MusicBrainz 上已有的原曲 Work 而非新建带伴奏后缀的新 Work
- **AND** 配套用户脚本默认将该轨 Work 模式置为跳过（不自动批量创建新 Work），但仍允许写入 Recording 级编曲关系，且保留用户人工改选模式的控制权

#### Scenario: 已有 Release 补录中仅缺伴奏 Work 关联时仍可独立发起复用预填
- **WHEN** 在 `CREDITS_ENRICHMENT` 卡片中，原版人声曲目在 MusicBrainz 远端已具备完整 Work 与词曲编关系，仅同专辑的伴奏曲目尚未关联到该原曲 Work（或缺少该伴奏轨的编曲关系）
- **THEN** 回馈工作台仍允许打开 Works 预填并导出包含完整配对线索的填充包
- **AND** 配套用户脚本结合填充包与当前编辑器页面音轨定位到原版主曲的已有 Work，直接为伴奏曲目建立带 `karaoke` 属性的 `recording -> work` 复用关系（以及已勾选的 `karaoke version of` 录音关系与编曲关系），即使未勾选任何新增词曲创作者关系也允许执行

## MODIFIED Requirements

### Requirement: 合规 Works 与曲目级幕后人员关系补录参考卡
鉴于 MusicBrainz Release Editor Seeding 无法单表单创建 Work 级词曲编关系，系统 SHALL 在绑定 Release MBID 后提供直达 `/release/<mbid>/edit-relationships` 的结构化幕后人员补录参考卡，按 MusicBrainz 社区规范清洗创作者末尾的所属厂牌或社团括号，并透出伴奏/衍生版本复用原曲 Work 与演奏属性的合规指引。

#### Scenario: 剥离所属括号生成合规关系指引且不修改本地音频标签
- **WHEN** 某首曲目的已核验创作者原文为带末尾所属厂牌/社团括号的写法（例如 `tepe (OTOIRO)` 或 `雨良 Amala (ninelive.)`）
- **THEN** 参考卡展示对应的 MusicBrainz Artist 实体链接、规范主名、剥离末尾所属括号后的干净人名变体建议（例如 `tepe` 主名留空 `credited as`，`雨良 Amala` 作为可选 `credited as`），并将原所属机构提示放至 Edit Note 参考区
- **AND** 本地已归档音频文件中的创作者标签仍保持变更 1 确定的原文写法，不被该参考卡清洗规则覆盖

#### Scenario: 明确区分已核验与推测来源并附带出处引文
- **WHEN** 某首曲目的作曲、作词或编曲分别处于 `verified` 与 `probable` 状态
- **THEN** 参考卡清晰标注各字段的核验级别并展示对应来源 URL 与原文短引文，对 `probable` 字段显式提醒用户在写入 MusicBrainz Edit Note 前二次核对出处，且自动排除未通过核验或冲突未决的字段

#### Scenario: 可选配套浏览器用户脚本在关系编辑页预填待核对关系且绝不自动提交
- **WHEN** 用户安装内置配套用户脚本（`/mb-works-helper.user.js`）并在已关联 Release 的条目上发起「一键预填词曲编」或手动导入填充包 JSON
- **THEN** 用户脚本严格校验填充包中的 `releaseId` 与当前 MusicBrainz 页面 Release MBID 一致后，提供逐轨 Work 模式、演奏关系属性、可选伴奏录音关系及逐条创作者复核勾选（`probable` 默认不勾选），仅通过 MusicBrainz 官方 React 关系编辑器状态分发写入待提交的 Work、带属性的 `recording -> work` 演奏关系、可选的 `recording -> recording` 伴奏关系、`composer`/`lyricist`（Work 级）、`arranger`（Recording 级）关系及 Edit Note
- **AND** 绝不自动提交编辑表单或直接发起写接口 `POST`，最终提交必须由用户在 MusicBrainz 原生页面核对后手动点击 `Enter edit`
