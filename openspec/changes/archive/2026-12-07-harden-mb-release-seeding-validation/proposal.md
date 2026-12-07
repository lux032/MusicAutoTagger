# Proposal

## Why

Manual review of auto-generated MusicBrainz Release Seeding drafts (e.g., digital releases with regional redirect URLs, punctuation-variant label names, unverified release territories, and unlinked prior recordings) surfaced systematic gaps in entity association, external URL normalization and link typing, release date/territory accuracy, Edit Note honesty, and pre-submission validation. Hardening the MusicBrainz Release generation and pre-submission pipeline prevents duplicate entities, broken external links, and misleading metadata from reaching the MusicBrainz Release Editor.

## What Changes

- **URL Normalization & Verified Relationship Types**: Safely unwrap known platform redirect/gate URLs (such as `mora.jp/env?returnUrl=...`, `music.line.me/launch`, `embed.spotify.com`, `geo.music.apple.com`), strip tracking parameters, normalize store/database URLs per MusicBrainz official `URLCleanup` rules, deduplicate and validate URLs, and emit verified MusicBrainz Release-URL `urls.n.link_type` numeric IDs (e.g., `74` purchase for download, `980` streaming, `85` free streaming, `79` mail-order, `77` Amazon ASIN, `76` Discogs, `86` VGMdb, `82` other databases, `755` AllMusic, `288` discography entry) while keeping non-release reference URLs (press releases, lyrics, link aggregators) in `edit_note` only.
- **Label Entity Resolution**: Add read-only MusicBrainz Label search (`/ws/2/label`) and conservative normalization-assisted matching (case, Unicode NFKC, punctuation, whitespace, and corporate legal suffixes used strictly for search/comparison without mutating official entity names). Prefer existing Label MBIDs (`labels.n.mbid`), never force-link on fuzzy score alone, warn on copyright-holder/agency/distributor roles, and surface ambiguous candidates for manual selection rather than creating duplicate labels.
- **Release Date, Media Format & Territory Hygiene**: Normalize unambiguous non-hyphenated release dates (e.g., `YYYY/MM/DD`, `YYYY.MM.DD`, `YYYY年M月D日`, ISO timestamps) into valid partial/full ISO dates so dates are never silently dropped; never fabricate date, country, media format, barcode, or catalog number; instruct online identification and evaluate storefront region evidence so digital releases neither default to `JP` solely from artist/platform nationality nor claim `XW` (Worldwide) solely from two observed regions.
- **Recording & Release Group Deduplication**: Extend existence pre-check to search existing MusicBrainz Recordings (`/ws/2/recording`) with strict version-type separation (Original vs Live/Remix/Instrumental/Karaoke/Remaster/Acoustic/Partial), Artist MBID verification, ISRC support, and duration rounding tolerance. Auto-bind only on verified fingerprint or exact ISRC+Artist+version+duration match; present title+Artist+duration matches (such as pre-release singles) as manual-review candidates (`NEEDS_REVIEW`) rather than guessing.
- **Source Prioritization, Duration Preservation & Factual Edit Note**: Order primary sources (official artist/label > digital stores/streaming > music databases > press releases), remove invalid/redirect-only links, preserve local vs platform durations without noisy overwrites within rounding tolerance, include cross-source conflicts and rationale, and generate strictly factual `edit_note` text that never claims unperformed manual review.
- **Unified Pre-Submission Validation**: Introduce a structured pre-submission validation report categorizing checks into `BLOCKING` errors, `WARNING` (manual confirmation required), and `INFO` notices covering entity binding, URL/link-type legality, date/territory/type/format legality, track count/order/number/duration integrity, and duplicate/mislinking risk. Surface the report and interactive Label/Recording candidate controls in the contributions workbench UI.

## Capabilities

### New Capabilities

_(none — all changes extend existing capabilities)_

### Modified Capabilities

- `musicbrainz-contribution`: Extend Release pre-check, Seeding payload construction, Label & Recording deduplication, URL normalization & relationship typing, Edit Note generation, and add unified pre-submission validation.
- `online-identification`: Tighten prompt/extraction rules for release dates, territories, media formats, and source URL normalization so upstream candidates do not fabricate region defaults (`JP`/`XW`) or pass raw redirect URLs.

## Impact

- **Backend**: `MusicBrainzUrlNormalizer` (new), `MusicBrainzLabelResolver` (new), `MusicBrainzRecordingMatcher` (new), `MusicBrainzPreSubmitValidator` (new), `MusicBrainzClient`, `MusicBrainzExistenceChecker`, `MusicBrainzSeedBuilder`, `MusicBrainzContributionService`, `MbContributionItem`, `OnlineIdentificationService`, `WebSearchClient`, `TagWriterService`/`MusicMetadata` (read-only ISRC support), `MbContributionServlet`.
- **Frontend & i18n**: `contributions.html`, `messages_zh_CN.properties`, `messages_en_US.properties`.
- **Tests**: New and updated unit/regression tests covering URL normalization, Label matching, Recording deduplication, date/territory guards, Edit Note accuracy, pre-submit validation, and a realistic end-to-end FACETS regression test without submitting live MusicBrainz edits.
- **Compatibility**: Backward-compatible with existing `mb-contributions.json`, audio fingerprinting, historical data merging, and startup reconciliation.
