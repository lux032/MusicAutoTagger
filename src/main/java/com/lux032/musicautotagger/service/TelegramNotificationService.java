package com.lux032.musicautotagger.service;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ReviewDiagnosis;
import com.lux032.musicautotagger.model.ReviewItem;
import com.lux032.musicautotagger.util.HttpClientFactory;
import com.lux032.musicautotagger.util.I18nUtil;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * 后台自动音乐整理流水线的单向纯文本 Telegram Bot 通知服务。
 *
 * 设计要点：
 * - 零第三方 Telegram SDK 依赖，直接复用 {@link HttpClientFactory}（自动继承全局代理）调用 Bot HTTP API sendMessage；
 * - 端到端请求超时（含响应体读取）与有界响应体上限（64 KiB），严格校验 Telegram JSON {@code ok: true}；
 * - 全异步有界队列（高优先级 ERROR 不被低优先级挤占）+ 单线程节流发送 + 尊重 Retry-After 退避窗口；
 * - 专辑整理完成按目录聚合（带 generation 防过期定时器误冲刷 + 主动完成冲刷 + 静默超时兜底 + 优雅关闭串行冲刷）；
 * - 提供可重入的 {@link #suppressCurrentThread()} 守卫，确保 Web 面板手动操作静默不推送；
 * - 所有日志与错误响应强制对 Bot Token 脱敏，绝不泄露明文密钥。
 */
@Slf4j
public class TelegramNotificationService {

    public enum ArchiveSource {
        MUSICBRAINZ,
        SYNTHESIZED,
        LLM_AUTO,
        LOOSE_TRACK
    }

    public enum FailureBucket {
        PARTIAL,
        FAILED
    }

    public enum EventCategory {
        SUCCESS,
        REVIEW,
        FAILURE,
        ERROR
    }

    @FunctionalInterface
    public interface SuppressionScope extends AutoCloseable {
        @Override
        void close();
    }

    public record TestResult(boolean ok, String message, int httpStatus) { }

    static final int MAX_QUEUE_SIZE = 100;
    static final int MAX_MESSAGE_CHARS = 3800;
    static final int MAX_RESPONSE_BODY_BYTES = 64 * 1024;
    static final int MAX_RETRIES = 2;
    static final long DEFAULT_ALBUM_QUIET_WINDOW_MS = 25_000L;
    static final long DEFAULT_MIN_SEND_INTERVAL_MS = 1_000L;
    static final long DEFAULT_DEDUP_WINDOW_MS = 5 * 60_000L;
    static final long DEFAULT_RETRY_BASE_DELAY_MS = 1_000L;
    static final long DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS = 5_000L;
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(15);

    private static final Pattern BOT_TOKEN_IN_URL_PATTERN =
        Pattern.compile("(?i)/bot[^/\\s?#]+");

    private static final ThreadLocal<Integer> SUPPRESSION_DEPTH = ThreadLocal.withInitial(() -> 0);

    /** 轻量守护定时器：用于为异步响应体读取提供端到端截止时间保护，防止反代发完响应头后挂起。 */
    private static final ScheduledExecutorService BODY_DEADLINE_WATCHDOG =
        Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "telegram-http-watchdog");
            t.setDaemon(true);
            return t;
        });

    private final MusicConfig config;
    private final Gson gson = new Gson();
    private final HttpClient overrideHttpClient;
    private final long albumQuietWindowMs;
    private final long minSendIntervalMs;
    private final long dedupWindowMs;
    private final long retryBaseDelayMs;
    private final long shutdownFlushTimeoutMs;
    private final long httpRequestTimeoutMs;

    private final Object httpClientLock = new Object();
    private volatile String cachedProxySignature;
    private volatile HttpClient cachedHttpClient;

    private final ScheduledExecutorService executor;
    private final Object queueLock = new Object();
    private final List<QueuedMessage> sendQueue = new ArrayList<>();
    private final AtomicBoolean drainScheduled = new AtomicBoolean(false);
    private volatile long nextEligibleSendAtMs = 0L;
    private volatile boolean shuttingDown = false;

    private final Map<String, PendingAlbumSummary> pendingAlbums = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> dedupTimestamps = new ConcurrentHashMap<>();

    public TelegramNotificationService(MusicConfig config) {
        this(config, null, DEFAULT_ALBUM_QUIET_WINDOW_MS, DEFAULT_MIN_SEND_INTERVAL_MS,
            DEFAULT_DEDUP_WINDOW_MS, DEFAULT_RETRY_BASE_DELAY_MS, DEFAULT_SHUTDOWN_FLUSH_TIMEOUT_MS,
            REQUEST_TIMEOUT.toMillis());
    }

    /** 供单元测试注入模拟 HttpClient 与短超时窗口。 */
    TelegramNotificationService(MusicConfig config,
                                HttpClient overrideHttpClient,
                                long albumQuietWindowMs,
                                long minSendIntervalMs,
                                long dedupWindowMs,
                                long retryBaseDelayMs,
                                long shutdownFlushTimeoutMs) {
        this(config, overrideHttpClient, albumQuietWindowMs, minSendIntervalMs,
            dedupWindowMs, retryBaseDelayMs, shutdownFlushTimeoutMs, REQUEST_TIMEOUT.toMillis());
    }

    TelegramNotificationService(MusicConfig config,
                                HttpClient overrideHttpClient,
                                long albumQuietWindowMs,
                                long minSendIntervalMs,
                                long dedupWindowMs,
                                long retryBaseDelayMs,
                                long shutdownFlushTimeoutMs,
                                long httpRequestTimeoutMs) {
        this.config = config;
        this.overrideHttpClient = overrideHttpClient;
        this.albumQuietWindowMs = Math.max(20L, albumQuietWindowMs);
        this.minSendIntervalMs = Math.max(0L, minSendIntervalMs);
        this.dedupWindowMs = Math.max(0L, dedupWindowMs);
        this.retryBaseDelayMs = Math.max(10L, retryBaseDelayMs);
        this.shutdownFlushTimeoutMs = Math.max(100L, shutdownFlushTimeoutMs);
        this.httpRequestTimeoutMs = Math.max(100L, httpRequestTimeoutMs);
        this.executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "telegram-notifier");
            t.setDaemon(true);
            return t;
        });
    }

    /**
     * 在当前线程进入静默通知上下文（可嵌套），用于 Web 面板发起的手动确认、恢复、扫描与回填流程。
     */
    public static SuppressionScope suppressCurrentThread() {
        int prev = SUPPRESSION_DEPTH.get();
        SUPPRESSION_DEPTH.set(prev + 1);
        return () -> {
            int cur = SUPPRESSION_DEPTH.get();
            if (cur <= 1) {
                SUPPRESSION_DEPTH.remove();
            } else {
                SUPPRESSION_DEPTH.set(cur - 1);
            }
        };
    }

    public static boolean isSuppressed() {
        Integer depth = SUPPRESSION_DEPTH.get();
        return depth != null && depth > 0;
    }

    /** 快速判断是否需要记录成功通知（供调用方在关闭通知时跳过额外的目录检查开销）。 */
    public boolean isSuccessNotificationActive() {
        return !shuttingDown && !isSuppressed() && isCategoryEnabled(EventCategory.SUCCESS);
    }

    /** 检查是否开启成功通知且未关闭（不检查当前线程静默标记，供已逐曲过滤来源的批处理路径使用）。 */
    boolean isSuccessCategoryEnabled() {
        return !shuttingDown && isCategoryEnabled(EventCategory.SUCCESS);
    }

    boolean hasPendingAlbum(String folderPath) {
        String key = normalizePathKey(folderPath);
        return !key.isEmpty() && pendingAlbums.containsKey(key);
    }

    /**
     * 记录专辑内一次批量或单首归档结果；按规范化目录路径聚合为单条「专辑整理完成」通知。
     *
     * @param folderCompleted 当已确认该目录没有剩余未处理音频时为 true，将立即冲刷汇总消息。
     */
    public void recordAlbumTrackOutcome(String folderPath,
                                        String albumTitle,
                                        String albumArtist,
                                        ArchiveSource source,
                                        int successDelta,
                                        int failureDelta,
                                        boolean folderCompleted) {
        recordAlbumTrackOutcome(folderPath, albumTitle, albumArtist, source,
            successDelta, failureDelta, folderCompleted, true);
    }

    void recordAlbumTrackOutcome(String folderPath,
                                 String albumTitle,
                                 String albumArtist,
                                 ArchiveSource source,
                                 int successDelta,
                                 int failureDelta,
                                 boolean folderCompleted,
                                 boolean respectThreadSuppression) {
        try {
            if (shuttingDown || (respectThreadSuppression && isSuppressed()) || !isCategoryEnabled(EventCategory.SUCCESS)) {
                return;
            }
            if (successDelta <= 0 && failureDelta <= 0) {
                return;
            }
            String key = normalizePathKey(folderPath);
            if (key.isEmpty()) {
                return;
            }
            PendingAlbumSummary[] readyToEmit = new PendingAlbumSummary[1];
            pendingAlbums.compute(key, (k, existing) -> {
                PendingAlbumSummary target = existing != null ? existing : new PendingAlbumSummary(k);
                target.merge(albumTitle, albumArtist, source, successDelta, failureDelta);
                cancelScheduled(target);
                if (folderCompleted) {
                    readyToEmit[0] = target;
                    return null;
                }
                if (!shuttingDown) {
                    final long expectedGen = target.generation;
                    target.scheduledFlush = executor.schedule(
                        () -> flushAlbumFolderIfGeneration(k, expectedGen),
                        albumQuietWindowMs, TimeUnit.MILLISECONDS);
                }
                return target;
            });

            if (readyToEmit[0] != null) {
                emitAlbumSummary(readyToEmit[0]);
            }
        } catch (RuntimeException e) {
            log.warn("记录 Telegram 专辑汇总事件异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 仅当摘要代数仍匹配时才冲刷，防止已启动但过期的定时器误冲刷刚更新的新批次。 */
    private void flushAlbumFolderIfGeneration(String normalizedKey, long expectedGen) {
        try {
            PendingAlbumSummary[] readyToEmit = new PendingAlbumSummary[1];
            pendingAlbums.compute(normalizedKey, (k, existing) -> {
                if (existing == null || existing.generation != expectedGen) {
                    return existing;
                }
                existing.scheduledFlush = null;
                readyToEmit[0] = existing;
                return null;
            });
            if (readyToEmit[0] != null) {
                emitAlbumSummary(readyToEmit[0]);
            }
        } catch (RuntimeException e) {
            log.warn("定时冲刷 Telegram 专辑汇总异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 主动冲刷指定专辑目录的聚合摘要。 */
    public void flushAlbumFolder(String folderPath) {
        try {
            String key = normalizePathKey(folderPath);
            if (key.isEmpty()) {
                return;
            }
            PendingAlbumSummary summary = pendingAlbums.remove(key);
            if (summary != null) {
                cancelScheduled(summary);
                emitAlbumSummary(summary);
            }
        } catch (RuntimeException e) {
            log.warn("冲刷 Telegram 专辑汇总异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /**
     * 冲刷除活跃目录（例如仍有曲目在主队列或重试队列中的目录）以外的全部待发送专辑聚合摘要。
     */
    public void flushPendingAlbumsExcept(Set<String> activeFolderPaths) {
        try {
            if (pendingAlbums.isEmpty()) {
                return;
            }
            Set<String> normalizedActive = Set.of();
            if (activeFolderPaths != null && !activeFolderPaths.isEmpty()) {
                java.util.HashSet<String> set = new java.util.HashSet<>(activeFolderPaths.size() * 2);
                for (String p : activeFolderPaths) {
                    String nk = normalizePathKey(p);
                    if (!nk.isEmpty()) {
                        set.add(nk);
                    }
                }
                normalizedActive = set;
            }
            List<String> keys = new ArrayList<>(pendingAlbums.keySet());
            for (String key : keys) {
                if (normalizedActive.contains(key)) {
                    continue;
                }
                PendingAlbumSummary summary = pendingAlbums.remove(key);
                if (summary != null) {
                    cancelScheduled(summary);
                    emitAlbumSummary(summary);
                }
            }
        } catch (RuntimeException e) {
            log.warn("按活跃目录过滤冲刷 Telegram 专辑汇总异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 冲刷所有待发送的专辑聚合摘要（例如服务优雅关闭时调用）。 */
    public void flushAllPendingAlbums() {
        flushPendingAlbumsExcept(null);
    }

    /** 散落单曲或单文件专辑自动整理完成通知。 */
    public void notifyLooseTrackSuccess(String title, String artist, String album, ArchiveSource source) {
        notifyLooseTrackSuccess(title, artist, album, source, true);
    }

    void notifyLooseTrackSuccess(String title, String artist, String album,
                                 ArchiveSource source, boolean respectThreadSuppression) {
        try {
            if (shuttingDown || (respectThreadSuppression && isSuppressed()) || !isCategoryEnabled(EventCategory.SUCCESS)) {
                return;
            }
            Properties msgs = messagesForConfig();
            StringBuilder sb = new StringBuilder();
            sb.append("<b>").append(escapeHtml(msg(msgs, "telegram.notify.track.success.title"))).append("</b>");
            appendField(sb, msg(msgs, "telegram.notify.field.title"), fallback(title, "Unknown Track"));
            if (!isBlank(artist)) {
                appendField(sb, msg(msgs, "telegram.notify.field.artist"), artist);
            }
            if (!isBlank(album)) {
                appendField(sb, msg(msgs, "telegram.notify.field.album"), album);
            }
            appendField(sb, msg(msgs, "telegram.notify.field.source"),
                sourceLabel(msgs, source != null ? source : ArchiveSource.LOOSE_TRACK));
            enqueueMessage(EventCategory.SUCCESS, sb.toString(), null);
        } catch (RuntimeException e) {
            log.warn("构建 Telegram 单曲整理通知异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 自动监控将条目放入「待人工确认」队列时的通知。 */
    public void notifyReviewQueued(ReviewItem item) {
        try {
            if (item == null || shuttingDown || isSuppressed() || !isCategoryEnabled(EventCategory.REVIEW)) {
                return;
            }
            // 纵深防御：恢复流程与音乐库手动扫描生成的条目绝不推送
            if (!isBlank(item.getRecoverySourceType())) {
                return;
            }
            if (item.getMissingCover() != null
                && item.getMissingCover().getMode() == ReviewItem.MissingCover.Mode.LIBRARY_EXISTING) {
                return;
            }
            Properties msgs = messagesForConfig();
            ReviewItem.Kind kind = item.effectiveKind();
            String kindLabel = switch (kind) {
                case TRACKS_MISSING -> msg(msgs, "telegram.notify.review.kind.tracks_missing");
                case COVER_MISSING -> msg(msgs, "telegram.notify.review.kind.cover_missing");
                case ALBUM_UNRESOLVED -> msg(msgs, "telegram.notify.review.kind.album_unresolved");
            };
            String title = I18nUtil.formatMessage(msg(msgs, "telegram.notify.review.title"), kindLabel);
            String folderDisplay = !isBlank(item.getFolderName())
                ? item.getFolderName() : extractLastSegment(item.getFolderPath());
            int fileCount = item.getFiles() != null ? item.getFiles().size() : 0;
            String reasonText = resolveReviewReason(msgs, item);

            StringBuilder sb = new StringBuilder();
            sb.append("<b>").append(escapeHtml(title)).append("</b>");
            appendField(sb, msg(msgs, "telegram.notify.field.folder"), fallback(folderDisplay, "Unknown Folder"));
            if (fileCount > 0) {
                appendField(sb, msg(msgs, "telegram.notify.field.tracks"),
                    I18nUtil.formatMessage(msg(msgs, "telegram.notify.tracks.count"), fileCount));
            }
            if (!isBlank(reasonText)) {
                appendField(sb, msg(msgs, "telegram.notify.field.reason"), reasonText);
            }
            String dedupKey = "review:" + kind.name() + ":" + normalizePathKey(item.getFolderPath());
            enqueueMessage(EventCategory.REVIEW, sb.toString(), dedupKey);
        } catch (RuntimeException e) {
            log.warn("构建 Telegram 待确认通知异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 自动监控识别失败或仅部分识别移入隔离目录的通知。 */
    public void notifyQuarantined(String targetName, boolean isAlbum, FailureBucket bucket, String reason) {
        notifyQuarantined(targetName, targetName, isAlbum, bucket, reason);
    }

    /** 支持按规范化完整路径去重，同时在消息正文中展示简洁目录/文件名；reason 支持 i18n 键或纯文本。 */
    public void notifyQuarantined(String targetName, String dedupPath, boolean isAlbum,
                                  FailureBucket bucket, String reasonOrKey) {
        try {
            if (shuttingDown || isSuppressed() || !isCategoryEnabled(EventCategory.FAILURE)) {
                return;
            }
            FailureBucket effectiveBucket = bucket != null ? bucket : FailureBucket.FAILED;
            Properties msgs = messagesForConfig();
            String bucketLabel = effectiveBucket == FailureBucket.PARTIAL
                ? msg(msgs, "telegram.notify.failure.bucket.partial")
                : msg(msgs, "telegram.notify.failure.bucket.failed");
            String title = I18nUtil.formatMessage(msg(msgs, "telegram.notify.failure.title"), bucketLabel);
            String resolvedReason = resolveLocalizedReason(msgs, reasonOrKey);

            StringBuilder sb = new StringBuilder();
            sb.append("<b>").append(escapeHtml(title)).append("</b>");
            appendField(sb,
                msg(msgs, isAlbum ? "telegram.notify.field.folder" : "telegram.notify.field.file"),
                fallback(targetName, "Unknown"));
            appendField(sb, msg(msgs, "telegram.notify.field.target"), bucketLabel);
            if (!isBlank(resolvedReason)) {
                appendField(sb, msg(msgs, "telegram.notify.field.reason"), resolvedReason);
            }
            String identity = !isBlank(dedupPath) ? normalizePathKey(dedupPath) : fallback(targetName, "");
            String dedupKey = "failure:" + effectiveBucket.name() + ":" + identity;
            enqueueMessage(EventCategory.FAILURE, sb.toString(), dedupKey);
        } catch (RuntimeException e) {
            log.warn("构建 Telegram 识别失败通知异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 网络重试达到上限并转入失败目录的通知。 */
    public void notifyRetryExhausted(String targetName, int maxRetries) {
        notifyRetryExhausted(targetName, targetName, maxRetries);
    }

    public void notifyRetryExhausted(String targetName, String dedupPath, int maxRetries) {
        try {
            if (shuttingDown || isSuppressed() || !isCategoryEnabled(EventCategory.ERROR)) {
                return;
            }
            Properties msgs = messagesForConfig();
            StringBuilder sb = new StringBuilder();
            sb.append("<b>").append(escapeHtml(msg(msgs, "telegram.notify.error.title"))).append("</b>");
            appendField(sb, msg(msgs, "telegram.notify.field.file"), fallback(targetName, "Unknown"));
            appendField(sb, msg(msgs, "telegram.notify.field.error"),
                I18nUtil.formatMessage(msg(msgs, "telegram.notify.error.retry.exhausted"), maxRetries));
            String identity = !isBlank(dedupPath) ? normalizePathKey(dedupPath) : fallback(targetName, "");
            String dedupKey = "error:retry:" + identity;
            enqueueMessage(EventCategory.ERROR, sb.toString(), dedupKey);
        } catch (RuntimeException e) {
            log.warn("构建 Telegram 重试耗尽通知异常: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 文件处理抛出未预期异常的通知。 */
    public void notifyProcessingException(String targetName, Throwable error) {
        notifyProcessingException(targetName, targetName, error);
    }

    public void notifyProcessingException(String targetName, String dedupPath, Throwable error) {
        try {
            if (shuttingDown || isSuppressed() || !isCategoryEnabled(EventCategory.ERROR)) {
                return;
            }
            Properties msgs = messagesForConfig();
            String summary = summarizeThrowable(error, msg(msgs, "telegram.notify.error.unexpected"));
            StringBuilder sb = new StringBuilder();
            sb.append("<b>").append(escapeHtml(msg(msgs, "telegram.notify.error.title"))).append("</b>");
            appendField(sb, msg(msgs, "telegram.notify.field.file"), fallback(targetName, "Unknown"));
            appendField(sb, msg(msgs, "telegram.notify.field.error"), summary);
            String errorType = error != null ? error.getClass().getSimpleName() : "Unknown";
            String identity = !isBlank(dedupPath) ? normalizePathKey(dedupPath) : fallback(targetName, "");
            String dedupKey = "error:proc:" + identity + ":" + errorType;
            enqueueMessage(EventCategory.ERROR, sb.toString(), dedupKey);
        } catch (RuntimeException e) {
            log.warn("构建 Telegram 处理异常通知失败: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /** 后台监控任务线程进入 FAULTED 停摆状态的通知。 */
    public void notifyMonitorTaskFaulted(String taskName, Throwable error) {
        try {
            if (shuttingDown || isSuppressed() || !isCategoryEnabled(EventCategory.ERROR)) {
                return;
            }
            Properties msgs = messagesForConfig();
            String summary = summarizeThrowable(error, msg(msgs, "telegram.notify.error.thread.faulted"));
            StringBuilder sb = new StringBuilder();
            sb.append("<b>").append(escapeHtml(msg(msgs, "telegram.notify.error.title"))).append("</b>");
            appendField(sb, msg(msgs, "telegram.notify.field.task"), fallback(taskName, "monitor"));
            appendField(sb, msg(msgs, "telegram.notify.field.error"), summary);
            String dedupKey = "error:fault:" + fallback(taskName, "monitor");
            enqueueMessage(EventCategory.ERROR, sb.toString(), dedupKey);
        } catch (RuntimeException e) {
            log.warn("构建 Telegram 监控故障通知失败: {}", redactTokens(e.getMessage(), currentToken()));
        }
    }

    /**
     * 同步发送一次测试通知（供 Web 设置页「发送测试消息」按钮调用，不受静默守卫与开关限制）。
     */
    public TestResult sendTestMessage(MusicConfig.TelegramSettings candidate) {
        return sendTestMessageInternal(this.config, candidate, resolveHttpClient(), this.httpRequestTimeoutMs);
    }

    /**
     * 无状态同步测试发送（不创建后台线程池，供 ConfigServlet / Setup 等轻量入口直接复用）。
     */
    public static TestResult sendTestMessageOnce(MusicConfig config, MusicConfig.TelegramSettings candidate) {
        HttpClient client = HttpClientFactory.jdkHttpClientBuilder(config, REQUEST_TIMEOUT).build();
        return sendTestMessageInternal(config, candidate, client, REQUEST_TIMEOUT.toMillis());
    }

    private static TestResult sendTestMessageInternal(MusicConfig config,
                                                      MusicConfig.TelegramSettings candidate,
                                                      HttpClient client,
                                                      long timeoutMs) {
        Properties msgs = messagesForConfig(config);
        if (candidate == null || isBlank(candidate.botToken()) || isBlank(candidate.chatId())) {
            return new TestResult(false, msg(msgs, "telegram.err.missing.credentials"), 0);
        }
        String token = candidate.botToken().trim();
        if (!isValidBotTokenFormat(token)) {
            return new TestResult(false, msg(msgs, "telegram.err.missing.credentials"), 0);
        }
        String normalizedBaseUrl;
        try {
            normalizedBaseUrl = normalizeAndValidateApiBaseUrl(candidate.apiBaseUrl());
        } catch (IllegalArgumentException e) {
            return new TestResult(false, msg(msgs, "telegram.err.invalid.api.url"), 0);
        }
        Integer threadId;
        try {
            threadId = parseMessageThreadId(candidate.messageThreadId());
        } catch (IllegalArgumentException e) {
            return new TestResult(false, msg(msgs, "telegram.err.invalid.thread.id"), 0);
        }

        String text = "<b>" + escapeHtml(msg(msgs, "telegram.notify.test.title")) + "</b>\n"
            + escapeHtml(msg(msgs, "telegram.notify.test.body"));
        DeliveryOutcome outcome = sendHttpOnceWithClient(
            client, new Gson(), normalizedBaseUrl, token, candidate.chatId().trim(),
            threadId, candidate.disableNotification(), text, timeoutMs);
        if (outcome.ok()) {
            return new TestResult(true, msg(msgs, "settings.telegram.test.ok"), outcome.statusCode());
        }
        String safeReason = redactTokens(outcome.errorSummary(), token);
        return new TestResult(false, safeReason, outcome.statusCode());
    }

    /**
     * 优雅关闭：在单线程派发器内串行完成「等待进行中回调 -> 冲刷全部待聚合专辑 -> 按节流/退避窗口尽量发完队列」后关闭执行器。
     */
    public void shutdown() {
        if (shuttingDown) {
            return;
        }
        shuttingDown = true;

        long deadlineMs = System.currentTimeMillis() + shutdownFlushTimeoutMs;
        CountDownLatch drained = new CountDownLatch(1);
        try {
            executor.submit(() -> {
                try {
                    flushAllPendingAlbums();
                    drainQueueUntilEmpty(deadlineMs);
                } finally {
                    drained.countDown();
                }
            });
            drained.await(shutdownFlushTimeoutMs + 1000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception ignored) {
            // executor already terminating
        }

        executor.shutdown();
        try {
            if (!executor.awaitTermination(2, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        }
    }

    /** 供测试观察当前待发送队列长度与待聚合专辑数。 */
    int pendingQueueSize() {
        synchronized (queueLock) {
            return sendQueue.size();
        }
    }

    int pendingAlbumCount() {
        return pendingAlbums.size();
    }

    private void emitAlbumSummary(PendingAlbumSummary summary) {
        if (summary == null || summary.successCount <= 0) {
            return;
        }
        if (!isCategoryEnabled(EventCategory.SUCCESS)) {
            return;
        }
        Properties msgs = messagesForConfig();
        StringBuilder sb = new StringBuilder();
        sb.append("<b>").append(escapeHtml(msg(msgs, "telegram.notify.album.success.title"))).append("</b>");
        String displayAlbum = !isBlank(summary.albumTitle)
            ? summary.albumTitle : extractLastSegment(summary.folderPath);
        appendField(sb, msg(msgs, "telegram.notify.field.album"), fallback(displayAlbum, "Unknown Album"));
        if (!isBlank(summary.albumArtist)) {
            appendField(sb, msg(msgs, "telegram.notify.field.artist"), summary.albumArtist);
        }
        String trackStats = summary.failureCount > 0
            ? I18nUtil.formatMessage(msg(msgs, "telegram.notify.tracks.with.fail"), summary.successCount, summary.failureCount)
            : I18nUtil.formatMessage(msg(msgs, "telegram.notify.tracks.all.ok"), summary.successCount);
        appendField(sb, msg(msgs, "telegram.notify.field.tracks"), trackStats);
        appendField(sb, msg(msgs, "telegram.notify.field.source"),
            sourceLabel(msgs, summary.source != null ? summary.source : ArchiveSource.MUSICBRAINZ));
        enqueueMessage(EventCategory.SUCCESS, sb.toString(), null);
    }

    private void enqueueMessage(EventCategory category, String htmlText, String dedupKey) {
        if (isBlank(htmlText)) {
            return;
        }
        if (dedupKey != null && dedupWindowMs > 0) {
            long now = System.currentTimeMillis();
            if (isDuplicateAndRecord(dedupKey, now)) {
                log.debug("跳过短时重复 Telegram 通知: {}", dedupKey);
                return;
            }
        }
        String safeText = truncateSafely(htmlText, MAX_MESSAGE_CHARS);
        if (admitToQueue(new QueuedMessage(category, safeText, 0), false)) {
            scheduleDrain(0L);
        }
    }

    /**
     * 统一的有界入队与优先级驱逐策略（新消息与重试消息共用）：
     * - 队列总长度严格不超过 {@link #MAX_QUEUE_SIZE}；
     * - 低优先级消息永不驱逐已排队的 {@link EventCategory#ERROR} 消息。
     */
    private boolean admitToQueue(QueuedMessage incoming, boolean insertAtFront) {
        synchronized (queueLock) {
            if (sendQueue.size() >= MAX_QUEUE_SIZE) {
                int dropIndex = -1;
                for (int i = 0; i < sendQueue.size(); i++) {
                    if (sendQueue.get(i).category != EventCategory.ERROR) {
                        dropIndex = i;
                        break;
                    }
                }
                if (dropIndex < 0) {
                    if (incoming.category != EventCategory.ERROR) {
                        log.warn("Telegram 通知队列已满且全为 ERROR 通知（上限 {}），丢弃新到达的 {} 通知",
                            MAX_QUEUE_SIZE, incoming.category);
                        return false;
                    }
                    // 全为 ERROR 且新消息也是 ERROR：重试点插队时丢弃队尾，新到达则丢弃最旧队头
                    dropIndex = insertAtFront ? sendQueue.size() - 1 : 0;
                }
                QueuedMessage dropped = sendQueue.remove(dropIndex);
                log.warn("Telegram 通知队列已满（上限 {}），丢弃最早的 {} 通知", MAX_QUEUE_SIZE, dropped.category);
            }
            if (insertAtFront) {
                sendQueue.add(0, incoming);
            } else {
                sendQueue.add(incoming);
            }
            return true;
        }
    }

    private void scheduleDrain(long delayMs) {
        if (shuttingDown) {
            return;
        }
        long waitUntilEligible = Math.max(0L, nextEligibleSendAtMs - System.currentTimeMillis());
        long effectiveDelay = Math.max(Math.max(0L, delayMs), waitUntilEligible);
        if (drainScheduled.compareAndSet(false, true)) {
            try {
                executor.schedule(this::runDrainStep, effectiveDelay, TimeUnit.MILLISECONDS);
            } catch (RuntimeException e) {
                drainScheduled.set(false);
            }
        }
    }

    private void runDrainStep() {
        drainScheduled.set(false);
        if (shuttingDown) {
            return;
        }
        QueuedMessage msg;
        synchronized (queueLock) {
            if (sendQueue.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            long waitMs = nextEligibleSendAtMs - now;
            if (waitMs > 0) {
                scheduleDrain(waitMs);
                return;
            }
            msg = sendQueue.remove(0);
        }

        long retryDelayMs = deliverQueuedMessage(msg);
        long finishedAt = System.currentTimeMillis();
        if (retryDelayMs > 0) {
            updateNextEligibleSendAt(finishedAt + retryDelayMs);
            if (!shuttingDown) {
                admitToQueue(new QueuedMessage(msg.category, msg.htmlText, msg.attempt + 1), true);
                scheduleDrain(retryDelayMs);
            }
            return;
        }

        updateNextEligibleSendAt(finishedAt + minSendIntervalMs);
        boolean hasMore;
        synchronized (queueLock) {
            hasMore = !sendQueue.isEmpty();
        }
        if (hasMore && !shuttingDown) {
            scheduleDrain(minSendIntervalMs);
        }
    }

    private void updateNextEligibleSendAt(long candidateTimestampMs) {
        synchronized (queueLock) {
            if (candidateTimestampMs > nextEligibleSendAtMs) {
                nextEligibleSendAtMs = candidateTimestampMs;
            }
        }
    }

    private void drainQueueUntilEmpty(long deadlineMs) {
        while (true) {
            long now = System.currentTimeMillis();
            if (now >= deadlineMs) {
                return;
            }
            QueuedMessage msg;
            long waitMs;
            synchronized (queueLock) {
                if (sendQueue.isEmpty()) {
                    return;
                }
                waitMs = nextEligibleSendAtMs - now;
                if (waitMs > 0) {
                    if (now + waitMs >= deadlineMs) {
                        return;
                    }
                    msg = null;
                } else {
                    msg = sendQueue.remove(0);
                }
            }
            if (msg == null) {
                try {
                    Thread.sleep(waitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            long retryDelayMs = deliverQueuedMessage(msg);
            long finishedAt = System.currentTimeMillis();
            if (retryDelayMs > 0) {
                updateNextEligibleSendAt(finishedAt + retryDelayMs);
                if (finishedAt + retryDelayMs >= deadlineMs) {
                    return;
                }
                admitToQueue(new QueuedMessage(msg.category, msg.htmlText, msg.attempt + 1), true);
            } else {
                updateNextEligibleSendAt(finishedAt + minSendIntervalMs);
            }
        }
    }

    /**
     * 执行单条消息投递；若需要退避重试则返回重试等待毫秒数（>0），否则返回 0。
     */
    private long deliverQueuedMessage(QueuedMessage msg) {
        MusicConfig.TelegramSettings settings = config != null ? config.getTelegramSettings() : null;
        if (settings == null || !settings.enabled() || !isCategoryEnabled(settings, msg.category)) {
            return 0L;
        }
        String token = settings.botToken();
        String chatId = settings.chatId();
        if (!isValidBotTokenFormat(token) || isBlank(chatId)) {
            return 0L;
        }
        String baseUrl;
        Integer threadId;
        try {
            baseUrl = normalizeAndValidateApiBaseUrl(settings.apiBaseUrl());
            threadId = parseMessageThreadId(settings.messageThreadId());
        } catch (IllegalArgumentException e) {
            log.warn("Telegram 通知配置无效，跳过发送: {}", e.getMessage());
            return 0L;
        }

        DeliveryOutcome outcome = sendHttpOnce(
            baseUrl, token, chatId, threadId, settings.disableNotification(), msg.htmlText);
        if (outcome.ok()) {
            return 0L;
        }

        String safeErr = redactTokens(outcome.errorSummary(), token);
        if (outcome.retryable() && msg.attempt < MAX_RETRIES) {
            long delayMs = outcome.retryAfterSeconds() > 0
                ? Math.min(60L, Math.max(1L, outcome.retryAfterSeconds())) * 1000L
                : retryBaseDelayMs * (1L << msg.attempt);
            log.warn("Telegram 通知发送暂时失败（第 {} 次尝试），将于 {}ms 后重试: {}",
                msg.attempt + 1, delayMs, safeErr);
            return delayMs;
        }
        log.warn("Telegram 通知发送失败，放弃本条消息（{}，已尝试 {} 次）: {}",
            msg.category, msg.attempt + 1, safeErr);
        return 0L;
    }

    private DeliveryOutcome sendHttpOnce(String apiBaseUrl,
                                         String botToken,
                                         String chatId,
                                         Integer messageThreadId,
                                         boolean disableNotification,
                                         String htmlText) {
        return sendHttpOnceWithClient(
            resolveHttpClient(), gson, apiBaseUrl, botToken, chatId,
            messageThreadId, disableNotification, htmlText, httpRequestTimeoutMs);
    }

    private static DeliveryOutcome sendHttpOnceWithClient(HttpClient client,
                                                          Gson gson,
                                                          String apiBaseUrl,
                                                          String botToken,
                                                          String chatId,
                                                          Integer messageThreadId,
                                                          boolean disableNotification,
                                                          String htmlText,
                                                          long timeoutMs) {
        String endpoint = apiBaseUrl + "/bot" + botToken + "/sendMessage";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("chat_id", chatId);
        payload.put("text", htmlText);
        payload.put("parse_mode", "HTML");
        payload.put("disable_notification", disableNotification);
        if (messageThreadId != null) {
            payload.put("message_thread_id", messageThreadId);
        }

        long effectiveTimeoutMs = Math.max(100L, timeoutMs);
        long deadlineMs = System.currentTimeMillis() + effectiveTimeoutMs;
        AtomicBoolean timedOut = new AtomicBoolean(false);
        AtomicReference<InputStream> streamRef = new AtomicReference<>();
        CompletableFuture<HttpResponse<InputStream>> future = null;
        ScheduledFuture<?> abortTask = null;

        try {
            HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofMillis(effectiveTimeoutMs))
                .header("Content-Type", "application/json; charset=UTF-8")
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(payload)))
                .build();

            future = client.sendAsync(request, HttpResponse.BodyHandlers.ofInputStream());
            final CompletableFuture<HttpResponse<InputStream>> reqFuture = future;
            abortTask = BODY_DEADLINE_WATCHDOG.schedule(() -> {
                timedOut.set(true);
                reqFuture.cancel(true);
                closeQuietly(streamRef.get());
            }, effectiveTimeoutMs, TimeUnit.MILLISECONDS);

            long headerWaitMs = Math.max(1L, deadlineMs - System.currentTimeMillis());
            HttpResponse<InputStream> response = future.get(headerWaitMs, TimeUnit.MILLISECONDS);
            int status = response.statusCode();
            String body;
            try (InputStream bodyStream = response.body()) {
                streamRef.set(bodyStream);
                if (timedOut.get()) {
                    closeQuietly(bodyStream);
                    return new DeliveryOutcome(false, status, true, 0, "Response body timeout");
                }
                body = readBoundedUtf8(bodyStream, MAX_RESPONSE_BODY_BYTES, timedOut);
            } finally {
                streamRef.set(null);
            }

            if (timedOut.get()) {
                return new DeliveryOutcome(false, status, true, 0, "Response body timeout");
            }

            JsonObject parsed = tryParseJsonObject(body);
            if (status >= 200 && status < 300) {
                if (isTelegramOkTrue(parsed)) {
                    return new DeliveryOutcome(true, status, false, 0, "");
                }
                String desc = extractDescription(parsed, "Invalid Telegram API response (missing ok=true)");
                return new DeliveryOutcome(false, status, false, 0, desc);
            }

            String desc = extractDescription(parsed, "HTTP " + status);
            if (status == 429) {
                int retryAfter = extractRetryAfter(parsed);
                return new DeliveryOutcome(false, status, true, retryAfter > 0 ? retryAfter : 2,
                    "HTTP 429: " + desc);
            }
            if (status >= 500) {
                return new DeliveryOutcome(false, status, true, 0, "HTTP " + status + ": " + desc);
            }
            return new DeliveryOutcome(false, status, false, 0, "HTTP " + status + ": " + desc);
        } catch (TimeoutException e) {
            if (future != null) {
                future.cancel(true);
            }
            return new DeliveryOutcome(false, 0, true, 0, "Request timeout");
        } catch (InterruptedException e) {
            if (future != null) {
                future.cancel(true);
            }
            Thread.currentThread().interrupt();
            return new DeliveryOutcome(false, 0, false, 0, "Interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            boolean retryable = timedOut.get() || cause instanceof IOException;
            return new DeliveryOutcome(false, 0, retryable, 0,
                cause.getClass().getSimpleName() + ": " + redactTokens(cause.getMessage(), botToken));
        } catch (IOException e) {
            return new DeliveryOutcome(false, 0, true, 0,
                e.getClass().getSimpleName() + ": " + redactTokens(e.getMessage(), botToken));
        } catch (RuntimeException e) {
            return new DeliveryOutcome(false, 0, timedOut.get(), 0,
                e.getClass().getSimpleName() + ": " + redactTokens(e.getMessage(), botToken));
        } finally {
            if (abortTask != null) {
                abortTask.cancel(false);
            }
        }
    }

    private static String readBoundedUtf8(InputStream in, int maxBytes, AtomicBoolean timedOut) throws IOException {
        if (in == null) {
            return "";
        }
        ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.min(4096, maxBytes));
        byte[] buf = new byte[4096];
        int total = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (timedOut.get()) {
                throw new IOException("Response body deadline exceeded");
            }
            int remaining = maxBytes - total;
            if (remaining <= 0) {
                // 截断超长响应体，立即停止读取避免内存膨胀
                break;
            }
            int toWrite = Math.min(n, remaining);
            baos.write(buf, 0, toWrite);
            total += toWrite;
            if (total >= maxBytes) {
                break;
            }
        }
        return baos.toString(StandardCharsets.UTF_8);
    }

    private static void closeQuietly(InputStream in) {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // ignore
            }
        }
    }

    private HttpClient resolveHttpClient() {
        if (overrideHttpClient != null) {
            return overrideHttpClient;
        }
        String sig = HttpClientFactory.proxySignature(config);
        HttpClient current = cachedHttpClient;
        if (current != null && sig.equals(cachedProxySignature)) {
            return current;
        }
        synchronized (httpClientLock) {
            if (cachedHttpClient != null && sig.equals(cachedProxySignature)) {
                return cachedHttpClient;
            }
            cachedHttpClient = HttpClientFactory.jdkHttpClientBuilder(config, Duration.ofMillis(httpRequestTimeoutMs)).build();
            cachedProxySignature = sig;
            return cachedHttpClient;
        }
    }

    private boolean isCategoryEnabled(EventCategory category) {
        return config != null && isCategoryEnabled(config.getTelegramSettings(), category);
    }

    private static boolean isCategoryEnabled(MusicConfig.TelegramSettings settings, EventCategory category) {
        if (settings == null || !settings.enabled()) {
            return false;
        }
        if (isBlank(settings.botToken()) || isBlank(settings.chatId())) {
            return false;
        }
        return switch (category) {
            case SUCCESS -> settings.notifySuccess();
            case REVIEW -> settings.notifyReview();
            case FAILURE -> settings.notifyFailure();
            case ERROR -> settings.notifyError();
        };
    }

    private boolean isDuplicateAndRecord(String key, long nowMs) {
        if (dedupTimestamps.size() > 512) {
            dedupTimestamps.entrySet().removeIf(entry -> (nowMs - entry.getValue()) > dedupWindowMs);
        }
        boolean[] duplicate = new boolean[1];
        dedupTimestamps.compute(key, (k, previous) -> {
            if (previous != null && (nowMs - previous) < dedupWindowMs) {
                duplicate[0] = true;
                return previous;
            }
            return nowMs;
        });
        return duplicate[0];
    }

    private Properties messagesForConfig() {
        return messagesForConfig(this.config);
    }

    private static Properties messagesForConfig(MusicConfig config) {
        String lang = config != null ? config.getLanguage() : null;
        if (!isBlank(lang)) {
            Properties loaded = I18nUtil.loadMessagesForLanguage(lang);
            if (loaded != null) {
                return loaded;
            }
        }
        return I18nUtil.getAllMessages();
    }

    private static String msg(Properties props, String key) {
        return props != null ? props.getProperty(key, key) : I18nUtil.getMessage(key);
    }

    private static String resolveLocalizedReason(Properties msgs, String reasonOrKey) {
        if (isBlank(reasonOrKey)) {
            return "";
        }
        String trimmed = reasonOrKey.trim();
        if (msgs != null && trimmed.startsWith("telegram.notify.") && msgs.containsKey(trimmed)) {
            return msgs.getProperty(trimmed);
        }
        return trimmed;
    }

    private static String sourceLabel(Properties msgs, ArchiveSource source) {
        return switch (source) {
            case MUSICBRAINZ -> msg(msgs, "telegram.notify.source.musicbrainz");
            case SYNTHESIZED -> msg(msgs, "telegram.notify.source.synthesized");
            case LLM_AUTO -> msg(msgs, "telegram.notify.source.llm");
            case LOOSE_TRACK -> msg(msgs, "telegram.notify.source.loose");
        };
    }

    private static String resolveReviewReason(Properties msgs, ReviewItem item) {
        if (!isBlank(item.getReason())) {
            return item.getReason().trim();
        }
        String code = ReviewDiagnosis.effectiveCode(item);
        return switch (code) {
            case ReviewDiagnosis.TRACKS_MISSING -> msg(msgs, "telegram.notify.review.kind.tracks_missing");
            case ReviewDiagnosis.COVER_MISSING -> msg(msgs, "telegram.notify.review.kind.cover_missing");
            default -> msg(msgs, "telegram.notify.review.kind.album_unresolved");
        };
    }

    private static void appendField(StringBuilder sb, String label, String value) {
        String safeVal = truncatePlain(value, 500);
        sb.append('\n').append("<b>").append(escapeHtml(label)).append(": </b>").append(escapeHtml(safeVal));
    }

    private String summarizeThrowable(Throwable error, String fallbackText) {
        if (error == null) {
            return fallbackText;
        }
        String rawMsg = error.getMessage();
        String type = error.getClass().getSimpleName();
        if (isBlank(rawMsg)) {
            return fallbackText + " (" + type + ")";
        }
        return type + ": " + redactTokens(rawMsg.trim(), currentToken());
    }

    private String currentToken() {
        return config != null ? config.getTelegramBotToken() : "";
    }

    private static void cancelScheduled(PendingAlbumSummary summary) {
        if (summary != null && summary.scheduledFlush != null) {
            summary.scheduledFlush.cancel(false);
            summary.scheduledFlush = null;
        }
    }

    private static JsonObject tryParseJsonObject(String body) {
        if (isBlank(body)) {
            return null;
        }
        try {
            JsonElement elem = JsonParser.parseString(body);
            return elem != null && elem.isJsonObject() ? elem.getAsJsonObject() : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isTelegramOkTrue(JsonObject obj) {
        if (obj == null || !obj.has("ok")) {
            return false;
        }
        JsonElement okElem = obj.get("ok");
        if (okElem == null || !okElem.isJsonPrimitive()) {
            return false;
        }
        JsonPrimitive prim = okElem.getAsJsonPrimitive();
        return prim.isBoolean() && prim.getAsBoolean();
    }

    private static String extractDescription(JsonObject obj, String fallback) {
        if (obj != null && obj.has("description")) {
            JsonElement descElem = obj.get("description");
            if (descElem != null && descElem.isJsonPrimitive() && descElem.getAsJsonPrimitive().isString()) {
                String desc = descElem.getAsString();
                if (!isBlank(desc)) {
                    return desc;
                }
            }
        }
        return fallback;
    }

    private static int extractRetryAfter(JsonObject obj) {
        if (obj == null || !obj.has("parameters") || !obj.get("parameters").isJsonObject()) {
            return 0;
        }
        JsonObject params = obj.getAsJsonObject("parameters");
        JsonElement retryElem = params.get("retry_after");
        if (retryElem != null && retryElem.isJsonPrimitive() && retryElem.getAsJsonPrimitive().isNumber()) {
            try {
                return retryElem.getAsInt();
            } catch (Exception ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** 校验并规范化 Telegram API Base URL（空值回落默认官方地址）。 */
    public static String normalizeAndValidateApiBaseUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return MusicConfig.DEFAULT_TELEGRAM_API_BASE_URL;
        }
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid Telegram API Base URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            throw new IllegalArgumentException("Telegram API Base URL must use http or https");
        }
        if (uri.getHost() == null || uri.getHost().isBlank()) {
            throw new IllegalArgumentException("Telegram API Base URL missing host");
        }
        if (uri.getUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("Telegram API Base URL must not contain credentials, query, or fragment");
        }
        int end = trimmed.length();
        while (end > 0 && trimmed.charAt(end - 1) == '/') {
            end--;
        }
        return trimmed.substring(0, end);
    }

    /** 校验可选群组话题 ID（空值返回 null，非空必须为正整数）。 */
    public static Integer parseMessageThreadId(String rawThreadId) {
        if (rawThreadId == null || rawThreadId.isBlank()) {
            return null;
        }
        try {
            int val = Integer.parseInt(rawThreadId.trim());
            if (val <= 0) {
                throw new IllegalArgumentException("messageThreadId must be positive");
            }
            return val;
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("messageThreadId must be a valid integer");
        }
    }

    /** 检查 Bot Token 基本形态（防止空白符或路径注入字符拼入 URL）。 */
    public static boolean isValidBotTokenFormat(String token) {
        if (token == null || token.isBlank()) {
            return false;
        }
        String trimmed = token.trim();
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (Character.isWhitespace(c) || c == '/' || c == '?' || c == '#' || c == '\\' || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    /** 对日志与错误响应中的 Bot Token 做脱敏替换。 */
    public static String redactTokens(String input, String knownToken) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        String out = BOT_TOKEN_IN_URL_PATTERN.matcher(input).replaceAll("/bot***REDACTED***");
        if (knownToken != null && !knownToken.isBlank()) {
            out = out.replace(knownToken.trim(), "***REDACTED***");
        }
        return out;
    }

    public static String escapeHtml(String input) {
        if (input == null || input.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder(input.length() + 16);
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String truncatePlain(String input, int maxChars) {
        if (input == null) {
            return "";
        }
        if (input.length() <= maxChars) {
            return input;
        }
        return input.substring(0, Math.max(0, maxChars - 1)) + "…";
    }

    static String truncateSafely(String htmlText, int maxChars) {
        if (htmlText == null || htmlText.length() <= maxChars) {
            return htmlText;
        }
        // 按行截断以保证不破坏 <b>...</b> HTML 标签配对
        String[] lines = htmlText.split("\n");
        StringBuilder sb = new StringBuilder();
        for (String line : lines) {
            if (sb.length() + line.length() + 4 > maxChars) {
                if (sb.length() == 0) {
                    String stripped = line.replaceAll("<[^>]+>", "");
                    sb.append(stripped, 0, Math.min(stripped.length(), maxChars - 1)).append("…");
                } else {
                    sb.append("\n…");
                }
                break;
            }
            if (sb.length() > 0) {
                sb.append('\n');
            }
            sb.append(line);
        }
        return sb.toString();
    }

    /** 规范化文件或目录路径键；保留合法路径中的尾部空格，避免不同目录名撞键。 */
    static String normalizePathKey(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return "";
        }
        try {
            return Path.of(rawPath).toAbsolutePath().normalize().toString();
        } catch (Exception e) {
            return rawPath;
        }
    }

    private static String extractLastSegment(String path) {
        if (isBlank(path)) {
            return "";
        }
        try {
            Path p = Path.of(path).getFileName();
            return p != null ? p.toString().trim() : path.trim();
        } catch (Exception e) {
            return path.trim();
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String fallback(String value, String def) {
        return isBlank(value) ? def : value.trim();
    }

    private record DeliveryOutcome(boolean ok, int statusCode, boolean retryable,
                                   int retryAfterSeconds, String errorSummary) { }

    private record QueuedMessage(EventCategory category, String htmlText, int attempt) { }

    private static final class PendingAlbumSummary {
        final String folderPath;
        String albumTitle;
        String albumArtist;
        ArchiveSource source;
        int successCount;
        int failureCount;
        long generation;
        ScheduledFuture<?> scheduledFlush;

        PendingAlbumSummary(String folderPath) {
            this.folderPath = folderPath;
        }

        void merge(String title, String artist, ArchiveSource src, int okDelta, int failDelta) {
            this.generation++;
            if (!isBlank(title)) {
                this.albumTitle = title.trim();
            }
            if (!isBlank(artist)) {
                this.albumArtist = artist.trim();
            }
            if (src != null) {
                this.source = src;
            }
            this.successCount += Math.max(0, okDelta);
            this.failureCount += Math.max(0, failDelta);
        }
    }
}
