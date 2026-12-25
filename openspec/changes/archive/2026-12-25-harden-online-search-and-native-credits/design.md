# Design

## Context

动机与问题现象见 [proposal.md](./proposal.md)。当前系统中：
- 联网搜索与幕后补全同时存在两条引擎路径：`TavilyWebSearchClient + TrackCreditEnrichmentService` 与 `NativeWebSearchClient + OnlineIdentificationService` 原生路径。
- `WebSearchClient.SourceReliability` 内部同时维护了 `HIGH_TRUST` / `MEDIUM_TRUST` 列表（用于专辑候选门槛 `high >= 1 || mediumDomains >= 2`）以及 `classifySourceType()` 的 `label_official` / `official_press_release` 列表（用于幕后人员权威分级与抓取打分），两套清单长期各自演进导致厂牌官网与多家音乐官媒在专辑门槛中被判为 `LOW`。
- 原生模式在 `OnlineIdentificationService.enrichCreditsForKnownRelease` 中仅执行一次 `client.search(SYSTEM, prompt)`，复用专辑识别 `SYSTEM`、缺少碟片标题与单曲艺人、没有补漏循环，且 `NativeWebSearchClient` 固定使用 `config.getLlmWebSearchMaxTokens()`（默认 4000），在 OpenAI `/v1/responses` 下还需扣除 reasoning tokens。
- `WebPageFetcher.extractYouTubeDescription()` 仅匹配首个 `"videoDetails":{` 并读取 `"shortDescription"`，而现代 YouTube 网页 HTML 中视频简介已迁移至 `ytInitialData` 的 `"attributedDescription":{"content":...}`。

## Goals / Non-Goals

**Goals:**
- 统一来源域名分级注册表，确保官方厂牌（`HIGH`）与权威音乐媒体/通稿（`MEDIUM`）在专辑识别门槛与幕后核验中保持一致，同时严格保留防仿冒精确/真子域校验。
- 解决同平台跨区域/展示参数 URL 差异导致的引用池误拒（如 Apple Music `/us/` vs `/jp/`、Uta-Net `?target=kashi`），但不放宽对未入池/捏造 URL 的零容忍拦截。
- 让原生模式幕后人员补全达到与 Tavily 路径相当的多曲目覆盖能力：专用系统提示词、完整碟片与单曲艺人上下文、明确的 Live/Acoustic 原曲词曲规则、多轮分批补漏、动态 `max_output_tokens`。
- 修复 YouTube 简介抓取、`CreditEvidenceVerifier` 单字符串容错与空名单证据语义一致性，以及前端诊断与 `notes` 可观测性。

**Non-Goals:**
- 不在本次引入跨 Release 搜索与复用 MusicBrainz 既有 Work 的机制及 `mb-works-helper.user.js` 联动（留待后续独立 change）。
- 不新增外部依赖或改变 SQLite/MySQL/文件存储的表结构；新增的 `OnlineTrack.mediumTitle` 为可空向后兼容 JSON 字段。
- 不放松防幻觉护栏（绝不回退为接受未入池 URL 或绕过 `allNamesFoundInText` 校验）。

## Decisions

### 1. 统一 `SourceReliability` 域名注册表与分层规则
- **方案**：在 `WebSearchClient.SourceReliability` 中将域名按语义组抽出私有不可变集合：
  - `MUSIC_DATABASES`（`musicbrainz.org`, `discogs.com`, `vgmdb.net`, `vocadb.net` 等核心库）+ `DIGITAL_STORE_HIGH`（`spotify.com`, `music.apple.com`, `bandcamp.com`, `ototoy.jp`, `mora.jp`, `recochoku.jp`, `linkco.re`, `tunecore.co.jp`, `qobuz.com`, `e-onkyo.com`, `tidal.com`, `deezer.com`, `music.line.me`, `kkbox.com`）+ `LABEL_OFFICIAL_DOMAINS`（复用原 `classifySourceType` 内的 `sonymusic.co.jp`, `lantis.jp`, `toysfactory.co.jp`, `kingrecords.co.jp`, `jvcmusic.co.jp`, `ponycanyon.co.jp`, `avex.jp`, `universal-music.co.jp`, `wmg.jp`, `columbia.jp`, `sacramusic.jp`, `aniplex.co.jp`, `bushiroad-music.com`, `hololivepro.com`, `nijisanji.jp`, `kamitsubaki.jp`, `asobisystem.com`, `bravegroup.co.jp`, `rkmusic.jp`, `stardustrecords.jp`, `bandainamcomusiclive.co.jp` 等）→ 共同构成 `HIGH_TRUST`。
  - `OFFICIAL_PRESS_DOMAINS`（复用 `classifySourceType` 内的 `prtimes.jp`, `natalie.mu`, `barks.jp`, `realsound.jp`, `skream.jp`, `lisani.jp`, `spice.eplus.jp`, `encore.usen.com`, `e.usen.com`, `cinra.net`, `rockinon.com`, `thefirsttimes.jp`, `musicvoice.jp`, `oricon.co.jp`, `billboard-japan.com`, `kai-you.net`, `animeanime.jp`, `famitsu.com`, `4gamer.net`, `dengekionline.com`, `panora.tokyo`, `moguravr.com`）+ 既有主流零售/百科/歌词站（`wikipedia.org`, `amazon.*`, `last.fm`, `allmusic.com`, `rateyourmusic.com`, `tower.jp`, `hmv.co.jp`, `cdjapan.co.jp`, `uta-net.com`, `utaten.com`, `lyrical-nonsense.com`, `genius.com`）→ 共同构成 `MEDIUM_TRUST`。
