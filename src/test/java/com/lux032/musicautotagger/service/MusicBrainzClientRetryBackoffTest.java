package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 MusicBrainzClient 在 HTTP 503/429 下的 Retry-After 解析、递增指数退避加正向抖动、
 * MAX_RETRIES=4 重试次数以及重试后限流时间戳刷新行为。
 */
class MusicBrainzClientRetryBackoffTest {

    private static MusicConfig newConfig() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig cfg = ctor.newInstance();
        cfg.setUserAgent("MusicAutoTaggerTest/1.0 (test@example.com)");
        return cfg;
    }

    @Test
    void retryAfterOneSecondUsesExponentialBackoffFloorPlusPositiveJitter() {
        assertEquals(4, MusicBrainzClient.MAX_RETRIES);
        MusicBrainzClient.RetryableHttpException ex503 = new MusicBrainzClient.RetryableHttpException(503, 1000L);

        // 确定性抖动验证：max(1s, 1s/2s/4s/8s) + jitter(250ms)
        assertEquals(1250L, MusicBrainzClient.retryDelayMs(ex503, 1, 250L));
        assertEquals(2250L, MusicBrainzClient.retryDelayMs(ex503, 2, 250L));
        assertEquals(4250L, MusicBrainzClient.retryDelayMs(ex503, 3, 250L));
        assertEquals(8250L, MusicBrainzClient.retryDelayMs(ex503, 4, 250L));

        // 随机抖动必须落在 [base + 100ms, base + 400ms] 且严格递增
        long d1 = MusicBrainzClient.retryDelayMs(ex503, 1);
        long d2 = MusicBrainzClient.retryDelayMs(ex503, 2);
        long d3 = MusicBrainzClient.retryDelayMs(ex503, 3);
        long d4 = MusicBrainzClient.retryDelayMs(ex503, 4);
        assertTrue(d1 >= 1100L && d1 <= 1400L, "attempt 1 应在 [1100, 1400]ms，实际: " + d1);
        assertTrue(d2 >= 2100L && d2 <= 2400L, "attempt 2 应在 [2100, 2400]ms，实际: " + d2);
        assertTrue(d3 >= 4100L && d3 <= 4400L, "attempt 3 应在 [4100, 4400]ms，实际: " + d3);
        assertTrue(d4 >= 8100L && d4 <= 8400L, "attempt 4 应在 [8100, 8400]ms，实际: " + d4);
    }

    @Test
    void longerRetryAfterAndHttpDateAreStrictlyRespectedAndCapped() {
        MusicBrainzClient.RetryableHttpException ex429 = new MusicBrainzClient.RetryableHttpException(429, 15_000L);
        long d1 = MusicBrainzClient.retryDelayMs(ex429, 1);
        long d4 = MusicBrainzClient.retryDelayMs(ex429, 4);
        assertTrue(d1 >= 15_100L && d1 <= 15_400L, "较长 Retry-After 不得被缩短: " + d1);
        assertTrue(d4 >= 15_100L && d4 <= 15_400L, "较长 Retry-After 不得被缩短: " + d4);

        // 超过 60s 的 Retry-After 封顶于 60s
        MusicBrainzClient.RetryableHttpException exHuge = new MusicBrainzClient.RetryableHttpException(503, 120_000L);
        assertEquals(60_000L, MusicBrainzClient.retryDelayMs(exHuge, 1, 300L));

        // 无 Retry-After 的 503/IOException 按 10s/20s/40s/60s 退避并加正向抖动
        IOException ioEx = new IOException("connection reset");
        assertEquals(10_200L, MusicBrainzClient.retryDelayMs(ioEx, 1, 200L));
        assertEquals(20_200L, MusicBrainzClient.retryDelayMs(ioEx, 2, 200L));
        assertEquals(40_200L, MusicBrainzClient.retryDelayMs(ioEx, 3, 200L));
        assertEquals(60_000L, MusicBrainzClient.retryDelayMs(ioEx, 4, 200L));

        // RFC 7231 HTTP-date 解析
        long nowMs = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli();
        String httpDate = DateTimeFormatter.RFC_1123_DATE_TIME
            .format(Instant.ofEpochMilli(nowMs + 25_000L).atOffset(ZoneOffset.UTC));
        assertEquals(25_000L, MusicBrainzClient.parseRetryAfterHeaderValue(httpDate, nowMs));
        assertEquals(5_000L, MusicBrainzClient.parseRetryAfterHeaderValue("5", nowMs));
        assertEquals(-1L, MusicBrainzClient.parseRetryAfterHeaderValue("0", nowMs));
        assertEquals(-1L, MusicBrainzClient.parseRetryAfterHeaderValue("not-a-date", nowMs));
    }

    @Test
    void executeRequestSucceedsOnFourthRetryAfterFour503sAndRefreshesLastRequestTime() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/ws/2/release", exchange -> {
            int n = attempts.incrementAndGet();
            if (n <= 4) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                byte[] body = "{\"error\":\"rate limited\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, body.length);
                exchange.getResponseBody().write(body);
            } else {
                byte[] body = "{\"releases\":[]}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.start();
        try {
            MusicBrainzClient client = new MusicBrainzClient(newConfig());
            List<Long> recordedSleeps = new ArrayList<>();
            client.setRetrySleeperForTesting(recordedSleeps::add);
            client.setRateLimitSleeperForTesting(ms -> {});

            long before = System.currentTimeMillis();
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/ws/2/release?query=test&fmt=json";
            String body = client.executeRequest(url);

            assertEquals("{\"releases\":[]}", body);
            assertEquals(5, attempts.get(), "前 4 次 503 后第 5 次尝试（第 4 次重试）应成功返回");
            assertEquals(4, recordedSleeps.size());
            assertTrue(recordedSleeps.get(0) >= 1100L && recordedSleeps.get(0) <= 1400L);
            assertTrue(recordedSleeps.get(1) >= 2100L && recordedSleeps.get(1) <= 2400L);
            assertTrue(recordedSleeps.get(2) >= 4100L && recordedSleeps.get(2) <= 4400L);
            assertTrue(recordedSleeps.get(3) >= 8100L && recordedSleeps.get(3) <= 8400L);
            assertTrue(client.getLastRequestTimeForTesting() >= before,
                "重试发送请求后必须刷新 lastRequestTime，防止后续请求 0ms 撞上限流");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void executeRequestDoesNotRetry404AndExhaustsAfterMaxRetriesOnPersistent503() throws Exception {
        AtomicInteger hits404 = new AtomicInteger();
        AtomicInteger hits503 = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/not-found", exchange -> {
            hits404.incrementAndGet();
            byte[] body = "{\"error\":\"not found\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(404, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.createContext("/always-503", exchange -> {
            hits503.incrementAndGet();
            exchange.getResponseHeaders().add("Retry-After", "1");
            byte[] body = "{\"error\":\"busy\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(503, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            MusicBrainzClient client = new MusicBrainzClient(newConfig());
            List<Long> sleeps = new ArrayList<>();
            client.setRetrySleeperForTesting(sleeps::add);
            client.setRateLimitSleeperForTesting(ms -> {});
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            assertThrows(MusicBrainzClient.NonRetryableHttpException.class,
                () -> client.executeRequest(base + "/not-found"));
            assertEquals(1, hits404.get(), "404 不可重试，应立即失败");
            assertTrue(sleeps.isEmpty());

            assertThrows(MusicBrainzClient.RetryableHttpException.class,
                () -> client.executeRequest(base + "/always-503"));
            assertEquals(5, hits503.get(), "持续 503 应尝试 1 + MAX_RETRIES(4) = 5 次后抛出");
            assertEquals(4, sleeps.size());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void hugeRetryAfterValuesSaturateSafelyWithoutLongOverflow() {
        long nowMs = Instant.parse("2026-12-25T12:00:00Z").toEpochMilli();
        // 46116860184273879 * 1000 原先会溢出或逼近 Long.MAX_VALUE 导致 base + jitter 变负
        long parsedOverflowTrigger = MusicBrainzClient.parseRetryAfterHeaderValue("46116860184273879", nowMs);
        assertEquals(Long.MAX_VALUE, parsedOverflowTrigger);
        assertEquals(Long.MAX_VALUE,
            MusicBrainzClient.parseRetryAfterHeaderValue(String.valueOf(Long.MAX_VALUE), nowMs));

        MusicBrainzClient.RetryableHttpException exMax = new MusicBrainzClient.RetryableHttpException(503, Long.MAX_VALUE);
        assertEquals(60_000L, MusicBrainzClient.retryDelayMs(exMax, 1, 300L));
        assertEquals(60_000L, MusicBrainzClient.retryDelayMs(exMax, 4, Long.MAX_VALUE));
        long withRandomJitter = MusicBrainzClient.retryDelayMs(exMax, 1);
        assertEquals(60_000L, withRandomJitter, "超大 Retry-After 加随机抖动后必须安全封顶于 60s 而非溢出为负");
    }

    @Test
    void delayedBodyRecordsCompletionAfterConsumptionAndRetryUsesSharedRateLimit() throws Exception {
        java.util.concurrent.atomic.AtomicLong slowBodyDoneAt = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong otherArrivalAt = new java.util.concurrent.atomic.AtomicLong();
        java.util.concurrent.atomic.AtomicLong retrySecondArrivalAt = new java.util.concurrent.atomic.AtomicLong();
        AtomicInteger retryHits = new AtomicInteger();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.setExecutor(java.util.concurrent.Executors.newCachedThreadPool());
        server.createContext("/slow-body", exchange -> {
            byte[] part1 = "{\"ok\":".getBytes(StandardCharsets.UTF_8);
            byte[] part2 = "true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, part1.length + part2.length);
            exchange.getResponseBody().write(part1);
            exchange.getResponseBody().flush();
            try {
                Thread.sleep(450);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
            }
            exchange.getResponseBody().write(part2);
            exchange.getResponseBody().flush();
            slowBodyDoneAt.set(System.currentTimeMillis());
            exchange.close();
        });
        server.createContext("/concurrent-retry", exchange -> {
            int n = retryHits.incrementAndGet();
            if (n == 1) {
                exchange.getResponseHeaders().add("Retry-After", "1");
                byte[] body = "{\"error\":\"503\"}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(503, body.length);
                exchange.getResponseBody().write(body);
            } else {
                retrySecondArrivalAt.set(System.currentTimeMillis());
                byte[] body = "{\"retried\":true}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
            exchange.close();
        });
        server.createContext("/other", exchange -> {
            otherArrivalAt.set(System.currentTimeMillis());
            byte[] body = "{\"other\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();

            // 1) 延迟响应体：完成时间戳必须在响应体完全读取并关闭后写入
            MusicBrainzClient bodyClient = new MusicBrainzClient(newConfig());
            assertEquals("{\"ok\":true}", bodyClient.executeRequest(base + "/slow-body"));
            bodyClient.rateLimit();
            long afterNextGate = System.currentTimeMillis();
            assertTrue(afterNextGate - slowBodyDoneAt.get() >= 900L,
                "后续 rateLimit 必须从响应体消费完成起至少等待 1s，而非从收到响应头算起，实际间隔: "
                    + (afterNextGate - slowBodyDoneAt.get()) + "ms");

            // 2) 并发限流准入：线程 A 在 503 退避期间，线程 B 抢占了限流槽位，线程 A 唤醒后必须经由共享 rateLimit 排队 >=1s
            MusicBrainzClient sharedClient = new MusicBrainzClient(newConfig());
            java.util.concurrent.CountDownLatch retrySleeping = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch otherDone = new java.util.concurrent.CountDownLatch(1);
            sharedClient.setRetrySleeperForTesting(ms -> {
                retrySleeping.countDown();
                // 等线程 B 刚完成 /other 请求后立即唤醒，测试线程 A 重试是否受共享 rateLimit 约束
                otherDone.await(5, java.util.concurrent.TimeUnit.SECONDS);
            });

            java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
            try {
                java.util.concurrent.Future<String> fRetry = pool.submit(() -> {
                    sharedClient.rateLimit();
                    return sharedClient.executeRequest(base + "/concurrent-retry");
                });
                assertTrue(retrySleeping.await(5, java.util.concurrent.TimeUnit.SECONDS));

                // 线程 B 正常获取限流并发送 /other
                sharedClient.rateLimit();
                assertEquals("{\"other\":true}", sharedClient.executeRequest(base + "/other"));
                otherDone.countDown();

                assertEquals("{\"retried\":true}", fRetry.get(10, java.util.concurrent.TimeUnit.SECONDS));
                long gapMs = retrySecondArrivalAt.get() - otherArrivalAt.get();
                assertTrue(gapMs >= 900L,
                    "重试尝试必须经由共享 rateLimit 准入，距并发请求至少间隔 ~1s，实际仅 " + gapMs + "ms");
            } finally {
                pool.shutdownNow();
            }
        } finally {
            server.stop(0);
        }
    }
}
