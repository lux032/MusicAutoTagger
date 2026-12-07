# Spec Delta

## MODIFIED Requirements

### Requirement: 合规构造 MusicBrainz Release Editor Seeding 预填表单
当用户对 Case B 或 Case C 条目发起 Release 提交时，系统 SHALL 构造符合 MusicBrainz 官方 Release Editor Seeding 规范（`POST https://musicbrainz.org/release/add`，`multipart/form-data`）的表单字段载荷，自动归一化并去重外部链接且附带经核验的 `urls.z.link_type` 数值 ID，优先复用已确认的 Label 与 Artist MBID，输出如实反映执行状态的 `edit_note`，并始终交由用户在浏览器登录态人工审核提交。

#### Scenario: Case B 与 Case C 生成标准 Seeding 字段与一手来源 Edit Note
- **WHEN** 用户请求某个待回馈条目的 Release Seeding 载荷并在浏览器中打开 MusicBrainz Release Editor
- **THEN** 载荷包含合法的 `name`、`status`（默认 `official`）、`type`（如 `album`/`single`/`ep`）、经统一归一化并校验历法合法性的发行事件（`events.0.date.year/month/day`、`events.0.country`）、厂牌（已绑定 MBID 时传 `labels.i.mbid`，否则传 `labels.i.name`；单厂牌时附带 `labels.0.catalog_number`，多厂牌拆分时将目录号写入 `edit_note` 供人工核对归属）、条码（`barcode`）、媒介格式（`mediums.x.format`）、完整曲目（`mediums.x.track.y.name/number/length` 与已确认 `recording`）、规范化去重后的专辑级外部权威链接（`urls.z.url` 与对应经核验的 `urls.z.link_type`）及按来源优先级列出可核验出处、冲突说明与如实状态声明（绝不声称已发生尚未执行的人工审核）的 `edit_note`
- **AND** 当条目为 Case B 且用户保留关联既有 Release Group 时，载荷携带 `release_group=<rgMbid>`；当用户选择新建或为 Case C 时省略 `release_group`（且全新独立 Release Group 省略纯国家/格式/类型通用消歧词）

#### Scenario: 多人艺人署名按已核验 MBID 与连接符正确展开
- **WHEN** 专辑艺人或曲目艺人包含单人或多位合作艺人，且部分或全部成员已绑定经核验的真实 MusicBrainz Artist MBID
- **THEN** Seeding 载荷按顺位生成 `artist_credit.names.i.mbid`（仅对已绑定的合法 UUID）、`artist_credit.names.i.name`（发行署名原文）、未绑定 MBID 时的 `artist_credit.names.i.artist.name` 搜索预填以及 `artist_credit.names.i.join_phrase`
- **AND** 绝不输出任何虚构或非法格式的 UUID

#### Scenario: 本地缺轨时不把残缺曲目表当完整专辑预填
- **WHEN** 联网核验出的官方完整曲目表共有 10 首，但本地已归档目录仅包含其中 6 首音频文件
- **THEN** Seeding 载荷按 10 首完整官方曲目表生成所有 `mediums.x.track.y` 条目，仅对高置信匹配到本地文件的 6 首使用本地精准毫秒时长（`length`）补强，其余 4 首沿用官方来源时长或留空

## ADDED Requirements

### Requirement: 外部 URL 安全解包归一化与 MusicBrainz 关系类型精确映射
系统 SHALL 对发行来源与外部链接执行安全跳转解包、追踪参数剥离、平台规范化、去重及公网合法性校验，仅将受支持且合法的专辑级外部链接输出到 `urls.z.url` 并匹配经 MusicBrainz 官方核实的 `urls.z.link_type` 数值 ID；单曲/歌词/新闻通稿/聚合跳转等辅助出处仅保留于 `edit_note`，无效或不可解码的纯中间跳转链接 MUST 自动移除。