- **理由**：`of(domain)` 与 `classifySourceType(url, artistHint)` 共享同一数据源，彻底消除“幕后核验认为是权威厂牌/通稿、专辑识别却当成 LOW 丢弃”的分裂；同时全部通过既有 `matches(domain, registry)`（精确匹配或 `.domain` 真子域匹配），保持防仿冒安全边界。
- **替代方案**：曾考虑让 `label_official` 仅算 `MEDIUM`（需配另一媒体），但对于新发行 1~2 天的日系专辑（如《Tribute to Khaos》），唱片公司官网 discography 页本身就是最权威一手数据源，应与数字商店同级为 `HIGH`。

### 2. 平台级同实体等价匹配与无害展示参数清理
- **方案**：
  - 在 `WebSearchClient.canonicalizeUrl()` 中新增针对已知站点的无害展示参数剥离（例如 `uta-net.com` 的 `target` 参数如 `?target=kashi`），保留其他站点有语义的查询参数（如 YouTube `v=`）。
  - 在 `WebSearchClient` 新增静态辅助方法 `platformEntityKey(String rawUrl)`，仅对具有确定稳定实体 ID 的主流平台提取规范键：
    - Apple Music / iTunes 专辑：`apple:album:<numericId>`（忽略 `/us/` vs `/jp/` 与 URL slug，匹配 `music.apple.com/(?:[a-z]{2}/)?album/(?:[^/]+/)?(?:id)?(\d+)`）
    - Spotify 专辑：`spotify:album:<id>`（忽略 `/intl-xx/`）
    - OTOTOY：`ototoy:p:<id>`；Mora：`mora:package:<id1>/<id2>`；Discogs：`discogs:release:<id>`；VGMdb：`vgmdb:album:<id>`；VocaDB：`vocadb:album:<id>`；YouTube：`youtube:video:<id>`（兼容 `youtube.com/watch?v=` 与 `youtu.be/`）。
  - `OnlineIdentificationService.parseCandidate()` 与 `CreditEvidenceVerifier.verifyRole()` 在引用池查找时先查精确 `canonicalizeUrl`，未命中时再查 `platformEntityKey` 二级索引，命中后绑定到**服务端真实池里的对应 `Citation`/`OnlineEvidence`（保留真实落地 URL）**。
- **理由**：解决模型在 JP 偏好下把 `/us/album/.../6850084964` 改写成 `/jp/album/.../6850084964` 或省略 slug、或改写 `youtu.be/` 与 `youtube.com/watch?v=` 导致的误杀，同时严格校验平台实体 ID 完全一致，捏造 ID 或未入池页面仍 100% 被拦截。

### 3. 专辑识别提示词透明化、被拒诊断与次轮反馈
- **方案**：
  - 在 `OnlineIdentificationService.SYSTEM` 中补充一行简明的可信来源指引（指明 MusicBrainz / Discogs / VGMdb / Apple Music / Spotify / OTOTOY / Mora / 官方厂牌官网为 HIGH，主流音乐媒体/通稿/零售/歌词站为 MEDIUM，强调必须原样复制已检索到的高可信 URL 到 `source_urls`）。
  - 在 `Parsed` 中增加 `List<String> rejectionSummaries`（仅用于日志与第 2 轮 prompt，不改变持久化字段结构）：每当 `parseCandidate()` 判定 `!c.isOfficialCandidate()` 时记录 `log.info(...)` 与简短诊断摘要（候选名、总 `source_urls` 数、入池匹配数、`HIGH`/`MEDIUM` 计数、未入池或 LOW 域名示例）。
  - 第 2 轮 `secondPrompt` 附带 `FIRST ROUND REJECTION REASONS`（若第 1 轮有被拒候选），明确告知原因并引导优先检索/引用达标来源。
  - 前端 `review.html` 的 `renderOnline()` 在 `list.length === 0 && item.resolutionNote` 时展示一行简洁的诊断提示（例如次轮降级说明），不破坏既有非待确认态 `renderResolution()` 布局。

