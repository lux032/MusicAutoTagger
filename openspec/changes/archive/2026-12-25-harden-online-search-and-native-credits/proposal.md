# Proposal

## Why

线上实际案例暴露了联网识别与原生模型（OpenAI `/v1/responses`）幕后人员补全链路中的多处系统性盲区：
1. **高热度新专辑搜到官网却 0 正式候选**（如《Tribute to Khaos》2026-12-23 发行）：检索池已包含 `music.apple.com/us/...`、索尼音乐官方唱片页 `sonymusic.co.jp/artist/.../discography/...`、`skream.jp`、`e.usen.com`、`utaten.com` 等一手权威页面，但 `SourceReliability.of()` 未与 `classifySourceType()` 对齐，将所有厂牌官网与多数日系音乐官媒判为 `LOW`，同时 `source_urls` 比对不支持同平台跨区域/展示参数等价匹配，导致合格候选被静默丢弃且第 2 轮无法知晓失败原因。
2. **原生模式幕后人员补全大面积漏检且界面呈现自相矛盾**（如星街すいせい《だって僕は》完全生産限定盤）：Disc 2（`8TH ANNIVERSARY ACOUSTIC LIVE`）包含 8 首过往名曲的现场原声版，但原生路径将全部 9 首缺失曲目塞进单次 `/v1/responses` 调用（复用专辑识别 `SYSTEM` prompt、固定 `max_output_tokens=4000`、丢弃碟片标题与单曲艺人 `Midnight Grand Orchestra`、无补漏循环），且未明示现场/不插电曲目的词曲应以 `original_only` 填入原曲作者；结果 6 首热门曲目完全漏检，另 2 首曲目模型交出 `names: []` 却附带真实引文与 URL，核验器将其标为 `NOT_FOUND` 却保留了 `evidence`，前端又不展示 `notes`，最终出现「顶部写未找到公网出处、输入框为空、底部却挂着正确引文与链接」的割裂体验。此外，YouTube 网页结构变更导致 `WebPageFetcher` 无法解析 `attributedDescription`，直连复核稳定失败。

## What Changes

- **统一来源可信度注册表与平台级 URL 归一化匹配**：
  - 将 `WebSearchClient.SourceReliability` 的域名分层与 `classifySourceType()` 合并维护，将厂牌官网域名（`label_official`，如 `sonymusic.co.jp`、`lantis.jp`、`avex.jp`、`universal-music.co.jp`、`hololivepro.com` 等）纳入 `HIGH`，将官媒通稿域名（`official_press_release`，如 `skream.jp`、`e.usen.com`、`lisani.jp`、`billboard-japan.com` 等）补齐纳入 `MEDIUM`，继续严格执行精确域名与真子域匹配防仿冒。
  - 扩充 URL 规范化与引用池等价匹配：剥离无害展示参数（如 Uta-Net 的 `target=kashi`），并在来源池比对中对已知主流平台（如 Apple Music `/us/` vs `/jp/` 同专辑 ID、Spotify、OTOTOY、Mora、YouTube）支持同实体等价匹配。
  - 在专辑识别提示词中明确来源分级参考，在第 2 轮检索中注入第 1 轮候选被拒原因并输出结构化诊断日志，同时在待确认页对未达门槛/次轮降级状态展示可观测说明。
- **补齐原生模式（Native）幕后人员多轮分批补全与完整上下文**：
  - 为 Native 幕后人员补全拆分独立专用 `SYSTEM` 提示词（不再复用专辑识别 `SYSTEM`），完整传入碟片/媒介标题（如 `8TH ANNIVERSARY ACOUSTIC LIVE`）、发行版本备注、单曲独立艺人（如 `Midnight Grand Orchestra`）及发行地区偏好。
  - 明确现场/不插电/翻唱/附赠碟曲目的词曲编规则：作曲与作词遵循底层 Work 归属原曲作者，MUST 填入 `names` 并标 `version_match="original_only"`（核验后为 `PROBABLE`）；仅编曲严禁继承原版。同时要求优先检索偏好语种一手出处，若仅获外文出处则 `names` 与引文保持一致，由后续 `OnlineEntityMbidResolver` 对齐官方名。
  - Native 幕后补全支持基于剩余缺失曲目的多轮/分批补漏（按每批 3~4 首缺失曲目定向补搜，受 `online.credits.maxFollowUpRounds` 与线程中断约束），并按曲目数动态抬高 Native 专辑识别与幕后补全的 `max_output_tokens` 上限以覆盖推理 token。
