package com.lux032.musicautotagger.config;

import com.lux032.musicautotagger.util.I18nUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Constructor;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Properties;

import static org.junit.jupiter.api.Assertions.*;

class TelegramConfigAndI18nTest {

    private static MusicConfig newConfig() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    @Test
    void loadsDefaultsPersistsAndMasksToString(@TempDir Path tempDir) throws Exception {
        MusicConfig def = newConfig();
        assertFalse(def.isTelegramEnabled());
        assertEquals("", def.getTelegramBotToken());
        assertEquals("", def.getTelegramChatId());
        assertEquals("", def.getTelegramMessageThreadId());
        assertEquals(MusicConfig.DEFAULT_TELEGRAM_API_BASE_URL, def.getTelegramApiBaseUrl());
        assertFalse(def.isTelegramDisableNotification());
        assertTrue(def.isTelegramNotifySuccess());
        assertTrue(def.isTelegramNotifyReview());
        assertTrue(def.isTelegramNotifyFailure());
        assertTrue(def.isTelegramNotifyError());

        for (String key : List.of(
            "telegram.enabled", "telegram.botToken", "telegram.chatId",
            "telegram.messageThreadId", "telegram.apiBaseUrl", "telegram.disableNotification",
            "telegram.notify.success", "telegram.notify.review",
            "telegram.notify.failure", "telegram.notify.error"
        )) {
            assertNotNull(ConfigFieldSpec.get(key), "Missing ConfigFieldSpec for " + key);
            assertFalse(ConfigFieldSpec.requiresRestart(key), key + " should support hot reload");
        }

        Path propsFile = tempDir.resolve("config.properties");
        Files.writeString(propsFile, """
            monitor.directory=%s
            monitor.outputDirectory=%s
            telegram.enabled=true
            telegram.botToken=123456:ABCDEF_secret_token
            telegram.chatId=-10099887766
            telegram.messageThreadId=42
            telegram.apiBaseUrl=https://tg-proxy.example.com///
            telegram.disableNotification=true
            telegram.notify.success=false
            telegram.notify.review=true
            telegram.notify.failure=false
            telegram.notify.error=true
            """.formatted(tempDir.resolve("in"), tempDir.resolve("out")));

        MusicConfig loaded = newConfig();
        loaded.loadFromFile(propsFile);
        assertTrue(loaded.isTelegramEnabled());
        assertEquals("123456:ABCDEF_secret_token", loaded.getTelegramBotToken());
        assertEquals("-10099887766", loaded.getTelegramChatId());
        assertEquals("42", loaded.getTelegramMessageThreadId());
        assertEquals("https://tg-proxy.example.com", loaded.getTelegramApiBaseUrl());
        assertTrue(loaded.isTelegramDisableNotification());
        assertFalse(loaded.isTelegramNotifySuccess());
        assertTrue(loaded.isTelegramNotifyReview());
        assertFalse(loaded.isTelegramNotifyFailure());
        assertTrue(loaded.isTelegramNotifyError());

        assertFalse(loaded.toString().contains("ABCDEF_secret_token"));
        assertFalse(loaded.getTelegramSettings().toString().contains("ABCDEF_secret_token"));

        Path savedFile = tempDir.resolve("saved.properties");
        loaded.saveToFile(savedFile);
        MusicConfig reloaded = newConfig();
        reloaded.loadFromFile(savedFile);
        assertEquals(loaded.getTelegramSettings(), reloaded.getTelegramSettings());
    }

    @Test
    void telegramI18nKeysCompleteAndAvoidMusicServerImportWording() {
        Properties zh = I18nUtil.loadMessagesForLanguage("zh_CN");
        Properties en = I18nUtil.loadMessagesForLanguage("en_US");
        assertNotNull(zh);
        assertNotNull(en);

        List<String> keys = List.of(
            "settings.tab.notifications",
            "settings.section.telegram",
            "settings.telegram.desc",
            "settings.telegram.enabled",
            "settings.telegram.botToken",
            "settings.telegram.chatId",
            "settings.telegram.messageThreadId",
            "settings.telegram.apiBaseUrl",
            "settings.telegram.disableNotification",
            "settings.telegram.events.title",
            "settings.telegram.notifySuccess",
            "settings.telegram.notifyReview",
            "settings.telegram.notifyFailure",
            "settings.telegram.notifyError",
            "settings.telegram.test.btn",
            "settings.telegram.test.sending",
            "settings.telegram.test.ok",
            "settings.telegram.test.failed",
            "telegram.notify.prefix",
            "telegram.notify.album.success.title",
            "telegram.notify.track.success.title",
            "telegram.notify.review.title",
            "telegram.notify.failure.title",
            "telegram.notify.error.title",
            "telegram.notify.test.title",
            "telegram.notify.test.body",
            "telegram.notify.field.album",
            "telegram.notify.field.artist",
            "telegram.notify.field.title",
            "telegram.notify.field.tracks",
            "telegram.notify.field.folder",
            "telegram.notify.field.file",
            "telegram.notify.field.source",
            "telegram.notify.field.reason",
            "telegram.notify.field.target",
            "telegram.notify.field.task",
            "telegram.notify.field.error",
            "telegram.notify.tracks.all.ok",
            "telegram.notify.tracks.with.fail",
            "telegram.notify.tracks.count",
            "telegram.notify.source.musicbrainz",
            "telegram.notify.source.synthesized",
            "telegram.notify.source.llm",
            "telegram.notify.source.loose",
            "telegram.notify.review.kind.album_unresolved",
            "telegram.notify.review.kind.tracks_missing",
            "telegram.notify.review.kind.cover_missing",
            "telegram.notify.failure.bucket.partial",
            "telegram.notify.failure.bucket.failed",
            "telegram.notify.error.retry.exhausted",
            "telegram.notify.error.unexpected",
            "telegram.notify.error.thread.faulted",
            "telegram.err.missing.credentials",
            "telegram.err.invalid.api.url",
            "telegram.err.invalid.thread.id"
        );

        for (String key : keys) {
            String z = zh.getProperty(key);
            String e = en.getProperty(key);
            assertNotNull(z, "zh_CN missing key: " + key);
            assertNotNull(e, "en_US missing key: " + key);
            assertFalse(z.isBlank(), "zh_CN blank key: " + key);
            assertFalse(e.isBlank(), "en_US blank key: " + key);
        }

        // 所有标题须带 [MusicAutoTagger] 且不含“入库成功”
        for (String titleKey : List.of(
            "telegram.notify.album.success.title",
            "telegram.notify.track.success.title",
            "telegram.notify.review.title",
            "telegram.notify.failure.title",
            "telegram.notify.error.title",
            "telegram.notify.test.title"
        )) {
            assertTrue(zh.getProperty(titleKey).contains("[MusicAutoTagger]"), titleKey);
            assertTrue(en.getProperty(titleKey).contains("[MusicAutoTagger]"), titleKey);
            assertFalse(zh.getProperty(titleKey).contains("入库成功"), titleKey);
        }

        // 占位符格式化验证
        assertEquals("成功 8 首，失败 2 首",
            I18nUtil.formatMessage(zh.getProperty("telegram.notify.tracks.with.fail"), 8, 2));
        assertEquals("8 succeeded, 2 failed",
            I18nUtil.formatMessage(en.getProperty("telegram.notify.tracks.with.fail"), 8, 2));
    }
}
