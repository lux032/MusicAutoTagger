# Design

## Context

See `proposal.md` for motivation and scope. Currently:

- Companion userscript `src/main/resources/static/mb-works-helper.user.js` parses alternate-version suffixes with a single bracket-only regex (`ALT_VERSION_SUFFIX_RE`), so non-parenthesized suffixes like `-instrumental-` or `～off vocal～` fail to match their vocal base track and fall through to `workMode = 'CREATE'`.
- When `REUSE` does trigger, `mb-works-helper.user.js` dispatches `update-relationship-state` with `attributes: mb.tree.empty`, omitting MusicBrainz's `karaoke` / `instrumental` / `live` / `partial` performance attributes and never adding the `recording -> recording` `karaoke` (`karaoke version of`) relationship.
- Backend `MusicBrainzCreditSanitizer.buildWorksGuide()` and frontend `contributions.html` render every track independently without surfacing Work-reuse guidance or standalone-instrumental warnings, and `hasAnyCredits` gates the prefill button strictly on per-track credit arrays.
- Instrumental detection patterns are duplicated with subtle drift across `CreditEvidenceVerifier`, `MusicBrainzSeedBuilder`, and `mb-works-helper.user.js`.
- `MusicBrainzClient.extractCreatorCredits()` blindly collects `lyricist` (and the lyricist side of `writer`) from `relation.work.relations` even when the `performance` relation carries `karaoke` or `instrumental` attributes.

## Goals / Non-Goals

**Goals:**
- Unify derivative/instrumental suffix stripping and classification rules across backend Java and `mb-works-helper.user.js` (covering parentheses, brackets, CJK brackets `【】`/`（）`, hyphen wrappers `-...-`, tilde wrappers `～...～`/`~...~`, trailing `- xxx` / `/ xxx`, and stacked suffixes).
- Follow MusicBrainz STYLE-2096 accurately in both the Works reference card and `mb-works-helper.user.js`: reuse the vocal Work with `karaoke` performance attribute (`karaoke recording of`), support per-track attribute override (`karaoke`, `instrumental`, `live`, `partial`, none), and default-enable optional `recording -> recording` `karaoke` (`karaoke version of`) links for paired karaoke tracks.
- Prevent accidental creation of suffixed Works for standalone/unpaired instrumental tracks and handle `CREDITS_ENRICHMENT` releases where only karaoke Work linking is missing.
- Keep `MusicBrainzClient` read-back consistent with shared-Work karaoke modeling by skipping Work-level `lyricist` inheritance when a `performance` relation has `karaoke`/`instrumental` attributes (or the recording title is instrumental).

**Non-Goals:**
- Never auto-submit edits or send write `POST` requests to MusicBrainz from either the backend or the userscript.
- Never silently mutate or delete pre-existing `recording -> work` or `recording -> recording` relationships already stored on MusicBrainz (if an existing Work link lacks `karaoke`, only display an informational note; never overwrite it automatically).
- Do not change Release Editor Seeding (`/release/add`) track titles or database schemas.
- Do not query external MusicBrainz Work search endpoints automatically from the userscript for standalone instrumental tracks in this change (keep the helper strictly read-only on current release + Artist entity lookup and guide the user with a warning).

## Decisions

### 1. Unified Derivative Suffix Stripping & Version Classification

Create a focused Java utility (e.g., `TrackVersionSuffixSupport` in `com.lux032.musicautotagger.util`, or static helpers referenced by `MusicBrainzCreditSanitizer`, `MusicBrainzSeedBuilder`, and `CreditEvidenceVerifier`) and mirror the exact rule set in `mb-works-helper.user.js`:

