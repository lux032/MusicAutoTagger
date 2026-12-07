package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.service.llm.WebSearchClient;
import com.lux032.musicautotagger.util.OutboundUrlValidator;

import java.net.InetAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * MusicBrainz Release 外部链接与来源 URL 归一化、安全解包、去重及官方 Relationship Type ID 映射器。
 *
 * <p>关系类型数值 ID 与规范化规则均核验自 {@code metabrainz/musicbrainz-server}
 * （{@code ReleaseEditor.pm::_seeded_url}、{@code t/sql/initial.sql}、{@code musicbrainz.org/relationship/*}
 * 以及 {@code root/static/scripts/edit/URLCleanup.js}）。
 */
public final class MusicBrainzUrlNormalizer {

    // ==================== 经 MusicBrainz 官方核实的 Release-URL Link Type 数值 ID ====================
    /** purchase for download (98e08c20-8402-4163-8970-53504bb6a1e4) */
    public static final int LINK_TYPE_PURCHASE_FOR_DOWNLOAD = 74;
    /** download for free (9896ecd0-6d29-482d-a21e-bd5d1b5e3425) */
    public static final int LINK_TYPE_DOWNLOAD_FOR_FREE = 75;
    /** discogs (4a78823c-1c53-4176-a5f3-58026c76f2bc) */
    public static final int LINK_TYPE_DISCOGS = 76;
    /** amazon asin (4f2e710d-166c-480c-a293-2e2c8d658d87) */
    public static final int LINK_TYPE_AMAZON_ASIN = 77;
    /** purchase for mail-order (3ee51e05-a06a-415e-b40c-b3f740dedfd7) */
    public static final int LINK_TYPE_PURCHASE_FOR_MAIL_ORDER = 79;
    /** other databases (c74dee45-3c85-41e9-a804-92ab1c654446) */
    public static final int LINK_TYPE_OTHER_DATABASES = 82;
    /** free streaming (08445ccf-7b99-4438-9f9a-fb9ac18099ee) */
    public static final int LINK_TYPE_FREE_STREAMING = 85;
    /** vgmdb (6af0134a-df6a-425a-96e2-895f9cd342ba) */
    public static final int LINK_TYPE_VGMDB = 86;
    /** discography entry (823656dd-0309-4247-b282-b92d287d59c5) */
    public static final int LINK_TYPE_DISCOGRAPHY_ENTRY = 288;
    /** allmusic (90ff18ad-3e9d-4472-a3d1-71d4df7e8484) */
    public static final int LINK_TYPE_ALLMUSIC = 755;
    /** streaming (paid/subscription, 320adf26-96fa-4183-9045-1f5f32f833cb) */
    public static final int LINK_TYPE_STREAMING = 980;

    /** MusicBrainz 当前支持且未弃用的 Release-URL 关系类型数值 ID 集合。 */
    public static final Set<Integer> VALID_RELEASE_URL_LINK_TYPES = Set.of(
        74, 75, 76, 77, 79, 82, 85, 86, 288, 301, 308, 729, 755, 850, 906, 980
    );

    public static final String TERRITORY_GLOBAL_PLATFORM = "GLOBAL_PLATFORM";

    private static final Pattern IPV4_LITERAL = Pattern.compile("^\\d{1,3}(?:\\.\\d{1,3}){3}$");
    private static final Set<String> UNIVERSAL_TRACKING_PARAMS = Set.of(
        "utm_source", "utm_medium", "utm_campaign", "utm_term", "utm_content", "utm_id",
        "fbclid", "gclid", "yclid", "msclkid", "mc_cid", "mc_eid", "_gl", "igsh", "igshid"
    );
    private static final Pattern OFFICIAL_DISCOGRAPHY_DETAIL_PATH = Pattern.compile(
        "(?:^|/)(?:discography|releases?|music|albums?|singles?|cd|products?|items?)/([^/]+)(?:/.*)?$");
    private static final Set<String> GENERIC_INDEX_SEGMENTS = Set.of(
        "index", "index.html", "index.htm", "index.php", "list", "all", "top", "page",
        "category", "categories", "tag", "tags", "archive", "archives", "search"
    );

    private static final Set<String> OPAQUE_REDIRECT_HOSTS = Set.of(
        "spotify.link", "apple.co", "amzn.to", "link.deezer.com", "kkbox.fm",
        "bit.ly", "t.co", "tinyurl.com", "goo.gl", "ow.ly", "is.gd", "buff.ly"
    );

    private static final Set<String> LINK_AGGREGATOR_HOSTS = Set.of(
        "linkco.re", "tunecore.co.jp", "lnk.to", "orcd.co", "nex-tone.link",
        "ffm.to", "smarturl.it", "song.link", "album.link", "odesli.co"
    );

    private static final Set<String> LYRICS_ONLY_DOMAINS = Set.of(
        "uta-net.com", "utamap.com", "j-lyric.net", "lyrical-nonsense.com",
        "kashinavi.com", "petitlyrics.com", "mojim.com", "utaten.com",
        "musixmatch.com", "azlyrics.com", "lyrics.com", "metrolyrics.com", "songlyrics.com"
    );

    private static final Pattern MORA_PACKAGE = Pattern.compile("^/package/([0-9]+)/([a-zA-Z0-9_-]+)/?$");
    private static final Pattern MORA_ARTIST = Pattern.compile("^/artist/([0-9]+)/?$");
    private static final Pattern OTOTOY_RELEASE = Pattern.compile("^/_/default/p/([0-9]+)/?$");
    private static final Pattern RECOCHOKU_ALBUM = Pattern.compile("^/album/([a-zA-Z0-9]+)/?$");
    private static final Pattern EONKYO_ALBUM = Pattern.compile("^/(?:music|sp)/album/([a-zA-Z0-9]+)/?$");
    private static final Pattern APPLE_MUSIC_ALBUM = Pattern.compile(
        "^(?:/([a-zA-Z]{2}))?/album/(?:[^/]+/)?(?:id)?([0-9]+)/?$");
    private static final Pattern APPLE_MUSIC_SONG = Pattern.compile(
        "^(?:/([a-zA-Z]{2}))?/song/(?:[^/]+/)?(?:id)?([0-9]+)/?$");
    private static final Pattern ITUNES_ALBUM = Pattern.compile(
        "^(?:/([a-zA-Z]{2}))?/album/(?:[^/]+/)?(?:id)?([0-9]+)/?$");
    private static final Pattern SPOTIFY_ALBUM = Pattern.compile(
        "^(?:/intl-[a-zA-Z-]+)?/album/([a-zA-Z0-9_-]+)/?$");
    private static final Pattern SPOTIFY_EMBED_URI = Pattern.compile(
        "^spotify:(album|track|artist):([a-zA-Z0-9_-]+)$", Pattern.CASE_INSENSITIVE);
    private static final Pattern AMAZON_MUSIC_ALBUM = Pattern.compile(
        "^/albums/(B[0-9A-Z]{9}|[0-9]{9}[0-9X])(?:/.*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern AMAZON_ASIN_PATH = Pattern.compile(
        "/(?:gp/product|dp|exec/obidos/ASIN)/(B[0-9A-Z]{9}|[0-9]{9}[0-9X])(?:/|$)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DEEZER_ALBUM = Pattern.compile("^(?:/[a-zA-Z]{2})?/album/([0-9]+)/?$");
    private static final Pattern TIDAL_ALBUM = Pattern.compile(
        "^(?:/[a-zA-Z]{2})?(?:/(?:browse|store))?/album/(?:[\\w-]+/)?([0-9]+)/?$");
    private static final Pattern KKBOX_ALBUM = Pattern.compile(
        "^/([a-zA-Z]{2})(?:/[a-zA-Z]{2})?/album/([a-zA-Z0-9._-]+)/?$");
    private static final Pattern LINE_MUSIC_ALBUM = Pattern.compile(
        "^(?:/webapp)?/album/([0-9a-zA-Z]+)/?$");
    private static final Pattern AWA_ALBUM = Pattern.compile("^/album/([0-9a-fA-F-]+)/?$");
    private static final Pattern QOBUZ_STORE_ALBUM = Pattern.compile(
        "^(?:/([a-zA-Z]{2})-([a-zA-Z]{2}))?/album/([\\w-]+/(?:[\\w-]+/)?[\\w]+)/?$");
    private static final Pattern QOBUZ_PLAY_ALBUM = Pattern.compile("^/album/([\\w-]+)/?$");
    private static final Pattern BANDCAMP_ALBUM = Pattern.compile("^/album/([^/]+)/?$");
    private static final Pattern DISCOGS_RELEASE = Pattern.compile("^(?:/[a-zA-Z]{2})?/release/([0-9]+)(?:-.*)?/?$");
    private static final Pattern VGMDB_ALBUM = Pattern.compile("^/album/([1-9][0-9]*)/?$");
    private static final Pattern VOCADB_ALBUM = Pattern.compile("^/Al/([1-9][0-9]*)/?$");
    private static final Pattern ALLMUSIC_RELEASE = Pattern.compile("^/album/release/(mr[0-9]+)/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern CDJAPAN_PRODUCT = Pattern.compile("^/product/([^/]+)/?$");
    private static final Pattern TOWER_ITEM = Pattern.compile("^/(?:item|ec/collection/item/summary)/([0-9]+)/?$");
    private static final Pattern HMV_PRODUCT_DETAIL = Pattern.compile("^/product/detail/([0-9]+)/?$");
    private static final Pattern HMV_ITEM_ALT = Pattern.compile("^/(?:[a-zA-Z]{2}/)?artist_.+_\\d+/item_.+_([0-9]+).*$");
    private static final Pattern YOUTUBE_ID = Pattern.compile("^[a-zA-Z0-9_-]{6,64}$");

    private static final Map<String, String> AMAZON_TLD_COUNTRY = Map.ofEntries(
        Map.entry("co.jp", "JP"),
        Map.entry("jp", "JP"),
        Map.entry("com", "US"),
        Map.entry("co.uk", "GB"),
        Map.entry("de", "DE"),
        Map.entry("fr", "FR"),
        Map.entry("it", "IT"),
        Map.entry("es", "ES"),
        Map.entry("ca", "CA"),
        Map.entry("com.au", "AU"),
        Map.entry("com.br", "BR"),
        Map.entry("com.mx", "MX"),
        Map.entry("nl", "NL"),
        Map.entry("pl", "PL"),
        Map.entry("se", "SE"),
        Map.entry("in", "IN"),
        Map.entry("sg", "SG"),
        Map.entry("ae", "AE"),
        Map.entry("sa", "SA"),
        Map.entry("cn", "CN"),
        Map.entry("com.tr", "TR")
    );

    private MusicBrainzUrlNormalizer() { }

    public enum Classification {
        /** 合法且受支持的 Release 级外部链接（可写入 urls.z.url + urls.z.link_type）。 */
        RELEASE_EXTERNAL_LINK,
        /** 仅作可信出处参考（单曲/歌词/通稿/百科/聚合页等：保留在 edit_note，不写入 urls.*）。 */
        SOURCE_REFERENCE_ONLY,
        /** 无效链接、内网/不安全链接、搜索页或不可静态解包的纯中间跳转链接（自动剔除）。 */
        INVALID_OR_REDIRECT_ONLY
    }

    public record NormalizedUrl(
        String rawUrl,
        String canonicalUrl,
        Classification classification,
        Integer linkTypeId,
        String linkTypeName,
        String platformKey,
        String territorySignal,
        boolean inferredTerritory,
        int sourcePriority,
        boolean unwrappedRedirect,
        String note
    ) {
        public boolean isSeedableExternalUrl() {
            return classification == Classification.RELEASE_EXTERNAL_LINK
                && canonicalUrl != null
                && !canonicalUrl.isBlank()
                && linkTypeId != null
                && VALID_RELEASE_URL_LINK_TYPES.contains(linkTypeId);
        }

        public boolean isUsableSourceReference() {
            return (classification == Classification.RELEASE_EXTERNAL_LINK
                || classification == Classification.SOURCE_REFERENCE_ONLY)
                && canonicalUrl != null
                && !canonicalUrl.isBlank();
        }
    }

    /**
     * 安全解包已知同源平台跳转/环境检测链接（例如 {@code mora.jp/env?returnUrl=...}），
     * 严禁跨站开放重定向或返回非公网 HTTP(S) URL。
     *
     * @return 解包后的公网 URL；若无需解包返回原 URL；若为非法/跨站跳转返回 {@code null}
     */
    public static String unwrapKnownRedirectUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return null;
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception e) {
            return null;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return null;
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            return null;
        }
        String host = rawHost.toLowerCase(Locale.ROOT);
        String bareHost = host.startsWith("www.") ? host.substring(4) : host;
        String path = uri.getRawPath() == null ? "" : uri.getRawPath();
        Map<String, String> query = parseFirstQueryParams(uri.getRawQuery());

        // 1. mora.jp/env?returnUrl=... （地区验证/环境检测跳转页）
        if ((bareHost.equals("mora.jp") || bareHost.endsWith(".mora.jp"))
                && path.toLowerCase(Locale.ROOT).startsWith("/env")) {
            String ret = firstNonBlank(query, "returnurl", "return_url", "redirect", "url");
            if (ret == null) {
                return null;
            }
            return resolveSameDomainReturnUrl("https://mora.jp", "mora.jp", ret);
        }

        // 2. music.line.me/launch?target=album&item=<id>
        if (bareHost.equals("music.line.me") && path.equalsIgnoreCase("/launch")) {
            String target = firstNonBlank(query, "target");
            String item = firstNonBlank(query, "item");
            String subitem = firstNonBlank(query, "subitem");
            if ("track".equalsIgnoreCase(target) && subitem != null && subitem.matches("^[0-9a-zA-Z]+$")) {
                return "https://music.line.me/webapp/track/" + subitem;
            }
            if (target != null && target.matches("^(?i)(album|artist|track|video)$")
                    && item != null && item.matches("^[0-9a-zA-Z]+$")) {
                return "https://music.line.me/webapp/" + target.toLowerCase(Locale.ROOT) + "/" + item;
            }
            return null;
        }

        // 3. embed.spotify.com/?uri=spotify:album:<id>（兼容百分号编码的 spotify%3Aalbum%3A...）
        if (bareHost.equals("embed.spotify.com")) {
            String spUri = firstNonBlank(query, "uri");
            if (spUri != null) {
                String decodedUri;
                try {
                    decodedUri = URLDecoder.decode(spUri.trim(), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    return null;
                }
                Matcher m = SPOTIFY_EMBED_URI.matcher(decodedUri.trim());
                if (m.matches()) {
                    return "https://open.spotify.com/" + m.group(1).toLowerCase(Locale.ROOT) + "/" + m.group(2);
                }
            }
            return null;
        }

        // 4. cdjapan.co.jp/detailview.html?KEY=<id>
        if (bareHost.equals("cdjapan.co.jp") && path.equalsIgnoreCase("/detailview.html")) {
            String key = firstNonBlank(query, "key");
            if (key != null && key.matches("^[A-Za-z0-9_-]+$")) {
                return "https://www.cdjapan.co.jp/product/" + key;
            }
            return null;
        }

        return trimmed;
    }

    /**
     * 完整分析、安全解包、归一化并分类单条 URL（可选提供艺人提示以识别艺人官网 discography 页面）。
     */
    public static NormalizedUrl normalize(String rawUrl, String artistHint) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return invalid(rawUrl, "URL 为空");
        }
        String trimmed = rawUrl.trim();
        if (!isSafePublicHttpUrl(trimmed)) {
            return invalid(rawUrl, "非公网 HTTP(S) URL 或包含不安全主机/端口");
        }

        String unwrapped = unwrapKnownRedirectUrl(trimmed);
        if (unwrapped == null) {
            return invalid(rawUrl, "不可解析或跨站的中间跳转链接");
        }
        boolean wasUnwrapped = !unwrapped.equals(trimmed);
        if (wasUnwrapped && !isSafePublicHttpUrl(unwrapped)) {
            return invalid(rawUrl, "解包后的目标 URL 不合法或指向非公网主机");
        }

        URI uri;
        try {
            uri = URI.create(unwrapped);
        } catch (Exception e) {
            return invalid(rawUrl, "URL 语法非法");
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            return invalid(rawUrl, "缺少有效域名");
        }
        String host = rawHost.toLowerCase(Locale.ROOT);
        String bareHost = host.startsWith("www.") ? host.substring(4) : host;
        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String lowerPath = path.toLowerCase(Locale.ROOT);
        Map<String, String> query = parseFirstQueryParams(uri.getRawQuery());

        // 0. 拒绝不可静态解包的纯短链/跳转域名与站内搜索/登录页
        if (matchesDomain(bareHost, OPAQUE_REDIRECT_HOSTS)) {
            return invalid(rawUrl, "纯短链或不可静态解包的中间跳转链接");
        }
        if (lowerPath.contains("/search") || lowerPath.equals("/login") || lowerPath.startsWith("/login/")
                || lowerPath.equals("/signin") || lowerPath.startsWith("/auth/")) {
            return invalid(rawUrl, "搜索页或登录跳转页，非发行页面");
        }

        // 1. MusicBrainz 站内链接绝不能作为外部链接写入 Release urls.*
        if (bareHost.equals("musicbrainz.org") || bareHost.endsWith(".musicbrainz.org")) {
            String canon = genericCanonical(uri, bareHost, path, query);
            return new NormalizedUrl(rawUrl, canon, Classification.SOURCE_REFERENCE_ONLY,
                null, null, "musicbrainz", null, false, 40, wasUnwrapped, "MusicBrainz 站内链接仅作参考");
        }

        // 2. 平台专属规范化 + 经核验的 Release-URL link_type 映射
        // 2a. mora.jp
        if (bareHost.equals("mora.jp") || bareHost.endsWith(".mora.jp")) {
            Matcher pm = MORA_PACKAGE.matcher(path);
            if (pm.matches()) {
                String trackMaterial = firstNonBlank(query, "trackmaterialno");
                if (trackMaterial != null && trackMaterial.matches("^\\d+$")) {
                    String canon = "https://mora.jp/package/" + pm.group(1) + "/" + pm.group(2)
                        + "/?trackMaterialNo=" + trackMaterial;
                    return referenceOnly(rawUrl, canon, "mora", "JP", 50, wasUnwrapped, "mora 单曲链接仅保留在编辑说明");
                }
                String canon = "https://mora.jp/package/" + pm.group(1) + "/" + pm.group(2) + "/";
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_DOWNLOAD, "purchase for download",
                    "mora", "JP", 20, wasUnwrapped, wasUnwrapped ? "已安全解包 mora 跳转链接" : null);
            }
            if (MORA_ARTIST.matcher(path).matches()) {
                return referenceOnly(rawUrl, genericCanonical(uri, "mora.jp", path, Map.of()),
                    "mora", "JP", 60, wasUnwrapped, "mora 艺人页非发行页");
            }
            return invalid(rawUrl, "mora 非商品发行页链接");
        }

        // 2b. ototoy.jp
        if (bareHost.equals("ototoy.jp") || bareHost.endsWith(".ototoy.jp")) {
            Matcher om = OTOTOY_RELEASE.matcher(path);
            if (om.matches()) {
                String canon = "https://ototoy.jp/_/default/p/" + om.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_DOWNLOAD, "purchase for download",
                    "ototoy", "JP", 20, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "ototoy.jp", path, Map.of()),
                "ototoy", "JP", 55, wasUnwrapped, "OTOTOY 非发行商品页，仅作来源参考");
        }

        // 2c. recochoku.jp
        if (bareHost.equals("recochoku.jp") || bareHost.endsWith(".recochoku.jp")) {
            Matcher rm = RECOCHOKU_ALBUM.matcher(path);
            if (rm.matches()) {
                String canon = "https://recochoku.jp/album/" + rm.group(1) + "/";
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_DOWNLOAD, "purchase for download",
                    "recochoku", "JP", 22, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "recochoku.jp", path, Map.of()),
                "recochoku", "JP", 55, wasUnwrapped, "Recochoku 单曲或非专辑页仅作来源参考");
        }

        // 2d. e-onkyo.com
        if (bareHost.equals("e-onkyo.com") || bareHost.endsWith(".e-onkyo.com")) {
            Matcher em = EONKYO_ALBUM.matcher(path);
            if (em.matches()) {
                String canon = "https://www.e-onkyo.com/music/album/" + em.group(1) + "/";
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_DOWNLOAD, "purchase for download",
                    "e-onkyo", "JP", 22, wasUnwrapped, null);
            }
            return invalid(rawUrl, "e-onkyo 非专辑页链接");
        }

        // 2e. music.apple.com (streaming = 980)
        if (bareHost.equals("music.apple.com") || bareHost.endsWith(".music.apple.com")) {
            boolean classical = bareHost.equals("classical.music.apple.com");
            String appleHost = classical ? "classical.music.apple.com" : "music.apple.com";
            String songParam = firstNonBlank(query, "i");
            Matcher am = APPLE_MUSIC_ALBUM.matcher(path);
            if (am.matches()) {
                boolean inferredCc = am.group(1) == null;
                String cc = inferredCc ? "us" : am.group(1).toLowerCase(Locale.ROOT);
                if (songParam != null && songParam.matches("^\\d+$")) {
                    String canon = "https://" + appleHost + "/" + cc + "/song/" + songParam;
                    return referenceOnly(rawUrl, canon, "apple_music", cc.toUpperCase(Locale.ROOT), inferredCc,
                        50, wasUnwrapped, "Apple Music 单轨链接仅保留在编辑说明");
                }
                String canon = "https://" + appleHost + "/" + cc + "/album/" + am.group(2);
                return releaseLink(rawUrl, canon, LINK_TYPE_STREAMING, "streaming",
                    "apple_music", cc.toUpperCase(Locale.ROOT), inferredCc, 20, wasUnwrapped, null);
            }
            Matcher sm = APPLE_MUSIC_SONG.matcher(path);
            if (sm.matches()) {
                boolean inferredCc = sm.group(1) == null;
                String cc = inferredCc ? "us" : sm.group(1).toLowerCase(Locale.ROOT);
                String canon = "https://" + appleHost + "/" + cc + "/song/" + sm.group(2);
                return referenceOnly(rawUrl, canon, "apple_music", cc.toUpperCase(Locale.ROOT), inferredCc,
                    55, wasUnwrapped, "Apple Music 单曲页仅保留在编辑说明");
            }
            return referenceOnly(rawUrl, genericCanonical(uri, appleHost, path, Map.of()),
                "apple_music", null, 60, wasUnwrapped, "Apple Music 非专辑页仅作来源参考");
        }

        // 2f. itunes.apple.com (purchase for download = 74)
        if (bareHost.equals("itunes.apple.com") || bareHost.endsWith(".itunes.apple.com")) {
            String songParam = firstNonBlank(query, "i");
            Matcher im = ITUNES_ALBUM.matcher(path);
            if (im.matches()) {
                boolean inferredCc = im.group(1) == null;
                String cc = inferredCc ? "us" : im.group(1).toLowerCase(Locale.ROOT);
                if (songParam != null && songParam.matches("^\\d+$")) {
                    String canon = "https://itunes.apple.com/" + cc + "/album/id" + im.group(2) + "?i=" + songParam;
                    return referenceOnly(rawUrl, canon, "itunes", cc.toUpperCase(Locale.ROOT), inferredCc,
                        50, wasUnwrapped, "iTunes 单轨链接仅保留在编辑说明");
                }
                String canon = "https://itunes.apple.com/" + cc + "/album/id" + im.group(2);
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_DOWNLOAD, "purchase for download",
                    "itunes", cc.toUpperCase(Locale.ROOT), inferredCc, 22, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "itunes.apple.com", path, Map.of()),
                "itunes", null, 60, wasUnwrapped, "iTunes 非专辑页仅作来源参考");
        }

        // 2g. open.spotify.com / play.spotify.com (free streaming = 85)
        if (bareHost.equals("open.spotify.com") || bareHost.equals("play.spotify.com") || bareHost.equals("spotify.com")) {
            Matcher sp = SPOTIFY_ALBUM.matcher(path);
            if (sp.matches()) {
                String canon = "https://open.spotify.com/album/" + sp.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_FREE_STREAMING, "free streaming",
                    "spotify", TERRITORY_GLOBAL_PLATFORM, 21, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "open.spotify.com", path, Map.of()),
                "spotify", TERRITORY_GLOBAL_PLATFORM, 55, wasUnwrapped, "Spotify 非专辑页仅作来源参考");
        }

        // 2h. music.amazon.<tld> (streaming = 980)
        if (bareHost.startsWith("music.amazon.")) {
            String tld = bareHost.substring("music.amazon.".length());
            String country = AMAZON_TLD_COUNTRY.get(tld);
            String trackAsin = firstNonBlank(query, "trackasin");
            Matcher azm = AMAZON_MUSIC_ALBUM.matcher(path);
            if (country != null && azm.matches()) {
                String asin = azm.group(1).toUpperCase(Locale.ROOT);
                if (trackAsin != null && trackAsin.matches("^(?i)(B[0-9A-Z]{9}|[0-9]{9}[0-9X])$")) {
                    String canon = "https://music.amazon." + tld + "/albums/" + asin
                        + "?trackAsin=" + trackAsin.toUpperCase(Locale.ROOT);
                    return referenceOnly(rawUrl, canon, "amazon_music", country,
                        50, wasUnwrapped, "Amazon Music 单轨链接仅保留在编辑说明");
                }
                String canon = "https://music.amazon." + tld + "/albums/" + asin;
                return releaseLink(rawUrl, canon, LINK_TYPE_STREAMING, "streaming",
                    "amazon_music", country, 23, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, bareHost, path, Map.of()),
                "amazon_music", country, 55, wasUnwrapped, "Amazon Music 非专辑页仅作来源参考");
        }

        // 2i. amazon.<tld> (amazon asin = 77)
        if (bareHost.startsWith("amazon.")) {
            String tld = bareHost.substring("amazon.".length());
            String country = AMAZON_TLD_COUNTRY.get(tld);
            Matcher az = AMAZON_ASIN_PATH.matcher(path);
            if (country != null && az.find()) {
                String asin = az.group(1).toUpperCase(Locale.ROOT);
                String canon = "https://www.amazon." + tld + "/gp/product/" + asin;
                return releaseLink(rawUrl, canon, LINK_TYPE_AMAZON_ASIN, "amazon asin",
                    "amazon", country, 26, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "www." + bareHost, path, Map.of()),
                "amazon", country, 58, wasUnwrapped, "Amazon 缺少有效 ASIN，仅作来源参考");
        }

        // 2j. qobuz.com
        if (bareHost.equals("play.qobuz.com")) {
            Matcher qp = QOBUZ_PLAY_ALBUM.matcher(path);
            if (qp.matches()) {
                String canon = "https://play.qobuz.com/album/" + qp.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_STREAMING, "streaming",
                    "qobuz", TERRITORY_GLOBAL_PLATFORM, 22, wasUnwrapped, null);
            }
        }
        if (bareHost.equals("qobuz.com") || bareHost.endsWith(".qobuz.com")) {
            Matcher qs = QOBUZ_STORE_ALBUM.matcher(path);
            if (qs.matches()) {
                String cc = qs.group(2) == null ? null : qs.group(2).toUpperCase(Locale.ROOT);
                String localePart = (qs.group(1) != null && qs.group(2) != null)
                    ? ("/" + qs.group(1).toLowerCase(Locale.ROOT) + "-" + qs.group(2).toLowerCase(Locale.ROOT)) : "";
                String canon = "https://www.qobuz.com" + localePart + "/album/" + qs.group(3);
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_DOWNLOAD, "purchase for download",
                    "qobuz", cc != null ? cc : TERRITORY_GLOBAL_PLATFORM, 22, wasUnwrapped, null);
            }
        }

        // 2k. bandcamp.com
        if (bareHost.endsWith(".bandcamp.com") && !bareHost.equals("daily.bandcamp.com")) {
            Matcher bm = BANDCAMP_ALBUM.matcher(path);
            if (bm.matches()) {
                String canon = "https://" + bareHost + "/album/" + bm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_DOWNLOAD, "purchase for download",
                    "bandcamp", TERRITORY_GLOBAL_PLATFORM, 21, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, bareHost, path, Map.of()),
                "bandcamp", TERRITORY_GLOBAL_PLATFORM, 55, wasUnwrapped, "Bandcamp 非专辑页仅作来源参考");
        }

        // 2l. deezer.com (free streaming = 85)
        if (bareHost.equals("deezer.com") || bareHost.endsWith(".deezer.com")) {
            Matcher dm = DEEZER_ALBUM.matcher(path);
            if (dm.matches()) {
                String canon = "https://www.deezer.com/album/" + dm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_FREE_STREAMING, "free streaming",
                    "deezer", TERRITORY_GLOBAL_PLATFORM, 23, wasUnwrapped, null);
            }
        }

        // 2m. tidal.com (streaming = 980)
        if (bareHost.equals("tidal.com") || bareHost.endsWith(".tidal.com")) {
            Matcher tm = TIDAL_ALBUM.matcher(path);
            if (tm.matches()) {
                String canon = "https://tidal.com/album/" + tm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_STREAMING, "streaming",
                    "tidal", TERRITORY_GLOBAL_PLATFORM, 23, wasUnwrapped, null);
            }
        }

        // 2n. kkbox.com (streaming = 980)
        if (bareHost.equals("kkbox.com") || bareHost.endsWith(".kkbox.com")) {
            Matcher km = KKBOX_ALBUM.matcher(path);
            if (km.matches()) {
                String cc = km.group(1).toLowerCase(Locale.ROOT);
                String canon = "https://www.kkbox.com/" + cc + "/album/" + km.group(2);
                return releaseLink(rawUrl, canon, LINK_TYPE_STREAMING, "streaming",
                    "kkbox", cc.toUpperCase(Locale.ROOT), 24, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "www.kkbox.com", path, Map.of()),
                "kkbox", null, 55, wasUnwrapped, "KKBOX 非专辑页仅作来源参考");
        }

        // 2o. music.line.me (streaming = 980)
        if (bareHost.equals("music.line.me")) {
            Matcher lm = LINE_MUSIC_ALBUM.matcher(path);
            if (lm.matches()) {
                String canon = "https://music.line.me/webapp/album/" + lm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_STREAMING, "streaming",
                    "line_music", "JP", 24, wasUnwrapped, wasUnwrapped ? "已解包 LINE MUSIC 启动链接" : null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, bareHost, path, Map.of()),
                "line_music", "JP", 55, wasUnwrapped, "LINE MUSIC 非专辑页仅作来源参考");
        }

        // 2p. s.awa.fm (streaming = 980)
        if (bareHost.equals("s.awa.fm")) {
            Matcher awm = AWA_ALBUM.matcher(path);
            if (awm.matches()) {
                String canon = "https://s.awa.fm/album/" + awm.group(1).toLowerCase(Locale.ROOT);
                return releaseLink(rawUrl, canon, LINK_TYPE_STREAMING, "streaming",
                    "awa", "JP", 24, wasUnwrapped, null);
            }
        }

        // 2q. youtube.com / music.youtube.com / youtu.be (仅专辑级播放列表映射为 free streaming = 85；单视频留作来源参考)
        if (bareHost.equals("youtu.be")) {
            String vid = path.startsWith("/") ? path.substring(1) : path;
            int slash = vid.indexOf('/');
            if (slash >= 0) vid = vid.substring(0, slash);
            if (YOUTUBE_ID.matcher(vid).matches()) {
                String canon = "https://www.youtube.com/watch?v=" + vid;
                return referenceOnly(rawUrl, canon, "youtube", TERRITORY_GLOBAL_PLATFORM,
                    35, wasUnwrapped, "YouTube 单视频链接无法仅凭 URL 确认为整张发行，仅保留在编辑说明");
            }
            return invalid(rawUrl, "YouTube 短链缺少有效视频 ID");
        }
        if (bareHost.equals("music.youtube.com") || bareHost.equals("youtube.com") || bareHost.equals("m.youtube.com")) {
            String list = firstNonBlank(query, "list");
            String vid = firstNonBlank(query, "v");
            if (lowerPath.equals("/playlist") && list != null && YOUTUBE_ID.matcher(list).matches()) {
                String ytHost = bareHost.equals("music.youtube.com") ? "music.youtube.com" : "www.youtube.com";
                String canon = "https://" + ytHost + "/playlist?list=" + list;
                return releaseLink(rawUrl, canon, LINK_TYPE_FREE_STREAMING, "free streaming",
                    bareHost.equals("music.youtube.com") ? "youtube_music" : "youtube",
                    TERRITORY_GLOBAL_PLATFORM, 25, wasUnwrapped, null);
            }
            if (lowerPath.equals("/watch") && vid != null && YOUTUBE_ID.matcher(vid).matches()) {
                String canon = "https://www.youtube.com/watch?v=" + vid;
                return referenceOnly(rawUrl, canon, "youtube", TERRITORY_GLOBAL_PLATFORM,
                    35, wasUnwrapped, "YouTube 单视频链接无法仅凭 URL 确认为整张发行，仅保留在编辑说明");
            }
            return referenceOnly(rawUrl, genericCanonical(uri, bareHost, path, query),
                "youtube", TERRITORY_GLOBAL_PLATFORM, 55, wasUnwrapped, "YouTube 非播放列表页仅作来源参考");
        }

        // 2r. discogs.com (discogs = 76)
        if (bareHost.equals("discogs.com") || bareHost.endsWith(".discogs.com")) {
            Matcher dm = DISCOGS_RELEASE.matcher(path);
            if (dm.matches()) {
                String canon = "https://www.discogs.com/release/" + dm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_DISCOGS, "discogs",
                    "discogs", null, 30, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "www.discogs.com", path, Map.of()),
                "discogs", null, 50, wasUnwrapped, "Discogs 非 Release 页（如 Master/Artist）仅作来源参考");
        }

        // 2s. vgmdb.net (vgmdb = 86)
        if (bareHost.equals("vgmdb.net") || bareHost.equals("vgmdb.com")) {
            Matcher vm = VGMDB_ALBUM.matcher(path);
            if (vm.matches()) {
                String canon = "https://vgmdb.net/album/" + vm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_VGMDB, "vgmdb",
                    "vgmdb", null, 30, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, genericCanonical(uri, "vgmdb.net", path, Map.of()),
                "vgmdb", null, 52, wasUnwrapped, "VGMdb 非专辑页仅作来源参考");
        }

        // 2t. vocadb.net (other databases = 82)
        if (bareHost.equals("vocadb.net")) {
            Matcher vcm = VOCADB_ALBUM.matcher(path);
            if (vcm.matches()) {
                String canon = "https://vocadb.net/Al/" + vcm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_OTHER_DATABASES, "other databases",
                    "vocadb", null, 32, wasUnwrapped, null);
            }
        }

        // 2u. allmusic.com (allmusic = 755)
        if (bareHost.equals("allmusic.com") || bareHost.endsWith(".allmusic.com")) {
            Matcher am = ALLMUSIC_RELEASE.matcher(path);
            if (am.matches()) {
                String canon = "https://www.allmusic.com/album/release/" + am.group(1).toLowerCase(Locale.ROOT);
                return releaseLink(rawUrl, canon, LINK_TYPE_ALLMUSIC, "allmusic",
                    "allmusic", null, 32, wasUnwrapped, null);
            }
        }

        // 2v. Physical Japanese mail-order stores (purchase for mail-order = 79)
        if (bareHost.equals("cdjapan.co.jp")) {
            Matcher cm = CDJAPAN_PRODUCT.matcher(path);
            if (cm.matches()) {
                String canon = "https://www.cdjapan.co.jp/product/" + cm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_MAIL_ORDER, "purchase for mail-order",
                    "cdjapan", "JP", 27, wasUnwrapped, null);
            }
        }
        if (bareHost.equals("tower.jp") || bareHost.endsWith(".tower.jp")) {
            Matcher tm = TOWER_ITEM.matcher(path);
            if (tm.matches()) {
                String canon = "https://tower.jp/item/" + tm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_MAIL_ORDER, "purchase for mail-order",
                    "tower", "JP", 27, wasUnwrapped, null);
            }
        }
        if (bareHost.equals("hmv.co.jp") || bareHost.endsWith(".hmv.co.jp")) {
            Matcher hm = HMV_PRODUCT_DETAIL.matcher(path);
            if (!hm.matches()) {
                hm = HMV_ITEM_ALT.matcher(path);
            }
            if (hm.matches()) {
                String canon = "https://www.hmv.co.jp/product/detail/" + hm.group(1);
                return releaseLink(rawUrl, canon, LINK_TYPE_PURCHASE_FOR_MAIL_ORDER, "purchase for mail-order",
                    "hmv", "JP", 27, wasUnwrapped, null);
            }
        }

        // 3. 歌词站、链接聚合页、通稿、维基百科 -> 仅作为 edit_note 来源参考，不写入 Release 外部链接
        String canonGeneric = genericCanonical(uri, bareHost, path, query);
        if (matchesDomain(bareHost, LYRICS_ONLY_DOMAINS)
                || ((bareHost.equals("genius.com") || bareHost.endsWith(".genius.com")) && lowerPath.endsWith("-lyrics"))) {
            return referenceOnly(rawUrl, canonGeneric, "lyrics", null, 70, wasUnwrapped, "单曲歌词页仅保留在编辑说明");
        }
        if (matchesDomain(bareHost, LINK_AGGREGATOR_HOSTS)) {
            return referenceOnly(rawUrl, canonGeneric, "link_aggregator", null, 38, wasUnwrapped, "发行聚合跳转页仅保留在编辑说明");
        }

        String sourceType = WebSearchClient.SourceReliability.classifySourceType(canonGeneric, artistHint);
        if ("artist_official".equals(sourceType) || "label_official".equals(sourceType)) {
            // 艺人官网或厂牌官网的发行详情页可映射为 discography entry (288)；新闻通稿/首页保留于 edit_note
            if (isLikelyOfficialDiscographyPath(lowerPath)) {
                return releaseLink(rawUrl, canonGeneric, LINK_TYPE_DISCOGRAPHY_ENTRY, "discography entry",
                    sourceType, null, "artist_official".equals(sourceType) ? 10 : 12, wasUnwrapped, null);
            }
            return referenceOnly(rawUrl, canonGeneric, sourceType, null,
                "artist_official".equals(sourceType) ? 11 : 13, wasUnwrapped, "官方公告页保留在编辑说明");
        }
        if ("official_press_release".equals(sourceType)) {
            return referenceOnly(rawUrl, canonGeneric, "press_release", null, 45, wasUnwrapped, "媒体通稿仅保留在编辑说明");
        }
        if ("community_wiki".equals(sourceType)) {
            return referenceOnly(rawUrl, canonGeneric, "wiki", null, 65, wasUnwrapped, "社区百科仅保留在编辑说明");
        }

        return referenceOnly(rawUrl, canonGeneric, "other", null, 60, wasUnwrapped, "未纳入 MusicBrainz 固定链接映射，仅保留在编辑说明");
    }

    /** 校验公网 HTTP/HTTPS URL（拒绝私网/本地/凭证/非标端口）。 */
    public static boolean isSafePublicHttpUrl(String url) {
        if (url == null || url.isBlank()) return false;
        URI uri;
        try {
            uri = URI.create(url.trim());
        } catch (Exception e) {
            return false;
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            return false;
        }
        if (uri.getUserInfo() != null) {
            return false;
        }
        int port = uri.getPort();
        if (port != -1 && port != 80 && port != 443) {
            return false;
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.isBlank()) {
            return false;
        }
        String host = OutboundUrlValidator.stripIpv6Brackets(rawHost).toLowerCase(Locale.ROOT);
        if (host.isEmpty() || "localhost".equals(host) || host.endsWith(".localhost")
                || host.endsWith(".local") || host.endsWith(".internal") || host.endsWith(".lan")
                || host.endsWith(".home") || host.endsWith(".arpa")) {
            return false;
        }
        boolean isIpLiteral = host.indexOf(':') >= 0 || IPV4_LITERAL.matcher(host).matches() || host.matches("^\\d+$");
        if (isIpLiteral) {
            try {
                InetAddress addr = InetAddress.getByName(host);
                return OutboundUrlValidator.isPublic(addr);
            } catch (Exception e) {
                return false;
            }
        }
        if (!host.contains(".")) {
            return false;
        }
        try {
            InetAddress[] resolved = InetAddress.getAllByName(host);
            if (resolved != null) {
                for (InetAddress addr : resolved) {
                    if (!OutboundUrlValidator.isPublic(addr)) {
                        return false;
                    }
                }
            }
        } catch (UnknownHostException ignored) {
            // 离线或代理环境放行已过字面量与后缀校验的公网 FQDN
        } catch (Exception e) {
            return false;
        }
        return true;
    }

    private static String resolveSameDomainReturnUrl(String originBase, String allowedRootDomain, String rawReturn) {
        if (rawReturn == null || rawReturn.isBlank()) {
            return null;
        }
        String decoded = rawReturn.trim();
        for (int pass = 0; pass < 2; pass++) {
            String next;
            try {
                next = URLDecoder.decode(decoded, StandardCharsets.UTF_8);
            } catch (Exception e) {
                return null;
            }
            if (next.equals(decoded)) {
                break;
            }
            decoded = next.trim();
        }
        if (decoded.isEmpty() || decoded.contains("\r") || decoded.contains("\n") || decoded.contains(" ")) {
            return null;
        }
        // 去除尾部空 "?" （例如 "/package/43000074/TCJPR0002038824_hires/?"）
        while (decoded.endsWith("?") || decoded.endsWith("&")) {
            decoded = decoded.substring(0, decoded.length() - 1);
        }
        String candidate;
        if (decoded.startsWith("/")) {
            // 严禁 protocol-relative 开放重定向 ("//evil.com/...")
            if (decoded.startsWith("//")) {
                return null;
            }
            candidate = originBase + decoded;
        } else if (decoded.regionMatches(true, 0, "https://", 0, 8)) {
            candidate = decoded;
        } else {
            return null;
        }
        if (!isSafePublicHttpUrl(candidate)) {
            return null;
        }
        try {
            URI target = URI.create(candidate);
            if (!"https".equalsIgnoreCase(target.getScheme())) {
                return null;
            }
            String targetHost = target.getHost() == null ? "" : target.getHost().toLowerCase(Locale.ROOT);
            if (targetHost.startsWith("www.")) {
                targetHost = targetHost.substring(4);
            }
            if (!targetHost.equals(allowedRootDomain) && !targetHost.endsWith("." + allowedRootDomain)) {
                return null;
            }
            // 防止自循环指向 /env
            String targetPath = target.getRawPath() == null ? "" : target.getRawPath().toLowerCase(Locale.ROOT);
            if (targetPath.startsWith("/env")) {
                return null;
            }
            return target.toString();
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isLikelyOfficialDiscographyPath(String lowerPath) {
        if (lowerPath == null || lowerPath.isEmpty() || "/".equals(lowerPath)) {
            return false;
        }
        if (lowerPath.contains("/news") || lowerPath.contains("/post/") || lowerPath.contains("/info/")) {
            return false;
        }
        Matcher m = OFFICIAL_DISCOGRAPHY_DETAIL_PATH.matcher(lowerPath);
        if (!m.find()) {
            return false;
        }
        String detailSlug = m.group(1);
        return detailSlug != null && !detailSlug.isBlank() && !GENERIC_INDEX_SEGMENTS.contains(detailSlug);
    }

    private static String genericCanonical(URI uri, String host, String rawPath, Map<String, String> parsedQuery) {
        String scheme = "https".equalsIgnoreCase(uri.getScheme()) ? "https" : "http";
        String cleanPath = rawPath == null || rawPath.isEmpty() ? "/" : rawPath;
        while (cleanPath.length() > 1 && cleanPath.endsWith("/")) {
            cleanPath = cleanPath.substring(0, cleanPath.length() - 1);
        }
        String cleanQuery = buildFilteredQuery(uri.getRawQuery());
        StringBuilder sb = new StringBuilder();
        sb.append(scheme).append("://").append(host).append(cleanPath);
        if (!cleanQuery.isEmpty()) {
            sb.append('?').append(cleanQuery);
        }
        return sb.toString();
    }

    private static String buildFilteredQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isBlank()) {
            return "";
        }
        List<String> kept = new ArrayList<>();
        for (String part : rawQuery.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String rawKey = eq >= 0 ? part.substring(0, eq) : part;
            String decodedKey;
            try {
                decodedKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8);
            } catch (Exception e) {
                decodedKey = rawKey;
            }
            String lowerKey = decodedKey.toLowerCase(Locale.ROOT);
            if (lowerKey.startsWith("utm_") || UNIVERSAL_TRACKING_PARAMS.contains(lowerKey)) {
                continue;
            }
            kept.add(part);
        }
        return String.join("&", kept);
    }

    private static Map<String, String> parseFirstQueryParams(String rawQuery) {
        Map<String, String> out = new LinkedHashMap<>();
        if (rawQuery == null || rawQuery.isBlank()) {
            return out;
        }
        for (String part : rawQuery.split("&")) {
            if (part.isEmpty()) continue;
            int eq = part.indexOf('=');
            String rawKey = eq >= 0 ? part.substring(0, eq) : part;
            String rawVal = eq >= 0 ? part.substring(eq + 1) : "";
            String key;
            try {
                key = URLDecoder.decode(rawKey, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            } catch (Exception e) {
                key = rawKey.toLowerCase(Locale.ROOT);
            }
            out.putIfAbsent(key, rawVal);
        }
        return out;
    }

    private static String firstNonBlank(Map<String, String> map, String... keys) {
        for (String k : keys) {
            String v = map.get(k);
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return null;
    }

    private static boolean matchesDomain(String bareHost, Set<String> domains) {
        for (String d : domains) {
            if (bareHost.equals(d) || bareHost.endsWith("." + d)) {
                return true;
            }
        }
        return false;
    }

    private static NormalizedUrl releaseLink(String rawUrl, String canonicalUrl, int linkTypeId, String linkTypeName,
                                             String platformKey, String territorySignal, int priority,
                                             boolean unwrapped, String note) {
        return releaseLink(rawUrl, canonicalUrl, linkTypeId, linkTypeName, platformKey, territorySignal, false,
            priority, unwrapped, note);
    }

    private static NormalizedUrl releaseLink(String rawUrl, String canonicalUrl, int linkTypeId, String linkTypeName,
                                             String platformKey, String territorySignal, boolean inferredTerritory,
                                             int priority, boolean unwrapped, String note) {
        return new NormalizedUrl(rawUrl, canonicalUrl, Classification.RELEASE_EXTERNAL_LINK,
            linkTypeId, linkTypeName, platformKey, territorySignal, inferredTerritory, priority, unwrapped, note);
    }

    private static NormalizedUrl referenceOnly(String rawUrl, String canonicalUrl, String platformKey,
                                               String territorySignal, int priority, boolean unwrapped, String note) {
        return referenceOnly(rawUrl, canonicalUrl, platformKey, territorySignal, false, priority, unwrapped, note);
    }

    private static NormalizedUrl referenceOnly(String rawUrl, String canonicalUrl, String platformKey,
                                               String territorySignal, boolean inferredTerritory, int priority,
                                               boolean unwrapped, String note) {
        return new NormalizedUrl(rawUrl, canonicalUrl, Classification.SOURCE_REFERENCE_ONLY,
            null, null, platformKey, territorySignal, inferredTerritory, priority, unwrapped, note);
    }

    private static NormalizedUrl invalid(String rawUrl, String reason) {
        return new NormalizedUrl(rawUrl, null, Classification.INVALID_OR_REDIRECT_ONLY,
            null, null, null, null, false, 999, false, reason);
    }
}
