package com.lux032.musicautotagger.config;

import lombok.Data;
import lombok.ToString;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/**
 * 音乐监控系统配置类
 */
@Data
public class MusicConfig {
    
    // Web 监控面板配置
    private int webPort;

    // 监控目录配置
    private String monitorDirectory;
    private String outputDirectory; // 输出目录
    private int scanIntervalSeconds;
    /** 专辑子目录静默稳定等待时间（秒）：0 表示关闭目录级等待，默认 5 秒。 */
    private volatile int folderStabilitySeconds = 5;
    
    // MusicBrainz API 配置
    private String musicBrainzApiUrl;
    private String coverArtApiUrl; // Cover Art Archive API URL
    private String userAgent;
    
    // AcoustID 配置
    public record AcoustIdSettings(String apiKey, String apiUrl, String userApiKey, String submitApiUrl) { }

    @ToString.Exclude
    private volatile String acoustIdApiKey;
    private volatile String acoustIdApiUrl;
    /** AcoustID 个人用户提交 Key（用于 /v2/submit 上传本地 Chromaprint 声纹，可选，支持热更新） */
    @ToString.Exclude
    private volatile String acoustIdUserApiKey;
    private volatile String acoustIdSubmitApiUrl;
    @ToString.Exclude
    private volatile AcoustIdSettings acoustIdSettings = new AcoustIdSettings(
        null, "https://api.acoustid.org/v2/lookup", null, "https://api.acoustid.org/v2/submit");

    public AcoustIdSettings getAcoustIdSettings() {
        AcoustIdSettings s = this.acoustIdSettings;
        return s != null ? s : new AcoustIdSettings(acoustIdApiKey, acoustIdApiUrl, acoustIdUserApiKey, acoustIdSubmitApiUrl);
    }

    public synchronized void setAcoustIdApiKey(String acoustIdApiKey) {
        this.acoustIdApiKey = acoustIdApiKey;
        publishAcoustIdSettings();
    }

    public synchronized void setAcoustIdApiUrl(String acoustIdApiUrl) {
        this.acoustIdApiUrl = acoustIdApiUrl;
        publishAcoustIdSettings();
    }

    public synchronized void setAcoustIdUserApiKey(String acoustIdUserApiKey) {
        this.acoustIdUserApiKey = acoustIdUserApiKey;
        publishAcoustIdSettings();
    }

    public synchronized void setAcoustIdSubmitApiUrl(String acoustIdSubmitApiUrl) {
        this.acoustIdSubmitApiUrl = acoustIdSubmitApiUrl;
        publishAcoustIdSettings();
    }

    /** 原子发布 AcoustID 端点与凭据快照，防止并发提交读到旧 Key + 新端点。 */
    public synchronized AcoustIdSettings updateAcoustIdSettings(boolean hasApiKey, String apiKey,
                                                                boolean hasApiUrl, String apiUrl,
                                                                boolean hasUserApiKey, String userApiKey,
                                                                boolean hasSubmitApiUrl, String submitApiUrl) {
        if (hasApiKey) this.acoustIdApiKey = apiKey;
        if (hasApiUrl) this.acoustIdApiUrl = apiUrl;
        if (hasUserApiKey) this.acoustIdUserApiKey = userApiKey;
        if (hasSubmitApiUrl) {
            this.acoustIdSubmitApiUrl = (submitApiUrl == null || submitApiUrl.isBlank())
                ? "https://api.acoustid.org/v2/submit" : submitApiUrl.trim();
        }
        return publishAcoustIdSettings();
    }

    private AcoustIdSettings publishAcoustIdSettings() {
        AcoustIdSettings snap = new AcoustIdSettings(
            this.acoustIdApiKey,
            this.acoustIdApiUrl,
            this.acoustIdUserApiKey,
            this.acoustIdSubmitApiUrl);
        this.acoustIdSettings = snap;
        return snap;
    }
    
    // 文件处理配置
    private String[] supportedFormats;
    private boolean autoRename;
    private boolean createBackup;
    private String failedDirectory; // 识别失败文件存放目录
    private String partialDirectory; // 部分识别文件存放目录(有标签或封面但指纹识别失败)
    private int maxRetries; // 最大重试次数
    
    // 日志配置
    private boolean enableDetailedLogging;
    private String processedFileLogPath; // 已处理文件日志路径
    
    // 缓存配置
    private String coverArtCacheDirectory; // 封面缓存目录

    // 封面偏好配置
    /** 是否优先选择「动画版/动画盘」封面（日系动画 OP/ED 单曲常有动画封面与歌手真人封面两个版本） */
    private boolean preferAnimeCover;
    /** 判定「动画版」发行版的关键词（按优先级从高到低，命中越靠前的关键词权重越高） */
    private List<String> animeCoverKeywords;
    /** 每张专辑最多尝试多少个候选发行版的封面，避免过多 Cover Art Archive 请求 */
    private int animeCoverMaxCandidates;
    
    // 数据库配置
    private String dbType; // sqlite (默认) / mysql / file
    private String dbSqlitePath; // SQLite 数据库文件路径（相对路径基于工作目录）
    private String dbHost;
    private int dbPort;
    private String dbDatabase;
    private String dbUsername;
    @ToString.Exclude
    private String dbPassword;
    private int dbMaxPoolSize;
    private int dbMinIdle;
    private long dbConnectionTimeout;
    
    // HTTP 代理配置
    private boolean proxyEnabled;
    private String proxyHost;
    private int proxyPort;
    private String proxyUsername;
    @ToString.Exclude
    private String proxyPassword;

    // 国际化配置
    private String language; // 语言设置

    // 歌词配置
    private boolean exportLyricsToFile; // 是否将歌词导出为独立文件
    private volatile boolean collapseAlbumArtistToVariousArtists = false; // 多艺术家专辑是否折叠为 VA
    private volatile boolean preferNativeArtistName = true; // 东亚艺人纯罗马音署名是否优先使用原生文字名

    // 音频规格规范化配置
    private boolean audioNormalizeEnabled; // 是否将高规格音频转换为24/48
    private String audioNormalizeFfmpegPath; // ffmpeg 路径

    // CUE 分割配置
    private boolean cueSplitEnabled; // 是否启用 cue 分割
    private String cueSplitOutputDir; // cue 分割输出目录

    // 发行地区优先级配置
    private volatile List<String> releaseCountryPriority = List.of(); // 发行地区优先级列表（不可变副本，支持安全热更新）

    // 人工确认队列配置（阶段六）
    /**
     * 是否启用「待人工确认」链路。
     *
     * 关闭（默认）时保持阶段一的行为：专辑定不下来时直接合成专辑信息并归档。
     * 打开后：这类文件不写标签、不移动，而是进入可跨重启的待确认队列，
     * 等人在 Web 面板上选定。默认关闭是为了避免无人值守部署里文件默默堆积。
     */
    private boolean reviewEnabled;
    /** 「锁定专辑缺曲」条目入队时自动触发一轮联网搜索（需已配置联网搜索） */
    private boolean reviewMissingTracksAutoOnlineSearch;
    /** 「缺少封面」时拦截不直接入库，进入「缺少封面」菜单等待补全或人工确认无封面入库（独立于 review.enabled） */
    private boolean coverMissingRequireReview;
    /** 「缺少封面」条目入队时自动触发后台封面搜索（iTunes + AI 联网找图） */
    private boolean coverMissingAutoOnlineSearch;
    private String reviewQueuePath;        // 待确认队列 JSON 路径
    private String reviewStagingDirectory; // 转码暂存目录（长期挂起时不能占用临时目录）

    // LLM 匹配配置
    private boolean enableLLMMatching; // 是否启用 LLM 辅助艺术家匹配

    /**
     * 供应商配置（当前结构）。存在独立的 JSON 文件里，见 {@link LlmProviderStore}。
     * 调用侧请用 {@link #getActiveLlmEndpoints()}，不要直接遍历本字段。
     */
    private List<LlmProviderConfig> llmProviders;
    private String llmProvidersPath;
    /**
     * 是否允许「拉取模型」访问内网 / 非 https 地址。
     *
     * 默认 false：该功能会让服务端请求用户填写的任意 URL，等于把一个登录会话升级成
     * SSRF 原语（探测容器内网、云元数据服务）。自建 Ollama / vLLM 需要时再显式打开。
     */
    private boolean llmAllowPrivateEndpoints;

    // 以下四个平行列表是旧结构，仅用于首次启动时迁移到 llmProviders。
    // 迁移完成（即 llm-providers.json 已存在）后它们不再参与任何运行时判断。
    @Deprecated
    @ToString.Exclude
    private List<String> llmApiKeys;
    @Deprecated
    private List<String> llmApiUrls;
    @Deprecated
    private List<String> llmModels;
    @Deprecated
    private List<Boolean> llmWebSearchEnabled;

    // LLM 通用调用参数（阶段七 #21）
    /** 协议：auto / anthropic / openai（auto 时按 URL 猜） */
    private String llmProvider;
    private int llmMaxTokens;        // 判定类任务要输出理由，100 不够
    private double llmTemperature;   // 判定任务固定 0，保证可复现
    private int llmTimeoutSeconds;
    private int llmMaxRetries;       // 429/5xx/网络错误的指数退避重试次数