### 4. Native 幕后人员补全：专用提示词、完整上下文、分批多轮补漏与动态 `max_output_tokens`
- **架构流转**：
  1. **上下文完整透传**：
     - `ReviewItem.OnlineTrack` 新增可选 `mediumTitle` 字段（`String`，向后兼容），`MusicBrainzCreditsEnrichmentService` 从 `ReleaseDetail.media()` 为每首曲目回填所在碟片的 `medTitle`（如 `8TH ANNIVERSARY ACOUSTIC LIVE`），并在 `syntheticCandidate.edition` 缺失时回填 `detail.disambiguation()`（如 `完全生産限定盤`）。
     - `OnlineIdentificationService.buildNativeCreditsFollowUpPrompt()` 改为输出：专辑名、发行版本/备注、专辑艺人、发行日期、发行地区偏好（复用 `appendRegionPreference` 精简规则）、逐轨 `disc` + `disc_title` + `track` + `title` + **`artist`**（当单曲艺人非空时始终显式输出，覆盖 `Midnight Grand Orchestra` 场景）+ `already_in_musicbrainz` + `unverified_local_hints`。
     - 同步更新 `TrackCreditEnrichmentService` 的 `runExtractionAndVerify()` 提示，也透传 `disc_title` 与 Live/Acoustic 原曲词曲规则，保持 Tavily 与 Native 两条路径语义一致。
  2. **专用 `CREDITS_SYSTEM` 提示词**：
     - 独立出 `NATIVE_CREDITS_SYSTEM`，移除专辑识别中的“最多 5 个候选 / HIGH-MEDIUM 来源门槛”等无关噪声，聚焦：
       - 明确 **Live / Acoustic / Unplugged / Cover / Bonus Disc** 规则：作曲（`composers`）与作词（`lyricists`）属于底层歌曲作品（Work），找到原曲公网权威出处时 MUST 填入 `names` 并标 `version_match="original_only"`；严禁因是现场/不插电版就把 `names` 留空同时只塞 `evidence`；仅编曲（`arrangers`）在非原版曲目上要求 `exact_version`。
       - 明确 **语种与引文一致规则**：优先检索偏好语种（如 JP）一手出处（官网、YouTube 日文简介、Uta-Net/UtaTen、日文维基、音乐官媒），使 `names` 与 `quote` 同语种；若某曲仅找到英文/罗马音出处，`names` 按引文原文填写（避免被 `allNamesFoundInText` 误杀），由下游 `OnlineEntityMbidResolver` 负责官方实体与日文名对齐。
  3. **多轮分批补漏循环（Native 专用）**：
     - 在 `OnlineIdentificationService.enrichCreditsForKnownRelease()` 的 Native 分支（以及单轮专辑识别后的原生定向补搜）中：
       - **首轮**：按整张专辑发 1 次定向检索（对常规原创专辑 1 轮即可一网打尽）。
       - **补漏轮**：若首轮后仍有缺失适用角色的曲目（判定逻辑复用与 `TrackCreditEnrichmentService` 一致的 `isTrackRoleSatisfied`：排除 MB 已有、伴奏作词、特殊版本编曲），且 `round < maxFollowUpRounds`（复用 `config.getOnlineCreditsMaxFollowUpRounds()`，默认 2，最小生效 1 当大于 0）：
         - 将剩余缺失曲目按 **每批最多 4 首** 切分（每轮最多覆盖剩余缺失曲目，每批上限受总调用预算 `Math.max(2, config.getOnlineCreditsMaxSearchCalls())` 与 `Thread.isInterrupted()` 保护），针对该批曲目构造**单曲聚焦补漏 prompt**（携带已核验状态摘要与待查曲目列表，明确指示按「单曲艺人 + 曲名」逐首检索原曲/该版词曲编），按 `CreditEvidenceVerifier.mergeFieldResults()` 只增不降合并进目标曲目，并持续累积 `citationPool` 与 `fetchedPages`。
         - 进度回调继续使用已有已映射阶段码（`CREDITS_ALBUM_SEARCH` → `CREDITS_GAP_FILL` → `CREDITS_NATIVE_SEARCH` / `CREDITS_NATIVE_RETRY` → `CREDITS_VERIFYING`），前端无需新增未映射阶段码。
  4. **动态 `max_output_tokens`**：
     - 在 `WebSearchClient` / `NativeWebSearchClient` 提供带 `maxOutputTokensOverride`（或重载方法）的调用入口：
       - 专辑识别：`Math.max(configuredMax, Math.min(16384, 3000 + fileCount * 450))`（如 13 首合辑约 8850 tokens，远超默认 4000，留足 reasoning + 13 轨 JSON 空间）；
       - 幕后补全：`Math.max(configuredMax, Math.min(16384, 2500 + batchTrackCount * 650))`；
       - 始终受限于安全硬顶 `16384`（且不小于用户显式配置的更大值，上限仍受 32000 约束）。
