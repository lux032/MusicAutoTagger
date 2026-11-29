# Spec Delta

## ADDED Requirements

### Requirement: 支持已有 Release 的幕后人员补录条目类型与同版本合并去重
待回馈 MusicBrainz 队列 SHALL 支持新增的「已有 Release 幕后人员补录（`CREDITS_ENRICHMENT`）」条目类型，与既有新建发行版条目在持久化存储、列表筛选与状态统计中向后兼容共存，并在同一 Release 下多次触发单曲或整专补全时合并维护至同一张活跃卡片。

#### Scenario: 历史待回馈数据升级后保持向后兼容
- **WHEN** 服务升级后加载旧版 `mb-contributions.json`，其中已有条目不含条目类型字段
- **THEN** 系统自动将旧条目默认识别为新建发行版类型，其原有步骤、状态统计与全部操作行为保持不变

#### Scenario: 同 Release 下单曲与整专补全自动合并至同一活跃卡片
- **WHEN** 用户先在处理记录页按文件视图对某张专辑的第 2 轨发起幕后人员补全生成活跃的 `CREDITS_ENRICHMENT` 卡片，随后又对该专辑的整张文件夹或第 5 轨发起补全
- **THEN** 系统将新补全的曲目结果、证据与人物级 MBID 合并更新至该 Release 对应的同一张活跃补录卡片，不产生多张重复碎片卡片
- **AND** 若该 Release 先前的补录卡片已处于 `COMPLETED` 或 `DISMISSED` 终态，新发起的补全创建全新活跃卡片而不篡改已归档历史条目

### Requirement: 以本地已有幕后人员为线索执行 LLM 联网补全与人物级 MBID 解析
当后台队列对已有 MusicBrainz Release 执行幕后人员补全时，系统 SHALL 先实时拉取该 Release 在 MusicBrainz 远端的最新关系作为跳过基线，将已归档本地音频中既有的词曲编作为未核验检索线索提供给 LLM 联网检索（兼容 Tavily 与 Native 模式），执行确定性五态证据核验，并对联网结果与本地线索涉及的全部创作者执行人物级 MusicBrainz Artist MBID 三层解析与 LLM 同名消歧。

#### Scenario: 本地已有词曲编作为检索线索核查公网出处而非跳过搜索
- **WHEN** 某首已归档歌曲在 MusicBrainz 远端缺少编曲关系，但本地音频文件标签已包含编曲人姓名
- **THEN** 补全任务 MUST NOT 因为本地已有编曲标签而跳过编曲联网检索，而是将该本地姓名作为未核验线索注入联网检索提示，寻找公开一手来源URL与原文引文并执行五态核验
- **AND** 无论联网是否找到公网出处，系统均对联网提取与本地线索涉及的创作者执行人物级 Artist MBID 解析（含本地缓存、网页外链回查与 MusicBrainz 搜索 + LLM 同名消歧）
- **AND** 若联网未找到该角色的公开证据，系统不得将本地线索标记为 `verified`，而是作为「本地线索」保留在卡片中供人工决定是否采纳

#### Scenario: MusicBrainz 远端已存在的关系作为只读基线不重复搜索
- **WHEN** 某首曲目在实时拉取的 MusicBrainz Release 关系中已包含作曲人，但仍缺少作词人与编曲人
- **THEN** 补全任务将远端已有作曲人记录为只读基线并跳过对作曲的联网检索，仅针对仍缺失的作词与编曲角色执行检索与核验

#### Scenario: 兼容 Tavily 与 Native 联网模式并遵守五态核验与中断保护
- **WHEN** 系统配置的联网搜索模式为 `tavily` 或 `native`，且补全任务运行过程中遇到来源冲突、伴奏曲目、Remix 版本或用户取消中断信号
- **THEN** 两种模式均按既有确定性核验护栏计算字段状态（`verified`、`probable`、`conflict`、`not_found`、`not_searched`）、拦截非原版编曲误继承与伴奏作词，并在收到取消信号时及时中止且不丢弃已完成阶段的有效数据

