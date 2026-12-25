package com.lux032.musicautotagger.util;

import com.lux032.musicautotagger.config.MusicConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.lang.reflect.Constructor;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 覆盖 FileSystemUtils 对分轨 CUE、EAC noncompliant CUE、整轨镜像 CUE、多编码与损坏 CUE 的曲目数可靠性判定。
 */
class CueReliabilityTest {

    @TempDir
    Path monitor;

    private FileSystemUtils utils;

    @BeforeEach
    void setUp() throws Exception {
        Constructor<MusicConfig> ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig config = ctor.newInstance();
        config.setMonitorDirectory(monitor.toString());
        config.setSupportedFormats(new String[]{"mp3", "flac", "m4a", "ogg", "wav"});
        utils = new FileSystemUtils(config);
    }

    private File touchAudio(Path dir, String name) throws Exception {
        Files.createDirectories(dir);
        Path p = dir.resolve(name);
        Files.writeString(p, "dummy-audio");
        return p.toFile();
    }

    @Test
    void cyanripTwoDiscSplitTrackCuesStayReliableAndAllowFastLock() throws Exception {
        Path album = Files.createDirectories(monitor.resolve("だって僕は (完全生産限定盤) [FLAC]"));
        StringBuilder cd1 = new StringBuilder("TITLE \"Disc 1\"\n");
        for (int i = 1; i <= 5; i++) {
            String fileName = String.format("1.%02d - Track %d.flac", i, i);
            touchAudio(album, fileName);
            cd1.append("FILE \"").append(fileName).append("\" WAVE\n")
                .append(String.format("  TRACK %02d AUDIO\n", i))
                .append("    INDEX 01 00:00:00\n");
        }
        StringBuilder cd2 = new StringBuilder("TITLE \"Disc 2\"\n");
        for (int i = 1; i <= 5; i++) {
            String fileName = String.format("2.%02d - Track %d.flac", i, i + 5);
            touchAudio(album, fileName);
            cd2.append("FILE \"").append(fileName).append("\" WAVE\n")
                .append(String.format("  TRACK %02d AUDIO\n", i))
                .append("    INDEX 01 00:00:00\n");
        }
        Files.writeString(album.resolve("CD1.cue"), cd1.toString(), StandardCharsets.UTF_8);
        Files.writeString(album.resolve("CD2.cue"), cd2.toString(), StandardCharsets.UTF_8);

        FileSystemUtils.MusicFileCountResult result =
            utils.inspectMusicFilesInFolder(album.resolve("1.01 - Track 1.flac").toFile());
        assertEquals(10, result.getCount());
        assertTrue(result.isReliable(), "cyanrip 双 CD 分轨 CUE 应判定为曲目数可靠，实际原因: " + result.getReasons());
        assertTrue(result.isSafeForFastLock(), "分轨 CUE 不应禁用第一文件立即锁定");
    }

    @Test
    void eacNoncompliantSplitCueWithIndex00PregapAndDataTrackStaysReliable() throws Exception {
        Path album = Files.createDirectories(monitor.resolve("EACNoncompliant"));
        touchAudio(album, "01 - Opening.flac");
        touchAudio(album, "02 - Ending.flac");
        String cue = """
            REM GENRE Anime
            FILE "01 - Opening.flac" WAVE
              TRACK 01 AUDIO
                TITLE "Opening"
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                TITLE "Ending"
                INDEX 00 03:45:12
            FILE "02 - Ending.flac" WAVE
                INDEX 01 00:00:00
              TRACK 03 MODE1/2352
                INDEX 00 04:10:00
            """;
        Files.writeString(album.resolve("Album.cue"), cue, StandardCharsets.UTF_8);

        FileSystemUtils.MusicFileCountResult result =
            utils.inspectMusicFilesInFolder(album.resolve("01 - Opening.flac").toFile());
        assertEquals(2, result.getCount());
        assertTrue(result.isReliable(), "EAC noncompliant 含 INDEX 00 pregap 与数据轨的分轨 CUE 应判定为可靠: " + result.getReasons());
        assertTrue(result.isSafeForFastLock());
    }

