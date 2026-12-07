# Design

## Context

See `proposal.md` for motivation. MusicAutoTagger currently generates MusicBrainz Release Editor Seeding payloads via `MusicBrainzContributionService` -> `MusicBrainzExistenceChecker` -> `MusicBrainzSeedBuilder` -> `MbContributionServlet` -> `contributions.html`.

Key architectural gaps found during audit:
1. `WebSearchClient.canonicalizeUrl` does not unwrap same-origin gate/redirect URLs (e.g., `mora.jp/env?returnUrl=...`) or strip store-specific tracking parameters; `MusicBrainzSeedBuilder` never emits `urls.n.link_type` and passes press releases/wikis/aggregators into `urls.*`.
2. `MusicBrainzClient` lacks `/ws/2/label` and `/ws/2/recording` search helpers; `ReleaseDraft` has no Label MBID resolution model or Recording deduplication candidate model.
3. `MusicBrainzSeedBuilder.appendReleaseEvent` silently drops non-hyphenated valid dates (e.g., `YYYY/MM/DD`, `YYYY年M月D日`); `MusicBrainzContributionService.inferMediaFormat` fabricates `"Digital Media"` even without format evidence; `OnlineIdentificationService` lacks territory anti-fabrication prompt rules.
4. `MusicBrainzSeedBuilder.buildEditNote` unconditionally claims `"reviewed by editor before submission"` even for unreviewed drafts, and `ContributionTrack` overwrites platform duration with local duration without retaining both for tolerance comparison.
5. `MusicBrainzSeedBuilder` has only flat string `warnings` without structured `BLOCKING` / `WARNING` / `INFO` pre-submission validation or serialization integrity verification.

## Goals / Non-Goals

**Goals:**
- Reusable, zero-hardcoding URL normalizer + verified MusicBrainz Release-URL `link_type` mapper.
- Read-only Label and Recording deduplication integrated into existing `MusicBrainzExistenceChecker` with strict accuracy gates and bounded API budget.
- Honest, evidence-backed release date, media format, territory, duration, and Edit Note handling.
- Unified `MusicBrainzPreSubmitValidator` producing structured `BLOCKING` / `WARNING` / `INFO` diagnostics surfaced in API and UI.
- Preserve existing audio fingerprinting, historical data merging, backfill, and startup reconciliation behavior with full backward compatibility for persisted `mb-contributions.json`.

**Non-Goals:**
- Automated submission to MusicBrainz (all edits remain human-submitted in MusicBrainz web editor).
- Hardcoded special cases for specific artists, albums (e.g., FACETS), or labels (e.g., ANYCOLOR).
- Scraping hidden DOM error nodes inside MusicBrainz Release Editor (if browser DOM inspection is ever added, only truly visible elements may be treated as active errors).

## Decisions

### 1. Verified MusicBrainz Release-URL Relationship Type IDs (`MusicBrainzUrlNormalizer`)
Verified directly from `metabrainz/musicbrainz-server` (`lib/MusicBrainz/Server/Controller/ReleaseEditor.pm` `_seeded_url` uses `LinkType->get_by_id($id)` taking numeric IDs, cross-checked against `t/sql/initial.sql`, live `musicbrainz.org/relationship/<uuid>`, and `root/static/scripts/edit/URLCleanup.js`):
- `74`: `purchase for download` (`mora.jp/package/.../`, `ototoy.jp/_/default/p/...`, `recochoku.jp/album/.../`, `www.e-onkyo.com/music/album/.../`, `itunes.apple.com/<cc>/album/id...`, `*.bandcamp.com/album/...`, `www.qobuz.com/.../album/...`)
- `980`: `streaming` (`music.apple.com/<cc>/album/<id>`, `music.amazon.<tld>/albums/<ASIN>`, `tidal.com/album/<id>`, `www.kkbox.com/<cc>/album/<id>`, `music.line.me/webapp/album/<id>`, `s.awa.fm/album/<uuid>`, `play.qobuz.com/album/<id>`)
- `85`: `free streaming` (`open.spotify.com/album/<id>`, `www.deezer.com/album/<id>`, `youtube.com/playlist?list=...`, `music.youtube.com/playlist?list=...`, `youtube.com/watch?v=...`)
- `79`: `purchase for mail-order` (`www.cdjapan.co.jp/product/...`, `tower.jp/item/...`, `www.hmv.co.jp/product/detail/...`)
- `77`: `amazon asin` (`www.amazon.<tld>/gp/product/<ASIN>`)
- `76`: `discogs` (`www.discogs.com/release/<id>`)
- `86`: `vgmdb` (`vgmdb.net/album/<id>`)
- `82`: `other databases` (`vocadb.net/Al/<id>`)
- `755`: `allmusic` (`www.allmusic.com/album/release/mr<id>`)
- `288`: `discography entry` (verified artist/label official discography detail pages)

