# Spec Delta

## ADDED Requirements

### Requirement: 原生联网路径支持专用幕后补全提示词、完整碟片上下文与多轮分批补漏
当系统在原生模型联网（`native`）模式下执行幕后人员补全（包括已有 MusicBrainz Release 幕后补录与常规联网识别后的原生幕后定向补搜）时，系统 SHALL 使用专用的幕后人员提取系统提示词（不得复用专辑候选识别提示词），在请求上下文中完整传入各碟片标题、发行版本说明、每首曲目各自的署名艺人及当前发行地区偏好，并在首轮检索结束后仍存在缺失适用幕后角色的曲目时，按剩余缺失曲目在预算上限内执行多轮分批定向补漏；同时，系统 SHALL 根据目标曲目数动态放宽原生联网单次响应的输出 token 上限以兼顾推理 token 与长 JSON 输出。

#### Scenario: 附赠现场碟或原声碟按原曲归属补全词曲并严禁继承原版编曲
- **WHEN** 待补全发行版包含现场版、不插电版、翻唱或附赠精选碟（例如 Disc 2 标题为 `8TH ANNIVERSARY ACOUSTIC LIVE`）且各曲目存在与专辑主艺人不同的独立曲目艺人（例如 `Midnight Grand Orchestra`）
- **THEN** 系统在请求提示中传入碟片标题、每首曲目各自的署名艺人以及明确的版本规则：现场/不插电/翻唱曲目的作曲与作词遵循底层作品归属原曲作者，MUST 在找到原曲公开出处时将作者填入 `names` 并标注 `version_match="original_only"`（核验后记为 `probable`），而编曲（`arrangers`）仅在存在该演出版独立编曲出处时填写
- **AND** 系统要求优先检索偏好语种一手出处，若仅获外文/罗马音出处则 `names` 与引文原文保持一致以便通过原文核验，由后续人物级 MBID 解析通过官方别名对齐

#### Scenario: 多首曲目首轮漏检时按剩余缺失曲目分批多轮补漏并遵守中断保护
- **WHEN** 一张包含 9 首缺失曲目的专辑在原生模式首轮补全后仍有 6 首曲目缺少适用的作曲、作词或编曲
- **THEN** 系统仅收集仍缺失适用角色的曲目，按每批不超过固定曲目数（如 3~4 首）与配置允许的补漏轮次上限（`online.credits.maxFollowUpRounds`）发起定向原生补搜，每轮携带压缩后的已核验状态与剩余缺失清单，按只增不降策略合并核验结果
- **AND** 当所有适用曲目均已满足（含 `verified`、准入 `probable` 或 `conflict`）时提前早停；若运行中收到取消中断信号，立即停止后续批次并保留已完成轮次的有效成果

#### Scenario: 大曲目数专辑在原生联网模式下自动放宽输出 token 上限
- **WHEN** 系统在原生联网模式下执行包含大量曲目（例如 10~13 首合辑）的专辑识别或幕后人员补全，且基础配置 `llm.webSearch.maxTokens` 较低（如默认 `4000`）
- **THEN** 系统按曲目规模动态提升当次原生请求的输出 token 上限（不超过安全硬顶），避免推理模型的推理 token 与逐轨结构化证据 JSON 叠加触发输出截断

### Requirement: 专辑联网识别在候选未过门槛时保留可观测诊断并反馈次轮检索
当专辑联网识别解析出的候选因来源可信度门槛或引用池未匹配被过滤时，系统 SHALL 记录结构化的被拒诊断日志（包含候选标题、模型声明 `source_urls`、未命中引用池或分级不足明细），并在触发第 2 轮检索时将第 1 轮未达门槛的具体原因注入检索提示；当条目仍处于待确认且仅有线索或第 2 轮失败降级时，界面 SHALL 向用户呈现明确的状态说明而非静默隐藏。

#### Scenario: 首轮候选因来源不足被拒时记录诊断并指导次轮定向补搜权威来源
- **WHEN** 第 1 轮联网识别返回了候选对象，但其 `source_urls` 全部仅命中 `LOW` 来源或单个 `MEDIUM` 来源，未能满足正式候选门槛
- **THEN** 系统记录包含候选名与各 `source_urls` 匹配/分级明细的诊断日志
- **AND** 在发起第 2 轮检索时明确告知模型第 1 轮候选因缺少达标权威来源被拒，引导模型优先检索高可信平台、官方厂牌唱片页或两家以上独立权威媒体，并原样复制检索到的真实 URL

#### Scenario: 待确认条目展示次轮失败或门槛未达提示
- **WHEN** 某待确认条目第 1 轮未产出正式候选且第 2 轮搜索因网络/解析异常降级保留第 1 轮线索
- **THEN** 待确认详情界面在联网候选区向用户展示当前状态备注，不再仅在非待确认态才渲染处理备注

