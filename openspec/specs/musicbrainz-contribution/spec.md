# musicbrainz-contribution Specification

## Purpose

规范 MusicBrainz 缺失专辑与版本的存在性预检分流、待回馈队列管理、合规 Release Editor Seeding 预填、Cover Art Archive 高画质封面上传引导、去所属括号的 Works 幕后人员补录参考、关联真实 Release 回填本地全套官方 MBID 及可选 AcoustID 声纹提交的可观测行为。

## Requirements

### Requirement: MusicBrainz 存在性预检与四类分流
系统 SHALL 支持对联网识别确认归档的专辑执行只读 MusicBrainz 存在性预检，按条码、目录号与「专辑名 + 艺人（优先使用已解析 Artist MBID）」结合曲目数和时长序列将目标专辑划分为四类结论：`EXISTING_RELEASE`（Case A）、`MISSING_EDITION`（Case B）、`MISSING_RELEASE_GROUP`（Case C）或 `NOT_ELIGIBLE`（Case D）。

#### Scenario: 条码或目录号精确命中已有 Release 时归为 Case A 并拦截重复上传
- **WHEN** 预检携带合法的 `barcode` 或 `catalogNumber` 向 MusicBrainz 检索到已有官方 Release，且该 Release 的曲目数与本地/候选曲目数一致、已匹配曲目时长差均在容差范围内
- **THEN** 系统将预检结论判定为 `EXISTING_RELEASE`（Case A），记录命中的 Release MBID、Release Group MBID 与外部链接
- **AND** 系统禁用「新建 Release（Seeding）」主操作，转而提示用户直接关联该已有 Release 并回填本地全套官方 MBID

#### Scenario: 标题与艺人命中已有 Release Group 且缺当前版本时归为 Case B
- **WHEN** 预检在 MusicBrainz 中检索到同名同艺人的已有 Release Group，但该 Release Group 下不存在与当前曲目数、时长序列、地区或版本信息精确匹配的 Release
- **THEN** 系统将预检结论判定为 `MISSING_EDITION`（Case B），记录候选既有 Release Group MBID 与摘要信息
- **AND** 允许用户以挂入该既有 Release Group 的方式发起 Release Editor Seeding，并允许在确认不对时切换为新建 Release Group

#### Scenario: MusicBrainz 未检索到对应专辑或版本时归为 Case C
- **WHEN** 按条码、目录号与「专辑名 + 艺人」依次向 MusicBrainz 检索均未发现匹配的 Release 或 Release Group
- **THEN** 系统将预检结论判定为 `MISSING_RELEASE_GROUP`（Case C），生成待回馈条目用于新建 Release Group 与 Release

#### Scenario: 非官方候选或本地覆盖不完整时归为 Case D 不自动建议上传
- **WHEN** 联网候选未标记为官方发行（`officialCandidate=false`）、无可靠一手来源 URL，或本地已归档曲目未完整覆盖候选曲目表且无法确认官方发行信息
- **THEN** 系统将预检结论判定为 `NOT_ELIGIBLE`（Case D），不自动在待回馈队列中创建待上传卡片

### Requirement: 待回馈 MusicBrainz 队列持久化与非阻塞生命周期管理
系统 SHALL 将待回馈条目原子持久化到数据目录并支持跨重启保留；联网归档成功后 MUST 以非阻塞方式触发预检与入队，且待回馈工作台 SHALL 支持列表筛选、状态统计、重新预检、字段微调、手动发起与忽略关闭。

#### Scenario: 联网确认归档完成后异步预检并持久化待回馈卡片
- **WHEN** `mb.contribution.enabled` 与 `mb.contribution.autoCheckAfterArchive` 均为 `true`，用户完成一次联网候选确认归档
- **THEN** 归档请求立即返回成功而不等待外部存在性预检完成
- **AND** 后台任务执行 MusicBrainz 存在性预检，在命中 Case A、Case B 或 Case C 时生成去重后的待回馈条目并原子落盘，服务重启后状态完整保留

