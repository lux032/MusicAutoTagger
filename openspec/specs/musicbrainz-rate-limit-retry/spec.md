# musicbrainz-rate-limit-retry Specification

## Purpose

规范 MusicBrainz 及共用重试策略的 Cover Art Archive 客户端在遭遇 HTTP 503 过载或 HTTP 429 限流时的退避等待、最大重试次数与限流同步行为，避免在服务端返回极短 `Retry-After` 时以固定 1 秒间隔高频撞击限流窗口导致快速扫描过早降级。

## Requirements

### Requirement: 503 与 429 重试结合 Retry-After 与递增指数退避加正向抖动
当客户端请求 MusicBrainz 或 Cover Art Archive 收到可重试状态码（`HTTP 503`、`HTTP 429` 或其他 `5xx`）时，系统 MUST 允许最多 `4` 次自动重试（共最多 5 次请求尝试），并在尊重 `Retry-After` 响应头（支持正整数秒数及 HTTP-date 格式）的前提下，采用递增指数退避叠加正向随机抖动：
- 当响应携带有效 `Retry-After` 时，基础等待时长 MUST 取 `max(Retry-After, 1s * 2^(attempt - 1))`（依次至少 `1s`、`2s`、`4s`、`8s`），并叠加小幅正向抖动（确保实际等待绝不短于 `Retry-After`），最终封顶于最大单次等待上限 `60s`；
- 当响应未携带有效 `Retry-After` 或发生可重试网络 I/O 异常时，系统 MUST 沿用指数退避并叠加正向抖动，同样封顶于 `60s`；
- 收到不可重试的 `4xx`（如 `404`）时 MUST 立即失败不重试。

#### Scenario: 连续收到 HTTP 503 与 Retry-After 1 秒时按递增退避加抖动重试而非固定 1 秒
- **WHEN** MusicBrainz 接口连续返回 `HTTP 503` 且响应头均为 `Retry-After: 1`
- **THEN** 第 1 至第 4 次重试的等待时长分别不低于 `1s`、`2s`、`4s`、`8s` 且包含正向抖动（不超过 `60s`），不会在 4 秒内以固定 1 秒间隔连续耗尽重试

#### Scenario: 服务端返回较长 Retry-After 时严格尊重且不缩短等待时间
- **WHEN** 服务端返回 `HTTP 429` 或 `HTTP 503` 并携带 `Retry-After: 15`
- **THEN** 当次重试等待时长不低于 `15s`（并受 `60s` 上限约束），即使当前退避基数小于 `15s` 也不得缩短等待时间

#### Scenario: 第 4 次重试成功时完整返回结果而不降级
- **WHEN** 请求前 4 次均返回 `HTTP 503 (Retry-After: 1)`，第 5 次尝试（第 4 次重试）返回 `HTTP 200`
- **THEN** 客户端成功返回响应正文，不向调用方抛出重试耗尽异常

### Requirement: 重试发送请求后同步刷新客户端速率限制时间戳
每当客户端在重试循环中实际发出一次外部 HTTP 请求后，系统 MUST 刷新客户端的最近请求时间戳，确保重试成功返回后紧随其后的下一次请求仍满足 MusicBrainz 的最小请求间隔限制，避免 0ms 紧贴发出再次触发限流。

#### Scenario: 重试成功后下一次 API 调用保持最小请求间隔
- **WHEN** 一次 MusicBrainz 请求在经历重试后最终成功返回，调用方随即发起下一次 MusicBrainz API 查询
- **THEN** 速率限制器基于重试请求的实际完成时间计算间隔，保持至少 1 秒的请求间隔