    @Test
    void splitCueReferencingWavMatchesUniqueFlacTracks() throws Exception {
        Path album = Files.createDirectories(monitor.resolve("WavRefToFlac"));
        touchAudio(album, "01 - Song A.flac");
        touchAudio(album, "02 - Song B.flac");
        String cue = """
            FILE "01 - Song A.wav" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            FILE "02 - Song B.wav" WAVE
              TRACK 02 AUDIO
                INDEX 01 00:00:00
            """;
        Files.writeString(album.resolve("Album.cue"), cue, StandardCharsets.UTF_8);

        FileSystemUtils.MusicFileCountResult result =
            utils.inspectMusicFilesInFolder(album.resolve("01 - Song A.flac").toFile());
        assertEquals(2, result.getCount());
        assertTrue(result.isReliable(), "分轨 CUE 引用 .wav 且目录存在唯一同主干 .flac 应判定可靠");
    }

    @Test
    void splitCueWithAmbiguousDuplicateFormatsIsUnreliable() throws Exception {
        Path album = Files.createDirectories(monitor.resolve("DuplicateStem"));
        touchAudio(album, "01 - Song A.flac");
        touchAudio(album, "01 - Song A.mp3");
        touchAudio(album, "02 - Song B.flac");
        String cue = """
            FILE "01 - Song A.wav" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            FILE "02 - Song B.wav" WAVE
              TRACK 02 AUDIO
                INDEX 01 00:00:00
            """;
        Files.writeString(album.resolve("Album.cue"), cue, StandardCharsets.UTF_8);

        FileSystemUtils.MusicFileCountResult result =
            utils.inspectMusicFilesInFolder(album.resolve("01 - Song A.flac").toFile());
        assertFalse(result.isReliable(), "同主干名存在多个重复音频格式时应保守判定为不可靠");
    }

    @Test
    void singleFileImageCueMixedWithSplitTracksRemainsUnreliable() throws Exception {
        Path album = Files.createDirectories(monitor.resolve("MixedImageAndSplit"));
        touchAudio(album, "AlbumImage.flac");
        touchAudio(album, "01.flac");
        touchAudio(album, "02.flac");
        String cue = """
            FILE "AlbumImage.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                INDEX 01 03:20:00
            """;
        Files.writeString(album.resolve("AlbumImage.cue"), cue, StandardCharsets.UTF_8);

        FileSystemUtils.MusicFileCountResult result =
            utils.inspectMusicFilesInFolder(album.resolve("01.flac").toFile());
        assertEquals(3, result.getCount());
        assertFalse(result.isReliable(), "整轨大文件 CUE 与分轨混存必须判定为不可靠");
        assertFalse(result.isSafeForFastLock());
    }

    @Test
    void twoWholeDiscImageCuesCoexistingRemainUnreliable() throws Exception {
        Path album = Files.createDirectories(monitor.resolve("TwoWholeImages"));
        touchAudio(album, "CD1.flac");
        touchAudio(album, "CD2.flac");
        String cd1Cue = """
            FILE "CD1.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                INDEX 01 04:00:00
            """;
        String cd2Cue = """
            FILE "CD2.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                INDEX 01 04:00:00
            """;
        Files.writeString(album.resolve("CD1.cue"), cd1Cue, StandardCharsets.UTF_8);
        Files.writeString(album.resolve("CD2.cue"), cd2Cue, StandardCharsets.UTF_8);

        FileSystemUtils.MusicFileCountResult result =
            utils.inspectMusicFilesInFolder(album.resolve("CD1.flac").toFile());
        assertFalse(result.isReliable(), "双整轨未切分镜像共存必须判定为不可靠");
    }