- **Iterative suffix peeling**: Strip trailing version markers repeatedly (up to 3 passes) so stacked titles such as `キセキ色 (TV Size) -instrumental-` or `Song -off vocal- (Short Ver.)` peel down to base title `キセキ色` / `Song`, while recording all matched marker categories across passes.
- **Supported wrapper forms**:
  - Paired delimiters: `(...)`, `（...）`, `[...]`, `【...】`, `《...》`, `-...-`, `–...–`, `—...—`, `~...~`, `～...～`
  - Unpaired trailing separators (strictly restricted to recognized version tokens to avoid chopping normal titles like `Foo - Bar`): `\s+[-–—/／]\s+<version-phrase>$`
- **Strict false-positive guard**: Non-version parentheticals such as `Song (Midnight)` or `Song (feat. Alice)` MUST NOT be peeled as version suffixes.
- **Classification priority** (when multiple suffixes stack, e.g., `(TV Size) -instrumental-`):
  1. `karaoke`: `instrumental`, `inst.`, `off vocal`, `off-vocal`, `offvocal`, `karaoke`, `original karaoke`, `less vocal`, `without vocal`, `vocal less`, `vocalless`, `no vocal`, `backing track`, `back track`, `minus one`, `カラオケ`, `オリジナル・カラオケ`, `インスト`, `インストゥルメンタル`, `伴奏`, `純音楽`, `纯音乐`
  2. `instrumental`: explicit instrument-led rearrangements where a solo/ensemble instrument replaces vocals (`piano ver.`, `orchestra`/`orchestral ver.`, `strings ver.`, `music box`, `acoustic instrumental`, `オルゴール`) — note: plain `acoustic` alone stays `other` (often still has vocals) unless paired with instrumental keywords.
  3. `live`: `live`, `ライブ`, `ライヴ`
  4. `partial`: `tv size`, `tv ver`, `anime size`, `short ver`, `short edit`, `movie size`, `game size`, `radio edit`
  5. `other`: `remix`, `mix`, `ver.`, `version`, `edit`, `acoustic`, `ballad`, `extended`, `full ver`, `reprise`, `demo`, `remaster`, `arrangement`, `arr.`, `リミックス`, `リアレンジ`, `アレンジ`

*Alternative considered*: Keeping separate regexes in Java and JS with only `-instrumental-` patched into JS. Rejected because `CreditEvidenceVerifier`, `MusicBrainzSeedBuilder`, `MusicBrainzCreditSanitizer`, and `mb-works-helper.user.js` would continue drifting on edge cases like `off-vocal`, `less vocal`, and stacked suffixes.

### 2. Backend `WorksGuide` & Payload Extensions (`v: 1` Backwards-Compatible)

Extend `MusicBrainzCreditSanitizer.TrackWorksGuide` with optional Work-guidance metadata computed in a two-pass scan over `draft.getTracks()`:

- Pass 1 indexes non-derivative base tracks by normalized title key (`normalizeTitleKey`, collapsing whitespace and full-width spaces, case-insensitive).
- Pass 2 evaluates each track's peeled base title and version kind:
  - If a track peels to a base track on the same release (`baseTrack != currentTrack`):
    - Record `workReuseTarget` (`discNo`, `trackNo`, `title`, `recordingId`)
    - Record `suggestedPerformanceAttribute` (`"karaoke"`, `"instrumental"`, `"live"`, `"partial"`, or `null`)
    - Record `suggestKaraokeRecordingLink = ("karaoke".equals(suggestedPerformanceAttribute))`
  - If a track is classified as `karaoke` (e.g., `-instrumental-`, `off vocal`, `karaoke`) and NO matching base track exists on the release:
    - Record `standaloneInstrumental = true` so both the Works reference card and userscript warn the editor instead of encouraging new Work creation.
- Update `WorksGuide.hasAnyCredits` (or expose `hasActionableWorks`) so that in `CREDITS_ENRICHMENT` items, if a track has `workReuseTarget != null` and is still missing Work-level composer on MB (`mbMissingRoles` contains `C`), the prefill & copy-payload actions in `contributions.html` remain enabled even when all new credit arrays are empty.
- Keep `buildWorksHelperPayload()` at `v: 1` and append optional per-track hints (`versionKind`, `suggestedPerformanceAttr`, `reuseBaseDiscNo`, `reuseBaseTrackNo`, `reuseBaseRecordingId`, `standaloneInstrumental`) while letting `mb-works-helper.user.js` also independently recompute matching from titles + live `state.mediums` when loading older payloads.