#### Scenario: 缺封面拦截在补图或确认无封面完成后同样触发预检
- **WHEN** 联网确认因缺少封面转入「缺少封面」队列，随后用户在「缺少封面」页面补全封面或确认无封面完成最终落盘
- **THEN** 系统在最终落盘成功后同样非阻塞触发 MusicBrainz 存在性预检与入队（携带最终选定的高清封面线索）

#### Scenario: 待回馈工作台支持重新预检、忽略与手动发起
- **WHEN** 用户在待回馈工作台对条目点击「重新预检」或「忽略」，或在已确认的联网归档记录上手动发起「检查并回馈 MusicBrainz」
- **THEN** 「重新预检」立即按最新 MusicBrainz 数据刷新 Case 判定与已有 RG/Release 候选；「忽略」将条目置为 `DISMISSED` 并释放其暂存原图备份；手动发起可在自动入队关闭或此前被跳过时按需创建或刷新待回馈条目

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

### Requirement: Cover Art Archive 高画质原图保留与双模式上传引导
系统 SHALL 在联网归档选图与缺封面补图时为待回馈条目保留最高画质封面来源（公网原图 URL 或未压缩本地原图备份），并在绑定 Release MBID 后提供面向 `https://musicbrainz.org/release/<mbid>/add-cover-art` 的通用拖拽与 `x_seed` 双模式上传引导。

#### Scenario: 公网原图封面保留高清 URL 并生成兼容 x_seed 的上传链接
- **WHEN** 选定的封面来自公网来源（如 Apple Music/iTunes 封面可升级至高分辨率原图 URL 或权威站点原图 URL）且条目已绑定合法 Release MBID
- **THEN** 系统提供直达 `https://musicbrainz.org/release/<mbid>/add-cover-art` 且附带 `x_seed.origin`（自动避开单曲歌词页）、`x_seed.image.0.url`、`x_seed.image.0.types=[1]`（URL 编码为 `%5B1%5D`）参数的链接（兼容 ECAU 等社区脚本），同时提供建议 CAA Edit Note 文本一键复制与原图查看/下载

#### Scenario: 本地或上传封面保留未压缩原图备份并在终态自动清理
- **WHEN** 选定的封面来自本地目录图片、内嵌封面或用户本地上传（无公网原图 URL）
- **THEN** 系统在归档压缩 `1200px` 嵌图的同时额外保留一份未压缩原图备份供用户在待回馈工作台安全下载上传至 CAA
- **AND** 当条目被标记为 `COMPLETED`、`DISMISSED` 或清理过期数据时，系统自动删除该条目的本地原图备份文件且校验路径不得越界逃逸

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

### Requirement: 贴回 MusicBrainz Release 链接回填本地全套官方 MBID
当用户在待回馈条目（含 Case A 已有版本与 Case B/C 新建版本）提交真实 MusicBrainz Release URL 或 UUID 后，系统 SHALL 从 MusicBrainz 拉取该 Release 的权威完整元数据，校验曲目匹配后原位回填本地已归档音频文件的官方 MBID 与发行元数据，并保持处理记录与本地艺人缓存同步。

#### Scenario: 权威拉取并原位回填全套官方 MBID 且不破坏既有词曲编与监控血缘
- **WHEN** 用户提交有效的 `https://musicbrainz.org/release/<uuid>` 或纯 UUID，后端从 MusicBrainz 拉取该 Release（含 Release Group、Mediums、Tracks、Recordings、Artist Credits、Labels 与 Barcode），且每首本地已归档音频均通过曲序或时长容差安全匹配到唯一官方 Track
- **THEN** 系统按本地既有并发锁原位更新音频标签，写入真实的 `MUSICBRAINZ_ALBUMID`、`MUSICBRAINZ_RELEASEGROUPID`、`MUSICBRAINZ_TRACKID`、`MUSICBRAINZ_RELEASETRACKID`、`MUSICBRAINZ_ARTISTID`、`MUSICBRAINZ_RELEASEARTISTID` 及缺失的官方发行元数据（如目录号、厂牌、条码、发行国家、状态），且不覆盖或清空本地已有的有效作曲、作词、编曲标签与内嵌封面
- **AND** 系统原位更新 `processed_files` 中对应记录的 `recording_id` 与 `release_group_id`，保持原有监控目录 `file_path` 与 `target_file_path` 血缘不分裂，并将本次拉取到的真实艺人沉淀进本地艺人 MBID 缓存

