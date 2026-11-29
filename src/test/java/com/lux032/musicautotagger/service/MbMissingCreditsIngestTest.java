package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.MusicMetadata;
import com.lux032.musicautotagger.util.MetadataUtils;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

class MbMissingCreditsIngestTest {

    private static final String REL_ID = "44444444-4444-4444-8444-444444444444";
    private static final String RG_ID = "55555555-5555-4555-8555-555555555555";
    private static final String REC_1 = "77777777-7777-4777-8777-777777777771";
    private static final String REC_2 = "77777777-7777-4777-8777-777777777772";
    private static final String REC_3 = "77777777-7777-4777-8777-777777777773";

    private static final String RELEASE_JSON = """
        {
          "id": "44444444-4444-4444-8444-444444444444",
          "title": "Sample Album",
          "status": "Official",
          "date": "2025-06-01",
          "country": "JP",
          "artist-credit": [{"name": "Sample Artist", "artist": {"id": "c2deade3-c5e4-4061-8c13-9bd8f53a143b", "name": "Sample Artist"}}],
          "release-group": {"id": "55555555-5555-4555-8555-555555555555", "primary-type": "Single"},
          "media": [{
            "position": 1,
            "format": "Digital Media",
            "track-count": 3,
            "tracks": [
              {
                "id": "66666666-6666-4666-8666-666666666661",
                "position": 1,
                "number": "1",
                "title": "Vocal Track Missing Arranger",
                "length": 200000,
                "recording": {
                  "id": "77777777-7777-4777-8777-777777777771",
                  "title": "Vocal Track Missing Arranger",
                  "length": 200000,
                  "relations": [{
                    "type": "performance",
                    "work": {
                      "id": "88888888-8888-4888-8888-888888888881",
                      "title": "Vocal Track Missing Arranger",
                      "relations": [
                        {"type": "composer", "artist": {"id": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1", "name": "Comp A"}},
                        {"type": "lyricist", "artist": {"id": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa2", "name": "Lyric B"}}
                      ]
                    }
                  }]
                }
              },
              {
                "id": "66666666-6666-4666-8666-666666666662",
                "position": 2,
                "number": "2",
                "title": "Vocal Track (Instrumental)",
                "length": 200000,
                "recording": {
                  "id": "77777777-7777-4777-8777-777777777772",
                  "title": "Vocal Track (Instrumental)",
                  "length": 200000,
                  "relations": [
                    {"type": "arranger", "artist": {"id": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa3", "name": "Arr C"}},
                    {
                      "type": "performance",
                      "work": {
                        "id": "88888888-8888-4888-8888-888888888882",
                        "title": "Vocal Track",
                        "relations": [
                          {"type": "composer", "artist": {"id": "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaa1", "name": "Comp A"}}
                        ]
                      }
                    }
                  ]
                }
              },
              {
                "id": "66666666-6666-4666-8666-666666666663",
                "position": 3,
                "number": "3",
                "title": "Empty Credits Track",
                "length": 180000,
                "recording": {
                  "id": "77777777-7777-4777-8777-777777777773",
                  "title": "Empty Credits Track",
                  "length": 180000,
                  "relations": []
                }
              }
            ]
          }]
        }
        """;