## MODIFIED Requirements

### Requirement: 原生联网搜索完整采集服务端来源池并规范化引用匹配
当系统使用 OpenAI `/v1/responses` 原生联网搜索时，系统 SHALL 请求并采集服务端真实检索与打开页面的来源 URL 池，并在去除追踪参数、无害展示参数与执行平台级同实体等价归一化后，与模型输出的 `source_urls` 及证据 URL 进行比对。

#### Scenario: 严格 JSON 模式下通过服务端来源池通过候选门槛
- **WHEN** 模型在 OpenAI `/v1/responses` 原生联网搜索中返回严格 JSON 导致 `content[].annotations` 为空，但服务端在 `web_search_call.action.sources` 或 `open_page`/`find_in_page` 动作中返回了真实检索 URL
- **THEN** 系统从 `web_search_call.action.sources`、动作 `url` 与 `annotations` 合并构建本轮真实引用池
- **AND** 与候选 `source_urls` 匹配成功的权威来源正常计入正式候选门槛，不因 `annotations` 为空而丢弃有效候选

#### Scenario: 自动剥离追踪参数完成引用匹配
- **WHEN** 原生联网响应返回的来源 URL 带有 `?utm_source=openai` 等追踪参数、尾斜杠差异、歌词站无害展示参数（如 `uta-net.com/song/<id>/?target=kashi`），或同平台跨地区/路径变体（如来源池为 `music.apple.com/us/album/tribute-to-khaos/6850084964` 而模型引用 `music.apple.com/jp/album/tribute-to-khaos/6850084964` 或 `music.apple.com/us/album/6850084964`）
- **THEN** 系统按规范化 URL 或已知平台同实体规范键完成等价匹配并关联到服务端真实证据项，不因跨区段、slug 省略或无害展示参数误拒真实来源
- **AND** 任何实体 ID 不匹配或未出现在服务端真实引用池中的捏造 URL MUST 仍被严格拒收，不计入正式候选来源或字段有效证据

#### Scenario: 端点不支持扩展参数时自动降级兼容
- **WHEN** 第三方 OpenAI `/v1/responses` 端点拒绝 `search_context_size` 或 `include` 字段并返回 HTTP 400
- **THEN** 系统自动移除不被支持的扩展参数重试一次
- **AND** 若仍失败才按既有故障转移策略切换下一个可用端点

### Requirement: 来源可信度表覆盖国际与东亚正版发行及权威音乐来源
系统 SHALL 在保持精确域名与真子域匹配防仿冒规则的前提下，将主流国际与东亚正版数字发行平台、音乐数据库、官方厂牌网站（`label_official`）、音乐零售、官方音乐媒体与通稿（`official_press_release`）及日文歌词库纳入统一维护的分层来源可信度注册表，并在联网识别提示词中向模型明确可信来源类别。

#### Scenario: 正版日系数字发行平台与厂牌媒体参与正式候选评估
- **WHEN** 联网识别检索到正版发行平台/数据库（如 `ototoy.jp`、`mora.jp`、`recochoku.jp`、`linkco.re`、`tunecore.co.jp`、`vocadb.net`、`tidal.com`、`deezer.com` 等）或官方厂牌站点（如 `sonymusic.co.jp`、`lantis.jp`、`avex.jp`、`universal-music.co.jp`、`toysfactory.co.jp`、`sacramusic.jp`、`hololivepro.com` 等），或两个及以上独立的权威音乐媒体/通稿/零售/歌词站（如 `prtimes.jp`、`natalie.mu`、`realsound.jp`、`skream.jp`、`e.usen.com`、`encore.usen.com`、`lisani.jp`、`billboard-japan.com`、`tower.jp`、`uta-net.com`、`utaten.com`）
- **THEN** 系统将正版发行平台、核心音乐数据库与官方厂牌站点统一判定为 `HIGH`，将权威音乐媒体、官媒通稿、主流零售与歌词站统一判定为 `MEDIUM`，并据此计算正式候选资格
- **AND** 仿冒域名（例如 `fake-ototoy.example.com`、`fake-sonymusic.co.jp.evil.org` 或 `not-vgmdb.net`）仍被精确判定为 `LOW`

### Requirement: 受控网页正文读取与安全降级提取
当联网幕后人员补全需要读取检索命中页面的完整正文时，系统 SHALL 通过受 SSRF 防护与体积限制的抓取器优先直连提取网页正文（兼容现代 YouTube 页面的简介结构），并在遭遇反爬拦截或空壳页面时按配置批量降级至外部提取器。