    // LLM 专辑判定（阶段七 #22）
    /** 是否允许在待确认面板上调用 LLM 做封闭式专辑判定 */
    private boolean llmAlbumJudgeEnabled;
    /** 是否允许直接按 LLM 结论落盘（默认 false：结论只是建议，仍需人工确认） */
    private boolean llmAlbumAutoApply;
    /** 自动落盘所需的最低置信度 */
    private double llmAlbumAutoApplyMinConfidence;

    // 部分识别（第 2 筐）准入配置（阶段八 #23/#24）
    /** 除封面外，是否还要求标签达到 Plex 可读标准才放进 partialDirectory */
    private boolean partialRequireReadableTags;
    /** album / tracknumber 的最低覆盖率 */
    private double partialMinTagCoverage;

    // 联网搜索专用调用参数
    /**
     * 联网搜索的输出上限，不复用 llm.maxTokens。
     * 后者默认 600 是为「艺术家名匹配」这类短回答定的，
     * 而搜索要返回最多 5 个候选、每个带完整曲目表与来源 URL，
     * 600 token 会直接截断 JSON 导致解析失败。
     */
    private int llmWebSearchMaxTokens;
    /** 联网搜索超时；搜索本身就要几十秒，比普通调用需要更宽的窗口 */
    private int llmWebSearchTimeoutSeconds;
    /** 联网搜索队列最大并发数（1..3，默认 1 串行，避免撞 LLM / Tavily 限流） */
    private int llmWebSearchMaxConcurrency;
    /** OpenAI 原生 /v1/responses web_search_preview 上下文深度：low | medium | high */
    private String llmWebSearchNativeContextSize;

    // 联网幕后人员深度补全配置
    /** 是否启用联网幕后人员（作词/作曲/编曲）深度补全（网页正文抓取与受控补漏） */
    private boolean onlineCreditsEnrichEnabled;
    /** Tavily 状态压缩补漏最大轮次（0..3，0 表示仅跑专辑级首轮） */
    private int onlineCreditsMaxFollowUpRounds;
    /** 单张专辑幕后人员补全最大搜索次数上限（1..12） */
    private int onlineCreditsMaxSearchCalls;
    /** 单张专辑幕后人员补全最大网页正文读取数上限（0..12） */
    private int onlineCreditsMaxFetchPages;
    /** 直连 HTTP 遭遇 403/429/空壳时是否允许批量降级调用 Tavily /extract */
    private boolean onlineCreditsAllowTavilyExtract;
    /** 联网自动合并时是否允许采用通过校验的 PROBABLE（推测级）幕后人员字段 */
    private boolean onlineCreditsApplyProbable;

    // 联网人物级 MusicBrainz ID 解析配置（不可变快照，保证跨线程热更新一致性）
    public record OnlineMbidSettings(
        boolean resolveEnabled,
        int maxLookupsPerAlbum,
        boolean llmDisambiguateEnabled
    ) {
        public OnlineMbidSettings {
            maxLookupsPerAlbum = Math.max(0, Math.min(50, maxLookupsPerAlbum));
        }

        public static OnlineMbidSettings defaults() {
            return new OnlineMbidSettings(true, 15, true);
        }
    }

    private volatile OnlineMbidSettings onlineMbidSettings = OnlineMbidSettings.defaults();

    public OnlineMbidSettings getOnlineMbidSettings() {
        OnlineMbidSettings s = this.onlineMbidSettings;
        return s != null ? s : OnlineMbidSettings.defaults();
    }

    public boolean isOnlineMbidResolveEnabled() {
        return getOnlineMbidSettings().resolveEnabled();
    }

    public synchronized void setOnlineMbidResolveEnabled(boolean enabled) {
        OnlineMbidSettings cur = getOnlineMbidSettings();
        this.onlineMbidSettings = new OnlineMbidSettings(enabled, cur.maxLookupsPerAlbum(), cur.llmDisambiguateEnabled());
    }

    public int getOnlineMbidMaxLookupsPerAlbum() {
        return getOnlineMbidSettings().maxLookupsPerAlbum();
    }

    public synchronized void setOnlineMbidMaxLookupsPerAlbum(int maxLookups) {
        OnlineMbidSettings cur = getOnlineMbidSettings();
        this.onlineMbidSettings = new OnlineMbidSettings(cur.resolveEnabled(), maxLookups, cur.llmDisambiguateEnabled());
    }

    public boolean isOnlineMbidLlmDisambiguateEnabled() {
        return getOnlineMbidSettings().llmDisambiguateEnabled();
    }

    public synchronized void setOnlineMbidLlmDisambiguateEnabled(boolean enabled) {
        OnlineMbidSettings cur = getOnlineMbidSettings();
        this.onlineMbidSettings = new OnlineMbidSettings(cur.resolveEnabled(), cur.maxLookupsPerAlbum(), enabled);
    }

    /** 原子发布人物级 MBID 热更新配置快照，避免工作线程观测到半更新状态。 */
    public synchronized OnlineMbidSettings updateOnlineMbidSettings(Boolean resolveEnabled,
                                                                    Integer maxLookupsPerAlbum,
                                                                    Boolean llmDisambiguateEnabled) {
        OnlineMbidSettings cur = getOnlineMbidSettings();
        OnlineMbidSettings next = new OnlineMbidSettings(
            resolveEnabled != null ? resolveEnabled : cur.resolveEnabled(),
            maxLookupsPerAlbum != null ? maxLookupsPerAlbum : cur.maxLookupsPerAlbum(),
            llmDisambiguateEnabled != null ? llmDisambiguateEnabled : cur.llmDisambiguateEnabled());
        this.onlineMbidSettings = next;
        return next;
    }

    /** MusicBrainz 回馈闭环热更新配置不可变快照。 */
    public record MbContributionSettings(boolean enabled, boolean autoCheckAfterArchive) { }

    private volatile MbContributionSettings mbContributionSettings = new MbContributionSettings(true, true);

    public MbContributionSettings getMbContributionSettings() {
        MbContributionSettings s = this.mbContributionSettings;
        return s != null ? s : new MbContributionSettings(true, true);
    }

    public boolean isMbContributionEnabled() {
        return getMbContributionSettings().enabled();
    }

    public synchronized void setMbContributionEnabled(boolean enabled) {
        MbContributionSettings cur = getMbContributionSettings();
        this.mbContributionSettings = new MbContributionSettings(enabled, cur.autoCheckAfterArchive());
    }

    public boolean isMbContributionAutoCheckAfterArchive() {
        return getMbContributionSettings().autoCheckAfterArchive();
    }

    public synchronized void setMbContributionAutoCheckAfterArchive(boolean autoCheckAfterArchive) {
        MbContributionSettings cur = getMbContributionSettings();
        this.mbContributionSettings = new MbContributionSettings(cur.enabled(), autoCheckAfterArchive);
    }

    public synchronized MbContributionSettings updateMbContributionSettings(Boolean enabled,
                                                                            Boolean autoCheckAfterArchive) {
        MbContributionSettings cur = getMbContributionSettings();
        MbContributionSettings next = new MbContributionSettings(
            enabled != null ? enabled : cur.enabled(),
            autoCheckAfterArchive != null ? autoCheckAfterArchive : cur.autoCheckAfterArchive());
        this.mbContributionSettings = next;
        return next;
    }

    // Tavily 外部检索（替代模型原生 Web Search）
    /**
     * 联网搜索的实现来源：native / tavily。
     *
     * native 依赖模型厂商自带的 web search 工具，多数第三方 OpenAI 兼容端点并不支持，
     * 且是否真的检索完全不可控；tavily 用外部检索器取回真实 URL，再让普通 chat 端点归纳。
     */
    private String webSearchProvider;
    @ToString.Exclude
    private String tavilyApiKey;
    private String tavilyApiUrl;
    /** basic 便宜但摘要短，advanced 更适合小众/日系发行的考据 */
    private String tavilySearchDepth;
    private int tavilyMaxResults;
    private int tavilyTimeoutSeconds;
    /** 限定检索域名；留空表示全网检索（此时低可信来源会明显变多） */
    private List<String> tavilyIncludeDomains;

    // 恢复与联网辅助识别
    /** 原子归档工作目录；空值时使用 outputDirectory/.recovery-work */
    private String recoveryWorkDirectory;
    /** 成功后隔离副本回收站保留天数：0 立即删除，-1 永久保留 */
    private int recoveryTrashRetentionDays;
    private String recoveryTrashDirectory;

    // Telegram 单向推送通知配置（不可变快照，支持无重启原子热更新）
    public static final String DEFAULT_TELEGRAM_API_BASE_URL = "https://api.telegram.org";