    @Test
    void utf8BomShiftJisAndGb18030SplitCuesDecodeReliably() throws Exception {
        // 1) UTF-8 with BOM
        Path bomDir = Files.createDirectories(monitor.resolve("Utf8BomAlbum"));
        touchAudio(bomDir, "01 - だって僕は.flac");
        touchAudio(bomDir, "02 - 星空.flac");
        String jpCue = """
            FILE "01 - だって僕は.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            FILE "02 - 星空.flac" WAVE
              TRACK 02 AUDIO
                INDEX 01 00:00:00
            """;
        ByteArrayOutputStream bomOut = new ByteArrayOutputStream();
        bomOut.write(new byte[]{(byte) 0xEF, (byte) 0xBB, (byte) 0xBF});
        bomOut.write(jpCue.getBytes(StandardCharsets.UTF_8));
        Files.write(bomDir.resolve("Album.cue"), bomOut.toByteArray());
        assertTrue(utils.inspectMusicFilesInFolder(bomDir.resolve("01 - だって僕は.flac").toFile()).isReliable(),
            "UTF-8 BOM 分轨 CUE 应可靠");

        // 2) Shift_JIS
        Path sjisDir = Files.createDirectories(monitor.resolve("ShiftJisAlbum"));
        touchAudio(sjisDir, "01 - だって僕は.flac");
        touchAudio(sjisDir, "02 - 星空.flac");
        Files.write(sjisDir.resolve("Album.cue"), jpCue.getBytes(Charset.forName("Shift_JIS")));
        assertTrue(utils.inspectMusicFilesInFolder(sjisDir.resolve("01 - だって僕は.flac").toFile()).isReliable(),
            "Shift_JIS 日文分轨 CUE 应可靠");

        // 3) GB18030
        Path gbDir = Files.createDirectories(monitor.resolve("Gb18030Album"));
        touchAudio(gbDir, "01 - 晴天.flac");
        touchAudio(gbDir, "02 - 七里香.flac");
        String zhCue = """
            FILE "01 - 晴天.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            FILE "02 - 七里香.flac" WAVE
              TRACK 02 AUDIO
                INDEX 01 00:00:00
            """;
        Files.write(gbDir.resolve("Album.cue"), zhCue.getBytes(Charset.forName("GB18030")));
        assertTrue(utils.inspectMusicFilesInFolder(gbDir.resolve("01 - 晴天.flac").toFile()).isReliable(),
            "GB18030 中文分轨 CUE 应可靠");
    }

    @Test
    void corruptedEmptyMissingOrPathEscapingCueSafelyDegradesToUnreliable() throws Exception {
        // 1) 空 CUE
        Path emptyDir = Files.createDirectories(monitor.resolve("EmptyCue"));
        touchAudio(emptyDir, "01.flac");
        touchAudio(emptyDir, "02.flac");
        Files.write(emptyDir.resolve("empty.cue"), new byte[0]);
        assertFalse(utils.inspectMusicFilesInFolder(emptyDir.resolve("01.flac").toFile()).isReliable());

        // 2) 二进制损坏 CUE（含 NUL 字节）
        Path corruptDir = Files.createDirectories(monitor.resolve("CorruptCue"));
        touchAudio(corruptDir, "01.flac");
        touchAudio(corruptDir, "02.flac");
        Files.write(corruptDir.resolve("corrupt.cue"), new byte[]{0x00, (byte) 0xFF, (byte) 0xFE, 0x00, 0x12});
        assertFalse(utils.inspectMusicFilesInFolder(corruptDir.resolve("01.flac").toFile()).isReliable());

        // 3) 引用不存在的文件
        Path missingDir = Files.createDirectories(monitor.resolve("MissingRefCue"));
        touchAudio(missingDir, "01.flac");
        touchAudio(missingDir, "02.flac");
        Files.writeString(missingDir.resolve("broken.cue"), """
            FILE "ghost.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            """, StandardCharsets.UTF_8);
        assertFalse(utils.inspectMusicFilesInFolder(missingDir.resolve("01.flac").toFile()).isReliable());

        // 4) 路径越界引用
        Path escapeDir = Files.createDirectories(monitor.resolve("EscapeCue"));
        touchAudio(monitor, "outside.flac");
        touchAudio(escapeDir, "01.flac");
        touchAudio(escapeDir, "02.flac");
        Files.writeString(escapeDir.resolve("escape.cue"), """
            FILE "../outside.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            """, StandardCharsets.UTF_8);
        assertFalse(utils.inspectMusicFilesInFolder(escapeDir.resolve("01.flac").toFile()).isReliable());
    }