- **替代方案**：曾考虑让 Native 首轮就按单曲逐首并发调用，但对常规同作者原创专辑会白白放大 API 调用次数与延迟；采用「首轮整专 + 剩余缺失曲目 3~4 首/批定向补漏」兼顾常规专辑延迟与多曲风合辑/附赠碟召回率。

### 5. `WebPageFetcher` YouTube 简介修复与 `CreditEvidenceVerifier` / UI 一致性
- **`WebPageFetcher.extractYouTubeDescription()`**：
  - 将 `if (!m.find())` 改为 `while (m.find())` 遍历全部 `"videoDetails":{` 匹配，找到首个含非空 `shortDescription` 的对象；
  - 若所有 `videoDetails` 均无 `shortDescription`（如现代 YouTube 未登录 watch 页），回退匹配 `"attributedDescription"\s*:\s*\{` 提取其 `"content"` 字段，同时从页面 `<title>` / `og:title` / `"ownerChannelName"` / `"author"` 提取 `YT_TITLE` 与 `YT_CHANNEL`，使 `CreditEvidenceVerifier.isAuthoritativeEvidence()` 对官方频道的校验重新生效。
- **`CreditEvidenceVerifier` 与 `contributions.html`**：
  - `parseFieldResult()` 中 `jsonStrList(o, "names")` 兼容单个 JSON 字符串值（如 `"names": "星街すいせい"` 包装为 `["星街すいせい"]`）。
  - `verifyRole()` 中当 `names.isEmpty()` 导致 `status = NOT_FOUND` 时：若 `keptEvidence` 非空且 `notes` 为空，自动写入明确说明（如 `"检索到相关参考引文但未产出可核验的该版本创作者名单"`），避免出现无说明的矛盾态；在 `contributions.html` 的 `renderCreditsRoleEditor()` 中：
    - 当 `of.status === 'NOT_FOUND'` 且 `of.evidence` 非空时，渲染明确的中性标签（如 `参考线索（未自动采纳）`）以及 `of.notes`，不再渲染空徽章 + 裸引文；
    - 只要 `of.notes` 非空，在角色卡片底部以柔和说明文字展示 `of.notes`。

## Risks / Trade-offs

- **Native 多轮分批补漏增加请求耗时与 Token 消耗** → 通过「首轮整专 + 仅对剩余缺失曲目分批（每批 4 首）+ 受 `maxFollowUpRounds` 与 `maxSearchCalls` 双上限约束 + 全部满足即早停 + 每批检查 `Thread.isInterrupted()`」严格封顶，且仅在常规首轮未找齐时触发。
- **将 `label_official` 纳入 `HIGH` 可能让厂牌新闻列表页/首页通过来源门槛** → 保持精确/真子域防仿冒检查，且专辑识别仍要求逐曲匹配覆盖率与人工确认（联网搜索永不自动归档），风险极低且可控。
- **平台同实体 URL 等价匹配误匹配不同专辑** → 仅对具备全局唯一数字/字母 ID 的明确平台路径模式（Apple Music album ID、Spotify album ID、OTOTOY p ID、Mora package ID、Discogs release ID、VGMdb/VocaDB album ID、YouTube video ID）提取实体键，其他任意 URL 仍强制精确 `canonicalizeUrl` 比对。
- **YouTube 页面结构继续演进导致回退解析再次失效** → `attributedDescription` 提取同样采用有界括号平衡扫描与异常收敛，单页提取失败时仍安全回落到 `js_shell_or_bot_gate`（Tavily 路径可继续走 `/extract`，Native 路径回落到服务端来源池校验）。