    public record TelegramSettings(
        boolean enabled,
        String botToken,
        String chatId,
        String messageThreadId,
        String apiBaseUrl,
        boolean disableNotification,
        boolean notifySuccess,
        boolean notifyReview,
        boolean notifyFailure,
        boolean notifyError
    ) {
        public TelegramSettings {
            botToken = botToken == null ? "" : botToken.trim();
            chatId = chatId == null ? "" : chatId.trim();
            messageThreadId = messageThreadId == null ? "" : messageThreadId.trim();
            apiBaseUrl = (apiBaseUrl == null || apiBaseUrl.isBlank())
                ? DEFAULT_TELEGRAM_API_BASE_URL : stripTrailingSlash(apiBaseUrl.trim());
        }

        public static TelegramSettings defaults() {
            return new TelegramSettings(
                false, "", "", "", DEFAULT_TELEGRAM_API_BASE_URL,
                false, true, true, true, true);
        }

        private static String stripTrailingSlash(String url) {
            int end = url.length();
            while (end > 0 && url.charAt(end - 1) == '/') {
                end--;
            }
            return end == 0 ? DEFAULT_TELEGRAM_API_BASE_URL : url.substring(0, end);
        }

        @Override
        public String toString() {
            return "TelegramSettings[enabled=" + enabled
                + ", botToken=" + (botToken.isEmpty() ? "<empty>" : "***REDACTED***")
                + ", chatId=" + chatId
                + ", messageThreadId=" + messageThreadId
                + ", apiBaseUrl=" + apiBaseUrl
                + ", disableNotification=" + disableNotification
                + ", notifySuccess=" + notifySuccess
                + ", notifyReview=" + notifyReview
                + ", notifyFailure=" + notifyFailure
                + ", notifyError=" + notifyError + "]";
        }
    }

    @ToString.Exclude
    private volatile TelegramSettings telegramSettings = TelegramSettings.defaults();

    public TelegramSettings getTelegramSettings() {
        TelegramSettings s = this.telegramSettings;
        return s != null ? s : TelegramSettings.defaults();
    }

    public boolean isTelegramEnabled() { return getTelegramSettings().enabled(); }
    public String getTelegramBotToken() { return getTelegramSettings().botToken(); }
    public String getTelegramChatId() { return getTelegramSettings().chatId(); }
    public String getTelegramMessageThreadId() { return getTelegramSettings().messageThreadId(); }
    public String getTelegramApiBaseUrl() { return getTelegramSettings().apiBaseUrl(); }
    public boolean isTelegramDisableNotification() { return getTelegramSettings().disableNotification(); }
    public boolean isTelegramNotifySuccess() { return getTelegramSettings().notifySuccess(); }
    public boolean isTelegramNotifyReview() { return getTelegramSettings().notifyReview(); }
    public boolean isTelegramNotifyFailure() { return getTelegramSettings().notifyFailure(); }
    public boolean isTelegramNotifyError() { return getTelegramSettings().notifyError(); }

    public synchronized void setTelegramEnabled(boolean enabled) {
        updateTelegramSettings(enabled, false, null, false, null, false, null, false, null, null, null, null, null, null);
    }

    public synchronized void setTelegramBotToken(String botToken) {
        updateTelegramSettings(null, true, botToken, false, null, false, null, false, null, null, null, null, null, null);
    }

    public synchronized void setTelegramChatId(String chatId) {
        updateTelegramSettings(null, false, null, true, chatId, false, null, false, null, null, null, null, null, null);
    }

    public synchronized void setTelegramMessageThreadId(String messageThreadId) {
        updateTelegramSettings(null, false, null, false, null, true, messageThreadId, false, null, null, null, null, null, null);
    }

    public synchronized void setTelegramApiBaseUrl(String apiBaseUrl) {
        updateTelegramSettings(null, false, null, false, null, false, null, true, apiBaseUrl, null, null, null, null, null);
    }

    public synchronized void setTelegramDisableNotification(boolean disableNotification) {
        updateTelegramSettings(null, false, null, false, null, false, null, false, null, disableNotification, null, null, null, null);
    }

    public synchronized void setTelegramNotifySuccess(boolean notifySuccess) {
        updateTelegramSettings(null, false, null, false, null, false, null, false, null, null, notifySuccess, null, null, null);
    }

    public synchronized void setTelegramNotifyReview(boolean notifyReview) {
        updateTelegramSettings(null, false, null, false, null, false, null, false, null, null, null, notifyReview, null, null);
    }

    public synchronized void setTelegramNotifyFailure(boolean notifyFailure) {
        updateTelegramSettings(null, false, null, false, null, false, null, false, null, null, null, null, notifyFailure, null);
    }

    public synchronized void setTelegramNotifyError(boolean notifyError) {
        updateTelegramSettings(null, false, null, false, null, false, null, false, null, null, null, null, null, notifyError);
    }

    /** 原子发布 Telegram 通知配置快照，防止热更新期间并发线程读到新端点 + 旧 Token 等半更新状态。 */
    public synchronized TelegramSettings updateTelegramSettings(
            Boolean enabled,
            boolean hasBotToken, String botToken,
            boolean hasChatId, String chatId,
            boolean hasMessageThreadId, String messageThreadId,
            boolean hasApiBaseUrl, String apiBaseUrl,
            Boolean disableNotification,
            Boolean notifySuccess,
            Boolean notifyReview,
            Boolean notifyFailure,
            Boolean notifyError) {
        TelegramSettings cur = getTelegramSettings();
        TelegramSettings next = new TelegramSettings(
            enabled != null ? enabled : cur.enabled(),
            hasBotToken ? botToken : cur.botToken(),
            hasChatId ? chatId : cur.chatId(),
            hasMessageThreadId ? messageThreadId : cur.messageThreadId(),
            hasApiBaseUrl ? apiBaseUrl : cur.apiBaseUrl(),
            disableNotification != null ? disableNotification : cur.disableNotification(),
            notifySuccess != null ? notifySuccess : cur.notifySuccess(),
            notifyReview != null ? notifyReview : cur.notifyReview(),
            notifyFailure != null ? notifyFailure : cur.notifyFailure(),
            notifyError != null ? notifyError : cur.notifyError()
        );
        this.telegramSettings = next;
        return next;
    }

    private static MusicConfig instance;
    
    private MusicConfig() {
        // 默认配置
        this.webPort = resolveDefaultWebPort();
        this.monitorDirectory = System.getProperty("user.home") + "/Downloads";
        this.outputDirectory = System.getProperty("user.home") + "/Music/Tagged";
        this.scanIntervalSeconds = 30;
        this.folderStabilitySeconds = 5;
        this.musicBrainzApiUrl = "https://musicbrainz.org/ws/2";
        this.coverArtApiUrl = "https://coverartarchive.org";
        this.userAgent = "MusicDemo/1.0 ( contact@example.com )";
        this.acoustIdApiUrl = "https://api.acoustid.org/v2/lookup";
        this.acoustIdSubmitApiUrl = "https://api.acoustid.org/v2/submit";
        this.acoustIdUserApiKey = null;
        this.mbContributionSettings = new MbContributionSettings(true, true);
        this.supportedFormats = new String[]{"mp3", "flac", "m4a", "ogg", "wav"};
        this.autoRename = true;
        this.createBackup = true;
        this.collapseAlbumArtistToVariousArtists = false;
        this.preferNativeArtistName = true;
        this.failedDirectory = null; // 默认不移动失败文件
        this.partialDirectory = null; // 默认不移动部分识别文件
        this.maxRetries = 3; // 默认重试3次
        this.enableDetailedLogging = true;
        this.processedFileLogPath = System.getProperty("user.home") + "/.musicdemo/processed_files.log";
        this.coverArtCacheDirectory = null; // 默认为null,后续会设置为 outputDirectory + "/.cover_cache"
        this.preferAnimeCover = false;
        // 只放「能标识封面版本」的词。
        // 切勿加入「アニメ」「tvアニメ」这类通用词：
        // MB 上的 disambiguation 常写成「TVアニメ「〇〇」オープニングテーマ」，
        // 那是曲目的 tie-in 说明，通常盘也有，会把真人封面误判为动画盘。
        this.animeCoverKeywords = defaultAnimeCoverKeywords();
        this.animeCoverMaxCandidates = 5;
        
        // 数据库默认配置
        this.dbType = "sqlite";
        this.dbSqlitePath = "data/music-tagger.db";
        this.dbHost = "localhost";
        this.dbPort = 3306;
        this.dbDatabase = "music_demo";
        this.dbUsername = "root";
        this.dbPassword = "";
        this.dbMaxPoolSize = 10;
        this.dbMinIdle = 2;
        this.dbConnectionTimeout = 30000;

        // 国际化默认配置
        this.language = "en_US";

        // 音频规格规范化默认配置
        this.audioNormalizeEnabled = false;
        this.audioNormalizeFfmpegPath = "ffmpeg";

        // CUE 分割默认配置
        this.cueSplitEnabled = false;
        this.cueSplitOutputDir = null;

        // 发行地区优先级默认配置（空列表表示不按地区筛选）
        this.releaseCountryPriority = List.of();

        // 人工确认队列默认配置
        this.reviewEnabled = false;
        this.reviewMissingTracksAutoOnlineSearch = true;
        this.coverMissingRequireReview = true;
        this.coverMissingAutoOnlineSearch = true;
        this.reviewQueuePath = "data/review-queue.json";
        this.reviewStagingDirectory = "data/review-staging";

        // LLM 匹配默认配置
        this.enableLLMMatching = false;
        this.llmProviders = new ArrayList<>();
        this.llmProvidersPath = "data/llm-providers.json";
        this.llmAllowPrivateEndpoints = false;
        this.llmApiKeys = new ArrayList<>();
        this.llmApiUrls = new ArrayList<>();
        this.llmModels = new ArrayList<>();
        this.llmWebSearchEnabled = new ArrayList<>();

        // LLM 通用调用参数默认值
        this.llmProvider = "auto";
        this.llmMaxTokens = 600;
        this.llmTemperature = 0.0;
        this.llmTimeoutSeconds = 60;
        this.llmMaxRetries = 2;

        // LLM 专辑判定默认关闭（额外的 API 调用 + 需要人工复核）
        this.llmAlbumJudgeEnabled = false;
        this.llmAlbumAutoApply = false;
        this.llmAlbumAutoApplyMinConfidence = 0.85;

        // 部分识别准入默认值：封面 + 标签可读性双门槛
        this.partialRequireReadableTags = true;
        this.partialMinTagCoverage = 0.8;

        this.llmWebSearchMaxTokens = 4000;
        this.llmWebSearchTimeoutSeconds = 180;
        this.llmWebSearchMaxConcurrency = 1;
        this.llmWebSearchNativeContextSize = "high";
        this.onlineCreditsEnrichEnabled = true;
        this.onlineCreditsMaxFollowUpRounds = 2;
        this.onlineCreditsMaxSearchCalls = 6;
        this.onlineCreditsMaxFetchPages = 6;
        this.onlineCreditsAllowTavilyExtract = true;
        this.onlineCreditsApplyProbable = true;
        this.onlineMbidSettings = OnlineMbidSettings.defaults();

        // 默认仍为 native，保证已有部署升级后行为不变；切到 tavily 需显式配置 key
        this.webSearchProvider = "native";
        this.tavilyApiKey = "";
        this.tavilyApiUrl = "https://api.tavily.com/search";
        this.tavilySearchDepth = "advanced";
        this.tavilyMaxResults = 8;
        this.tavilyTimeoutSeconds = 60;
        // 默认收敛到可信音乐数据库：全网检索会引入大量转载站，拉低候选质量
        this.tavilyIncludeDomains = new ArrayList<>(
            com.lux032.musicautotagger.service.llm.WebSearchClient.SourceReliability.defaultPreferredDomains());

        this.recoveryWorkDirectory = null;
        this.recoveryTrashRetentionDays = 7;
        this.recoveryTrashDirectory = "data/recovery-trash";
        this.telegramSettings = TelegramSettings.defaults();

    }
    
