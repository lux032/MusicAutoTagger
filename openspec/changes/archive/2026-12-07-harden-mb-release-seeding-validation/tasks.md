# Tasks

## 1. URL Normalization & Verified MusicBrainz Relationship Types

- [x] 1.1 Implement `MusicBrainzUrlNormalizer` with safe same-origin redirect unwrapping (e.g., `mora.jp/env?returnUrl=...`, LINE MUSIC launch, Spotify embed), tracking parameter stripping, MusicBrainz `URLCleanup` normalization, verified Release-URL `link_type` numeric ID mapping, source priority classification, and storefront territory extraction; integrate safe unwrapping into `WebSearchClient` without breaking existing tests. Verify via `MusicBrainzUrlNormalizerTest` and `WebSearchClientReliabilityAndUrlTest`.

## 2. MusicBrainz Label & Recording Search + Entity Resolution

- [x] 2.1 Extend `MusicBrainzClient` with `LabelMatch`, `searchLabels`/`searchLabelsAny` (`/ws/2/label`), `RecordingSearchHit`, and `searchRecordings` (`/ws/2/recording`), plus read-only `ISRC` tag reading in `MusicMetadata`/`TagWriterService`. Verify via `MusicBrainzClientContributionTest`.
- [x] 2.2 Extend `MbContributionItem` models with backward-compatible `LabelResolution`, `RecordingCandidate`, `FieldConflictNote`, `platformDurationMs`, `isrc`, and `recordingResolutionStatus`, and implement `MusicBrainzLabelResolver` with NFKC/case/punctuation/corporate-suffix normalization, copyright/agency role warnings, and no fuzzy auto-linking. Verify via `MusicBrainzLabelResolverTest`.
- [x] 2.3 Implement `MusicBrainzRecordingMatcher` with strict version isolation (Original/Live/Remix/Instrumental/Karaoke/Remaster/Acoustic/Partial), Artist MBID + ISRC + fingerprint + duration rounding checks, and `NEEDS_REVIEW` candidate retention; wire Label & Recording pre-check into `MusicBrainzExistenceChecker` and `MusicBrainzContributionService`. Verify via `MusicBrainzRecordingMatcherTest` and `MusicBrainzExistenceCheckerTest`.

## 3. Release Date, Territory, Source Hygiene, Edit Note & Pre-Submission Validator

- [x] 3.1 Update `OnlineIdentificationService` prompt and candidate parsing to prevent `JP`/`XW` default fabrication, normalize unambiguous dates and redirect URLs, and distinguish physical/digital/limited editions. Verify via `OnlineIdentificationServiceCreditsAndRegionTest`.
- [x] 3.2 Implement `MusicBrainzPreSubmitValidator` with structured `BLOCKING` / `WARNING` / `INFO` checks (entities, URL/link_type, date/country/type/format/barcode, track count/order/number/duration integrity, duplicate/mislink risk) and refactor `MusicBrainzSeedBuilder` to emit `labels.i.mbid`, `urls.z.link_type`, normalized dates, conflict notes, local/platform duration hygiene, and factual `edit_note`. Verify via `MusicBrainzSeedBuilderTest` and `MusicBrainzPreSubmitValidatorTest`.

## 4. API, Workbench UI & End-to-End Regression Verification

- [x] 4.1 Expose structured pre-submission validation, Label MBID override, and Recording candidate confirmation/unbinding in `MusicBrainzContributionService`, `MbContributionServlet`, `contributions.html`, and i18n bundles (`messages_zh_CN.properties`, `messages_en_US.properties`). Verify via `MbContributionServletTest` and `MusicBrainzContributionServiceTest`.
- [x] 4.2 Add comprehensive regression suite including the real-world FACETS (`フレン・E・ルスタリオ - FACETS`) case plus multi-platform and abnormal inputs (zero live MusicBrainz submissions), and run the full relevant Maven test suite (`mvn test`).