#### Scenario: 非法 Release 链接、远端不存在或曲目时长失配时拒绝回填
- **WHEN** 用户提交格式非法的 Release 链接/UUID、MusicBrainz 返回 404 不存在，或官方 Release 曲目数/时长与本地已归档音频文件存在明显失配且无法安全一一对应
- **THEN** 接口返回 HTTP `400` 或 `404` 及明确错误码，绝不修改任何本地音频文件或 `processed_files` 记录

#### Scenario: Case A 直接关联已有 Release 完成回填无需新建
- **WHEN** 存在性预检命中 Case A（`EXISTING_RELEASE`），用户点击「关联此 Release 并回填本地标签」
- **THEN** 系统直接使用预检命中的真实 Release MBID 执行权威拉取与本地全套 MBID 回填，无需打开 `/release/add`

### Requirement: 可选 AcoustID 声纹提交闭环
系统 SHALL 支持在配置 `acoustid.userApiKey` 且条目已绑定官方 Release 与曲目 Recording MBID 时，按需计算本地已归档音频的 Chromaprint 声纹并通过 AcoustID `/v2/submit` 接口提交，完成「新专辑反哺声纹库」的生态闭环。

#### Scenario: 配置用户密钥后一键批量提交 Chromaprint 声纹与 Recording MBID
- **WHEN** 已配置合法的 `acoustid.apiKey`（应用密钥）与 `acoustid.userApiKey`（用户提交密钥），且待回馈条目已完成 Release 回填并具备本地已归档音频与对应的官方 Recording MBID
- **THEN** 用户点击「提交声纹到 AcoustID」后，系统使用 `fpcalc` 提取各曲目时长与 Chromaprint 声纹，向 `https://api.acoustid.org/v2/submit` 提交 `client`、`user`、`duration.#`、`fingerprint.#`、`mbid.#`
- **AND** 提交成功后记录提交时间与曲目数并避免重复盲提；提交失败时返回明确错误原因且不影响已完成的本地 MBID 回填结果

#### Scenario: 缺少用户密钥或未绑定 Recording MBID 时拒绝提交
- **WHEN** 未配置 `acoustid.userApiKey`，或条目尚未完成官方 Release 关联与 Recording MBID 匹配
- **THEN** 系统拒绝发起 AcoustID `/v2/submit` 请求并返回明确的前置条件错误码，前端展示清晰的配置引导提示

### Requirement: 回馈闭环支持热更新配置与待初始化安全守卫
系统 SHALL 通过配置文件、配置 HTTP API 与 Web 设置页提供支持热更新的 `mb.contribution.enabled`、`mb.contribution.autoCheckAfterArchive` 与 `acoustid.userApiKey` 配置项，且待回馈 API 在系统处于待初始化模式时 MUST 受统一热装配守卫保护。

#### Scenario: 热更新关闭回馈功能或自动预检开关后立即生效
- **WHEN** 运行期间通过配置 API 或设置页将 `mb.contribution.enabled` 或 `mb.contribution.autoCheckAfterArchive` 设为 `false`
- **THEN** 新的联网归档不再自动触发存在性预检与入队；当 `mb.contribution.enabled` 为 `false` 且无遗留待处理条目时，侧栏自动隐藏回馈入口（若有遗留待处理条目仍保留入口以便处置）

#### Scenario: 配置 API 对 acoustid.userApiKey 脱敏掩码并支持安全留空或清空
- **WHEN** 前端读取 `/api/config` 或提交配置更新，且 `acoustid.userApiKey` 已配置
- **THEN** `GET /api/config` 对 `acoustid.userApiKey` 返回掩码状态而非明文；`POST /api/config` 提交掩码占位符时保留原值、提交显式清空动作时清除密钥，且 `acoustid.userApiKey` 绝不写入普通运行日志或前端响应明文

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
当后台队列对已有 MusicBrainz Release 执行幕后人员补全时，系统 SHALL 先实时拉取该 Release 在 MusicBrainz 远端的最新关系作为跳过基线，完整透传该 Release 的版本备注、各碟片媒介标题与每首曲目的独立署名艺人，将已归档本地音频中既有的词曲编作为未核验检索线索提供给 LLM 联网检索（兼容 Tavily 与 Native 模式及多轮分批补漏），执行确定性五态证据核验，并对联网结果与本地线索涉及的全部创作者执行人物级 MusicBrainz Artist MBID 三层解析与 LLM 同名消歧。