#### Scenario: 直连成功与反爬空壳批量降级
- **WHEN** 系统对高相关度候选页面执行正文读取，其中部分站点直连返回 HTTP 200 有效正文，另一些站点（如 `uta-net.com`、`youtube.com`）返回 403/429 或无正文 JS 空壳
- **THEN** 直连成功的页面直接完成编码识别与 HTML 正文清洗，不消耗外部提取额度
- **AND** 直连受阻且未返回 404 的页面在启用 `online.credits.allowTavilyExtract` 时按批次（每批最多 5 个 URL）降级调用 Tavily `/extract`

#### Scenario: 兼容现代 YouTube 页面多种简介结构完成直连提取
- **WHEN** 抓取器直连读取 YouTube 观看页（`youtube.com/watch?v=...` 或 `youtu.be/...`），页面首个 `videoDetails` 对象不含 `shortDescription`，而完整视频简介位于后续 `videoDetails` 或 `ytInitialData` 的 `attributedDescription.content` 中
- **THEN** 抓取器遍历有效 `videoDetails` 并在缺失 `shortDescription` 时回退提取 `attributedDescription.content` 及页面标题/频道名
- **AND** 抓取成功的结果可直接参与原文引文核验与官方频道判定

#### Scenario: 严格拦截私网 SSRF 与重定向越界
- **WHEN** 搜索引擎返回或页面 301/302 重定向指向环回地址、内网地址、云元数据地址或非 80/443 端口，或响应体超过安全上限（2 MB）
- **THEN** 系统立即中止该 URL 抓取并记录受阻状态
- **AND** 不向内网地址发起请求，也不因单个页面抓取失败中断整张专辑的联网搜索流程

### Requirement: 字段级五态确定性证据核验与版本角色防错护栏
系统 SHALL 对每首曲目的 `lyricists`、`composers`、`arrangers` 独立执行确定性代码级证据核验与状态计算（`verified`、`probable`、`conflict`、`not_found`、`not_searched`），不得仅凭模型主观置信度直接放行无证据、跨版本误继承或角色混淆的结果，同时保持空名单与证据列表的状态语义一致并对单字符串名单提供解析容错。

#### Scenario: 原文与来源池校验决定已核验与推测状态
- **WHEN** 某字段的提取结果引用了本会话实际抓取的完整页面，且原文引文与人名通过归一化校验、版本匹配为精确版本且无来源冲突
- **THEN** 系统将其状态计算为 `verified`
- **AND** 若仅命中搜索摘要未读全文、或非原版曲目的词/曲仅引用原曲证据（`original_only`），系统最高将其状态计算为 `probable`
- **AND** 若引用 URL 不在本会话真实检索/抓取池中，或完整正文中查无对应引文与人名，系统拒绝该无证据声称并将其降级为 `not_found`

#### Scenario: 解析单字符串名单并避免空名单与无说明裸证据并存
- **WHEN** 模型输出某角色的 `names` 为单个非空字符串（而非数组）且附带合法原文引文与来源 URL，或模型显式返回空 `names: []` 却附带了引文与 URL
- **THEN** 对单字符串 `names`，解析器将其规范化为单元素名单后正常进入全部确定性护栏核验
- **AND** 当字段最终无有效名单并被判定为 `not_found`（且非 `conflict`）时，若保留参考性证据则 MUST 附带明确原因说明（`notes`），不得呈现无任何原因说明、看似有效却与 `not_found` 矛盾的裸证据

#### Scenario: Remix 与特殊版本禁止继承原版编曲及混淆 Remixer
- **WHEN** 曲目标题或版本类型标识为 Remix、Latin、Acoustic、Live 等特殊版本，模型试图将原曲编曲人继承到该曲 `arrangers`，或将仅标注 `Remix:` / `Remixed by` / `Producer` / `Mix` 的人员填入 `arrangers`
- **THEN** 核验器 MUST 拦截该赋值并将该曲 `arrangers` 置空且状态标记为 `not_found`
- **AND** 允许在 `notes` 中保留 Remixer 等辅助说明供人工参考

#### Scenario: 伴奏曲目禁止写入作词人
- **WHEN** 曲目标题或版本类型明确标识为 `Instrumental`、`Off Vocal`、`Karaoke`、`伴奏` 或 `インスト`
- **THEN** 核验器 MUST 清空该曲联网提取的 `lyricists` 并将状态标记为 `not_found`

#### Scenario: 转载通稿去重与多源冲突保留候选
- **WHEN** 多个页面全文转载了高度重合的同一新闻通稿（5-gram 相似度达去重阈值）
- **THEN** 系统将其标注为转载副本，不计为独立多源佐证
- **AND** 当两个及以上独立可信来源对同一曲目的同一角色给出不一致的人名列表时，系统将该字段状态标记为 `conflict` 并在 `candidates` 中保留所有冲突候选及其来源 URL 与引文