    /**
     * 构造仅携带代理参数的轻量临时配置实例（供初始化引导连通性测试与模型拉取透传代理使用）。
     */
    public static MusicConfig forProxyOverride(boolean enabled, String host, int port,
                                               String username, String password) {
        MusicConfig temp = new MusicConfig();
        temp.setProxyEnabled(enabled);
        temp.setProxyHost(host);
        temp.setProxyPort(port);
        temp.setProxyUsername(username);
        temp.setProxyPassword(password);
        return temp;
    }

    /**
     * 动画版封面关键词默认值
     */
    public static List<String> defaultAnimeCoverKeywords() {
        return new ArrayList<>(Arrays.asList(
            "アニメ盤", "アニメ版", "アニメ・ジャケット", "アニメジャケット", "アニメイラスト",
            "アニメ ver", "アニメver", "アニメイト盤",
            "anime edition", "anime version", "anime cover", "anime jacket", "anime ver",
            "期間生産限定盤"
        ));
    }

    /** 线程安全发布不可变地区优先级副本，避免并发读取与热更新出现竞态或脏写。 */
    public void setReleaseCountryPriority(List<String> releaseCountryPriority) {
        if (releaseCountryPriority == null || releaseCountryPriority.isEmpty()) {
            this.releaseCountryPriority = List.of();
            return;
        }
        List<String> cleaned = new ArrayList<>(releaseCountryPriority.size());
        for (String code : releaseCountryPriority) {
            if (code != null && !code.isBlank()) {
                cleaned.add(code.trim());
            }
        }
        this.releaseCountryPriority = List.copyOf(cleaned);
    }

    /**
     * 获取配置单例
     */
    public static synchronized MusicConfig getInstance() {
        if (instance == null) {
            instance = new MusicConfig();
            instance.loadFromFile();
        }
        return instance;
    }
    
    /**
     * 从配置文件加载配置
     */
    private void loadFromFile() {
        loadFromFile(Paths.get("config.properties"));
    }