#### Scenario: 本地已有词曲编作为检索线索核查公网出处而非跳过搜索
- **WHEN** 某首已归档歌曲在 MusicBrainz 远端缺少编曲关系，但本地音频文件标签已包含编曲人姓名
- **THEN** 补全任务 MUST NOT 因为本地已有编曲标签而跳过编曲联网检索，而是将该本地姓名作为未核验线索注入联网检索提示，寻找公开一手来源URL与原文引文并执行五态核验
- **AND** 无论联网是否找到公网出处，系统均对联网提取与本地线索涉及的创作者执行人物级 Artist MBID 解析（含本地缓存、网页外链回查与 MusicBrainz 搜索 + LLM 同名消歧）
- **AND** 若联网未找到该角色的公开证据，系统不得将本地线索标记为 `verified`，而是作为「本地线索」保留在卡片中供人工决定是否采纳

#### Scenario: 透传多碟媒介标题与独立单曲艺人供联网检索准确区分版本与作者
- **WHEN** 目标 MusicBrainz Release 包含带标题的附赠碟（例如 Disc 2 标题为 `8TH ANNIVERSARY ACOUSTIC LIVE`）或包含与专辑主艺人不同的单曲署名艺人（例如 `Midnight Grand Orchestra`）
- **THEN** 补全流程将 Release 版本备注、对应碟片标题与每首缺失曲目各自的署名艺人一并传递给联网检索与版本判定逻辑
- **AND** 现场/不插电附赠碟中的曲目可据此按原曲出处补全作曲与作词（`probable`）同时阻断原版编曲误继承，独立合作曲目可按真实单曲艺人定位公网出处

#### Scenario: MusicBrainz 远端已存在的关系作为只读基线不重复搜索
- **WHEN** 某首曲目在实时拉取的 MusicBrainz Release 关系中已包含作曲人，但仍缺少作词人与编曲人
- **THEN** 补全任务将远端已有作曲人记录为只读基线并跳过对作曲的联网检索，仅针对仍缺失的作词与编曲角色执行检索与核验

#### Scenario: 兼容 Tavily 与 Native 联网模式并遵守五态核验与中断保护
- **WHEN** 系统配置的联网搜索模式为 `tavily` 或 `native`，且补全任务运行过程中遇到来源冲突、伴奏曲目、Remix 版本、多曲目分批补漏或用户取消中断信号
- **THEN** 两种模式均按既有确定性核验护栏计算字段状态（`verified`、`probable`、`conflict`、`not_found`、`not_searched`）、拦截非原版编曲误继承与伴奏作词，并在收到取消信号时及时中止且不丢弃已完成阶段的有效数据

### Requirement: 已有 Release 幕后人员补录工作台支持核对微调与解耦的本地写回
对于 `CREDITS_ENRICHMENT` 类型条目，回馈工作台 SHALL 隐藏新建 Release、贴链接、封面上传与 AcoustID 提交步骤，聚焦提供逐轨幕后人员与人物级 Artist MBID 的核对编辑能力（含字段级核验备注与被拦截/参考证据的清晰区分），以及与回传 MusicBrainz 相互独立的一键原位写回本地音频标签操作。

#### Scenario: 工作台对照展示多源信息并支持保存人工微调与 MBID 覆盖
- **WHEN** 用户在回馈工作台打开一张 `CREDITS_ENRICHMENT` 卡片
- **THEN** 界面逐轨展示 MusicBrainz 远端已有人员（只读参考）、本地音频既有线索（支持一键采纳）、联网核验结果（含状态徽章、可点击出处 URL、原文引文、核验/拦截备注 `notes` 及冲突候选一键点选）以及手动编辑输入
- **AND** 当某字段状态为 `not_found` 但仍附带参考证据或拦截说明时，界面清晰标注其参考/拦截原因而非仅呈现空白状态徽章的裸引文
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
