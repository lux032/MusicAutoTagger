package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.service.llm.WebSearchClient;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class MusicBrainzUrlNormalizerTest {

    @Test
    void safelyUnwrapsMoraEnvReturnUrlAndBlocksOpenRedirects() {
        String raw = "https://mora.jp/env?returnUrl=%2Fpackage%2F43000074%2FTCJPR0002038824_hires%2F%3F";
        MusicBrainzUrlNormalizer.NormalizedUrl norm = MusicBrainzUrlNormalizer.normalize(raw, "フレン・E・ルスタリオ");

        assertEquals("https://mora.jp/package/43000074/TCJPR0002038824_hires/", norm.canonicalUrl());
        assertEquals(MusicBrainzUrlNormalizer.Classification.RELEASE_EXTERNAL_LINK, norm.classification());
        assertEquals(MusicBrainzUrlNormalizer.LINK_TYPE_PURCHASE_FOR_DOWNLOAD, norm.linkTypeId());
        assertEquals("purchase for download", norm.linkTypeName());
        assertEquals("JP", norm.territorySignal());
        assertTrue(norm.unwrappedRedirect());
        assertTrue(norm.isSeedableExternalUrl());

        // WebSearchClient.canonicalizeUrl 同样安全解包 mora 跳转页以便引用池准确对齐
        assertEquals(
            "https://mora.jp/package/43000074/TCJPR0002038824_hires",
            WebSearchClient.canonicalizeUrl(raw)
        );

        // 严防开放重定向、协议相对路径、内网地址及自循环 /env
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://mora.jp/env?returnUrl=https%3A%2F%2Fevil.example.com%2Fphish", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://mora.jp/env?returnUrl=%2F%2Fevil.example.com%2Fphish", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://mora.jp/env?returnUrl=http%3A%2F%2F127.0.0.1%2Fadmin", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://mora.jp/env", null).classification());

        // mora 单曲页 (?trackMaterialNo=) 属于 Recording，不是 Release 级外部链接
        MusicBrainzUrlNormalizer.NormalizedUrl moraTrack = MusicBrainzUrlNormalizer.normalize(
            "https://mora.jp/package/43000074/TCJPR0002038824_hires/?trackMaterialNo=123456", null);
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY, moraTrack.classification());
        assertFalse(moraTrack.isSeedableExternalUrl());
    }

    @Test
    void mapsVerifiedMusicBrainzLinkTypesAcrossPlatformsAndFiltersNonReleaseLinks() {
        // OTOTOY -> purchase for download (74)
        var ototoy = MusicBrainzUrlNormalizer.normalize("https://ototoy.jp/_/default/p/2319747?utm_source=x", null);
        assertEquals("https://ototoy.jp/_/default/p/2319747", ototoy.canonicalUrl());
        assertEquals(74, ototoy.linkTypeId());

        // Apple Music (geo subdomain + slug + tracking) -> streaming (980)
        var apple = MusicBrainzUrlNormalizer.normalize("https://geo.music.apple.com/jp/album/facets-ep/1799999999?l=en&uo=4", null);
        assertEquals("https://music.apple.com/jp/album/1799999999", apple.canonicalUrl());
        assertEquals(980, apple.linkTypeId());
        assertEquals("JP", apple.territorySignal());

        // Apple Music default US storefront when country omitted
        var appleNoCc = MusicBrainzUrlNormalizer.normalize("https://music.apple.com/album/facets/1799999999", null);
        assertEquals("https://music.apple.com/us/album/1799999999", appleNoCc.canonicalUrl());
        assertEquals("US", appleNoCc.territorySignal());
        assertEquals(980, appleNoCc.linkTypeId());

        // Apple Music track (?i=) -> reference only
        var appleTrack = MusicBrainzUrlNormalizer.normalize("https://music.apple.com/jp/album/facets/1799999999?i=1799999901", null);
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY, appleTrack.classification());

        // Spotify (intl-ja + si tracking & embed unwrap) -> free streaming (85)
        var spotify = MusicBrainzUrlNormalizer.normalize("https://open.spotify.com/intl-ja/album/4aawyAB9vmqN3uQ7FjRGTy?si=abc123", null);
        assertEquals("https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy", spotify.canonicalUrl());
        assertEquals(85, spotify.linkTypeId());
        assertEquals(MusicBrainzUrlNormalizer.TERRITORY_GLOBAL_PLATFORM, spotify.territorySignal());

        var spotifyEmbed = MusicBrainzUrlNormalizer.normalize("https://embed.spotify.com/?uri=spotify:album:4aawyAB9vmqN3uQ7FjRGTy", null);
        assertEquals("https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy", spotifyEmbed.canonicalUrl());
        assertEquals(85, spotifyEmbed.linkTypeId());
        assertTrue(spotifyEmbed.unwrappedRedirect());

        // LINE MUSIC launch unwrap -> streaming (980)
        var lineLaunch = MusicBrainzUrlNormalizer.normalize("https://music.line.me/launch?target=album&item=mb0000000003abc123", null);
        assertEquals("https://music.line.me/webapp/album/mb0000000003abc123", lineLaunch.canonicalUrl());
        assertEquals(980, lineLaunch.linkTypeId());
        assertTrue(lineLaunch.unwrappedRedirect());

        // Recochoku / e-onkyo / Bandcamp / Qobuz -> purchase for download (74)
        assertEquals(74, MusicBrainzUrlNormalizer.normalize("https://recochoku.jp/album/A2005000001/?affiliate=1", null).linkTypeId());
        assertEquals("https://www.e-onkyo.com/music/album/abc123/",
            MusicBrainzUrlNormalizer.normalize("https://www.e-onkyo.com/sp/album/abc123/?ref=top", null).canonicalUrl());
        assertEquals(74, MusicBrainzUrlNormalizer.normalize("https://artist.bandcamp.com/album/demo-ep", null).linkTypeId());

        // Databases: Discogs release (76), VGMdb (86), VocaDB (82); Discogs master is NOT release external link
        assertEquals(76, MusicBrainzUrlNormalizer.normalize("https://www.discogs.com/ja/release/123456-Artist-Facets", null).linkTypeId());
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://www.discogs.com/master/99999", null).classification());
        assertEquals(86, MusicBrainzUrlNormalizer.normalize("https://vgmdb.net/album/12345", null).linkTypeId());
        assertEquals(82, MusicBrainzUrlNormalizer.normalize("https://vocadb.net/Al/54321", null).linkTypeId());

        // Physical mail-order & Amazon ASIN
        assertEquals(79, MusicBrainzUrlNormalizer.normalize("https://www.cdjapan.co.jp/detailview.html?KEY=ACN-10001", null).linkTypeId());
        assertEquals(79, MusicBrainzUrlNormalizer.normalize("https://tower.jp/ec/collection/item/summary/6543210", null).linkTypeId());
        assertEquals(79, MusicBrainzUrlNormalizer.normalize("https://www.hmv.co.jp/artist_Test_0001/item_Album_987654", null).linkTypeId());
        var amz = MusicBrainzUrlNormalizer.normalize("https://www.amazon.co.jp/dp/B0F1234567/ref=sr_1_1?qid=123", null);
        assertEquals("https://www.amazon.co.jp/gp/product/B0F1234567", amz.canonicalUrl());
        assertEquals(77, amz.linkTypeId());

        // Official label discography -> discography entry (288), press release / aggregator -> reference only
        var officialDiscog = MusicBrainzUrlNormalizer.normalize("https://www.nijisanji.jp/music/facets", "フレン・E・ルスタリオ");
        assertEquals(288, officialDiscog.linkTypeId());
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://prtimes.jp/main/html/rd/p/000001.html", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://linkco.re/abc12345", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://musicbrainz.org/release/11111111-1111-4111-8111-111111111111", null).classification());

        // Opaque redirectors & search pages -> INVALID_OR_REDIRECT_ONLY
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://spotify.link/abc123", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://apple.co/3xyz", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://amzn.to/4xyz", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.INVALID_OR_REDIRECT_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://www.e-onkyo.com/search/?q=facets", null).classification());

        // 审后加固回归用例：
        // 1. 百分号编码的 Spotify embed URI 应正确解包
        var encodedSpotify = MusicBrainzUrlNormalizer.normalize("https://embed.spotify.com/?uri=spotify%3Aalbum%3A4aawyAB9vmqN3uQ7FjRGTy", null);
        assertEquals("https://open.spotify.com/album/4aawyAB9vmqN3uQ7FjRGTy", encodedSpotify.canonicalUrl());
        assertEquals(85, encodedSpotify.linkTypeId());
        assertTrue(encodedSpotify.unwrappedRedirect());

        // 2. iTunes ?i= 与 Amazon Music ?trackAsin= 均属单轨链接，不得作为 Release 关系
        var itunesTrack = MusicBrainzUrlNormalizer.normalize("https://itunes.apple.com/jp/album/facets/id1800000001?i=1800000002", null);
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY, itunesTrack.classification());
        assertFalse(itunesTrack.isSeedableExternalUrl());
        var amzTrack = MusicBrainzUrlNormalizer.normalize("https://music.amazon.co.jp/albums/B0F1234567?trackAsin=B0F1234568", null);
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY, amzTrack.classification());
        assertFalse(amzTrack.isSeedableExternalUrl());

        // 3. YouTube 单视频与短链保留在 edit_note，仅播放列表映射到 free streaming (85)
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://youtu.be/dQw4w9WgXcQ", null).classification());
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY,
            MusicBrainzUrlNormalizer.normalize("https://www.youtube.com/watch?v=dQw4w9WgXcQ", null).classification());
        var ytList = MusicBrainzUrlNormalizer.normalize("https://music.youtube.com/playlist?list=OLAK5uy_k1234567890", null);
        assertEquals(MusicBrainzUrlNormalizer.Classification.RELEASE_EXTERNAL_LINK, ytList.classification());
        assertEquals(85, ytList.linkTypeId());

        // 4. 官网列表/目录索引页（/discography/）不得标为 288，仅具体发行详情页可标 288
        var officialIndex = MusicBrainzUrlNormalizer.normalize("https://www.nijisanji.jp/discography/", "フレン・E・ルスタリオ");
        assertEquals(MusicBrainzUrlNormalizer.Classification.SOURCE_REFERENCE_ONLY, officialIndex.classification());
        assertFalse(officialIndex.isSeedableExternalUrl());

        // 5. 通用域名保留功能性查询参数（l / ref / from / app），仅剥离通用广告追踪参数
        var genericWithFunctional = MusicBrainzUrlNormalizer.normalize(
            "https://label.example.org/release/123?l=ja&ref=catalog&utm_source=x&fbclid=y", null);
        assertEquals("https://label.example.org/release/123?l=ja&ref=catalog", genericWithFunctional.canonicalUrl());

        // 6. mora /env 拒绝降级 http:// 与带凭证链接，WebSearchClient.stripTrackingParams 亦同步拒绝
        assertNull(MusicBrainzUrlNormalizer.unwrapKnownRedirectUrl(
            "https://mora.jp/env?returnUrl=http%3A%2F%2Fmora.jp%2Fpackage%2F43000074%2FTCJPR0002038824%2F"));
        assertNull(MusicBrainzUrlNormalizer.unwrapKnownRedirectUrl(
            "https://mora.jp/env?returnUrl=https%3A%2F%2Fuser%3Apass%40mora.jp%2Fpackage%2F43000074%2FTCJPR0002038824%2F"));
        assertEquals("", WebSearchClient.stripTrackingParams(
            "https://mora.jp/env?returnUrl=https%3A%2F%2Fevil.example.com%2Fphish"));

        // 7. Apple Music 缺省国家码标记为 inferredTerritory=true，显式国家码为 false
        assertTrue(appleNoCc.inferredTerritory());
        assertFalse(apple.inferredTerritory());
    }
}
