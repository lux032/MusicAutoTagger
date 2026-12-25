# Tasks

## 1. 统一来源可信度注册表与平台级 URL 归一化

- [x] 1.1 在 `WebSearchClient.SourceReliability` 中统一域名注册表：抽出厂牌官网（`label_official`）与权威音乐媒体/通稿（`official_press_release`）常量，将厂牌官网及补齐的主流正版平台纳入 `HIGH_TRUST`，将全部权威官媒通稿纳入 `MEDIUM_TRUST`，令 `of(domain)` 与 `classifySourceType(url, artistHint)` 共享同一数据源并保持精确/真子域防仿冒检查；补充 `WebSearchClientReliabilityAndUrlTest` 用例覆盖 `sonymusic.co.jp`、`avex.jp`、`skream.jp`、`e.usen.com`、`lisani.jp` 及仿冒域名拦截，运行 `mvn -Dtest=WebSearchClientReliabilityAndUrlTest test` 验证通过
- [x] 1.2 扩展 `WebSearchClient.canonicalizeUrl()` 与 `platformEntityKey()`：对已知歌词站剥离无害展示参数（如 `uta-net.com` 的 `target=kashi`），对 Apple Music / Spotify / OTOTOY / Mora / Discogs / VGMdb / VocaDB / YouTube 提取平台级同实体规范键；在 `WebSearchClientReliabilityAndUrlTest` 中增加跨区 Apple Music（`/us/` vs `/jp/` 与无 slug）、Uta-Net `?target=kashi`、YouTube 短链与非同 ID 不误匹配的单元测试并运行验证通过

## 2. 专辑联网识别门槛匹配、诊断反馈与动态输出预算

- [x] 2.1 在 `OnlineIdentificationService` 中接入平台级 `platformEntityKey` 二级引用池查找（严格绑定到服务端真实池内证据，不放行未入池或不同 ID 的 URL），在 `SYSTEM` 提示词明示可信来源分级与原样复制高可信 URL 的要求，在 `parse()` / `parseCandidate()` 记录被拒候选诊断日志并向第 2 轮 `secondPrompt` 注入第 1 轮候选被拒原因；补充单元测试验证 Apple Music 跨区引用、索尼厂牌官网 `HIGH` 准入与次轮拒因提示并运行 `mvn -Dtest=OnlineIdentificationServiceCreditsAndRegionTest test` 通过
- [x] 2.2 在 `WebSearchClient` / `NativeWebSearchClient` 增加可选 `maxOutputTokensOverride` 支持，使原生模式在专辑识别与幕后补全遇到大曲目数专辑时按曲目数动态提升 `max_output_tokens`（预留推理 token 空间并受安全硬顶约束）；补充 `NativeWebSearchClientTest` 用例验证动态 `max_output_tokens` 生效及基础配置兼容并运行 `mvn -Dtest=NativeWebSearchClientTest test` 通过
- [x] 2.3 在 `review.html` 的 `renderOnline()` 中，当待确认条目无正式候选但存在 `resolutionNote`（如第 2 轮搜索降级保留首轮线索）时展示明确状态说明，同步检查中英文文案键并确认不破坏已确认/已驳回态的 `renderResolution()` 展示

## 3. 原生模式幕后人员补全增强与多碟/单曲上下文透传

- [x] 3.1 为 `ReviewItem.OnlineTrack` 增加可空 `mediumTitle` 字段，在 `MusicBrainzCreditsEnrichmentService` 构造 `syntheticCandidate` 时回填 Release 的 `disambiguation`（`edition`）、每首曲目所属碟片的 `medTitle` 与完整单曲艺人；补充单元测试验证多碟现场附赠碟（如 `8TH ANNIVERSARY ACOUSTIC LIVE`）与独立单曲艺人（如 `Midnight Grand Orchestra`）完整透传
- [x] 3.2 在 `OnlineIdentificationService` 中拆分原生幕后补全专用 `NATIVE_CREDITS_SYSTEM`（不再复用专辑识别 `SYSTEM`），重构 `buildNativeCreditsFollowUpPrompt()`（传入碟片标题、版本备注、每首曲目独立艺人、发行地区偏好、Live/Acoustic 原曲词曲填入 `names` + `version_match="original_only"` 规则以及优先偏好语种出处/引文与人名同语种规则），并同步补齐 `TrackCreditEnrichmentService` 的碟片标题与 Live/Acoustic 原曲词曲提示；补充单元测试覆盖新提示词内容并运行验证通过
- [x] 3.3 在 `OnlineIdentificationService.enrichCreditsForKnownRelease()`（及原生常规识别后的定向补搜入口）实现 Native 路径多轮分批补漏：首轮整专检索后若仍有曲目缺失适用角色，按每批最多 4 首缺失曲目与 `online.credits.maxFollowUpRounds` / `online.credits.maxSearchCalls` 双上限发起单曲聚焦补搜，按 `CreditEvidenceVerifier.mergeFieldResults()` 只增不降合并并持续上报已映射阶段进度（`CREDITS_GAP_FILL` / `CREDITS_NATIVE_SEARCH` / `CREDITS_VERIFYING`），满足即早停且严格响应 `Thread.isInterrupted()`；补充多轮分批补漏、早停与取消中断单元测试并运行验证通过

## 4. 核验器、YouTube 正文抓取与回馈工作台展示修复

- [x] 4.1 修复 `WebPageFetcher.extractYouTubeDescription()`：遍历全部 `"videoDetails":{` 寻找有效 `shortDescription`，缺失时回退提取现代页面 `ytInitialData` 中的 `attributedDescription.content` 及标题/频道名（`YT_TITLE` / `YT_CHANNEL`）；补充 `WebPageFetcherTest` 覆盖多 `videoDetails` 无 `shortDescription` + `attributedDescription` 结构与官方频道校验，运行 `mvn -Dtest=WebPageFetcherTest test` 验证通过
- [x] 4.2 加固 `CreditEvidenceVerifier`：接入 `platformEntityKey` 二级来源池查找；令 `parseFieldResult()` 兼容单字符串 `names` 容错；当 `names.isEmpty()` 判为 `NOT_FOUND` 且保留参考性 `keptEvidence` 时自动填充明确 `notes` 说明；补充 `CreditEvidenceVerifierTest` 回归测试并运行 `mvn -Dtest=CreditEvidenceVerifierTest test` 验证通过
- [x] 4.3 更新 `contributions.html` 与 `messages_zh_CN.properties` / `messages_en_US.properties`：在 `renderCreditsRoleEditor()` 中渲染 `of.notes`，并对 `of.status === 'NOT_FOUND'` 但携带 `evidence` 的情形渲染明确的参考/拦截状态标签与说明，消除空输入框下挂无标裸引文的视觉矛盾；检查前端无语法错误且回馈工作台静态文案键中英完整对齐

## 5. 全量验证

- [x] 5.1 运行完整后端测试套件与 OpenSpec 变更校验（`mvn test` 与 `openspec validate harden-online-search-and-native-credits`），确认所有既有与新增测试全部通过且无回归

## Workflow follow-up

- 实施完成后运行 `openspec verify` 核验代码与变更规格一致性。
- 评审通过后归档变更并同步主规格。