### 3. MusicBrainz React Relationship Editor Integration in `mb-works-helper.user.js` (v1.2.0)

```text
Live MB Editor State (window.MB)
  |
  +-- MB.linkedEntities.link_type
  |     * performance (recording->work):      a3005666-a872-32c3-ad06-98af558e99b0
  |     * karaoke (recording->recording):     39a08d0e-26e4-44fb-ae19-906f5fe9435d
  |     * composer / lyricist / arranger
  |
  +-- MB.linkedEntities.link_attribute_type
  |     * karaoke:      3d984f6e-bbe2-4620-9425-5f32e945b60d
  |     * instrumental: c031ed4f-c9bb-4394-8cf5-e8ce4db512ae
  |     * live:         70007db6-a8bc-46d7-a770-80e6a0bb551a
  |     * partial:      d2b63be6-91ec-426a-987a-30b47f8aae2d
  |
  +-- MB.tree.fromDistinctAscArray([{ type: attrObj, typeID: attrObj.id }])
```

Key behaviors in `mb-works-helper.user.js`:
- **Attribute lookup & tree construction**: Resolve attribute entities from `MB.linkedEntities.link_attribute_type` by canonical GID first, falling back to matching `attr.name` (`karaoke` / `instrumental` / `live` / `partial`) across `Object.values(...)` so both GID-keyed and ID-keyed maps work cleanly. Construct `attributes` via `mb.tree.fromDistinctAscArray(attrsSortedByTypeId)` (falling back to `mb.tree.empty` if attribute type is unavailable or empty).
- **Base track lookup fallback**: First match peeled base title against `payload.tracks`; if not found (e.g., partial payload), fall back to scanning all recordings in `window.MB.relationshipEditor.state.mediums` to locate a matching vocal recording (and its existing Work if present). Note: a fallback match from `state.mediums` with an existing Work can directly offer `EXISTING_OTHER:<workId>` (or reuse that recording's existing Work + link karaoke recording) without requiring that vocal track to be in `payload.tracks`.
- **Standalone instrumental protection**: When `existingWorks.length === 0`, no base track is matched, and the track is classified as `karaoke`, default `workMode = 'SKIP'` and render a clear amber warning badge (`未在本专找到原曲，请手动绑定已有 Work 避免新建伴奏 Work`). Still allow Recording-level `arranger` relationships to be selected and applied.
- **Per-track UI controls**:
  - When `workMode` starts with `REUSE:` (or `EXISTING_OTHER:`): display a compact attribute `<select>` (`无属性` / `karaoke` / `instrumental` / `live` / `partial`), pre-selected from version classification (`karaoke` for `-instrumental-`/`off vocal`/`karaoke`).
  - When paired to a vocal base recording (`baseRecDbId != null`) and attribute is `karaoke`: display a per-track checkbox `关联 karaoke version of (<base>)` (default checked; unchecked automatically if the user switches attribute away from `karaoke`, or manually togglable anytime).
- **Dispatching `recording -> recording` `karaoke` relationship**:
  - Look up `karaokeRecLt = findLinkTypeByGidOrName('39a08d0e-26e4-44fb-ae19-906f5fe9435d', 'recording', 'recording', 'karaoke')`.
  - Direction invariant verified against MusicBrainz schema: `entity0 = originalVocalRecording`, `entity1 = karaokeRecording` (reads as `{entity0} has a karaoke version {entity1}` / `{entity1} is a karaoke version of {entity0}`).
  - Deduplicate against both existing relationships on both `vocalRecState.targetTypeGroups` and `karaokeRecState.targetTypeGroups` (checking `linkTypeID === karaokeRecLt.id` and unordered/ordered recording pair match) as well as within-run `dispatchedRecRecDedup`.
  - Allow `applySnapshotToEditor` to proceed even when `selectedCreditCount === 0` if there is at least one standalone `REUSE` link to an `EXISTING` Work OR at least one selected `recording -> recording` `karaoke` link.
- **Verification**: After dispatching `REUSE` performance links and `recording -> recording` `karaoke` links, verify both appear in live editor state and include counts in the status summary message.

*Alternative considered*: Auto-editing existing `recording -> work` relationships on MB that lack `karaoke`. Rejected to preserve the strict additive-only safety invariant (never alter existing MB relationships automatically).

### 4. `MusicBrainzClient` Work-Level Lyricist Filtering for Karaoke / Instrumental Performances

In `MusicBrainzClient.extractCreatorCredits(JsonNode recording)` (and `extractCreatorCredits(JsonNode recording, String trackTitleHint)`):
- Inspect each recording-level `relation` before descending into `relation.path("work").path("relations")`:
  - Check whether `relation.path("attributes")` (JSON array of strings in MB WS/2 JSON, e.g., `["karaoke"]` or `["instrumental"]`) contains `"karaoke"` or `"instrumental"` (case-insensitive), OR whether the recording/track title is identified as instrumental/karaoke by the unified detector.
  - When true (`suppressWorkLyricists = true`):
    - Collect `COMPOSER_RELATION_TYPES` (note: `"writer"` is in `COMPOSER_RELATION_TYPES`, so `writer` continues to populate `composers`!) and `ARRANGER_RELATION_TYPES` from `work.relations`.
    - Skip `collectCredit(workRel, LYRICIST_RELATION_TYPES, lyricists)` for that `work.relations` loop so neither `lyricist`/`librettist` nor the lyricist side of `writer` leaks onto the karaoke/instrumental track.
  - Recording-level explicit credits remain untouched.
- Both `getFullReleaseWithTracklist` (passes `trackTitle`) and `parseCreatorCredits` (passes `metadata.getTitle()` or `recording.path("title")`) feed the title hint cleanly, so `MbMissingCreditsEvaluator.evaluate(...)` and local tag writing remain 100% consistent.

## Risks / Trade-offs

- **[Risk] False-positive suffix stripping on legitimate titles containing `-` or `/` (e.g., `Rock - Roll`, `Day / Night`)** -> Mitigation: Unpaired `-` / `/` suffix stripping ONLY triggers when the trailing segment strictly matches the curated version-keyword allowlist, and unit tests explicitly guard non-version titles like `Song (Midnight)` and `Rock - Roll`.
- **[Risk] `MB.linkedEntities.link_attribute_type` missing an attribute GID on a specific MB server version** -> Mitigation: Fall back from GID lookup to scanning by `name`, and if still absent degrade gracefully to `mb.tree.empty` with a warning status message rather than throwing or corrupting editor state.
- **[Risk] Multi-disc or unexpanded medium recordings not yet loaded in `MB.relationshipEditor.state`** -> Mitigation: Keep existing `recordingIdMismatch` warning and "重新匹配曲目" re-scan button; preserve user's manual attribute/checkbox selections across re-matches.
- **[Risk] Existing `MusicBrainzClientCreatorCreditsTest` expectations** -> Mitigation: Vocal tracks without `karaoke`/`instrumental` attributes or instrumental titles remain completely unchanged; add dedicated tests for `karaoke` attribute, `instrumental` attribute, `writer` composer-only retention, and `-instrumental-` titles.

## Migration Plan

- No database or JSON store migration needed (`MbContributionItem` schema is unchanged; `WorksGuide` is computed dynamically at read time).
- Bump `mb-works-helper.user.js` `@version` from `1.1.0` to `1.2.0` so Tampermonkey/Violentmonkey detects the update cleanly; existing `v: 1` payloads remain fully compatible.
- Rollback is a straightforward code revert with zero persistent data side effects.
