package com.lux032.musicautotagger.web;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.util.AdminCredentialsStore;
import com.lux032.musicautotagger.util.SetupStateStore;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.DispatcherType;
import org.eclipse.jetty.server.Server;
import org.eclipse.jetty.server.ServerConnector;
import org.eclipse.jetty.servlet.ServletContextHandler;
import org.eclipse.jetty.servlet.ServletHolder;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.net.CookieManager;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class TelegramConfigServletTest {

    private final Gson gson = new Gson();

    private static MusicConfig newConfig(Path tempDir) throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig cfg = ctor.newInstance();
        cfg.setLanguage("zh_CN");
        cfg.setMonitorDirectory(tempDir.resolve("in").toString());
        cfg.setOutputDirectory(tempDir.resolve("out").toString());
        cfg.setLlmProvidersPath(tempDir.resolve("data/llm-providers.json").toString());
        return cfg;
    }

    @Test
    void hotReloadsMasksSecretsValidatesFieldsAndBlocksCrossOriginMaskReuse(@TempDir Path tempDir) throws Exception {
        Path props = tempDir.resolve("config.properties");
        Files.writeString(props, "monitor.directory=" + tempDir.resolve("in") + "\n"
            + "monitor.outputDirectory=" + tempDir.resolve("out") + "\n");
        MusicConfig config = newConfig(tempDir);
        ConfigServlet servlet = new ConfigServlet(config, props);

        // 保存 Telegram 全部配置（热生效，无需重启）
        ConfigServlet.ApplyResult saved = servlet.applyConfigMap(Map.of(
            "telegramEnabled", true,
            "telegramBotToken", "123456:REAL_SECRET_TOKEN",
            "telegramChatId", "-100123456",
            "telegramMessageThreadId", "12",
            "telegramApiBaseUrl", "https://tg-proxy.example.com/",
            "telegramDisableNotification", true,
            "telegramNotifySuccess", true,
            "telegramNotifyReview", false,
            "telegramNotifyFailure", true,
            "telegramNotifyError", false
        ), false, false);
        assertTrue(saved.updated());
        assertFalse(saved.requiresRestart());
        assertTrue(config.isTelegramEnabled());
        assertEquals("123456:REAL_SECRET_TOKEN", config.getTelegramBotToken());
        assertEquals("-100123456", config.getTelegramChatId());
        assertEquals("12", config.getTelegramMessageThreadId());
        assertEquals("https://tg-proxy.example.com", config.getTelegramApiBaseUrl());
        assertTrue(config.isTelegramDisableNotification());
        assertFalse(config.isTelegramNotifyReview());
        assertFalse(config.isTelegramNotifyError());

        // 读取接口掩码保护
        Map<String, Object> snap = servlet.snapshotConfig();
        assertEquals("********", snap.get("telegramBotToken"));
        assertEquals(Boolean.TRUE, snap.get("telegramBotTokenSet"));

        // 沿用掩码但保持同源 URL -> 允许热更新其他开关
        ConfigServlet.ApplyResult maskKeep = servlet.applyConfigMap(Map.of(
            "telegramBotToken", "********",
            "telegramApiBaseUrl", "https://tg-proxy.example.com",
            "telegramNotifyReview", true
        ), false, false);
        assertTrue(maskKeep.updated());
        assertFalse(maskKeep.requiresRestart());
        assertEquals("123456:REAL_SECRET_TOKEN", config.getTelegramBotToken());
        assertTrue(config.isTelegramNotifyReview());

        // 更换为不同域名 URL 且沿用掩码 Token -> 必须拒绝以防密钥外泄
        ConfigServlet.ValidationException crossOrigin = assertThrows(ConfigServlet.ValidationException.class,
            () -> servlet.applyConfigMap(Map.of(
                "telegramBotToken", "********",
                "telegramApiBaseUrl", "https://evil.example.org"
            ), false, false));
        assertEquals("secret.required.on.endpoint.change", crossOrigin.error);

        // 非法 API URL 与非法 Thread ID 拒绝
        assertThrows(ConfigServlet.ValidationException.class,
            () -> servlet.applyConfigMap(Map.of("telegramApiBaseUrl", "ftp://invalid.host"), false, false));
        assertThrows(ConfigServlet.ValidationException.class,
            () -> servlet.applyConfigMap(Map.of("telegramMessageThreadId", "not-a-number"), false, false));
        assertThrows(ConfigServlet.ValidationException.class,
            () -> servlet.applyConfigMap(Map.of("telegramMessageThreadId", "-5"), false, false));

        // 显式清空 Token 与 Thread ID
        servlet.applyConfigMap(Map.of(
            "telegramBotToken", "",
            "telegramMessageThreadId", ""
        ), false, false);
        assertEquals("", config.getTelegramBotToken());
        assertEquals("", config.getTelegramMessageThreadId());
        assertEquals(Boolean.FALSE, servlet.snapshotConfig().get("telegramBotTokenSet"));
    }

    @Test
    void testEndpointEnforcesAuthCsrfCrossOriginAndRedaction(@TempDir Path tempDir) throws Exception {
        List<String> capturedPaths = new CopyOnWriteArrayList<>();
        List<JsonObject> capturedPayloads = new CopyOnWriteArrayList<>();
        HttpServer tgMock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        tgMock.createContext("/", exchange -> {
            capturedPaths.add(exchange.getRequestURI().getPath());
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            capturedPayloads.add(JsonParser.parseString(body).getAsJsonObject());
            byte[] resp = "{\"ok\":true,\"result\":{\"message_id\":9}}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            exchange.getResponseBody().write(resp);
            exchange.close();
        });
        tgMock.start();
        String mockBaseUrl = "http://127.0.0.1:" + tgMock.getAddress().getPort();

        Path props = tempDir.resolve("config.properties");
        Files.writeString(props, "");
        MusicConfig cfg = newConfig(tempDir);
        cfg.updateTelegramSettings(
            true,
            true, "888:SAVED_BOT_SECRET",
            true, "55555",
            true, "",
            true, mockBaseUrl,
            false,
            true, true, true, true
        );

        AdminCredentialsStore adminStore = new AdminCredentialsStore(tempDir.resolve("data/admin.json"));
        adminStore.save(new AdminCredentialsStore.AdminCredentials(
            "admin", org.mindrot.jbcrypt.BCrypt.hashpw("AdminPass123!", org.mindrot.jbcrypt.BCrypt.gensalt()),
            "2026-01-01T00:00:00Z"));
        SetupStateStore stateStore = new SetupStateStore(tempDir.resolve("data/setup-state.json"));
        ConfigServlet configServlet = new ConfigServlet(cfg, props);

        Server server = new Server(0);
        ServletContextHandler ctx = new ServletContextHandler(ServletContextHandler.SESSIONS);
        ctx.addFilter(AuthFilter.class, "/api/*", EnumSet.of(DispatcherType.REQUEST));
        ctx.addServlet(new ServletHolder(new AuthServlet(adminStore, stateStore, cfg, props)), "/api/auth/*");
        ctx.addServlet(new ServletHolder(configServlet), "/api/config");
        ctx.addServlet(new ServletHolder(configServlet), "/api/config/telegram/test");
        server.setHandler(ctx);
        server.start();

        try {
            int port = ((ServerConnector) server.getConnectors()[0]).getLocalPort();
            String serverBase = "http://127.0.0.1:" + port;
            CookieManager cookies = new CookieManager();
            HttpClient http = HttpClient.newBuilder().cookieHandler(cookies).build();

            // 1. 未登录返回 401
            HttpResponse<String> unauth = http.send(HttpRequest.newBuilder()
                .uri(URI.create(serverBase + "/api/config/telegram/test"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(401, unauth.statusCode());

            // 登录获取 CSRF Token
            HttpResponse<String> loginResp = http.send(HttpRequest.newBuilder()
                .uri(URI.create(serverBase + "/api/auth/login"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"username\":\"admin\",\"password\":\"AdminPass123!\"}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, loginResp.statusCode());
            String csrf = JsonParser.parseString(loginResp.body()).getAsJsonObject().get("csrfToken").getAsString();

            // 2. 缺 CSRF 返回 403
            HttpResponse<String> noCsrf = http.send(HttpRequest.newBuilder()
                .uri(URI.create(serverBase + "/api/config/telegram/test"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(403, noCsrf.statusCode());

            // 3. 掩码 Token + 更换不同域名 API URL -> 400 拒绝
            HttpResponse<String> crossOrigin = http.send(HttpRequest.newBuilder()
                .uri(URI.create(serverBase + "/api/config/telegram/test"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-Token", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of(
                    "telegramBotToken", "********",
                    "telegramChatId", "55555",
                    "telegramApiBaseUrl", "https://evil.example.com"
                ))))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, crossOrigin.statusCode());
            assertTrue(crossOrigin.body().contains("secret.required.on.endpoint.change"));
            assertTrue(capturedPaths.isEmpty());

            // 3b. 非法 API URL 与非法 Thread ID 在测试端点同样返回 JSON 400
            HttpResponse<String> badUrl = http.send(HttpRequest.newBuilder()
                .uri(URI.create(serverBase + "/api/config/telegram/test"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-Token", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of(
                    "telegramBotToken", "123:ABC",
                    "telegramChatId", "55555",
                    "telegramApiBaseUrl", "ftp://bad.host"
                ))))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badUrl.statusCode());
            assertTrue(badUrl.body().contains("telegram.err.invalid.api.url"));

            HttpResponse<String> badThread = http.send(HttpRequest.newBuilder()
                .uri(URI.create(serverBase + "/api/config/telegram/test"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-Token", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of(
                    "telegramBotToken", "123:ABC",
                    "telegramChatId", "55555",
                    "telegramApiBaseUrl", mockBaseUrl,
                    "telegramMessageThreadId", "abc"
                ))))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(400, badThread.statusCode());
            assertTrue(badThread.body().contains("telegram.err.invalid.thread.id"));

            // 4. 同源使用掩码 Token 测试发送 -> 200 成功
            HttpResponse<String> okSaved = http.send(HttpRequest.newBuilder()
                .uri(URI.create(serverBase + "/api/config/telegram/test"))
                .header("Content-Type", "application/json")
                .header("X-CSRF-Token", csrf)
                .POST(HttpRequest.BodyPublishers.ofString(gson.toJson(Map.of(
                    "telegramBotToken", "********",
                    "telegramChatId", "55555",
                    "telegramApiBaseUrl", mockBaseUrl,
                    "telegramMessageThreadId", "19",
                    "telegramDisableNotification", true
                ))))
                .build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, okSaved.statusCode());
            JsonObject okJson = JsonParser.parseString(okSaved.body()).getAsJsonObject();
            assertTrue(okJson.get("ok").getAsBoolean());
            assertEquals(1, capturedPaths.size());
            assertEquals("/bot888:SAVED_BOT_SECRET/sendMessage", capturedPaths.get(0));
            assertEquals(19, capturedPayloads.get(0).get("message_thread_id").getAsInt());
            assertTrue(capturedPayloads.get(0).get("disable_notification").getAsBoolean());
            assertTrue(capturedPayloads.get(0).get("text").getAsString().contains("[MusicAutoTagger]"));
        } finally {
            server.stop();
            tgMock.stop(0);
        }
    }
}