- **修复核验器、YouTube 正文抓取与回馈工作台展示一致性**：
  - 修复 `WebPageFetcher.extractYouTubeDescription()`，兼容现代 YouTube 页面中多处 `videoDetails` 与 `attributedDescription.content`，恢复 YouTube 简介直连核验与官方频道升级 `VERIFIED` 能力。
  - 加固 `CreditEvidenceVerifier`：`names` 解析兼容单字符串容错；在 `names` 为空被判为 `NOT_FOUND` 时不再输出语义割裂的裸证据，或显式区分拦截/参考原因并写入 `notes`。
  - 回馈工作台（`contributions.html`）在幕后人员角色卡片中展示 `of.notes`，清晰说明拦截原因或参考线索状态。

*(非本次范围：跨 Release 搜索并复用 MusicBrainz 既有 Work 及 `mb-works-helper.user.js` 联动，将在后续独立变更中规划。)*

## Capabilities

### New Capabilities

（无新增独立 capability，均属于既有联网识别与回馈工作台能力的契约演进与加固。）

### Modified Capabilities

- `online-identification`: 统一厂牌官网（`HIGH`）与官媒通稿（`MEDIUM`）的来源可信度注册表；扩展平台级同实体 URL 等价匹配与无害展示参数清理；增加被拒候选诊断与第 2 轮失败原因回传；为原生模式增加专用幕后补全提示词、完整碟片/单曲艺人上下文、Live/Acoustic 原曲词曲规则、多轮分批补漏与动态 `max_output_tokens`；修复 YouTube 现代页面 `attributedDescription` 正文提取与 `CreditEvidenceVerifier` 核验边界。
- `musicbrainz-contribution`: 已有 Release 幕后人员补全在构造检索上下文时透传 Release 碟片标题与版本备注及单曲艺人；回馈工作台逐轨角色编辑卡片展示字段级核验备注（`notes`）并清晰区分无出处与被拦截/参考线索，消除空输入框与裸引文的视觉矛盾。

## Impact

- **核心后端**：
  - `src/main/java/com/lux032/musicautotagger/service/llm/WebSearchClient.java`
  - `src/main/java/com/lux032/musicautotagger/service/llm/NativeWebSearchClient.java`
  - `src/main/java/com/lux032/musicautotagger/service/llm/WebPageFetcher.java`
  - `src/main/java/com/lux032/musicautotagger/service/llm/CreditEvidenceVerifier.java`
  - `src/main/java/com/lux032/musicautotagger/service/llm/TrackCreditEnrichmentService.java`
  - `src/main/java/com/lux032/musicautotagger/service/OnlineIdentificationService.java`
  - `src/main/java/com/lux032/musicautotagger/service/MusicBrainzCreditsEnrichmentService.java`
  - `src/main/java/com/lux032/musicautotagger/model/ReviewItem.java`（如需在 `OnlineTrack` 透传可选 `mediumTitle`）
- **前端与国际化**：
  - `src/main/resources/static/contributions.html`
  - `src/main/resources/static/review.html`
  - `src/main/resources/messages_zh_CN.properties` / `src/main/resources/messages_en_US.properties`
- **测试**：
  - `WebSearchClientReliabilityAndUrlTest`、`NativeWebSearchClientTest`、`WebPageFetcherTest`、`CreditEvidenceVerifierTest`、`OnlineIdentificationServiceCreditsAndRegionTest` 及新增回归测试。