#### Scenario: 安全解包 mora 地区环境跳转链接并匹配付费下载关系类型
- **WHEN** 数据源返回 `https://mora.jp/env?returnUrl=%2Fpackage%2F43000074%2FTCJPR0002038824_hires%2F%3F`
- **THEN** 系统安全解码并校验同源 `returnUrl`，将其归一化为 `https://mora.jp/package/43000074/TCJPR0002038824_hires/`
- **AND** 在 Release Seeding 中将其输出为 `urls.z.url` 并附带 `urls.z.link_type=74`（`purchase for download`），且拒绝跨站或非法 `returnUrl`

#### Scenario: 多平台链接按官方规范清洗并映射对应 Release-URL 关系类型 ID
- **WHEN** 草稿包含 OTOTOY 专辑页、Apple Music 专辑页、Spotify 专辑页、Amazon Music 专辑页、Discogs Release 页或 VGMdb 专辑页，且带有追踪参数或地区子域变体
- **THEN** 系统按 MusicBrainz 官方规范剥离追踪参数并归一化各平台 URL 后去重，分别附带经核验的 `link_type` ID（OTOTOY/mora/Recochoku/e-onkyo 为 `74`，Apple Music/Amazon Music/Tidal/KKBOX/LINE MUSIC/AWA 为 `980`，Spotify/Deezer 为 `85`，Discogs 为 `76`，VGMdb 为 `86`，CDJapan/Tower/HMV 为 `79`，Amazon ASIN 为 `77`，VocaDB 为 `82`，官方 Discography 页为 `288`）
- **AND** 诸如 `spotify.link`、`apple.co`、`amzn.to` 等无法静态解包的纯短链/跳转链接及 `musicbrainz.org` 站内链接绝不输出至 `urls.z.url`

#### Scenario: 仅保留一手可靠出处并按权威优先级排序与记录冲突
- **WHEN** 草稿同时包含艺人/厂牌官网、数字平台商店、新闻通稿、重复跳转链接及本地/平台时长误差在 2 秒内的曲目
- **THEN** 系统按「艺人/厂牌官网 > 正规数字平台 > 权威音乐数据库 > 官方通稿」排序来源，自动剔除重复与无效跳转链接，并在 `edit_note` 中列出跨源冲突与采用依据
- **AND** 本地音频实测时长与平台时长在合理取整误差范围内时保留实测时长与平台参考值而不产生无意义冲突覆盖

### Requirement: MusicBrainz Label 实体归一化匹配与防重入库
系统 SHALL 在存在性预检阶段调用 MusicBrainz `/ws/2/label` 只读检索，对厂牌名称执行大小写、Unicode NFKC、标点、空白及常见公司法后缀的归一化仅用于候选检索与比对，优先复用已有 Label MBID，绝不篡改实体正式名称，也绝不因模糊分高而强制关联不同实体或自动创建重复厂牌。

#### Scenario: 标点差异厂牌精确复用已有 Label MBID 且不篡改正式名称
- **WHEN** 数据源提供厂牌 `ANYCOLOR, Inc.` 而 MusicBrainz 已存在唯一规范匹配的厂牌 `ANYCOLOR Inc.`
- **THEN** 系统通过归一化比对将状态解析为 `RESOLVED`，在 Release Seeding 中输出 `labels.0.mbid` 复用该已有 Label MBID，同时保留 MusicBrainz 官方正式名称 `ANYCOLOR Inc.` 与原始来源名
- **AND** 对具备公司法后缀或权利人/发行商特征的厂牌给出核实实际发行厂牌与版权持有者/所属公司区别的人工提醒

#### Scenario: 多个候选或仅模糊命中时保留人工确认入口而不强行关联
- **WHEN** MusicBrainz Label 检索返回多个同名/近似候选或仅存在模糊高分候选（无唯一归一化精确匹配）
- **THEN** 系统将厂牌解析状态标记为 `AMBIGUOUS` 且 `selectedMbid` 置空，持久化候选列表供用户在待回馈工作台人工点选或输入合法 Label MBID，绝不自动强制绑定

### Requirement: 发行日期规范化、地区证据校验与防编造约束
系统 SHALL 规范化无歧义的多种日期写法（`YYYY-MM-DD`、`YYYY/MM/DD`、`YYYY.MM.DD`、`YYYY年M月D日` 及 ISO 时间戳）并校验真实历法后传递至 Release Editor，且 MUST 不得在缺少可靠证据时编造日期、地区、媒介格式、条码或目录号，亦不得仅凭艺人/平台所属国家默认地区为 `JP` 或仅凭两地区上架断定为 `XW`。

