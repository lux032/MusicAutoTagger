# cue-track-count-reliability Specification

## Purpose

规范专辑目录存在 `.cue` 文件时的曲目数可靠性判定行为，通过解析 CUE 的文件与音轨归属结构并兼容常见多语言字符编码，精准放行标准分轨 CUE 专辑同时继续拦截整轨镜像混存或异常 CUE。

## Requirements

### Requirement: 精准区分标准分轨 CUE 与整轨镜像 CUE
当专辑目录（含碟片子目录）内同时存在 `.cue` 与多个音频文件时，系统 MUST 解析专辑范围内所有 `.cue` 的 `FILE`、`TRACK AUDIO`（忽略数据轨）与 `INDEX 01` 归属关系：若每个 `.cue` 均有效、每个 `FILE` 至多拥有 1 条音频轨（以 `INDEX 01` 所在 `FILE` 为主归属，无则回退 `TRACK` 所在 `FILE`）且全部引用文件均可唯一匹配到目录内实际分轨音频（含精确名及唯一同主干名），则 MUST 保持曲目数可靠；若任一 `FILE` 拥有 2 条及以上音频轨或存在无法确认的引用，则 MUST 标记曲目数不可靠。

#### Scenario: cyanrip 双 CD 分轨 CUE 与 10 首分轨 FLAC 共存判定为曲目数可靠
- **WHEN** 专辑目录包含 `CD1.cue`（5 个 `FILE`，各 1 条 `TRACK AUDIO` + `INDEX 01`）、`CD2.cue`（5 个 `FILE`，各 1 条 `TRACK AUDIO` + `INDEX 01`）以及对应的 10 个分轨 `.flac` 文件
- **THEN** 系统判定这些 `.cue` 为标准分轨 CUE，不添加“CUE 与多个音频文件并存”硬告警，曲目数保持可靠且允许首曲快速锁定

#### Scenario: EAC noncompliant 含前间隙 INDEX 00 的分轨 CUE 不被误判为整轨镜像
- **WHEN** 分轨 `.cue` 在 `FILE "01.flac" WAVE` 下先声明 `TRACK 01 AUDIO` 与 `INDEX 01 00:00:00`，再声明下一轨 `TRACK 02 AUDIO` 仅含 `INDEX 00 03:45:12`，随后切至 `FILE "02.flac" WAVE` 声明 `INDEX 01 00:00:00`
- **THEN** 系统按 `INDEX 01` 将 Track 01 归属至 `01.flac`、Track 02 归属至 `02.flac`，认定每个 `FILE` 仅拥有 1 条音频轨并保持曲目数可靠

#### Scenario: 分轨 CUE 引用 .wav 文件名而目录存放对应 .flac 分轨时判定为可靠
- **WHEN** 分轨 `.cue` 中每个 `FILE` 为 `"01 - Song.wav"`、`"02 - Song.wav"` 各 1 条音频轨，而目录中实际存放对应同主干名的 `"01 - Song.flac"` 与 `"02 - Song.flac"`
- **THEN** 系统成功将每个 `FILE` 唯一关联到目录内的分轨 `.flac`，保持曲目数可靠

#### Scenario: 整轨大文件 CUE 与分轨音频混存或双整轨镜像共存仍判定为不可靠
- **WHEN** 目录中存在单个 `FILE "Album.flac" WAVE` 下包含 10 条 `TRACK AUDIO` 的整轨 `.cue` 且与分轨 `.flac` 共存，或存在 `CD1.cue`+`CD1.flac` 与 `CD2.cue`+`CD2.flac` 两张未切分整轨镜像
- **THEN** 系统检测到单 `FILE` 对应多条音频轨，将目录曲目数标记为不可靠

### Requirement: CUE 多编码容错与异常损坏文件安全降级
系统解析 `.cue` 文件时 MUST 支持常见编码（UTF-8 含/不含 BOM、UTF-16 BOM、Shift_JIS、GB18030、Windows-1252），在非 UTF-8 回退解码存在多种候选字符集时优先选取与目录实际文件名匹配度最高的解码结果；对于无法读取、内容为空、缺少有效 `FILE` / `TRACK AUDIO` 指令、存在路径越界引用或结构损坏的 `.cue` 文件，系统 MUST 捕获异常并保守降级为曲目数不可靠，不得抛出未捕获异常中断音频处理。

#### Scenario: Shift-JIS 与 UTF-8 BOM 编码的日文分轨 CUE 正确识别为可靠
- **WHEN** 目录中包含 UTF-8 带 BOM 或 Shift-JIS 编码且引用日文曲目文件名的标准分轨 `.cue` 以及对应日文 `.flac` 文件
- **THEN** 系统正确解码并匹配所有引用的分轨音频文件，保持目录曲目数可靠

#### Scenario: 损坏或空 CUE 文件安全降级为曲目数不可靠
- **WHEN** 目录中的 `.cue` 文件为空、全为乱码二进制内容、仅含注释无有效音轨，或引用目录中不存在的文件名
- **THEN** 系统不抛出异常，将目录曲目数保守判定为不可靠