Safe redirect unwrapping (e.g. `mora.jp/env?returnUrl=...`) strictly validates same-origin relative path or same-domain HTTPS target, decodes at most twice, rejects open redirects/private IPs via `OutboundUrlValidator`, and strips empty `?` and tracking params. Non-release references (press releases, link aggregators like `linkco.re`, lyrics sites, track-specific URLs such as `mora.jp/package/.../?trackMaterialNo=...` or Apple Music `?i=...`) stay in `edit_note` only.

### 2. Label Resolution Strategy (`MusicBrainzLabelResolver`)
- Normalize with NFKC, lowercase, punctuation/whitespace collapse (`"ANYCOLOR, Inc."` -> `"anycolor inc"`), and legal corporate suffix stripping (`Inc.`, `Ltd.`, `Co., Ltd.`, `Corp.`, `LLC`, `GmbH`, `K.K.`, `株式会社`, etc.) **only for Lucene OR query expansion and candidate comparison**; never alter MB's canonical entity name.
- Auto-resolve (`RESOLVED`) only when there is a single unambiguous normalized exact match (punctuation/case/Unicode match on name or alias, or pure legal-form equivalence with no competing candidate).
- Mark `AMBIGUOUS` when multiple candidates match or only fuzzy score hits exist; persist up to 5 candidates so the user selects manually in `contributions.html` (avoiding duplicate label creation or mislinking).
- Flag role warnings when label text or MB label type indicates copyright holder / holding / distributor / rights society / talent agency (`℗`/`©` prefixes, corporate legal suffixes, MB types `Holding`, `Distributor`, `Rights Society`).

### 3. Recording Deduplication Strategy (`MusicBrainzRecordingMatcher`)
- Runs within a bounded per-album lookup budget during existence check (Case B / Case C) after Release Group check.
- Reuses `TrackVersionSuffixSupport` plus explicit `REMASTER` / `REMIX` / `ACOUSTIC` / `ALTERNATE` detection across both track title and MB recording title + disambiguation.
- Hard-rejects `video=true` and any version-category mismatch.
- Auto-binds (`AUTO_MATCHED`) **only** on:
  1. Pre-verified audio fingerprint Recording MBID passing artist & version compatibility, or
  2. Unique exact ISRC + Artist MBID + version compatibility + duration within `<= 2500ms`.
- Marks Artist MBID + exact normalized title + version compatibility + duration within `<= 5000ms` (without ISRC/fingerprint) as `NEEDS_REVIEW` with persisted candidates, so pre-release singles are surfaced without false auto-linking.

### 4. Date, Territory, Duration Hygiene & Unified Pre-Submit Validator
- Unambiguous date parser normalizes `YYYY/MM/DD`, `YYYY.MM.DD`, `YYYY年M月D日`, and ISO timestamps to `YYYY[-MM[-DD]]` with `LocalDate` calendar validation.
- Territory evaluator derives storefront country signals from normalized URLs:
  - Warns if a `Digital Media` release claims `JP` alongside international streaming platforms or without JP-exclusivity evidence.
  - Warns if a `Digital Media` release claims `XW` while observed regional storefronts cover `< 3` distinct regions (e.g., only `JP` + `US`).
- `ContributionTrack` retains `platformDurationMs` alongside `durationMs`: differences `<= 2000ms` keep measured local duration quietly (`INFO` only); differences `> 5000ms` emit a `WARNING` and conflict note.
- `MusicBrainzPreSubmitValidator` runs after `MusicBrainzSeedBuilder` constructs fields and cross-checks emitted `SeedField` track count, order, track numbers, durations, entity MBIDs, URLs/link_types, date/country/type/format/barcode, and duplicate risks into `BLOCKING` / `WARNING` / `INFO`. Any `BLOCKING` issue forces `seedable = false`.

## Risks / Trade-offs

- [Additional MusicBrainz API calls for Labels and Recordings may slow pre-check] → Cap label queries at 1 OR-query per label (max 5) and recording queries at a bounded budget (max 12 per album), honoring 1 req/s rate limiting and thread interruption; skip when `mbClient == null` or Case A already matched.
- [Stricter URL filtering and `link_type` emission may change some existing test assertions] → Update affected specs/tests cleanly while maintaining backward compatibility for `SeedPayload` fields and persisted `mb-contributions.json`.
- [Platform URL conventions on MusicBrainz evolve over time] → Centralize all verified `link_type` numeric IDs and cleanup patterns in `MusicBrainzUrlNormalizer` with explicit documentation comments citing MusicBrainz `URLCleanup.js` and `link_type` IDs.