    @Test
    void rejectsOutOfScopeSymlinksAndNonAlbumSubdirsInSnapshotAndCueResolution() throws Exception {
        Path externalDir = Files.createDirectories(monitor.resolveSibling("external-audio-" + System.nanoTime()));
        Path externalAudio1 = touchAudio(externalDir, "ext1.flac").toPath();
        touchAudio(externalDir, "ext2.flac");

        // 1) 越界 CD1 目录软链不得被纳入专辑快照统计
        Path symlinkDirAlbum = Files.createDirectories(monitor.resolve("SymlinkDiscAlbum"));
        touchAudio(symlinkDirAlbum, "01.flac");
        touchAudio(symlinkDirAlbum, "02.flac");
        Files.createSymbolicLink(symlinkDirAlbum.resolve("CD1"), externalDir);
        FileSystemUtils.MusicFileCountResult dirSymRes =
            utils.inspectMusicFilesInFolder(symlinkDirAlbum.resolve("01.flac").toFile());
        assertEquals(2, dirSymRes.getCount(), "越界目录符号链接内的音频不得被计入专辑曲目数");

        // 2) 越界文件软链不得通过 CUE 校验
        Path symlinkFileAlbum = Files.createDirectories(monitor.resolve("SymlinkFileAlbum"));
        touchAudio(symlinkFileAlbum, "01.flac");
        touchAudio(symlinkFileAlbum, "02.flac");
        Files.createSymbolicLink(symlinkFileAlbum.resolve("linked.flac"), externalAudio1);
        Files.writeString(symlinkFileAlbum.resolve("Album.cue"), """
            FILE "01.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            FILE "linked.flac" WAVE
              TRACK 02 AUDIO
                INDEX 01 00:00:00
            """, StandardCharsets.UTF_8);
        assertFalse(utils.inspectMusicFilesInFolder(symlinkFileAlbum.resolve("01.flac").toFile()).isReliable(),
            "指向专辑外部文件的符号链接不得通过 CUE 校验");

        // 3) 非碟片子目录 Extras/ 不属于专辑范围，CUE 引用它应判定不可靠
        Path extrasAlbum = Files.createDirectories(monitor.resolve("ExtrasScopeAlbum"));
        touchAudio(extrasAlbum, "01.flac");
        touchAudio(extrasAlbum, "02.flac");
        touchAudio(extrasAlbum.resolve("Extras"), "bonus.flac");
        Files.writeString(extrasAlbum.resolve("Album.cue"), """
            FILE "01.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            FILE "Extras/bonus.flac" WAVE
              TRACK 02 AUDIO
                INDEX 01 00:00:00
            """, StandardCharsets.UTF_8);
        assertFalse(utils.inspectMusicFilesInFolder(extrasAlbum.resolve("01.flac").toFile()).isReliable(),
            "引用非碟片子目录 Extras/ 内的文件应判定为不可靠");
    }