    /**
     * 从指定路径加载配置文件（UTF-8）。
     */
    public void loadFromFile(Path configPath) {
        Properties props = new Properties();
        // 必须按 UTF-8 读取: Properties.load(InputStream) 规范上按 ISO-8859-1 解码，
        // 会把配置里的日文关键词(如 cover.animeEditionKeywords)读成乱码。
        // props.store 写出的是纯 ASCII + Unicode 转义序列，
        // 因此对 ASCII 配置和本程序自己写出的旧配置完全兼容（手写的 ISO-8859-1 高位字符除外）。
        try (java.io.Reader reader = new java.io.InputStreamReader(
                new FileInputStream(configPath.toFile()), java.nio.charset.StandardCharsets.UTF_8)) {
            props.load(reader);
            
            // 加载配置项
            if (props.containsKey("web.port")) {
                this.webPort = parseIntInRange(
                    props.getProperty("web.port"), this.webPort, 1, 65535, "web.port");
            }
            if (props.containsKey("monitor.directory")) {
                this.monitorDirectory = props.getProperty("monitor.directory");
            }
            if (props.containsKey("monitor.outputDirectory")) {
                this.outputDirectory = props.getProperty("monitor.outputDirectory");
            }
            if (props.containsKey("monitor.scanInterval")) {
                this.scanIntervalSeconds = parseIntInRange(
                    props.getProperty("monitor.scanInterval"), this.scanIntervalSeconds, 1, 86400,
                    "monitor.scanInterval");
            }
            if (props.containsKey("monitor.folderStabilitySeconds")) {
                this.folderStabilitySeconds = parseIntInRange(
                    props.getProperty("monitor.folderStabilitySeconds"), this.folderStabilitySeconds, 0, 300,
                    "monitor.folderStabilitySeconds");
            }
            if (props.containsKey("musicbrainz.apiUrl")) {
                this.musicBrainzApiUrl = props.getProperty("musicbrainz.apiUrl");
            }
            if (props.containsKey("musicbrainz.coverArtApiUrl")) {
                this.coverArtApiUrl = props.getProperty("musicbrainz.coverArtApiUrl");
            }
            if (props.containsKey("musicbrainz.userAgent")) {
                this.userAgent = props.getProperty("musicbrainz.userAgent");
            }
            if (props.containsKey("acoustid.apiKey")) {
                this.acoustIdApiKey = props.getProperty("acoustid.apiKey");
            }
            if (props.containsKey("acoustid.apiUrl")) {
                this.acoustIdApiUrl = props.getProperty("acoustid.apiUrl");
            }
            if (props.containsKey("acoustid.userApiKey")) {
                String ukey = props.getProperty("acoustid.userApiKey", "").trim();
                this.acoustIdUserApiKey = ukey.isEmpty() ? null : ukey;
            }
            if (props.containsKey("acoustid.submitApiUrl")) {
                String submitUrl = props.getProperty("acoustid.submitApiUrl", "").trim();
                if (!submitUrl.isEmpty()) {
                    this.acoustIdSubmitApiUrl = submitUrl;
                }
            }
            publishAcoustIdSettings();
            if (props.containsKey("file.autoRename")) {
                this.autoRename = Boolean.parseBoolean(props.getProperty("file.autoRename"));
            }
            if (props.containsKey("file.createBackup")) {
                this.createBackup = Boolean.parseBoolean(props.getProperty("file.createBackup"));
            }
            if (props.containsKey("tag.albumArtist.collapseToVariousArtists")) {
                this.collapseAlbumArtistToVariousArtists = Boolean.parseBoolean(
                    props.getProperty("tag.albumArtist.collapseToVariousArtists"));
            }
            if (props.containsKey("tag.artist.preferNativeName")) {
                this.preferNativeArtistName = Boolean.parseBoolean(
                    props.getProperty("tag.artist.preferNativeName"));
            } else {
                this.preferNativeArtistName = true;
            }
            if (props.containsKey("file.supportedFormats")) {
                String formats = props.getProperty("file.supportedFormats", "").trim();
                if (!formats.isEmpty()) {
                    this.supportedFormats = Arrays.stream(formats.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .toArray(String[]::new);
                }
            }
            if (props.containsKey("file.failedDirectory")) {
                this.failedDirectory = props.getProperty("file.failedDirectory");
            }
            if (props.containsKey("file.partialDirectory")) {
                this.partialDirectory = props.getProperty("file.partialDirectory");
            }
            if (props.containsKey("file.maxRetries")) {
                try {
                    this.maxRetries = Integer.parseInt(props.getProperty("file.maxRetries").trim());
                } catch (NumberFormatException e) {
                    System.err.println("Invalid max retries configuration: " + props.getProperty("file.maxRetries"));
                }
            }
            if (props.containsKey("logging.detailed")) {
                this.enableDetailedLogging = Boolean.parseBoolean(props.getProperty("logging.detailed"));
            }
            if (props.containsKey("logging.processedFileLogPath")) {
                this.processedFileLogPath = props.getProperty("logging.processedFileLogPath");
            }
            
            // 加载缓存配置
            if (props.containsKey("cover.preferAnimeEdition")) {
                this.preferAnimeCover = Boolean.parseBoolean(props.getProperty("cover.preferAnimeEdition").trim());
            }
            if (props.containsKey("cover.animeEditionKeywords")) {
                List<String> keywords = new ArrayList<>();
                for (String keyword : props.getProperty("cover.animeEditionKeywords").split(",")) {
                    String trimmed = keyword.trim();
                    if (!trimmed.isEmpty()) {
                        keywords.add(trimmed);
                    }
                }
                if (!keywords.isEmpty()) {
                    this.animeCoverKeywords = keywords;
                }
            }
            if (props.containsKey("cover.animeEditionMaxCandidates")) {
                this.animeCoverMaxCandidates = parseIntInRange(
                    props.getProperty("cover.animeEditionMaxCandidates"),
                    this.animeCoverMaxCandidates, 1, 20, "cover.animeEditionMaxCandidates");
            }
            if (props.containsKey("cache.coverArtDirectory")) {
                this.coverArtCacheDirectory = props.getProperty("cache.coverArtDirectory");
            }
            
            // 加载代理配置
            if (props.containsKey("proxy.enabled")) {
                this.proxyEnabled = Boolean.parseBoolean(props.getProperty("proxy.enabled"));
            }
            if (props.containsKey("proxy.host")) {
                this.proxyHost = props.getProperty("proxy.host");
            }
            if (props.containsKey("proxy.port")) {
                try {
                    this.proxyPort = Integer.parseInt(props.getProperty("proxy.port").trim());
                } catch (NumberFormatException e) {
                    System.err.println("Invalid proxy port configuration: " + props.getProperty("proxy.port"));
                }
            }
            if (props.containsKey("proxy.username")) {
                this.proxyUsername = props.getProperty("proxy.username");
            }
            if (props.containsKey("proxy.password")) {
                this.proxyPassword = props.getProperty("proxy.password");
            }
            
            // 加载数据库配置
            if (props.containsKey("db.type")) {
                String type = props.getProperty("db.type");
                if (type != null && !type.isBlank()) {
                    this.dbType = type.trim().toLowerCase(java.util.Locale.ROOT);
                }
            }
            if (props.containsKey("db.sqlite.path") && !props.getProperty("db.sqlite.path").isBlank()) {
                this.dbSqlitePath = props.getProperty("db.sqlite.path").trim();
            }
            if (props.containsKey("db.mysql.host")) {
                this.dbHost = props.getProperty("db.mysql.host");
            }
            if (props.containsKey("db.mysql.port")) {
                try {
                    this.dbPort = Integer.parseInt(props.getProperty("db.mysql.port").trim());
                } catch (NumberFormatException e) {
                    System.err.println("Invalid database port configuration: " + props.getProperty("db.mysql.port"));
                }
            }
            if (props.containsKey("db.mysql.database")) {
                this.dbDatabase = props.getProperty("db.mysql.database");
            }
            if (props.containsKey("db.mysql.username")) {
                this.dbUsername = props.getProperty("db.mysql.username");
            }
            if (props.containsKey("db.mysql.password")) {
                this.dbPassword = props.getProperty("db.mysql.password");
            }
            if (props.containsKey("db.mysql.pool.maxPoolSize")) {
                try {
                    this.dbMaxPoolSize = Integer.parseInt(props.getProperty("db.mysql.pool.maxPoolSize").trim());
                } catch (NumberFormatException e) {
                    System.err.println("Invalid max pool size configuration: " + props.getProperty("db.mysql.pool.maxPoolSize"));
                }
            }
            if (props.containsKey("db.mysql.pool.minIdle")) {
                try {
                    this.dbMinIdle = Integer.parseInt(props.getProperty("db.mysql.pool.minIdle").trim());
                } catch (NumberFormatException e) {
                    System.err.println("Invalid min idle configuration: " + props.getProperty("db.mysql.pool.minIdle"));
                }
            }
            if (props.containsKey("db.mysql.pool.connectionTimeout")) {
                try {
                    this.dbConnectionTimeout = Long.parseLong(props.getProperty("db.mysql.pool.connectionTimeout").trim());
                } catch (NumberFormatException e) {
                    System.err.println("Invalid connection timeout configuration: " + props.getProperty("db.mysql.pool.connectionTimeout"));
                }
            }

            // 加载国际化配置
            if (props.containsKey("i18n.language")) {
                this.language = props.getProperty("i18n.language");
            }

            // 加载歌词配置
            if (props.containsKey("lyrics.exportToFile")) {
                this.exportLyricsToFile = Boolean.parseBoolean(props.getProperty("lyrics.exportToFile"));
            }

            // 加载音频规格规范化配置
            if (props.containsKey("audio.normalize.enabled")) {
                this.audioNormalizeEnabled = Boolean.parseBoolean(props.getProperty("audio.normalize.enabled"));
            }
            if (props.containsKey("audio.normalize.ffmpegPath")) {
                this.audioNormalizeFfmpegPath = props.getProperty("audio.normalize.ffmpegPath");
            }

            // 加载 CUE 分割配置
            if (props.containsKey("cue.split.enabled")) {
                this.cueSplitEnabled = Boolean.parseBoolean(props.getProperty("cue.split.enabled"));
            }
            if (props.containsKey("cue.split.outputDir")) {
                this.cueSplitOutputDir = props.getProperty("cue.split.outputDir");
            }

            // 加载发行地区优先级配置
            if (props.containsKey("release.countryPriority")) {
                String countryPriorityStr = props.getProperty("release.countryPriority", "").trim();
                if (!countryPriorityStr.isEmpty()) {
                    setReleaseCountryPriority(Arrays.stream(countryPriorityStr.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(java.util.stream.Collectors.toList()));
                    System.out.println("Release country priority configured: " + this.releaseCountryPriority);
                } else {
                    setReleaseCountryPriority(List.of());
                }
            }

            // 加载人工确认队列配置
            if (props.containsKey("review.enabled")) {
                this.reviewEnabled = Boolean.parseBoolean(props.getProperty("review.enabled"));
            }
            if (props.containsKey("review.missingTracks.autoOnlineSearch")) {
                this.reviewMissingTracksAutoOnlineSearch =
                    Boolean.parseBoolean(props.getProperty("review.missingTracks.autoOnlineSearch"));
            }
            if (props.containsKey("cover.missing.requireReview")) {
                this.coverMissingRequireReview =
                    Boolean.parseBoolean(props.getProperty("cover.missing.requireReview"));
            }
            if (props.containsKey("cover.missing.autoOnlineSearch")) {
                this.coverMissingAutoOnlineSearch =
                    Boolean.parseBoolean(props.getProperty("cover.missing.autoOnlineSearch"));
            }
            if (props.containsKey("review.queuePath")) {
                this.reviewQueuePath = props.getProperty("review.queuePath");
            }
            if (props.containsKey("review.stagingDirectory")) {
                this.reviewStagingDirectory = props.getProperty("review.stagingDirectory");
            }

            // 加载 LLM 匹配配置
            if (props.containsKey("llm.matching.enabled")) {
                this.enableLLMMatching = Boolean.parseBoolean(props.getProperty("llm.matching.enabled"));
            }
            if (props.containsKey("llm.apiKey")) {
                String keys = props.getProperty("llm.apiKey", "").trim();
                if (!keys.isEmpty()) {
                    this.llmApiKeys = Arrays.asList(keys.split(","))
                        .stream()
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(java.util.stream.Collectors.toList());
                }
            }
            if (props.containsKey("llm.apiUrl")) {
                String urls = props.getProperty("llm.apiUrl", "").trim();
                if (!urls.isEmpty()) {
                    this.llmApiUrls = Arrays.asList(urls.split(","))
                        .stream()
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(java.util.stream.Collectors.toList());
                }
            }
            if (props.containsKey("llm.model")) {
                String models = props.getProperty("llm.model", "").trim();
                if (!models.isEmpty()) {
                    this.llmModels = Arrays.asList(models.split(","))
                        .stream()
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(java.util.stream.Collectors.toList());
                }
            }
            if (props.containsKey("llm.webSearchEnabled")) {
                String flags = props.getProperty("llm.webSearchEnabled", "").trim();
                if (!flags.isEmpty()) {
                    this.llmWebSearchEnabled = Arrays.stream(flags.split(","))
                        .map(String::trim)
                        .map(Boolean::parseBoolean)
                        .collect(java.util.stream.Collectors.toList());
                }
            }
            if (props.containsKey("llm.allowPrivateEndpoints")) {
                this.llmAllowPrivateEndpoints =
                    Boolean.parseBoolean(props.getProperty("llm.allowPrivateEndpoints"));
            }
            if (props.containsKey("llm.providersPath")) {
                String path = props.getProperty("llm.providersPath", "").trim();
                if (!path.isEmpty()) {
                    this.llmProvidersPath = path;
                }
            }

            // 加载 LLM 通用调用参数（阶段七 #21）
            if (props.containsKey("llm.provider")) {
                this.llmProvider = props.getProperty("llm.provider", "auto").trim();
            }
            if (props.containsKey("llm.maxTokens")) {
                this.llmMaxTokens = parseIntInRange(
                    props.getProperty("llm.maxTokens"), this.llmMaxTokens, 1, 32000, "llm.maxTokens");
            }
            if (props.containsKey("llm.temperature")) {
                // 上限取 2.0（OpenAI 允许 0~2，Anthropic 是 0~1，超过的值会被端点 400）
                this.llmTemperature = parseDoubleInRange(
                    props.getProperty("llm.temperature"), this.llmTemperature, 0.0, 2.0, "llm.temperature");
            }
            if (props.containsKey("llm.timeoutSeconds")) {
                this.llmTimeoutSeconds = parseIntInRange(
                    props.getProperty("llm.timeoutSeconds"), this.llmTimeoutSeconds, 5, 600, "llm.timeoutSeconds");
            }
            if (props.containsKey("llm.maxRetries")) {
                this.llmMaxRetries = parseIntInRange(
                    props.getProperty("llm.maxRetries"), this.llmMaxRetries, 0, 10, "llm.maxRetries");
            }
            if (props.containsKey("llm.webSearch.maxTokens")) {
                this.llmWebSearchMaxTokens = parseIntInRange(
                    props.getProperty("llm.webSearch.maxTokens"),
                    this.llmWebSearchMaxTokens, 256, 32000, "llm.webSearch.maxTokens");
            }
            if (props.containsKey("llm.webSearch.timeoutSeconds")) {
                this.llmWebSearchTimeoutSeconds = parseIntInRange(
                    props.getProperty("llm.webSearch.timeoutSeconds"),
                    this.llmWebSearchTimeoutSeconds, 30, 900, "llm.webSearch.timeoutSeconds");
            }
            if (props.containsKey("llm.webSearch.maxConcurrency")) {
                this.llmWebSearchMaxConcurrency = parseIntInRange(
                    props.getProperty("llm.webSearch.maxConcurrency"),
                    this.llmWebSearchMaxConcurrency, 1, 3, "llm.webSearch.maxConcurrency");
            }
            if (props.containsKey("llm.webSearch.nativeContextSize")) {
                this.llmWebSearchNativeContextSize = normalizeNativeContextSize(
                    props.getProperty("llm.webSearch.nativeContextSize"));
            }
            if (props.containsKey("online.credits.enrich.enabled")) {
                this.onlineCreditsEnrichEnabled = Boolean.parseBoolean(
                    props.getProperty("online.credits.enrich.enabled").trim());
            }
            if (props.containsKey("online.credits.maxFollowUpRounds")) {
                this.onlineCreditsMaxFollowUpRounds = parseIntInRange(
                    props.getProperty("online.credits.maxFollowUpRounds"),
                    this.onlineCreditsMaxFollowUpRounds, 0, 3, "online.credits.maxFollowUpRounds");
            }
            if (props.containsKey("online.credits.maxSearchCalls")) {
                this.onlineCreditsMaxSearchCalls = parseIntInRange(
                    props.getProperty("online.credits.maxSearchCalls"),
                    this.onlineCreditsMaxSearchCalls, 1, 12, "online.credits.maxSearchCalls");
            }
            if (props.containsKey("online.credits.maxFetchPages")) {
                this.onlineCreditsMaxFetchPages = parseIntInRange(
                    props.getProperty("online.credits.maxFetchPages"),
                    this.onlineCreditsMaxFetchPages, 0, 12, "online.credits.maxFetchPages");
            }
            if (props.containsKey("online.credits.allowTavilyExtract")) {
                this.onlineCreditsAllowTavilyExtract = Boolean.parseBoolean(
                    props.getProperty("online.credits.allowTavilyExtract").trim());
            }
            if (props.containsKey("online.credits.applyProbable")) {
                this.onlineCreditsApplyProbable = Boolean.parseBoolean(
                    props.getProperty("online.credits.applyProbable").trim());
            }
            boolean mbidResolve = props.containsKey("online.mbid.resolve.enabled")
                ? Boolean.parseBoolean(props.getProperty("online.mbid.resolve.enabled").trim())
                : true;
            int mbidMaxLookups = props.containsKey("online.mbid.maxLookupsPerAlbum")
                ? parseIntInRange(props.getProperty("online.mbid.maxLookupsPerAlbum"),
                    15, 0, 50, "online.mbid.maxLookupsPerAlbum")
                : 15;
            boolean mbidLlmDisambiguate = props.containsKey("online.mbid.llmDisambiguate.enabled")
                ? Boolean.parseBoolean(props.getProperty("online.mbid.llmDisambiguate.enabled").trim())
                : true;
            this.onlineMbidSettings = new OnlineMbidSettings(mbidResolve, mbidMaxLookups, mbidLlmDisambiguate);

            boolean mbContribEnabled = props.containsKey("mb.contribution.enabled")
                ? Boolean.parseBoolean(props.getProperty("mb.contribution.enabled").trim())
                : true;
            boolean mbContribAutoCheck = props.containsKey("mb.contribution.autoCheckAfterArchive")
                ? Boolean.parseBoolean(props.getProperty("mb.contribution.autoCheckAfterArchive").trim())
                : true;
            this.mbContributionSettings = new MbContributionSettings(mbContribEnabled, mbContribAutoCheck);

            // 加载 Tavily 外部检索配置
            if (props.containsKey("llm.webSearch.provider")) {
                String provider = props.getProperty("llm.webSearch.provider", "native").trim();
                // 未知值一律回落 native，避免拼错后静默停用联网搜索
                this.webSearchProvider = "tavily".equalsIgnoreCase(provider) ? "tavily" : "native";
            }
            if (props.containsKey("tavily.apiKey")) {
                this.tavilyApiKey = props.getProperty("tavily.apiKey", "").trim();
            }
            if (props.containsKey("tavily.apiUrl")) {
                String url = props.getProperty("tavily.apiUrl", "").trim();
                if (!url.isEmpty()) {
                    this.tavilyApiUrl = url;
                }
            }
            if (props.containsKey("tavily.searchDepth")) {
                String depth = props.getProperty("tavily.searchDepth", "advanced").trim();
                this.tavilySearchDepth = "basic".equalsIgnoreCase(depth) ? "basic" : "advanced";
            }
            if (props.containsKey("tavily.maxResults")) {
                this.tavilyMaxResults = parseIntInRange(
                    props.getProperty("tavily.maxResults"), this.tavilyMaxResults, 1, 20, "tavily.maxResults");
            }
            if (props.containsKey("tavily.timeoutSeconds")) {
                this.tavilyTimeoutSeconds = parseIntInRange(
                    props.getProperty("tavily.timeoutSeconds"), this.tavilyTimeoutSeconds, 5, 300,
                    "tavily.timeoutSeconds");
            }
            if (props.containsKey("tavily.includeDomains")) {
                // 显式写空值表示「不限域名」，因此这里不做非空回退
                String domains = props.getProperty("tavily.includeDomains", "").trim();
                this.tavilyIncludeDomains = Arrays.stream(domains.split(","))
                    .map(String::trim)
                    .filter(s -> !s.isEmpty())
                    .collect(java.util.stream.Collectors.toList());
            }

            // 加载 LLM 专辑判定配置（阶段七 #22）
            if (props.containsKey("llm.album.judge.enabled")) {
                this.llmAlbumJudgeEnabled = Boolean.parseBoolean(props.getProperty("llm.album.judge.enabled"));
            }
            if (props.containsKey("llm.album.autoApply")) {
                this.llmAlbumAutoApply = Boolean.parseBoolean(props.getProperty("llm.album.autoApply"));
            }
            if (props.containsKey("llm.album.autoApplyMinConfidence")) {
                // 必须是 0~1 的有限值：NaN 会让 `confidence < 阈值` 永远为 false，
                // 直接**绕过自动落盘的唯一安全门槛**
                this.llmAlbumAutoApplyMinConfidence = parseDoubleInRange(
                    props.getProperty("llm.album.autoApplyMinConfidence"),
                    this.llmAlbumAutoApplyMinConfidence, 0.0, 1.0, "llm.album.autoApplyMinConfidence");
            }

            // 加载恢复与原子归档配置
            if (props.containsKey("recovery.workDirectory")) {
                this.recoveryWorkDirectory = props.getProperty("recovery.workDirectory").trim();
            }
            if (props.containsKey("recovery.trashDirectory")) {
                this.recoveryTrashDirectory = props.getProperty("recovery.trashDirectory").trim();
            }
            if (props.containsKey("recovery.trash.retentionDays")) {
                this.recoveryTrashRetentionDays = parseIntInRange(
                    props.getProperty("recovery.trash.retentionDays"),
                    this.recoveryTrashRetentionDays, -1, 365, "recovery.trash.retentionDays");
            }

            // 加载部分识别准入配置（阶段八 #23/#24）
            if (props.containsKey("file.partial.requireReadableTags")) {
                this.partialRequireReadableTags =
                    Boolean.parseBoolean(props.getProperty("file.partial.requireReadableTags"));
            }
            if (props.containsKey("file.partial.minTagCoverage")) {
                // 同上：NaN / 负数会让覆盖率比较全部失效，等于门槛不存在
                this.partialMinTagCoverage = parseDoubleInRange(
                    props.getProperty("file.partial.minTagCoverage"),
                    this.partialMinTagCoverage, 0.0, 1.0, "file.partial.minTagCoverage");
            }

            // 加载 Telegram 单向通知配置
            boolean tgEnabled = props.containsKey("telegram.enabled")
                ? Boolean.parseBoolean(props.getProperty("telegram.enabled", "false").trim())
                : false;
            String tgBotToken = props.getProperty("telegram.botToken", "").trim();
            String tgChatId = props.getProperty("telegram.chatId", "").trim();
            String tgThreadId = props.getProperty("telegram.messageThreadId", "").trim();
            String tgApiBaseUrl = props.getProperty("telegram.apiBaseUrl", DEFAULT_TELEGRAM_API_BASE_URL).trim();
            boolean tgDisableNotification = props.containsKey("telegram.disableNotification")
                ? Boolean.parseBoolean(props.getProperty("telegram.disableNotification", "false").trim())
                : false;
            boolean tgNotifySuccess = props.containsKey("telegram.notify.success")
                ? Boolean.parseBoolean(props.getProperty("telegram.notify.success", "true").trim())
                : true;
            boolean tgNotifyReview = props.containsKey("telegram.notify.review")
                ? Boolean.parseBoolean(props.getProperty("telegram.notify.review", "true").trim())
                : true;
            boolean tgNotifyFailure = props.containsKey("telegram.notify.failure")
                ? Boolean.parseBoolean(props.getProperty("telegram.notify.failure", "true").trim())
                : true;
            boolean tgNotifyError = props.containsKey("telegram.notify.error")
                ? Boolean.parseBoolean(props.getProperty("telegram.notify.error", "true").trim())
                : true;
            this.telegramSettings = new TelegramSettings(
                tgEnabled, tgBotToken, tgChatId, tgThreadId, tgApiBaseUrl,
                tgDisableNotification, tgNotifySuccess, tgNotifyReview, tgNotifyFailure, tgNotifyError);

            System.out.println("Configuration file loaded successfully");
            if (proxyEnabled) {
                System.out.println("HTTP proxy enabled: " + proxyHost + ":" + proxyPort);
            }
        } catch (IOException e) {
            if (!Files.exists(configPath)) {
                System.out.println("Configuration file not found, generating default configuration");
                try {
                    saveToFile(configPath);
                    System.out.println("Default configuration saved to " + configPath);
                } catch (IOException ioException) {
                    System.err.println("Failed to create default configuration: " + ioException.getMessage());
                }
            } else {
                System.out.println("Configuration file not found, using default configuration");
            }
        }

        // 供应商配置独立存储，必须在 properties 读完后加载（迁移需要用到旧字段）
        loadLlmProviders();
    }

    /**
     * 加载供应商配置；JSON 文件不存在时从旧的四个平行列表迁移一次并落盘。
     *
     * 迁移只发生在文件缺失时，所以一旦用户在面板上改过供应商，
     * config.properties 里残留的旧配置行就永远不会再覆盖它。
     */
    private void loadLlmProviders() {
        List<LlmProviderConfig> loaded = LlmProviderStore.load(llmProvidersPath);
        if (loaded != null) {
            this.llmProviders = loaded;
            return;
        }
        this.llmProviders = LlmProviderStore.migrateFromLegacy(
            llmApiKeys, llmApiUrls, llmModels, llmWebSearchEnabled, llmProvider);
        if (this.llmProviders.isEmpty()) {
            return;
        }
        try {
            LlmProviderStore.save(llmProvidersPath, this.llmProviders);
            System.out.println("Migrated " + this.llmProviders.size()
                + " legacy LLM endpoint(s) to " + llmProvidersPath);
        } catch (IOException e) {
            // 落盘失败不影响本次运行（内存里已经是新结构），下次启动会重试迁移
            System.err.println("Failed to persist migrated LLM providers: " + e.getMessage());
        }
    }

    public void saveLlmProviders() throws IOException {
        LlmProviderStore.save(llmProvidersPath, llmProviders);
    }

    /**
     * 展开成调用侧用的端点列表，顺序即故障转移顺序（供应商顺序 -> 供应商内模型顺序）。
     * 未启用、缺少必填项的供应商与模型在这里统一过滤，调用侧无需再判空。
     */
    public List<LlmEndpoint> getActiveLlmEndpoints() {
        List<LlmEndpoint> endpoints = new ArrayList<>();
        if (llmProviders == null) {
            return endpoints;
        }
        for (LlmProviderConfig provider : llmProviders) {
            if (provider == null || !provider.isUsable()) {
                continue;
            }
            for (LlmProviderConfig.Model model : provider.getModels()) {
                if (model == null || !model.isEnabled() || model.getId() == null || model.getId().isBlank()) {
                    continue;
                }
                endpoints.add(new LlmEndpoint(
                    provider.getId(), provider.getName(), provider.getApiUrl(), provider.getApiKey(),
                    model.getId(), provider.normalizedFormat(), model.isWebSearch()));
            }
        }
        return endpoints;
    }

    private static int parseIntSafe(String value, int defaultValue) {
        try {
            return Integer.parseInt(value.trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    private static double parseDoubleSafe(String value, double defaultValue) {
        try {
            return Double.parseDouble(value.trim());
        } catch (Exception e) {
            return defaultValue;
        }
    }

    /**
     * 解析并**校验范围**的浮点配置。
     *
     * {@code Double.parseDouble("NaN")} 是合法的，而 NaN 参与的任何比较都返回 false，
     * 这会让「低于阈值就拒绝」这类**安全门槛静默失效**（而不是报错）。
     * 同理，负数 / 大于 1 的比例也会让门槛要么形同虚设、要么永远不可能通过。
     * 因此非法值一律回退到默认值并告警，而不是默默接受。
     */
    private static double parseDoubleInRange(String value, double defaultValue,
                                             double min, double max, String key) {
        double parsed = parseDoubleSafe(value, Double.NaN);
        if (Double.isFinite(parsed) && parsed >= min && parsed <= max) {
            return parsed;
        }
        System.err.println("Invalid value for " + key + ": '" + value
            + "' (expected a finite number in [" + min + ", " + max + "]), using default " + defaultValue);
        return defaultValue;
    }

    private static int parseIntInRange(String value, int defaultValue, int min, int max, String key) {
        int parsed = parseIntSafe(value, Integer.MIN_VALUE);
        if (parsed >= min && parsed <= max) {
            return parsed;
        }
        System.err.println("Invalid value for " + key + ": '" + value
            + "' (expected an integer in [" + min + ", " + max + "]), using default " + defaultValue);
        return defaultValue;
    }

    private static int resolveDefaultWebPort() {
        String envPort = System.getenv("WEB_PORT");
        if (envPort != null && !envPort.isBlank()) {
            return parseIntInRange(envPort, 8080, 1, 65535, "WEB_PORT");
        }
        return 8080;
    }

    public void saveToFile(Path configPath) throws IOException {
        Properties props = new Properties();
        props.setProperty("web.port", String.valueOf(webPort));
        props.setProperty("monitor.directory", monitorDirectory);
        props.setProperty("monitor.outputDirectory", outputDirectory);
        props.setProperty("monitor.scanInterval", String.valueOf(scanIntervalSeconds));
        props.setProperty("monitor.folderStabilitySeconds", String.valueOf(folderStabilitySeconds));
        props.setProperty("musicbrainz.apiUrl", musicBrainzApiUrl);
        props.setProperty("musicbrainz.coverArtApiUrl", coverArtApiUrl);
        props.setProperty("musicbrainz.userAgent", userAgent);
        if (acoustIdApiKey != null) {
            props.setProperty("acoustid.apiKey", acoustIdApiKey);
        }
        props.setProperty("acoustid.apiUrl", acoustIdApiUrl);
        if (acoustIdUserApiKey != null && !acoustIdUserApiKey.isEmpty()) {
            props.setProperty("acoustid.userApiKey", acoustIdUserApiKey);
        }
        if (acoustIdSubmitApiUrl != null && !acoustIdSubmitApiUrl.isEmpty()) {
            props.setProperty("acoustid.submitApiUrl", acoustIdSubmitApiUrl);
        }
        props.setProperty("file.autoRename", String.valueOf(autoRename));
        props.setProperty("file.createBackup", String.valueOf(createBackup));
        props.setProperty("tag.albumArtist.collapseToVariousArtists",
            String.valueOf(collapseAlbumArtistToVariousArtists));
        props.setProperty("tag.artist.preferNativeName",
            String.valueOf(preferNativeArtistName));
        if (supportedFormats != null && supportedFormats.length > 0) {
            props.setProperty("file.supportedFormats", String.join(",", supportedFormats));
        }
        if (failedDirectory != null) {
            props.setProperty("file.failedDirectory", failedDirectory);
        }
        if (partialDirectory != null) {
            props.setProperty("file.partialDirectory", partialDirectory);
        }
        props.setProperty("file.maxRetries", String.valueOf(maxRetries));
        props.setProperty("logging.detailed", String.valueOf(enableDetailedLogging));
        if (processedFileLogPath != null) {
            props.setProperty("logging.processedFileLogPath", processedFileLogPath);
        }
        if (coverArtCacheDirectory != null) {
            props.setProperty("cache.coverArtDirectory", coverArtCacheDirectory);
        }
        props.setProperty("cover.preferAnimeEdition", String.valueOf(preferAnimeCover));
        if (animeCoverKeywords != null && !animeCoverKeywords.isEmpty()) {
            props.setProperty("cover.animeEditionKeywords", String.join(",", animeCoverKeywords));
        }
        props.setProperty("cover.animeEditionMaxCandidates", String.valueOf(animeCoverMaxCandidates));
        props.setProperty("db.type", dbType);
        if (dbSqlitePath != null) {
            props.setProperty("db.sqlite.path", dbSqlitePath);
        }
        props.setProperty("db.mysql.host", dbHost);
        props.setProperty("db.mysql.port", String.valueOf(dbPort));
        props.setProperty("db.mysql.database", dbDatabase);
        props.setProperty("db.mysql.username", dbUsername);
        props.setProperty("db.mysql.password", dbPassword == null ? "" : dbPassword);
        props.setProperty("db.mysql.pool.maxPoolSize", String.valueOf(dbMaxPoolSize));
        props.setProperty("db.mysql.pool.minIdle", String.valueOf(dbMinIdle));
        props.setProperty("db.mysql.pool.connectionTimeout", String.valueOf(dbConnectionTimeout));
        props.setProperty("proxy.enabled", String.valueOf(proxyEnabled));
        if (proxyHost != null) {
            props.setProperty("proxy.host", proxyHost);
        }
        props.setProperty("proxy.port", String.valueOf(proxyPort));
        if (proxyUsername != null) {
            props.setProperty("proxy.username", proxyUsername);
        }
        if (proxyPassword != null) {
            props.setProperty("proxy.password", proxyPassword);
        }
        props.setProperty("i18n.language", language);
        props.setProperty("lyrics.exportToFile", String.valueOf(exportLyricsToFile));
        props.setProperty("audio.normalize.enabled", String.valueOf(audioNormalizeEnabled));
        props.setProperty("audio.normalize.ffmpegPath", audioNormalizeFfmpegPath);
        props.setProperty("cue.split.enabled", String.valueOf(cueSplitEnabled));
        if (cueSplitOutputDir != null) {
            props.setProperty("cue.split.outputDir", cueSplitOutputDir);
        }
        if (releaseCountryPriority != null && !releaseCountryPriority.isEmpty()) {
            props.setProperty("release.countryPriority", String.join(",", releaseCountryPriority));
        }
        props.setProperty("review.enabled", String.valueOf(reviewEnabled));
        props.setProperty("review.missingTracks.autoOnlineSearch", String.valueOf(reviewMissingTracksAutoOnlineSearch));
        props.setProperty("cover.missing.requireReview", String.valueOf(coverMissingRequireReview));
        props.setProperty("cover.missing.autoOnlineSearch", String.valueOf(coverMissingAutoOnlineSearch));
        if (reviewQueuePath != null) {
            props.setProperty("review.queuePath", reviewQueuePath);
        }
        if (reviewStagingDirectory != null) {
            props.setProperty("review.stagingDirectory", reviewStagingDirectory);
        }
        props.setProperty("llm.matching.enabled", String.valueOf(enableLLMMatching));
        // 供应商与模型不再写回 properties（已迁到 llm-providers.json），
        // 否则两处存储会分叉，而迁移只在 JSON 缺失时发生，用户永远看不到旧值生效
        props.setProperty("llm.providersPath", llmProvidersPath == null
            ? "data/llm-providers.json" : llmProvidersPath);
        props.setProperty("llm.allowPrivateEndpoints", String.valueOf(llmAllowPrivateEndpoints));
        props.setProperty("llm.provider", llmProvider == null ? "auto" : llmProvider);
        props.setProperty("llm.maxTokens", String.valueOf(llmMaxTokens));
        props.setProperty("llm.temperature", String.valueOf(llmTemperature));
        props.setProperty("llm.timeoutSeconds", String.valueOf(llmTimeoutSeconds));
        props.setProperty("llm.maxRetries", String.valueOf(llmMaxRetries));
        props.setProperty("llm.album.judge.enabled", String.valueOf(llmAlbumJudgeEnabled));
        props.setProperty("llm.album.autoApply", String.valueOf(llmAlbumAutoApply));
        props.setProperty("llm.album.autoApplyMinConfidence", String.valueOf(llmAlbumAutoApplyMinConfidence));
        props.setProperty("file.partial.requireReadableTags", String.valueOf(partialRequireReadableTags));
        props.setProperty("file.partial.minTagCoverage", String.valueOf(partialMinTagCoverage));
        props.setProperty("llm.webSearch.maxTokens", String.valueOf(llmWebSearchMaxTokens));
        props.setProperty("llm.webSearch.timeoutSeconds", String.valueOf(llmWebSearchTimeoutSeconds));
        props.setProperty("llm.webSearch.maxConcurrency", String.valueOf(llmWebSearchMaxConcurrency));
        props.setProperty("llm.webSearch.nativeContextSize", normalizeNativeContextSize(llmWebSearchNativeContextSize));
        props.setProperty("online.credits.enrich.enabled", String.valueOf(onlineCreditsEnrichEnabled));
        props.setProperty("online.credits.maxFollowUpRounds", String.valueOf(onlineCreditsMaxFollowUpRounds));
        props.setProperty("online.credits.maxSearchCalls", String.valueOf(onlineCreditsMaxSearchCalls));
        props.setProperty("online.credits.maxFetchPages", String.valueOf(onlineCreditsMaxFetchPages));
        props.setProperty("online.credits.allowTavilyExtract", String.valueOf(onlineCreditsAllowTavilyExtract));
        props.setProperty("online.credits.applyProbable", String.valueOf(onlineCreditsApplyProbable));
        OnlineMbidSettings mbid = getOnlineMbidSettings();
        props.setProperty("online.mbid.resolve.enabled", String.valueOf(mbid.resolveEnabled()));
        props.setProperty("online.mbid.maxLookupsPerAlbum", String.valueOf(mbid.maxLookupsPerAlbum()));
        props.setProperty("online.mbid.llmDisambiguate.enabled", String.valueOf(mbid.llmDisambiguateEnabled()));
        MbContributionSettings mbContrib = getMbContributionSettings();
        props.setProperty("mb.contribution.enabled", String.valueOf(mbContrib.enabled()));
        props.setProperty("mb.contribution.autoCheckAfterArchive", String.valueOf(mbContrib.autoCheckAfterArchive()));
        props.setProperty("llm.webSearch.provider", webSearchProvider == null ? "native" : webSearchProvider);
        props.setProperty("tavily.apiKey", tavilyApiKey == null ? "" : tavilyApiKey);
        props.setProperty("tavily.apiUrl", tavilyApiUrl == null ? "https://api.tavily.com/search" : tavilyApiUrl);
        props.setProperty("tavily.searchDepth", tavilySearchDepth == null ? "advanced" : tavilySearchDepth);
        props.setProperty("tavily.maxResults", String.valueOf(tavilyMaxResults));
        props.setProperty("tavily.timeoutSeconds", String.valueOf(tavilyTimeoutSeconds));
        props.setProperty("tavily.includeDomains",
            tavilyIncludeDomains == null ? "" : String.join(",", tavilyIncludeDomains));
        if (recoveryWorkDirectory != null && !recoveryWorkDirectory.isEmpty()) {
            props.setProperty("recovery.workDirectory", recoveryWorkDirectory);
        }
        // Properties 不接受 null value，直接 setProperty 会抛 NPE 并让整个配置保存失败
        if (recoveryTrashDirectory != null && !recoveryTrashDirectory.isEmpty()) {
            props.setProperty("recovery.trashDirectory", recoveryTrashDirectory);
        }
        props.setProperty("recovery.trash.retentionDays", String.valueOf(recoveryTrashRetentionDays));
        TelegramSettings tg = getTelegramSettings();
        props.setProperty("telegram.enabled", String.valueOf(tg.enabled()));
        props.setProperty("telegram.botToken", tg.botToken());
        props.setProperty("telegram.chatId", tg.chatId());
        props.setProperty("telegram.messageThreadId", tg.messageThreadId());
        props.setProperty("telegram.apiBaseUrl", tg.apiBaseUrl());
        props.setProperty("telegram.disableNotification", String.valueOf(tg.disableNotification()));
        props.setProperty("telegram.notify.success", String.valueOf(tg.notifySuccess()));
        props.setProperty("telegram.notify.review", String.valueOf(tg.notifyReview()));
        props.setProperty("telegram.notify.failure", String.valueOf(tg.notifyFailure()));
        props.setProperty("telegram.notify.error", String.valueOf(tg.notifyError()));

        try (FileOutputStream fos = new FileOutputStream(configPath.toFile())) {
            props.store(fos, "Auto-generated by MusicAutoTagger");
        }
    }
    
    public static String normalizeNativeContextSize(String value) {
        if (value == null) {
            return "high";
        }
        String normalized = value.trim().toLowerCase(java.util.Locale.ROOT);
        if ("low".equals(normalized) || "medium".equals(normalized) || "high".equals(normalized)) {
            return normalized;
        }
        return "high";
    }

    /**
     * 暴露声明式配置字段元数据（单一事实源，供 Web 配置接口与校验逻辑共享）。
     */
    public static java.util.Map<String, ConfigFieldSpec.Spec> fieldSpecs() {
        return ConfigFieldSpec.all();
    }

    /**
     * 验证配置是否有效
     */
    public boolean isValid() {
        if (monitorDirectory == null || monitorDirectory.isEmpty()) {
            System.err.println("Monitor directory not configured");
            return false;
        }
        if (outputDirectory == null || outputDirectory.isEmpty()) {
            System.err.println("Output directory not configured");
            return false;
        }
        if (acoustIdApiKey == null || acoustIdApiKey.isEmpty()) {
            System.err.println("WARNING: AcoustID API Key not configured, audio fingerprint recognition will be unavailable");
        }
        return true;
    }
}

