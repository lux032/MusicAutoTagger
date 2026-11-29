# Spec Delta

## MODIFIED Requirements

### Requirement: 常规入库基于 MusicBrainz 远端关系零阻塞检测幕后人员缺失
系统在常规 MusicBrainz 识别归档（包括指纹识别、锁定 Release 批处理、快速扫描与待确认选定 MB 版本）时，SHALL 在合并本地音频源文件已有标签之前，仅依据 MusicBrainz 远端返回的曲目级与作品级关系判定作曲、作词与编曲的缺失情况；当曲目通过带 `karaoke` 或 `instrumental` 属性的演奏关系指向人声原曲 Work（或曲目标题本身标识为伴奏/纯音乐）时，系统 SHALL 保留 Work 级作曲与编曲提取并跳过继承 Work 级作词人；三角色中任一适用角色缺失即记录具体缺失角色集合，且检测过程 MUST NOT 阻塞归档或在入库阶段自动调用 LLM 联网搜索。

#### Scenario: 远端缺少任一幕后角色时记录具体缺失集合并正常归档
- **WHEN** 某首歌曲通过常规 MusicBrainz 识别匹配到真实 Recording 与 Release，MusicBrainz 远端返回了作曲人但缺少作词人与编曲人
- **THEN** 系统正常完成音频标签写入与归档入库，不发起任何 LLM 或外部联网搜索请求
- **AND** 系统记录该曲目在 MusicBrainz 远端缺少作词与编曲两个角色

#### Scenario: 本地源文件自带词曲编但远端缺失时仍判定为远端缺失
- **WHEN** 待归档音频源文件本身已包含作曲、作词、编曲标签，但 MusicBrainz 远端未收录该曲目的对应关系
- **THEN** 归档音频文件仍按既有规则保留并写入本地源文件的词曲编标签
- **AND** 处理记录中的 MusicBrainz 远端缺失标识仍准确记录远端缺失的角色，不被本地已有标签掩盖

#### Scenario: 锁定 Release 与快速扫描归档同样获取远端关系完成判定
- **WHEN** 整张专辑通过文件夹锁定 Release、快速扫描或人工选定 MusicBrainz 版本归档，部分曲目未单独调用单曲录音接口
- **THEN** 系统在拉取 Release 详情时一并获取曲目级与作品级创作者关系，据此准确判定每首曲目的远端幕后人员缺失情况

#### Scenario: 伴奏与纯音乐曲目豁免作词缺失判定
- **WHEN** 某首已匹配 MusicBrainz 的曲目标题或版本明确标识为 `Instrumental`、`Off Vocal`、`Karaoke`、`伴奏` 或 `インスト`
- **THEN** 当 MusicBrainz 远端已具备作曲与编曲关系、仅缺少作词关系时，系统判定该曲目幕后人员完整而不标记为缺失
- **AND** 若该伴奏曲目在远端仍缺少作曲或编曲，系统仅记录缺失的作曲或编曲角色

#### Scenario: 伴奏或纯音乐共享原曲 Work 时仅继承作曲编曲而不继承作词人
- **WHEN** 某首伴奏或纯音乐录音在 MusicBrainz 上通过带 `karaoke` 或 `instrumental` 属性的 `performance` 关系指向同一首人声原曲 Work（或该录音标题本身明确标识为伴奏/纯音乐），且该共享 Work 同时包含作曲人（或 `writer`）与作词人关系
- **THEN** 系统从该 Work 关系中正常提取作曲人（包含 `writer` 的作曲归属）与编曲人及其对齐的 Artist MBID，但跳过提取 Work 级作词人及作词人 MBID
- **AND** 当作曲与编曲均已具备时，系统判定该伴奏曲目的远端幕后人员完整（不标为缺失），且不会将原曲作词人写入该伴奏音频的本地标签

#### Scenario: 远端三角色齐全或非 MusicBrainz 匹配记录不标为缺失
- **WHEN** 某首常规入库曲目在 MusicBrainz 远端同时具备作曲、作词与编曲关系，或记录属于无真实 MusicBrainz Recording MBID 的联网入库、识别失败或人工驳回条目
- **THEN** 系统不将该记录标记为「MusicBrainz 缺少幕后人员」

#### Scenario: 处理记录重新识别与中转迁移保留远端缺失标识
- **WHEN** 用户在处理记录页对既往已识别成功的专辑或曲目触发「重新识别」（无论源文件仍在监控目录重新入队，还是仅剩已归档音频走暂存重识别，或中途经由「待确认」/「缺少封面」完成落盘），且重新匹配到的 MusicBrainz 远端仍缺少幕后人员
- **THEN** 系统清除旧专辑缓存后按最新 MusicBrainz 远端关系重新判定缺失角色，并在临时记录迁移回正式处理记录的全路径中完整保留 `mb_release_id` 与远端幕后人员缺失标识，不得在迁移回写时丢失为未检测