#### Scenario: 非连字符合法日期准确传递至 Release Editor 事件字段
- **WHEN** 候选草稿携带 `2026/05/13` 或 `2026年5月13日` 等无歧义发行日期
- **THEN** 系统将其归一化为 `2026-05-13` 并在 Seeding 载荷中完整输出 `events.0.date.year=2026`、`events.0.date.month=5`、`events.0.date.day=13`

#### Scenario: 数字发行地区证据不足或跨国上架时给出人工确认警告而不盲判 JP 或 XW
- **WHEN** 一张 `Digital Media` 发行草稿仅凭日本平台/日本艺人被标为 `JP`（且同时含国际流媒体链接），或仅凭日本与美国两个地区的上架证据被标为 `XW`
- **THEN** 系统在提交前校验中明确发出需人工确认的 `WARNING` 提示发行范围证据不足或存在冲突，不自动认定为全球发行（`XW`）或日本独占（`JP`）

### Requirement: Recording 去重预检与严格版本隔离
系统 SHALL 在创建 Release 前对曲目执行有界预算的 MusicBrainz `/ws/2/recording` 只读去重预检，综合 Artist MBID、曲名、时长、ISRC、音频指纹及版本类型识别候选已有录音；系统 MUST 严格隔离原版、Live、Remix、Instrumental/Karaoke、Remaster、Acoustic 及节选版本，仅在经验证指纹或精确 ISRC 强证据匹配时自动绑定，其余候选保留人工审核入口。

#### Scenario: 严格区分不同录音版本绝不误复用已有 Recording
- **WHEN** 本地曲目为原版曲目而 MusicBrainz 同艺人同名录音为 `(Live)`、`(Remix)`、`-instrumental-` 或 `(Remastered)`（或 `video=true`），即便时长接近
- **THEN** Recording 去重预检直接拒收该候选，绝不自动绑定或推荐为同一录音

#### Scenario: 仅曲名与时长相近的先行配信录音保留人工审核而不自动强绑
- **WHEN** 本地曲目缺少 ISRC 与前置指纹命中，但 MusicBrainz 中存在同 Artist MBID、同名、同版本且时长在容差范围内的既有先行配信 Recording
- **THEN** 系统将该轨道标记为 `NEEDS_REVIEW` 并持久化候选 Recording 列表供人工审核确认，不自动写入 `mediums.x.track.y.recording`；用户显式确认后方可输出该 Recording MBID

### Requirement: Release 提交前统一校验与分级反馈
系统 SHALL 在生成 Seeding 载荷与工作台展示时执行统一的提交前校验，检查 Release/Release Group/Artist/Label/Recording 关联状态、URL 与 Relationship Type 合法性、日期/地区/类型/格式/条码合法性、曲目数/顺序/编号/时长完整性以及重复或错绑风险，并将结果严格区分为阻断性错误（`BLOCKING`）、人工确认警告（`WARNING`）与普通提示（`INFO`）。

#### Scenario: 存在阻断性错误时拦截 Seeding 并展示分级校验明细
- **WHEN** 草稿存在非法日历日期、非法国家码、重复或丢失的曲目编号、缺失必填标题/艺人或 Case A 已存在精确 Release 等阻断性问题
- **THEN** 提交前校验输出至少一条 `BLOCKING` 问题并置 `seedable=false`，阻止向 MusicBrainz Release Editor 发起预填提交，并在待回馈工作台清晰展示阻断原因、需人工确认的警告与普通提示

#### Scenario: 仅存在人工确认警告与普通提示时允许在提示下继续预填
- **WHEN** 草稿所有阻断性校验均通过，但存在未绑定厂牌 MBID、待审核 Recording 候选或数字发行地区待复核等 `WARNING` 与归一化 `INFO`
- **THEN** 提交前校验允许生成合法 Seeding 载荷（`seedable=true`），并同时返回完整的结构化分级校验报告供用户在工作台逐项复核后再打开 Release Editor