    private static MusicConfig newConfig() throws Exception {
        java.lang.reflect.Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @Test
    void releaseLookupIncludesRelsAndEvaluatesRemoteMissingCredits() throws Exception {
        MusicConfig config = newConfig();
        List<String> urls = new ArrayList<>();
        MusicBrainzClient client = new MusicBrainzClient(config) {
            @Override
            synchronized void rateLimit() { }

            @Override
            String executeRequest(String url) throws IOException {
                urls.add(url);
                if (url.contains("/release/" + REL_ID)) {
                    return RELEASE_JSON;
                }
                throw new NonRetryableHttpException(404);
            }
        };

        Optional<MusicBrainzClient.ReleaseDetail> detailOpt = client.getFullReleaseWithTracklist(REL_ID);
        assertTrue(detailOpt.isPresent());
        assertFalse(urls.isEmpty());
        String reqUrl = urls.get(0);
        assertTrue(reqUrl.contains("recording-level-rels"), "Release 请求必须携带 recording-level-rels: " + reqUrl);
        assertTrue(reqUrl.contains("work-rels"), "Release 请求必须携带 work-rels: " + reqUrl);
        assertTrue(reqUrl.contains("work-level-rels"), "Release 请求必须携带 work-level-rels: " + reqUrl);
        assertTrue(reqUrl.contains("artist-rels"), "Release 请求必须携带 artist-rels: " + reqUrl);

        List<MusicBrainzClient.ReleaseTrackDetail> tracks = detailOpt.get().allTracks();
        assertEquals(3, tracks.size());
        assertEquals("A", tracks.get(0).mbMissingCredits());
        assertEquals(List.of("Comp A"), tracks.get(0).composers());
        assertEquals(List.of("Lyric B"), tracks.get(0).lyricists());

        // 伴奏曲目仅有作曲和编曲、无作词，仍判定为 NONE
        assertEquals("NONE", tracks.get(1).mbMissingCredits());
        assertEquals(List.of("Arr C"), tracks.get(1).arrangers());

        // relations=[] 时判定为三角色全缺
        assertEquals("C,L,A", tracks.get(2).mbMissingCredits());

        // 锁定 Release 匹配曲目同样解析 MB 远端关系与缺失标记
        MusicBrainzClient.TrackMatch match = client.matchTrackInRelease(
            REL_ID, RG_ID, REC_3, "Empty Credits Track", 180, "Sample Album", "Sample Artist");
        assertTrue(match.isFound());
        assertEquals("C,L,A", match.getMetadata().getMbMissingCredits());
    }

    @Test
    void localSourceFileCreditsDoNotMaskMusicBrainzRemoteMissingCredits() {
        MusicMetadata mbMetadata = new MusicMetadata();
        mbMetadata.setRecordingId(REC_3);
        mbMetadata.setReleaseId(REL_ID);
        mbMetadata.setTitle("Empty Credits Track");
        mbMetadata.setArtist("Sample Artist");
        mbMetadata.setMbMissingCredits("C,L,A");

        MusicMetadata localSource = new MusicMetadata();
        localSource.setTitle("Empty Credits Track");
        localSource.setComposer("Local Composer");
        localSource.setLyricist("Local Lyricist");
        localSource.setArranger("Local Arranger");

        MusicMetadata merged = MetadataUtils.mergeMetadata(localSource, mbMetadata);
        // 音频标签保留源文件已有词曲编
        assertEquals("Local Composer", merged.getComposer());
        assertEquals("Local Lyricist", merged.getLyricist());
        assertEquals("Local Arranger", merged.getArranger());
        // 但 MB 远端缺失标识依然保留为 C,L,A，不被本地标签掩盖
        assertEquals("C,L,A", merged.getMbMissingCredits());

        // copyWithoutHeavyFields 必须完整保留 mbMissingCredits
        assertEquals("C,L,A", merged.copyWithoutHeavyFields().getMbMissingCredits());
    }

    @Test
    void lockedReleaseTrackResolverMarksAcoustIdMissingWhenResolvingUnfingerprintedTrack() throws Exception {
        MusicConfig config = newConfig();
        MusicBrainzClient client = new MusicBrainzClient(config) {
            @Override
            synchronized void rateLimit() { }

            @Override
            String executeRequest(String url) throws IOException {
                if (url.contains("/release/" + REL_ID)) {
                    return RELEASE_JSON;
                }
                throw new NonRetryableHttpException(404);
            }
        };

        // 1. AcoustID 未命中（base.recordingId == null）但定位到 Release 曲目 -> 必须标 acoustIdMissing=true 且保留 mbMissingCredits
        MusicMetadata unfingerprinted = new MusicMetadata();
        unfingerprinted.setTitle("Empty Credits Track");
        LockedReleaseTrackResolver resolver = new LockedReleaseTrackResolver(client);
        LockedReleaseTrackResolver.Resolution resMiss = resolver.resolve(
            unfingerprinted, 180, REL_ID, RG_ID, "Sample Album", "Sample Artist", "Single", false);
        assertEquals(MusicBrainzClient.TrackMatchType.TITLE_AND_DURATION, resMiss.getMatchType());
        assertEquals(REC_3, resMiss.getMetadata().getRecordingId());
        assertEquals("C,L,A", resMiss.getMetadata().getMbMissingCredits());
        assertEquals(Boolean.TRUE, resMiss.getMetadata().getAcoustIdMissing());
        assertEquals(Boolean.TRUE, resMiss.getMetadata().copyWithoutHeavyFields().getAcoustIdMissing());

        // 2. AcoustID 已经命中同一个 Recording MBID（acoustIdMissing=false）-> 必须保留 acoustIdMissing=false
        MusicMetadata fingerprinted = new MusicMetadata();
        fingerprinted.setRecordingId(REC_1);
        fingerprinted.setTitle("Vocal Track Missing Arranger");
        fingerprinted.setAcoustIdMissing(Boolean.FALSE);
        LockedReleaseTrackResolver.Resolution resHit = resolver.resolve(
            fingerprinted, 200, REL_ID, RG_ID, "Sample Album", "Sample Artist", "Single", false);
        assertEquals(REC_1, resHit.getMetadata().getRecordingId());
        assertEquals("A", resHit.getMetadata().getMbMissingCredits());
        assertEquals(Boolean.FALSE, resHit.getMetadata().getAcoustIdMissing());
    }
}