### Requirement: 已有 Release 幕后人员补录工作台支持核对微调与解耦的本地写回
对于 `CREDITS_ENRICHMENT` 类型条目，回馈工作台 SHALL 隐藏新建 Release、贴链接、封面上传与 AcoustID 提交步骤，聚焦提供逐轨幕后人员与人物级 Artist MBID 的核对编辑能力，以及与回传 MusicBrainz 相互独立的一键原位写回本地音频标签操作。

#### Scenario: 工作台对照展示多源信息并支持保存人工微调与 MBID 覆盖
- **WHEN** 用户在回馈工作台打开一张 `CREDITS_ENRICHMENT` 卡片
- **THEN** 界面逐轨展示 MusicBrainz 远端已有人员（只读参考）、本地音频既有线索（支持一键采纳）、联网核验结果（含状态徽章、可点击出处 URL、原文引文与冲突候选一键点选）以及手动编辑输入
- **AND** 界面展示涉及全部创作者的人物级 Artist MBID 解析状态与同名候选列表，允许用户点选同名候选、手填合法 UUID（或 Artist 链接）或取消绑定并持久化保存；若提交非法格式 UUID，接口 MUST 返回 HTTP `400` 拒绝保存

#### Scenario: 一键安全原位写回本地音频标签并保持全员对齐与回滚保护
- **WHEN** 用户在 `CREDITS_ENRICHMENT` 卡片点击「写回本地音频标签」
- **THEN** 系统在真实输出目录路径校验、并发写锁与同目录临时备份保护下，仅对已确认有变更的曲目原位更新作曲、作词、编曲标准标签、复数伴随标签及按“全有或全无”位置对齐规则写入的 `MUSICBRAINZ_COMPOSERID`、`MUSICBRAINZ_LYRICISTID`、`MUSICBRAINZ_ARRANGERID`
- **AND** 写入过程 MUST NOT 覆盖或清空原有 Release/Release Group/Recording/Artist MBID、内嵌封面、歌词或处理记录血缘；若任一文件写入失败，系统完整回滚全部已修改音频文件并返回明确错误

#### Scenario: 本地写回与回传 MusicBrainz 相互独立
- **WHEN** 用户未执行「写回本地音频标签」而直接点击「一键预填词曲编」回传 MusicBrainz，或仅执行「写回本地音频标签」而不前往 MusicBrainz 提交
- **THEN** 两个操作均独立可用且互不阻塞，系统分别记录本地写回状态与回传状态

### Requirement: 幕后人员补录支持仅预填缺失关系的回传与复检同步消除记录标识
对于 `CREDITS_ENRICHMENT` 条目，系统 SHALL 复用合规 Works 关系清洗规范与配套浏览器用户脚本，仅针对 MusicBrainz 远端尚缺的新增词曲编关系生成补录参考卡与预填包，并支持在提交后重新检测 MusicBrainz 远端关系以同步刷新处理记录页的缺失标识。

#### Scenario: 补录参考卡与预填包仅包含远端尚缺的新增关系
- **WHEN** 某张 `CREDITS_ENRICHMENT` 卡片中某首曲目在 MusicBrainz 远端已有作曲人，经补全与人工核对后新增了作词人与编曲人
- **THEN** 生成的 Works 参考卡与配套用户脚本填充包仅输出尚缺的作词人与编曲人新增关系（附带去所属厂牌/社团括号后的合规人名、Artist MBID 与一手出处 Edit Note），不重复建议已存在于远端的作曲关系
- **AND** 最终关系提交仍完全由用户在 MusicBrainz 原生 `/release/<mbid>/edit-relationships` 页面核对后手动点击 `Enter edit`，绝不自动提交

#### Scenario: 复检远端关系后自动同步刷新卡片与处理记录缺失标识
- **WHEN** 用户在 MusicBrainz 提交关系编辑后，在 `CREDITS_ENRICHMENT` 卡片点击「重新校验 MB 幕后人员」
- **THEN** 系统实时拉取该 Release 在 MusicBrainz 的最新曲目级与作品级关系，更新卡片中每首曲目的远端基线与剩余缺失角色，并同步回写 `processed_files` 中对应记录的 `mb_missing_credits` 字段
- **AND** 当该专辑关联曲目在 MusicBrainz 远端均不再缺失适用幕后角色时，处理记录页对应记录与文件夹的「MB 缺幕后人员」标识随之消除，且卡片提示用户可标记为完成