    @Test
    void countsCueTracksByResolvedPhysicalIdentityAndMatchesCaseInsensitiveSubdir() throws Exception {
        // 1) 同物理文件的不同拼写变体（Album.flac / ./Album.flac / ALBUM.FLAC / Album.wav）必须按物理身份合并计数 -> 不可靠
        for (String[] pair : new String[][]{
            {"Album.flac", "./Album.flac"},
            {"Album.flac", "ALBUM.FLAC"},
            {"Album.flac", "Album.wav"}
        }) {
            Path dir = Files.createDirectories(monitor.resolve("Variant-" + Math.abs((pair[0] + pair[1]).hashCode())));
            touchAudio(dir, "Album.flac");
            touchAudio(dir, "01.flac");
            Files.writeString(dir.resolve("Album.cue"), String.format("""
                FILE "%s" WAVE
                  TRACK 01 AUDIO
                    INDEX 01 00:00:00
                FILE "%s" WAVE
                  TRACK 02 AUDIO
                    INDEX 01 03:30:00
                """, pair[0], pair[1]), StandardCharsets.UTF_8);
            assertFalse(utils.inspectMusicFilesInFolder(dir.resolve("01.flac").toFile()).isReliable(),
                "指向同一物理文件的不同路径变体 " + pair[0] + " / " + pair[1] + " 应合并判定为整轨不可靠");
        }

        // 2) 多碟子目录大小写不敏感匹配：CUE 引用 cd1/01.wav 命中 CD1/01.flac -> 可靠
        Path caseDir = Files.createDirectories(monitor.resolve("CaseSubdirAlbum"));
        touchAudio(caseDir.resolve("CD1"), "01.flac");
        touchAudio(caseDir.resolve("CD1"), "02.flac");
        Files.writeString(caseDir.resolve("Album.cue"), """
            FILE "cd1/01.wav" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            FILE "cd1/02.wav" WAVE
              TRACK 02 AUDIO
                INDEX 01 00:00:00
            """, StandardCharsets.UTF_8);
        FileSystemUtils.MusicFileCountResult caseRes =
            utils.inspectMusicFilesInFolder(caseDir.resolve("CD1/01.flac").toFile());
        assertEquals(2, caseRes.getCount());
        assertTrue(caseRes.isReliable(), "大小写不敏感的子目录分轨引用应判定为可靠: " + caseRes.getReasons());
    }

    @Test
    void rejectsMalformedCueDirectivesAndOversizedCueFile() throws Exception {
        String[] malformedCues = {
            // 非法轨号
            """
            FILE "01.flac" WAVE
              TRACK garbage AUDIO
                INDEX 01 00:00:00
            """,
            // 截断 TRACK 行
            """
            FILE "01.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
              TRACK 02
            """,
            // 缺少时间戳的 INDEX 01
            """
            FILE "01.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01
            """,
            // 同一音轨重复 INDEX 01
            """
            FILE "01.flac" WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
                INDEX 01 01:00:00
            """,
            // 未闭合引号的 FILE 指令
            """
            FILE "01.flac WAVE
              TRACK 01 AUDIO
                INDEX 01 00:00:00
            """
        };
        for (int i = 0; i < malformedCues.length; i++) {
            Path dir = Files.createDirectories(monitor.resolve("MalformedCue-" + i));
            touchAudio(dir, "01.flac");
            touchAudio(dir, "02.flac");
            Files.writeString(dir.resolve("bad.cue"), malformedCues[i], StandardCharsets.UTF_8);
            assertFalse(utils.inspectMusicFilesInFolder(dir.resolve("01.flac").toFile()).isReliable(),
                "畸形 CUE #" + i + " 必须保守降级为不可靠");
        }

        // 超出 2 MiB 上限的超大 CUE 文件应被流式有界读取安全拒绝
        Path hugeDir = Files.createDirectories(monitor.resolve("HugeCue"));
        touchAudio(hugeDir, "01.flac");
        touchAudio(hugeDir, "02.flac");
        StringBuilder huge = new StringBuilder(2 * 1024 * 1024 + 4096);
        huge.append("FILE \"01.flac\" WAVE\n  TRACK 01 AUDIO\n    INDEX 01 00:00:00\n");
        while (huge.length() <= 2 * 1024 * 1024 + 1024) {
            huge.append("REM padding-line-0123456789abcdef0123456789abcdef\n");
        }
        Files.writeString(hugeDir.resolve("huge.cue"), huge.toString(), StandardCharsets.UTF_8);
        assertFalse(utils.inspectMusicFilesInFolder(hugeDir.resolve("01.flac").toFile()).isReliable(),
            "超过 2 MiB 的 CUE 文件应被安全拒绝并判为不可靠");
    }
}
