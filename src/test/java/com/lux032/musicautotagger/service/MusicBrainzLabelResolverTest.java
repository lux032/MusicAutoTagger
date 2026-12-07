package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MbContributionItem;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MusicBrainzLabelResolverTest {

    private static MusicConfig newConfig() throws Exception {
        var ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @Test
    void matchesPunctuationAndUnicodeVariantsWithoutMutatingOfficialNameAndFlagsCorporateRole() {
        String mbid = "aaaa1111-1111-4111-8111-111111111111";
        MusicBrainzClient.LabelMatch mbLabel = new MusicBrainzClient.LabelMatch(
            mbid, "ANYCOLOR Inc.", "ANYCOLOR Inc.", "Original Production", "JP", null, null, 100,
            List.of("ANYCOLOR株式会社"));

        // 逗号差异：ANYCOLOR, Inc. -> 复用 ANYCOLOR Inc.，且保留 MB 官方正式名称，同时保留公司后缀角色核实警示
        MbContributionItem.LabelResolution res = MusicBrainzLabelResolver.evaluateCandidates(
            "ANYCOLOR, Inc.", "ANYCOLOR, Inc.", false, List.of(mbLabel));
        assertEquals(MbContributionItem.LabelResolutionStatus.RESOLVED, res.getStatus());
        assertEquals(mbid, res.getSelectedMbid());
        assertEquals("ANYCOLOR Inc.", res.getCanonicalName(), "不得篡改 MusicBrainz 实体正式名称");
        assertEquals("ANYCOLOR, Inc.", res.getRawName(), "保留原始来源名称");
        assertNotNull(res.getRoleWarning(), "即便 MB 类型为 Original Production，公司后缀来源名仍须提示核实发行厂牌与所属公司区别");

        // 全角 Unicode 与大小写差异同样能归一化召回并匹配
        MbContributionItem.LabelResolution fullWidth = MusicBrainzLabelResolver.evaluateCandidates(
            "ＡＮＹＣＯＬＯＲ，　ｉｎｃ．", "ＡＮＹＣＯＬＯＲ，　ｉｎｃ．", false, List.of(mbLabel));
        assertEquals(MbContributionItem.LabelResolutionStatus.RESOLVED, fullWidth.getStatus());
        assertEquals(mbid, fullWidth.getSelectedMbid());
        assertEquals("ANYCOLOR Inc.", fullWidth.getCanonicalName());

        // 非发行厂牌类型（如 Holding / Distributor / Rights Society）必须给出角色核实警示
        MusicBrainzClient.LabelMatch holdingLabel = new MusicBrainzClient.LabelMatch(
            mbid, "ANYCOLOR Inc.", "ANYCOLOR Inc.", "Holding", "JP", null, null, 100, List.of());
        MbContributionItem.LabelResolution holdingRes = MusicBrainzLabelResolver.evaluateCandidates(
            "ANYCOLOR, Inc.", "ANYCOLOR, Inc.", false, List.of(holdingLabel));
        assertEquals(MbContributionItem.LabelResolutionStatus.RESOLVED, holdingRes.getStatus());
        assertNotNull(holdingRes.getRoleWarning(), "Holding 类型应提示核实实际发行厂牌与母公司/版权方区别");
    }

    @Test
    void neverForceLinksOnFuzzyScoreOrAmbiguousCandidatesOrCoreStemOnlyMismatch() {
        // 1. 仅高模糊分（非归一化精确匹配）绝不自动关联
        MusicBrainzClient.LabelMatch fuzzyHit = new MusicBrainzClient.LabelMatch(
            "bbbb2222-2222-4222-8222-222222222222", "Nova Records", "Nova Records",
            "Original Production", "US", null, null, 94, List.of());
        MbContributionItem.LabelResolution fuzzyRes = MusicBrainzLabelResolver.evaluateCandidates(
            "Nova Music", "Nova Music", false, List.of(fuzzyHit));
        assertEquals(MbContributionItem.LabelResolutionStatus.AMBIGUOUS, fuzzyRes.getStatus());
        assertNull(fuzzyRes.getSelectedMbid(), "模糊高分候选不得强制自动绑定");
        assertEquals(1, fuzzyRes.getCandidates().size());

        // 2. 多个归一化同名候选 -> 交由人工确认
        MusicBrainzClient.LabelMatch dup1 = new MusicBrainzClient.LabelMatch(
            "cccc3333-3333-4333-8333-333333333331", "Starlight Records", "Starlight Records",
            "Original Production", "JP", "Japanese label", null, 100, List.of());
        MusicBrainzClient.LabelMatch dup2 = new MusicBrainzClient.LabelMatch(
            "cccc3333-3333-4333-8333-333333333332", "Starlight Records", "Starlight Records",
            "Original Production", "US", "US indie label", null, 100, List.of());
        MbContributionItem.LabelResolution ambig = MusicBrainzLabelResolver.evaluateCandidates(
            "Starlight Records", "Starlight Records", false, List.of(dup1, dup2));
        assertEquals(MbContributionItem.LabelResolutionStatus.AMBIGUOUS, ambig.getStatus());
        assertNull(ambig.getSelectedMbid());
        assertEquals(2, ambig.getCandidates().size());

        // 3. 去公司后缀主体匹配（"Aurora Co., Ltd." vs "Aurora"）-> 标记 AMBIGUOUS 供人工确认
        MusicBrainzClient.LabelMatch stemHit = new MusicBrainzClient.LabelMatch(
            "dddd4444-4444-4444-8444-444444444444", "Aurora", "Aurora",
            "Imprint", "JP", null, null, 95, List.of());
        MbContributionItem.LabelResolution stemRes = MusicBrainzLabelResolver.evaluateCandidates(
            "Aurora Co., Ltd.", "Aurora Co., Ltd.", false, List.of(stemHit));
        assertEquals(MbContributionItem.LabelResolutionStatus.AMBIGUOUS, stemRes.getStatus());
        assertNull(stemRes.getSelectedMbid());
        assertNotNull(stemRes.getRoleWarning(), "公司后缀应触发版权方/发行厂牌区分警示");

        // 4. 版权前缀 "℗ 2026 Example Music" 触发版权方警示
        MbContributionItem.LabelResolution cpRes = MusicBrainzLabelResolver.evaluateCandidates(
            "℗ 2026 Example Music", "Example Music", true, List.of());
        assertEquals(MbContributionItem.LabelResolutionStatus.NOT_FOUND, cpRes.getStatus());
        assertNotNull(cpRes.getRoleWarning());
        assertTrue(cpRes.getRoleWarning().contains("版权"));
    }

    @Test
    void parsesMusicBrainzLabelSearchJsonAccurately() throws Exception {
        MusicBrainzClient client = new MusicBrainzClient(newConfig());
        String json = """
            {
              "labels": [
                {
                  "id": "eeee5555-5555-4555-8555-555555555555",
                  "type": "Original Production",
                  "score": 100,
                  "name": "ANYCOLOR Inc.",
                  "sort-name": "ANYCOLOR Inc.",
                  "country": "JP",
                  "label-code": 12345,
                  "disambiguation": "Japanese entertainment company",
                  "aliases": [{"name": "ANYCOLOR株式会社"}]
                }
              ]
            }
            """;
        List<MusicBrainzClient.LabelMatch> parsed = client.parseLabelSearchResponse(json);
        assertEquals(1, parsed.size());
        MusicBrainzClient.LabelMatch m = parsed.get(0);
        assertEquals("eeee5555-5555-4555-8555-555555555555", m.mbid());
        assertEquals("ANYCOLOR Inc.", m.name());
        assertEquals("Original Production", m.type());
        assertEquals("JP", m.country());
        assertEquals(12345, m.labelCode());
        assertEquals(List.of("ANYCOLOR株式会社"), m.aliases());
    }
}
