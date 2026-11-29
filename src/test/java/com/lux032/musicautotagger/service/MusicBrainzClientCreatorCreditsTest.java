package com.lux032.musicautotagger.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class MusicBrainzClientCreatorCreditsTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private MusicBrainzClient client;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<MusicConfig> constructor = MusicConfig.class.getDeclaredConstructor();
        constructor.setAccessible(true);
        client = new MusicBrainzClient(constructor.newInstance());
    }

    private MusicMetadata parse(String json) throws Exception {
        JsonNode root = mapper.readTree(json);
        MusicMetadata metadata = new MusicMetadata();
        client.parseCreatorCredits(root, metadata);
        return metadata;
    }

    @Test
    void extractsArrangersFromRecordingAndWorkLevelRelations() throws Exception {
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"arranger","artist":{"name":"Rec Arranger"}},
              {"type":"instrument arranger","artist":{"name":"Strings Arranger"}},
              {"type":"vocal arranger","artist":{"name":"Vocal Arranger"}},
              {"type":"performance","work":{"relations":[
                {"type":"orchestrator","artist":{"name":"Orchestrator"}},
                {"type":"arranger","artist":{"name":"Rec Arranger"}},
                {"type":"composer","artist":{"name":"Work Composer"}},
                {"type":"lyricist","artist":{"name":"Work Lyricist"}}
              ]}}
            ]}
            """);

        assertEquals("Rec Arranger, Strings Arranger, Vocal Arranger, Orchestrator", md.getArranger());
        assertEquals("Work Composer", md.getComposer());
        assertEquals("Work Lyricist", md.getLyricist());
        assertEquals(java.util.List.of("Rec Arranger", "Strings Arranger", "Vocal Arranger", "Orchestrator"), md.getArrangers());
    }

    @Test
    void substringNamesAreNotTreatedAsDuplicates() throws Exception {
        // 旧实现用 contains 判重，"Ann" 会被当成已存在于 "Anna" 中而丢失
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"composer","artist":{"name":"Anna"}},
              {"type":"lyricist","artist":{"name":"Anna"}},
              {"type":"performance","work":{"relations":[
                {"type":"composer","artist":{"name":"Ann"}},
                {"type":"composer","artist":{"name":"Anna"}},
                {"type":"writer","artist":{"name":"Ann"}}
              ]}}
            ]}
            """);

        assertEquals("Anna, Ann", md.getComposer());
        assertEquals("Anna, Ann", md.getLyricist());
        assertEquals(java.util.List.of("Anna", "Ann"), md.getComposers());
        assertEquals(java.util.List.of("Anna", "Ann"), md.getLyricists());
        assertNull(md.getArranger());
    }

    @Test
    void writerCountsAsBothComposerAndLyricist() throws Exception {
        // writer = 词曲作者、分工不明；只录了 writer 的作品也必须有作曲
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"performance","work":{"relations":[
                {"type":"writer","artist":{"name":"Songwriter"}}
              ]}}
            ]}
            """);

        assertEquals("Songwriter", md.getComposer());
        assertEquals("Songwriter", md.getLyricist());
    }

    @Test
    void writerIsMergedWithExplicitCreditsWithoutDuplicates() throws Exception {
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"performance","work":{"relations":[
                {"type":"composer","artist":{"name":"Composer"}},
                {"type":"lyricist","artist":{"name":"Lyricist"}},
                {"type":"writer","artist":{"name":"Composer"}},
                {"type":"writer","artist":{"name":"Co-writer"}}
              ]}}
            ]}
            """);

        assertEquals("Composer, Co-writer", md.getComposer());
        assertEquals("Lyricist, Composer, Co-writer", md.getLyricist());
    }

    @Test
    void workLevelLibrettistCountsAsLyricist() throws Exception {
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"performance","work":{"relations":[
                {"type":"librettist","artist":{"name":"Librettist"}}
              ]}}
            ]}
            """);

        assertEquals("Librettist", md.getLyricist());
        assertNull(md.getComposer());
    }

    @Test
    void unrelatedRelationTypesAndBlankNamesAreIgnored() throws Exception {
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"producer","artist":{"name":"Producer"}},
              {"type":"arranger","artist":{"name":"  "}},
              {"type":"mix","artist":{"name":"Mixer"}}
            ]}
            """);

        assertNull(md.getComposer());
        assertNull(md.getLyricist());
        assertNull(md.getArranger());
    }

    @Test
    void missingRelationsLeavesMetadataUntouched() throws Exception {
        MusicMetadata md = parse("{}");
        assertNull(md.getArranger());
        assertNull(md.getComposer());
    }

    @Test
    void extractsAlignedCreatorMbidsFromRecordingAndWorkRelations() throws Exception {
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"arranger","artist":{"id":"11111111-1111-4111-8111-111111111111","name":"Rec Arranger"}},
              {"type":"performance","work":{"relations":[
                {"type":"composer","artist":{"id":"22222222-2222-4222-8222-222222222222","name":"Work Composer"}},
                {"type":"writer","artist":{"id":"33333333-3333-4333-8333-333333333333","name":"Co Writer"}}
              ]}}
            ]}
            """);

        assertEquals(java.util.List.of("11111111-1111-4111-8111-111111111111"), md.getArrangerIds());
        assertEquals(java.util.List.of("22222222-2222-4222-8222-222222222222", "33333333-3333-4333-8333-333333333333"), md.getComposerIds());
        assertEquals(java.util.List.of("33333333-3333-4333-8333-333333333333"), md.getLyricistIds());
    }

    @Test
    void omitsCreatorMbidsWhenAnyPersonLacksId() throws Exception {
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"composer","artist":{"id":"22222222-2222-4222-8222-222222222222","name":"A"}},
              {"type":"composer","artist":{"name":"B"}}
            ]}
            """);

        assertEquals(java.util.List.of("A", "B"), md.getComposers());
        assertNull(md.getComposerIds());
    }

    @Test
    void omitsCreatorMbidsWhenSameNameHasConflictingIds() throws Exception {
        MusicMetadata md = parse("""
            {"relations":[
              {"type":"composer","artist":{"id":"11111111-1111-4111-8111-111111111111","name":"A"}},
              {"type":"composer","artist":{"id":"22222222-2222-4222-8222-222222222222","name":"A"}}
            ]}
            """);

        assertEquals(java.util.List.of("A"), md.getComposers());
        assertNull(md.getComposerIds());
    }

    @Test
    void skipsWorkLyricistsForKaraokeAttributeWhileKeepingComposerWriterAndArranger() throws Exception {
        MusicMetadata md = parse("""
            {
              "id":"aaaa1111-1111-4111-8111-111111111111",
              "title":"キセキ色 (ver.2)",
              "relations":[
                {"type":"arranger","artist":{"id":"11111111-1111-4111-8111-111111111111","name":"Naozumi Mabuchi"}},
                {"type":"performance","attributes":["karaoke"],"work":{"relations":[
                  {"type":"composer","artist":{"id":"11111111-1111-4111-8111-111111111111","name":"Naozumi Mabuchi"}},
                  {"type":"writer","artist":{"id":"22222222-2222-4222-8222-222222222222","name":"Co Writer"}},
                  {"type":"lyricist","artist":{"id":"33333333-3333-4333-8333-333333333333","name":"Vocal Lyricist"}}
                ]}}
              ]
            }
            """);

        assertEquals("Naozumi Mabuchi, Co Writer", md.getComposer());
        assertEquals(java.util.List.of("11111111-1111-4111-8111-111111111111", "22222222-2222-4222-8222-222222222222"), md.getComposerIds());
        assertEquals("Naozumi Mabuchi", md.getArranger());
        assertNull(md.getLyricist());
        assertNull(md.getLyricists());
        assertNull(md.getLyricistIds());
        assertEquals("NONE", md.getMbMissingCredits());
    }

    @Test
    void skipsWorkLyricistsForInstrumentalAttributeAndHyphenInstrumentalTitle() throws Exception {
        MusicMetadata byAttr = parse("""
            {
              "id":"aaaa2222-2222-4222-8222-222222222222",
              "title":"Theme (Piano Arrangement)",
              "relations":[
                {"type":"arranger","artist":{"name":"Pianist"}},
                {"type":"performance","attributes":["instrumental"],"work":{"relations":[
                  {"type":"composer","artist":{"name":"Composer A"}},
                  {"type":"lyricist","artist":{"name":"Lyricist B"}}
                ]}}
              ]
            }
            """);
        assertEquals("Composer A", byAttr.getComposer());
        assertEquals("Pianist", byAttr.getArranger());
        assertNull(byAttr.getLyricist());
        assertEquals("NONE", byAttr.getMbMissingCredits());

        MusicMetadata byTitle = parse("""
            {
              "id":"aaaa3333-3333-4333-8333-333333333333",
              "title":"キセキ色 -instrumental-",
              "relations":[
                {"type":"arranger","artist":{"name":"Naozumi Mabuchi"}},
                {"type":"performance","work":{"relations":[
                  {"type":"composer","artist":{"name":"Naozumi Mabuchi"}},
                  {"type":"lyricist","artist":{"name":"Vocal Lyricist"}}
                ]}}
              ]
            }
            """);
        assertEquals("Naozumi Mabuchi", byTitle.getComposer());
        assertEquals("Naozumi Mabuchi", byTitle.getArranger());
        assertNull(byTitle.getLyricist());
        assertEquals("NONE", byTitle.getMbMissingCredits());
    }

    @Test
    void checksBothReleaseTrackAndRecordingTitlesAndPianoArrangementWithoutAttribute() throws Exception {
        // 1) release-track 为中性标题，recording 标题为 Off Vocal -> 仍应过滤 Work 作词人
        JsonNode recOffVocal = mapper.readTree("""
            {
              "id":"aaaa4444-4444-4444-8444-444444444444",
              "title":"キセキ色 (Off Vocal)",
              "relations":[
                {"type":"arranger","artist":{"name":"Arr A"}},
                {"type":"performance","work":{"relations":[
                  {"type":"composer","artist":{"name":"Comp A"}},
                  {"type":"lyricist","artist":{"name":"Lyr A"}}
                ]}}
              ]
            }
            """);
        MusicMetadata md1 = new MusicMetadata();
        md1.setTitle("キセキ色");
        client.parseCreatorCredits(recOffVocal, md1);
        assertEquals("Comp A", md1.getComposer());
        assertEquals("Arr A", md1.getArranger());
        assertNull(md1.getLyricist());
        assertEquals("NONE", md1.getMbMissingCredits());

        // 2) recording 为中性标题，release-track 标题为 Off Vocal -> 通过 extraTitleHint 过滤 Work 作词人
        JsonNode recNeutral = mapper.readTree("""
            {
              "id":"aaaa5555-5555-4555-8555-555555555555",
              "title":"キセキ色",
              "relations":[
                {"type":"arranger","artist":{"name":"Arr B"}},
                {"type":"performance","work":{"relations":[
                  {"type":"composer","artist":{"name":"Comp B"}},
                  {"type":"lyricist","artist":{"name":"Lyr B"}}
                ]}}
              ]
            }
            """);
        MusicMetadata md2 = new MusicMetadata();
        md2.setTitle("キセキ色");
        client.parseCreatorCredits(recNeutral, md2, "キセキ色 (Off Vocal)");
        assertEquals("Comp B", md2.getComposer());
        assertEquals("Arr B", md2.getArranger());
        assertNull(md2.getLyricist());
        assertEquals("NONE", md2.getMbMissingCredits());

        // 3) Piano Ver. 无 performance 属性时也应跳过 Work 作词人并豁免作词缺失
        MusicMetadata mdPiano = parse("""
            {
              "id":"aaaa6666-6666-4666-8666-666666666666",
              "title":"キセキ色 (Piano Ver.)",
              "relations":[
                {"type":"arranger","artist":{"name":"Pianist"}},
                {"type":"performance","work":{"relations":[
                  {"type":"composer","artist":{"name":"Comp C"}},
                  {"type":"lyricist","artist":{"name":"Lyr C"}}
                ]}}
              ]
            }
            """);
        assertEquals("Comp C", mdPiano.getComposer());
        assertEquals("Pianist", mdPiano.getArranger());
        assertNull(mdPiano.getLyricist());
        assertEquals("NONE", mdPiano.getMbMissingCredits());

        // 4) performance 带 karaoke 属性但未内嵌 work.relations，中性标题 + 已有录音级词曲之外的作曲编曲 -> 豁免作词缺失
        MusicMetadata mdNoNested = parse("""
            {
              "id":"aaaa7777-7777-4777-8777-777777777777",
              "title":"キセキ色 (ver.2)",
              "relations":[
                {"type":"composer","artist":{"name":"Comp D"}},
                {"type":"arranger","artist":{"name":"Arr D"}},
                {"type":"performance","attributes":["karaoke"],"work":{"id":"bbbb1111-1111-4111-8111-111111111111"}}
              ]
            }
            """);
        assertEquals("Comp D", mdNoNested.getComposer());
        assertEquals("Arr D", mdNoNested.getArranger());
        assertNull(mdNoNested.getLyricist());
        assertEquals("NONE", mdNoNested.getMbMissingCredits());
    }
}
