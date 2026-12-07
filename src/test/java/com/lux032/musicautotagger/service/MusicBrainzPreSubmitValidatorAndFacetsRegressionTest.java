package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 综合回归测试：以「フレン・E・ルスタリオ - FACETS」作为真实回归案例，同时覆盖多平台链接、
 * Label 实体归一化复用、发行日期/地区护栏、Recording 去重隔离、Edit Note 真实性与提交前分级校验。
 * 全程不向 MusicBrainz 真实提交任何编辑。
 */
class MusicBrainzPreSubmitValidatorAndFacetsRegressionTest {

    private static final String ARTIST_MBID = "11111111-1111-4111-8111-111111111111";
    private static final String LABEL_MBID = "22222222-2222-4222-8222-222222222222";
    private static final String PRE_RELEASE_REC_MBID = "33333333-3333-4333-8333-333333333331";
    private static final String ISRC_REC_MBID = "33333333-3333-4333-8333-333333333333";

    private static MusicConfig newConfig() throws Exception {
        var ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @Test
    void facetsEndToEndRegressionCoversUrlsLabelDateTerritoryRecordingsEditNoteAndValidation(@TempDir Path tmp) throws Exception {
        MusicConfig config = newConfig();
        MbContributionStore store = new MbContributionStore(
            tmp.resolve("mb-contributions.json"), tmp.resolve("mb-contribution-covers"));

        // 模拟只读 MusicBrainzClient（绝不发外网或提交真实编辑）
        MusicBrainzClient stubClient = new MusicBrainzClient(config) {
            @Override
            public List<ReleaseSearchHit> searchReleasesByBarcode(String rawBarcode) { return List.of(); }

            @Override
            public List<ReleaseSearchHit> searchReleasesByCatalogNumber(String rawCatno, String artist) { return List.of(); }

            @Override
            public List<ReleaseGroupSearchHit> searchReleaseGroups(String title, String artistName, String artistMbid, int limit) {
                return List.of();
            }

            @Override
            public List<LabelMatch> searchLabelsAny(List<String> queryNames, int limit) {
                return List.of(new LabelMatch(
                    LABEL_MBID, "ANYCOLOR Inc.", "ANYCOLOR Inc.", "Original Production", "JP",
                    null, null, 100, List.of("ANYCOLOR株式会社")));
            }

            @Override
            public RecordingSearchPage searchRecordingsPage(String title, String artistName, String artistMbid,
                                                            String isrc, int limit) {
                if ("JPAC02600003".equals(isrc)) {
                    List<RecordingSearchHit> hits = List.of(new RecordingSearchHit(
                        ISRC_REC_MBID, "Starlight Path", 240000L, null, false,
                        "フレン・E・ルスタリオ", List.of("フレン・E・ルスタリオ"), List.of(ARTIST_MBID),
                        List.of("JPAC02600003"), "2026-03-01", List.of(), 100));
                    return new RecordingSearchPage(hits, hits.size());
                }
                if ("Opening Facet".equals(title)) {
                    // 先行配信单曲（无 ISRC）+ 一个同名 Live 版本（应被严格排除）
                    List<RecordingSearchHit> hits = List.of(
                        new RecordingSearchHit(
                            PRE_RELEASE_REC_MBID, "Opening Facet", 210000L, null, false,
                            "フレン・E・ルスタリオ", List.of("フレン・E・ルスタリオ"), List.of(ARTIST_MBID),
                            List.of(), "2026-04-01",
                            List.of(new RecordingReleaseSummary("44444444-4444-4444-8444-444444444444",
                                "Opening Facet", "2026-04-01", "XW", "Official", "single")),
                            100),
                        new RecordingSearchHit(
                            "33333333-3333-4333-8333-333333333399", "Opening Facet (Live)", 210200L, "live", false,
                            "フレン・E・ルスタリオ", List.of("フレン・E・ルスタリオ"), List.of(ARTIST_MBID),
                            List.of(), "2026-04-10", List.of(), 99)
                    );
                    return new RecordingSearchPage(hits, hits.size());
                }
                return new RecordingSearchPage(List.of(), 0);
            }

            @Override
            public java.util.Optional<LabelMatch> getLabelById(String rawMbid) {
                if (LABEL_MBID.equalsIgnoreCase(rawMbid)) {
                    return java.util.Optional.of(new LabelMatch(
                        LABEL_MBID, "ANYCOLOR Inc.", "ANYCOLOR Inc.", "Original Production", "JP",
                        null, null, 100, List.of("ANYCOLOR株式会社")));
                }
                return java.util.Optional.empty();
            }

            @Override
            public java.util.Optional<RecordingSearchHit> getRecordingSummaryById(String rawMbid) {
                if (PRE_RELEASE_REC_MBID.equalsIgnoreCase(rawMbid)) {
                    return java.util.Optional.of(new RecordingSearchHit(
                        PRE_RELEASE_REC_MBID, "Opening Facet", 210000L, null, false,
                        "フレン・E・ルスタリオ", List.of("フレン・E・ルスタリオ"), List.of(ARTIST_MBID),
                        List.of(), "2026-04-01", List.of(), 100));
                }
                return java.util.Optional.empty();
            }
        };

        MbContributionItem item = new MbContributionItem();
        item.setId("facets-case");
        item.setStatus(MbContributionItem.Status.CHECKING);
        MbContributionItem.ReleaseDraft draft = item.getDraft();
        draft.setTitle("FACETS");
        draft.setAlbumArtist("フレン・E・ルスタリオ");
        draft.setAlbumArtists(List.of("フレン・E・ルスタリオ"));
        // 非连字符合法日期，验证能准确归一化并传入 events.0.date.*
        draft.setReleaseDate("2026/05/13");
        // 先故意设为 XW（仅观察到 JP + US 两区商店）验证防盲判 XW 告警
        draft.setCountry("XW");
        draft.setReleaseType("ep");
        draft.setMediaFormat("Digital Media");
        draft.setLabel("ANYCOLOR, Inc.");
        draft.setOfficialCandidate(true);
        draft.setTrackCoverage(1.0);

        MbContributionItem.EntityMbidRef artistRef = new MbContributionItem.EntityMbidRef();
        artistRef.setMbid(ARTIST_MBID);
        artistRef.setDisplayName("フレン・E・ルスタリオ");
        artistRef.setCanonicalName("フレン・E・ルスタリオ");
        draft.setEntityMbids(Map.of(MusicBrainzArtistCache.normalizePersonKey("フレン・E・ルスタリオ"), artistRef));

        // 混合多种真实来源：mora 跳转链接、重复 mora 链接、OTOTOY、Apple Music JP & US、Spotify、官网、通稿、无效短链
        draft.setSourceUrls(List.of(
            src("https://mora.jp/env?returnUrl=%2Fpackage%2F43000074%2FTCJPR0002038824_hires%2F%3F", "mora Hi-Res", "HIGH"),
            src("https://mora.jp/package/43000074/TCJPR0002038824_hires/?utm_source=test", "mora dup", "HIGH"),
            src("https://ototoy.jp/_/default/p/2500001", "OTOTOY", "HIGH"),
            src("https://geo.music.apple.com/jp/album/facets/1800000001?uo=4", "Apple Music JP", "HIGH"),
            src("https://music.apple.com/us/album/facets/1800000001", "Apple Music US", "HIGH"),
            src("https://open.spotify.com/intl-ja/album/6FacetsAlbumId123456?si=trackme", "Spotify", "HIGH"),
            src("https://www.nijisanji.jp/music/facets", "NIJISANJI Official", "HIGH"),
            src("https://prtimes.jp/main/html/rd/p/000001234.000030865.html", "PR TIMES", "MEDIUM"),
            src("https://spotify.link/opaqueRedirect", "Spotify Short", "HIGH")
        ));

        MbContributionItem.ContributionTrack t1 = track(1, "Opening Facet", 210600L, 210000L, "LOCAL_PRECISE", null);
        MbContributionItem.ContributionTrack t2 = track(2, "Facet Interlude", 185200L, 185000L, "LOCAL_PRECISE", null);
        MbContributionItem.ContributionTrack t3 = track(3, "Starlight Path", 240400L, 240000L, "LOCAL_PRECISE", "JPAC02600003");
        draft.setTracks(List.of(t1, t2, t3));

        MbContributionItem.FieldConflictNote conflict = new MbContributionItem.FieldConflictNote();
        conflict.setField("label");
        conflict.setSummary("mora 标注为 ANYCOLOR, Inc.，MusicBrainz 既有厂牌正式名为 ANYCOLOR Inc.");
        conflict.setAdoptedValue("ANYCOLOR Inc. (" + LABEL_MBID + ")");
        conflict.setRationale("归一化复用既有厂牌实体");
        draft.setConflictNotes(List.of(conflict));

        store.upsert(item);
        MusicBrainzExistenceChecker checker = new MusicBrainzExistenceChecker(stubClient);
        try (MusicBrainzContributionService svc = new MusicBrainzContributionService(
                config, store, stubClient, null, checker, null, null, null, null, null)) {

            MusicBrainzContributionService.DetailView view = svc.recheck(item.getId());
            MusicBrainzSeedBuilder.SeedPayload seed = view.seedPayload();
            assertTrue(seed.seedable());

            Map<String, String> fields = new LinkedHashMap<>();
            seed.fields().forEach(f -> fields.put(f.name(), f.value()));

            // 1. 日期正确归一化并传递到 events.0.date.*
            assertEquals("2026", fields.get("events.0.date.year"));
            assertEquals("5", fields.get("events.0.date.month"));
            assertEquals("13", fields.get("events.0.date.day"));

            // 2. Label 通过归一化复用已有 ANYCOLOR Inc. MBID（不创建重复 Label，不篡改 MB 官方名称）
            assertEquals(LABEL_MBID, fields.get("labels.0.mbid"));
            assertNull(fields.get("labels.0.name"), "已绑定 MBID 时传 labels.0.mbid 而非未绑定纯文本");
            assertEquals("ANYCOLOR Inc.", view.item().getDraft().getLabelResolutions().get(0).getCanonicalName());

            // 3. URL 安全解包、去重、权威排序并匹配经核验的 link_type ID
            Map<String, String> urlToLinkType = new LinkedHashMap<>();
            for (int i = 0; i < 10; i++) {
                String u = fields.get("urls." + i + ".url");
                if (u == null) break;
                urlToLinkType.put(u, fields.get("urls." + i + ".link_type"));
            }
            assertEquals("288", urlToLinkType.get("https://nijisanji.jp/music/facets"));
            assertEquals("74", urlToLinkType.get("https://mora.jp/package/43000074/TCJPR0002038824_hires/"));
            assertEquals("74", urlToLinkType.get("https://ototoy.jp/_/default/p/2500001"));
            assertEquals("980", urlToLinkType.get("https://music.apple.com/jp/album/1800000001"));
            assertEquals("980", urlToLinkType.get("https://music.apple.com/us/album/1800000001"));
            assertEquals("85", urlToLinkType.get("https://open.spotify.com/album/6FacetsAlbumId123456"));
            assertFalse(urlToLinkType.containsKey("https://prtimes.jp/main/html/rd/p/000001234.000030865.html"),
                "通稿不应写入 Release urls.*，仅留 edit_note");
            assertFalse(urlToLinkType.keySet().stream().anyMatch(u -> u.contains("spotify.link") || u.contains("/env")),
                "跳转链接与短链绝不得出现在 Release urls.*");

            // 4. Recording 去重：Track 1 留待人工审核（不强绑），Track 3 经精确 ISRC 自动绑定
            assertNull(fields.get("mediums.0.track.0.recording"), "无 ISRC 的先行配信候选不得自动强绑");
            assertEquals(ISRC_REC_MBID, fields.get("mediums.0.track.2.recording"));
            MbContributionItem.ContributionTrack savedT1 = view.item().getDraft().getTracks().get(0);
            assertEquals(MbContributionItem.RecordingResolutionStatus.NEEDS_REVIEW, savedT1.getRecordingResolutionStatus());
            assertEquals(1, savedT1.getRecordingCandidates().size(), "Live 版本必须被严格排除，仅保留原版候选");
            assertEquals(PRE_RELEASE_REC_MBID, savedT1.getRecordingCandidates().get(0).getRecordingId());

            // 5. Edit Note 真实性：未审阅前不得声称已审阅，且不包含无效跳转链接、包含通稿与冲突依据
            String note = fields.get("edit_note");
            assertFalse(note.contains("reviewed by editor before submission"));
            assertTrue(note.contains("https://mora.jp/package/43000074/TCJPR0002038824_hires/"));
            assertTrue(note.contains("https://prtimes.jp/main/html/rd/p/000001234.000030865.html"));
            assertFalse(note.contains("spotify.link"));
            assertFalse(note.contains("mora.jp/env"));
            assertTrue(note.contains("Source discrepancies & rationale:"));

            // 6. 提交前分级校验：JP+US 两区标 XW 触发 WARNING；待审核 Recording 触发 WARNING；本地与平台 600ms 误差不触发冲突警告
            MusicBrainzPreSubmitValidator.ValidationReport report = seed.validation();
            assertTrue(report.validForSeed());
            assertEquals(0, report.blockingCount());
            assertTrue(report.issues().stream().anyMatch(i ->
                i.severity() == MusicBrainzPreSubmitValidator.Severity.WARNING
                    && "TERRITORY_XW_INSUFFICIENT_EVIDENCE".equals(i.code())));
            assertTrue(report.issues().stream().anyMatch(i ->
                i.severity() == MusicBrainzPreSubmitValidator.Severity.WARNING
                    && "RECORDING_CANDIDATES_NEED_REVIEW".equals(i.code())));
            assertFalse(report.issues().stream().anyMatch(i -> "TRACK_DURATION_DISCREPANCY".equals(i.code())),
                "600ms 合理取整误差不得触发时长冲突警告");

            // 7. 人工在工作台确认 Track 1 先行配信 Recording 并改为留空 country 后，Recording 正确输出且 XW 警告消除
            MusicBrainzContributionService.DraftPatch confirmPatch = new MusicBrainzContributionService.DraftPatch(
                null, null, null, null, null, "", null, null, null, null, null, null, null,
                null, Map.of("1:1", PRE_RELEASE_REC_MBID));
            MusicBrainzContributionService.DetailView afterConfirm = svc.updateDraft(item.getId(), confirmPatch);
            Map<String, String> afterFields = new LinkedHashMap<>();
            afterConfirm.seedPayload().fields().forEach(f -> afterFields.put(f.name(), f.value()));
            assertEquals(PRE_RELEASE_REC_MBID, afterFields.get("mediums.0.track.0.recording"));
            assertNull(afterFields.get("events.0.country"));
            assertFalse(afterConfirm.seedPayload().validation().issues().stream()
                .anyMatch(i -> "TERRITORY_XW_INSUFFICIENT_EVIDENCE".equals(i.code())));
            assertTrue(afterFields.get("edit_note").contains("adjusted in workbench"));
        }
    }

    @Test
    void blocksSeedingOnBlockingValidationErrorsAndWarnsOnJpDefaultAndLargeDurationGap() {
        MbContributionItem item = new MbContributionItem();
        item.setId("invalid-case");
        item.setStatus(MbContributionItem.Status.READY_TO_SEED);
        item.setCheckCase(MbContributionItem.CheckCase.MISSING_RELEASE_GROUP);
        MbContributionItem.ReleaseDraft d = item.getDraft();
        d.setOfficialCandidate(true);
        d.setTrackCoverage(1.0);
        d.setTitle("Test Album");
        d.setAlbumArtist("Test Artist");
        d.setAlbumArtists(List.of("Test Artist"));
        d.setReleaseDate("2026-02-31"); // 非法日历日期 -> BLOCKING
        d.setCountry("JPN"); // 非两位 ISO -> BLOCKING
        d.setBarcode("NOT-DIGITS"); // 非法条码 -> BLOCKING
        d.setMediaFormat("Digital Media");
        d.setSourceUrls(List.of(src("https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy", "Spotify", "HIGH")));
        MbContributionItem.ContributionTrack t1 = track(1, "Song 1", 200000L, 200000L, "LOCAL_PRECISE", null);
        MbContributionItem.ContributionTrack tDup = track(1, "Song 2", 180000L, 180000L, "LOCAL_PRECISE", null); // 重复曲目号 -> BLOCKING
        d.setTracks(List.of(t1, tDup));

        MusicBrainzSeedBuilder.SeedPayload blocked = MusicBrainzSeedBuilder.build(item);
        assertFalse(blocked.seedable());
        assertEquals("mb.contribution.seed.validation.blocked", blocked.blockedReason());
        assertTrue(blocked.fields().isEmpty());
        assertTrue(blocked.validation().blockingCount() >= 4);
        assertTrue(blocked.validation().issues().stream().anyMatch(i -> "RELEASE_DATE_INVALID".equals(i.code())));
        assertTrue(blocked.validation().issues().stream().anyMatch(i -> "COUNTRY_INVALID".equals(i.code())));
        assertTrue(blocked.validation().issues().stream().anyMatch(i -> "BARCODE_INVALID".equals(i.code())));
        assertTrue(blocked.validation().issues().stream().anyMatch(i -> "TRACK_NUMBER_DUPLICATE".equals(i.code())));

        // 修正阻断错误后：检查 JP 默认地区告警（有 Spotify 国际链接）与 12 秒时长大差异告警
        d.setReleaseDate("2026年5月13日");
        d.setCountry("JP");
        d.setBarcode(null);
        tDup.setTrackNo(2);
        tDup.setDurationMs(192000L);
        tDup.setPlatformDurationMs(180000L);

        MusicBrainzSeedBuilder.SeedPayload ok = MusicBrainzSeedBuilder.build(item);
        assertTrue(ok.seedable());
        assertEquals(0, ok.validation().blockingCount());
        assertTrue(ok.validation().issues().stream().anyMatch(i ->
            i.severity() == MusicBrainzPreSubmitValidator.Severity.WARNING
                && "TERRITORY_JP_CONFLICTS_GLOBAL".equals(i.code())));
        assertTrue(ok.validation().issues().stream().anyMatch(i ->
            i.severity() == MusicBrainzPreSubmitValidator.Severity.WARNING
                && "TRACK_DURATION_DISCREPANCY".equals(i.code())));
        assertTrue(ok.validation().issues().stream().anyMatch(i ->
            i.severity() == MusicBrainzPreSubmitValidator.Severity.INFO
                && "RELEASE_DATE_NORMALIZED".equals(i.code())));
        // P2-21: 大时长差异必须自动写入 Edit Note 的 Source discrepancies & rationale 段落
        assertTrue(ok.editNote().contains("Source discrepancies & rationale:"));
        assertTrue(ok.editNote().contains("192.0s"));
    }

    @Test
    void hardensDateTimestampCountryGapSkippedChecksBlockedReportMergeAndSourceDedupe() {
        // P2-19: 严格 ISO 时间戳解析（拒绝非时间戳范围文本与非法时间）
        assertEquals("2026-05-13", MusicBrainzSeedBuilder.normalizeReleaseDate("2026-05-13T00:00:00Z"));
        assertNull(MusicBrainzSeedBuilder.normalizeReleaseDate("2026-05-13 to 2026-05-20"));
        assertNull(MusicBrainzSeedBuilder.normalizeReleaseDate("2026-05-13T99:99:99Z"));

        // P2-15: ZZ 非合法 MB 地区码，XW/XE/JP 合法
        assertFalse(MusicBrainzPreSubmitValidator.isValidMusicBrainzCountryCode("ZZ"));
        assertTrue(MusicBrainzPreSubmitValidator.isValidMusicBrainzCountryCode("XW"));
        assertTrue(MusicBrainzPreSubmitValidator.isValidMusicBrainzCountryCode("JP"));

        // P2-32: 早期 blocked() 载荷必须同时令 validation.validForSeed() == false
        MbContributionItem terminal = new MbContributionItem();
        terminal.setId("term-1");
        terminal.setStatus(MbContributionItem.Status.COMPLETED);
        MusicBrainzSeedBuilder.SeedPayload termSeed = MusicBrainzSeedBuilder.build(terminal);
        assertFalse(termSeed.seedable());
        assertFalse(termSeed.validation().validForSeed());
        assertTrue(termSeed.validation().blockingCount() >= 1);

        // P2-20 & P2-31 & P2-16 & P2-22: 跳号阻断、SKIPPED 告警、忽略推断 US 地区与实体邮购、无平台对比不发 TRACK_DURATION_MEASURED
        MbContributionItem item = new MbContributionItem();
        item.setId("hardening-1");
        item.setStatus(MbContributionItem.Status.READY_TO_SEED);
        item.setCheckCase(MbContributionItem.CheckCase.MISSING_RELEASE_GROUP);
        MbContributionItem.ReleaseDraft d = item.getDraft();
        d.setOfficialCandidate(true);
        d.setTrackCoverage(1.0);
        d.setTitle("Gap Test");
        d.setAlbumArtist("Artist");
        d.setAlbumArtists(List.of("Artist"));
        d.setReleaseDate("2026-05-13");
        d.setCountry("XW");
        d.setMediaFormat("Digital Media");
        d.setLabel("Indie Label");
        MbContributionItem.LabelResolution skippedLabel = new MbContributionItem.LabelResolution();
        skippedLabel.setRawName("Indie Label");
        skippedLabel.setStatus(MbContributionItem.LabelResolutionStatus.SKIPPED);
        d.setLabelResolutions(List.of(skippedLabel));
        // JP mora + 缺省国码 Apple (inferred US) + CDJapan (实体邮购) -> 仅 1 个有效数字地区 JP，不得豁免 XW 告警
        d.setSourceUrls(List.of(
            src("https://mora.jp/package/43000074/TCJPR0002038824_hires/", "mora", "HIGH"),
            src("https://music.apple.com/album/gap-test/1800000001", "Apple Default", "HIGH"),
            src("https://www.cdjapan.co.jp/product/ACN-10001", "CDJapan", "HIGH")
        ));
        MbContributionItem.ContributionTrack g1 = track(1, "Track 1", 200000L, 0L, "LOCAL_PRECISE", null);
        g1.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.SKIPPED);
        MbContributionItem.ContributionTrack g3 = track(3, "Track 3", 210000L, 0L, "LOCAL_PRECISE", null);
        d.setTracks(List.of(g1, g3));

        MusicBrainzSeedBuilder.SeedPayload gapBlocked = MusicBrainzSeedBuilder.build(item);
        assertFalse(gapBlocked.seedable());
        assertTrue(gapBlocked.validation().issues().stream().anyMatch(i ->
            i.severity() == MusicBrainzPreSubmitValidator.Severity.BLOCKING && "TRACK_NUMBER_GAP".equals(i.code())));
        assertTrue(gapBlocked.validation().issues().stream().anyMatch(i ->
            i.severity() == MusicBrainzPreSubmitValidator.Severity.WARNING && "LABEL_MBID_SKIPPED".equals(i.code())));
        assertTrue(gapBlocked.validation().issues().stream().anyMatch(i ->
            i.severity() == MusicBrainzPreSubmitValidator.Severity.WARNING && "RECORDING_CHECK_SKIPPED".equals(i.code())));
        assertTrue(gapBlocked.validation().issues().stream().anyMatch(i ->
            i.severity() == MusicBrainzPreSubmitValidator.Severity.WARNING && "TERRITORY_XW_INSUFFICIENT_EVIDENCE".equals(i.code())));
        assertFalse(gapBlocked.validation().issues().stream().anyMatch(i -> "TRACK_DURATION_MEASURED".equals(i.code())),
            "缺少平台对比时长时不得宣称实测与平台一致");

        // P2-23 & P2-24: 篡改曲目位置值和 URL link_type 必须被统一校验器阻断
        g3.setTrackNo(2);
        List<MusicBrainzSeedBuilder.SeedField> tamperedFields = List.of(
            new MusicBrainzSeedBuilder.SeedField("mediums.0.track.0.name", "Track 3"),
            new MusicBrainzSeedBuilder.SeedField("mediums.0.track.0.number", "1"),
            new MusicBrainzSeedBuilder.SeedField("mediums.0.track.0.length", "210000"),
            new MusicBrainzSeedBuilder.SeedField("mediums.0.track.1.name", "Track 1"),
            new MusicBrainzSeedBuilder.SeedField("mediums.0.track.1.number", "2"),
            new MusicBrainzSeedBuilder.SeedField("mediums.0.track.1.length", "200000"),
            new MusicBrainzSeedBuilder.SeedField("urls.0.url", "https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy"),
            new MusicBrainzSeedBuilder.SeedField("urls.0.link_type", "76") // 错把 Discogs(76) 配给 Spotify
        );
        MusicBrainzPreSubmitValidator.ValidationReport tamperReport = MusicBrainzPreSubmitValidator.validate(
            item, tamperedFields, List.of(), 1, false);
        assertFalse(tamperReport.validForSeed());
        assertTrue(tamperReport.issues().stream().anyMatch(i -> "SEED_TRACK_TRANSMISSION_LOSS".equals(i.code())));
        assertTrue(tamperReport.issues().stream().anyMatch(i -> "SEED_DURATION_TRANSMISSION_LOSS".equals(i.code())));
        assertTrue(tamperReport.issues().stream().anyMatch(i -> "SEED_URL_LINK_TYPE_INVALID".equals(i.code())));

        // P2-3 & P2-2 & P2-4: 合并预检结果时保留并发手工 Label 覆写与 MANUAL_NEW，同时传播清除过时自动绑定
        MbContributionItem.ReleaseDraft live = new MbContributionItem.ReleaseDraft();
        live.setLabel("ANYCOLOR, Inc.");
        MbContributionItem.LabelResolution manualLabel = new MbContributionItem.LabelResolution();
        manualLabel.setRawName("ANYCOLOR, Inc.");
        manualLabel.setStatus(MbContributionItem.LabelResolutionStatus.RESOLVED);
        manualLabel.setSelectedMbid(LABEL_MBID);
        manualLabel.setManualOverride(true);
        live.setLabelResolutions(List.of(manualLabel));
        MbContributionItem.ContributionTrack liveT1 = track(1, "A", 200000L, 200000L, "LOCAL_PRECISE", null);
        liveT1.setExistingRecordingId(ISRC_REC_MBID);
        liveT1.setExistingRecordingSource("ISRC_EXACT");
        liveT1.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED);
        MbContributionItem.ContributionTrack liveT2 = track(2, "B", 200000L, 200000L, "LOCAL_PRECISE", null);
        liveT2.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.MANUAL_NEW);
        live.setTracks(List.of(liveT1, liveT2));

        MbContributionItem.ReleaseDraft enriched = new MbContributionItem.ReleaseDraft();
        enriched.setLabel("ANYCOLOR, Inc.");
        MbContributionItem.LabelResolution freshLabel = new MbContributionItem.LabelResolution();
        freshLabel.setRawName("ANYCOLOR, Inc.");
        freshLabel.setStatus(MbContributionItem.LabelResolutionStatus.NOT_FOUND);
        enriched.setLabelResolutions(List.of(freshLabel));
        MbContributionItem.ContributionTrack enrT1 = track(1, "A", 200000L, 200000L, "LOCAL_PRECISE", null);
        enrT1.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.NOT_FOUND);
        MbContributionItem.ContributionTrack enrT2 = track(2, "B", 200000L, 200000L, "LOCAL_PRECISE", null);
        enrT2.setExistingRecordingId(PRE_RELEASE_REC_MBID);
        enrT2.setRecordingResolutionStatus(MbContributionItem.RecordingResolutionStatus.AUTO_MATCHED);
        enriched.setTracks(List.of(enrT1, enrT2));

        MusicBrainzContributionService.mergeEnrichedEntityResolutions(live, enriched);
        assertEquals(LABEL_MBID, live.getLabelResolutions().get(0).getSelectedMbid(), "并发手工 Label 覆写必须保留");
        assertNull(live.getTracks().get(0).getExistingRecordingId(), "新检索否决旧自动绑定后必须同步清除");
        assertNull(live.getTracks().get(1).getExistingRecordingId(), "用户 MANUAL_NEW 决策不得被重检覆盖");
        assertEquals(MbContributionItem.RecordingResolutionStatus.MANUAL_NEW,
            live.getTracks().get(1).getRecordingResolutionStatus());

        // P2-14: 同一规范 URL 碰撞时保留更高可信度（HIGH > LOW）并自动勾选 included
        com.lux032.musicautotagger.model.ReviewItem.OnlineEvidence lowEv =
            new com.lux032.musicautotagger.model.ReviewItem.OnlineEvidence();
        lowEv.setUrl("https://mora.jp/env?returnUrl=%2Fpackage%2F43000074%2FTCJPR0002038824_hires%2F");
        lowEv.setReliability("LOW");
        com.lux032.musicautotagger.model.ReviewItem.OnlineEvidence highEv =
            new com.lux032.musicautotagger.model.ReviewItem.OnlineEvidence();
        highEv.setUrl("https://mora.jp/package/43000074/TCJPR0002038824_hires/");
        highEv.setTitle("mora Direct");
        highEv.setReliability("HIGH");
        List<MbContributionItem.SourceUrlEntry> deduped =
            MusicBrainzContributionService.buildSourceEntries(List.of(lowEv, highEv), null);
        assertEquals(1, deduped.size());
        assertEquals("HIGH", deduped.get(0).getReliability());
        assertTrue(deduped.get(0).isIncluded());
        assertEquals("mora Direct", deduped.get(0).getTitle());
    }

    private static MbContributionItem.SourceUrlEntry src(String url, String title, String rel) {
        MbContributionItem.SourceUrlEntry e = new MbContributionItem.SourceUrlEntry();
        e.setUrl(url);
        e.setTitle(title);
        e.setReliability(rel);
        e.setIncluded(true);
        return e;
    }

    private static MbContributionItem.ContributionTrack track(int no, String title, long localMs,
                                                              long platformMs, String durSource, String isrc) {
        MbContributionItem.ContributionTrack t = new MbContributionItem.ContributionTrack();
        t.setDiscNo(1);
        t.setTrackNo(no);
        t.setTitle(title);
        t.setArtist("フレン・E・ルスタリオ");
        t.setArtists(List.of("フレン・E・ルスタリオ"));
        t.setDurationMs(localMs);
        t.setPlatformDurationMs(platformMs);
        t.setDurationSource(durSource);
        t.setIsrc(isrc);
        t.setLocalFilePath("/Music/FACETS/0" + no + ".flac");
        t.setMatchedConfidence(1.0);
        return t;
    }
}
