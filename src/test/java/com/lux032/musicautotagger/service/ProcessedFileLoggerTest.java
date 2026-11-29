package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.model.ProcessedRecord;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProcessedFileLoggerTest {
    @TempDir
    Path tempDir;

    @Test
    void releaseGroupBackfillPreservesTargetPathColumn() throws Exception {
        Path source = Files.writeString(tempDir.resolve("source.flac"), "audio");
        Path target = Files.createDirectories(tempDir.resolve("output/Artist/Album"))
            .resolve("target.flac");
        Files.writeString(target, "tagged audio");
        Path log = tempDir.resolve("processed.log");
        Files.writeString(log, String.join("|", source.toString(), "recording", "Artist", "Title",
            "Album", "2026-09-20 17:47:30", "", target.toString()) + System.lineSeparator());

        ProcessedFileLogger logger = new ProcessedFileLogger(fileConfig(log, tempDir.resolve("output")), null);
        assertEquals(1, logger.applyReleaseGroupId("Album", "rgid-1"));

        String[] parts = row(log);
        assertEquals(8, parts.length);
        assertEquals("rgid-1", parts[6]);
        assertEquals(target.toString(), parts[7]);
    }

    @Test
    void targetPathNeverReplacesSourceDeduplicationKey() throws Exception {
        Path source = Files.writeString(tempDir.resolve("incoming.flac"), "source bytes");
        Path target = Files.writeString(tempDir.resolve("archived.flac"), "target bytes");
        Path log = tempDir.resolve("processed.log");
        ProcessedFileLogger logger = new ProcessedFileLogger(fileConfig(log, tempDir.resolve("unused")), null);

        logger.markFileAsProcessed(source.toFile(), "recording", "Artist", "Title", "Album",
            null, target.toString());

        String[] parts = row(log);
        assertEquals(source.toFile().getAbsolutePath(), parts[0]);
        assertEquals(target.toFile().getAbsolutePath(), parts[7]);
        assertTrue(logger.isFileProcessed(source.toFile()));
        assertFalse(logger.isFileProcessed(target.toFile()));
    }

    @Test
    void startupDoesNotScanOutputDirectoryToBackfillHistoricalRows() throws Exception {
        Path output = Files.createDirectories(tempDir.resolve("output/Artist/NIGHTBREAK"));
        Files.writeString(output.resolve("01. Mori Calliope - NIGHTBREAK.flac"), "tagged");
        Path source = tempDir.resolve("download/NIGHTBREAK.flac");
        Path log = tempDir.resolve("processed.log");
        String historicalRow = String.join("|", source.toString(), "recording", "Mori Calliope",
            "NIGHTBREAK", "NIGHTBREAK", "2026-09-20 17:47:30", "") + System.lineSeparator();
        Files.writeString(log, historicalRow);

        new ProcessedFileLogger(fileConfig(log, tempDir.resolve("output")), null);

        assertEquals(historicalRow, Files.readString(log));
    }

    @Test
    void recoveryRebaseAndRollbackClearOnlyTargetColumn() throws Exception {
        Path source = Files.writeString(tempDir.resolve("source.flac"), "audio");
        Path workspace = tempDir.resolve("work/Artist/Album/track.flac").toAbsolutePath();
        Path output = tempDir.resolve("output/Artist/Album/track.flac").toAbsolutePath();
        Path log = tempDir.resolve("processed.log");
        ProcessedFileLogger logger = new ProcessedFileLogger(fileConfig(log, tempDir.resolve("unused")), null);
        logger.markFileAsProcessed(source.toFile(), "recording", "Artist", "Title", "Album", null,
            workspace.toString());

        logger.rebaseTargetPaths(tempDir.resolve("work").toString(), tempDir.resolve("output").toString());
        assertEquals(output.toString(), row(log)[7]);
        logger.clearTargetPathsUnder(tempDir.resolve("output").toString());

        String[] parts = row(log);
        assertEquals(source.toFile().getAbsolutePath(), parts[0]);
        assertEquals("", parts[7]);
    }

    @Test
    void markFileAsProcessedPreservesExplicitProcessedTimeInFileAndSqliteModes() throws Exception {
        Path source = Files.writeString(tempDir.resolve("source-time.flac"), "audio");
        Path target = Files.writeString(tempDir.resolve("target-time.flac"), "archived");
        LocalDateTime historicalTime = LocalDateTime.of(2025, 11, 12, 8, 30, 45);

        // File mode
        Path log = tempDir.resolve("processed-time.log");
        ProcessedFileLogger fileLogger = new ProcessedFileLogger(fileConfig(log, tempDir.resolve("out-file")), null);
        fileLogger.markFileAsProcessed(source.toFile(), "UNKNOWN", "fail", "source-time.flac", "Unknown Album");
        fileLogger.markFileAsProcessed(source.toFile(), "ONLINE_SEARCH", "HIMEHINA", "VAMPY", "VAMPY",
            null, target.toString(), historicalTime);
        fileLogger.markFileAsProcessed(source.toFile(), "ONLINE_SEARCH", "HIMEHINA", "VAMPY", "VAMPY",
            null, target.toString(), historicalTime);
        List<ProcessedRecord> fileRecs = fileLogger.loadAllRecords();
        assertEquals(1, fileRecs.size());
        assertEquals("2025-11-12 08:30:45", fileRecs.get(0).processedTime);
        assertEquals(historicalTime, fileLogger.parseProcessedTime(fileRecs.get(0).processedTime));
        assertNull(fileLogger.parseProcessedTime("invalid-time"));

        // SQLite mode (also verifies idempotent UPSERT and missing source file fallback)
        MusicConfig sqliteCfg = sqliteConfig(tempDir.resolve("processed-time.db"), tempDir.resolve("out-db"));
        try (DatabaseService db = new DatabaseService(sqliteCfg)) {
            ProcessedFileLogger dbLogger = new ProcessedFileLogger(sqliteCfg, db);
            dbLogger.markFileAsProcessed(source.toFile(), "UNKNOWN", "fail", "source-time.flac", "Unknown Album");
            dbLogger.markFileAsProcessed(source.toFile(), "ONLINE_SEARCH", "HIMEHINA", "VAMPY", "VAMPY",
                "rg-1", target.toString(), historicalTime);
            dbLogger.markFileAsProcessed(source.toFile(), "ONLINE_SEARCH", "HIMEHINA", "VAMPY", "VAMPY",
                "rg-1", target.toString(), historicalTime);

            List<ProcessedRecord> dbRecs = dbLogger.findRecordsByPaths(List.of(source.toFile().getAbsolutePath()));
            assertEquals(1, dbRecs.size());
            assertEquals("2025-11-12 08:30:45", dbRecs.get(0).processedTime);
            assertEquals(target.toFile().getAbsolutePath(), dbRecs.get(0).targetFilePath);

            // Unmounted/non-existent source file must still persist safely in DB mode AND preserve existing source hash/size on update
            Path offlineExisting = Files.writeString(tempDir.resolve("offline-existing.flac"), "original source content 12345");
            dbLogger.markFileAsProcessed(offlineExisting.toFile(), "UNKNOWN", "fail", "offline-existing.flac", "Unknown Album");
            String origHash;
            long origSize;
            try (var conn = db.getConnection();
                 var ps = conn.prepareStatement("SELECT file_hash, file_size FROM processed_files WHERE file_path = ?")) {
                ps.setString(1, offlineExisting.toFile().getAbsolutePath());
                try (var rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    origHash = rs.getString(1);
                    origSize = rs.getLong(2);
                }
            }
            assertFalse(origHash.isEmpty());
            assertTrue(origSize > 0);
            Files.delete(offlineExisting); // simulate source now offline

            dbLogger.markFileAsProcessed(offlineExisting.toFile(), "ONLINE_SEARCH", "HIMEHINA", "Song", "VAMPY",
                null, target.toString(), historicalTime);
            try (var conn = db.getConnection();
                 var ps = conn.prepareStatement("SELECT file_hash, file_size FROM processed_files WHERE file_path = ?")) {
                ps.setString(1, offlineExisting.toFile().getAbsolutePath());
                try (var rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(origHash, rs.getString(1), "离线更新不得用归档哈希覆写原监控源 file_hash");
                    assertEquals(origSize, rs.getLong(2), "离线更新不得用归档体积覆写原监控源 file_size");
                }
            }

            Path missingSource = tempDir.resolve("offline/missing.flac");
            dbLogger.markFileAsProcessed(missingSource.toFile(), "ONLINE_SEARCH", "HIMEHINA", "Song", "VAMPY",
                null, target.toString(), historicalTime);
            List<ProcessedRecord> offlineRecs = dbLogger.findRecordsByPaths(List.of(missingSource.toFile().getAbsolutePath()));
            assertEquals(1, offlineRecs.size());
            assertEquals(ProcessedRecord.Status.SUCCESS, offlineRecs.get(0).status);
            assertEquals("2025-11-12 08:30:45", offlineRecs.get(0).processedTime);
        }
    }

    @Test
    void mbMissingCreditsPersistenceMigrationAndSyncWorkInFileAndSqliteModes() throws Exception {
        String relId = "44444444-4444-4444-8444-444444444444";
        String rec1 = "77777777-7777-4777-8777-777777777771";
        String rec2 = "77777777-7777-4777-8777-777777777772";
        Path legacyFile = Files.writeString(tempDir.resolve("legacy.flac"), "a");
        Path missingFile = Files.writeString(tempDir.resolve("missing.flac"), "b");
        Path completeFile = Files.writeString(tempDir.resolve("complete.flac"), "c");
        Path migratedTarget = Files.writeString(tempDir.resolve("migrated.flac"), "d");

        // 1. File mode: legacy 8-col line + new 10-col lines + RecordMigration propagation + updateMbMissingCreditsByPaths
        Path log = tempDir.resolve("mb-credits.log");
        Files.writeString(log, String.join("|", legacyFile.toString(), rec1, "Artist", "Legacy Song",
            "Album", "2026-09-20 10:00:00", "rg-1", "") + System.lineSeparator());
        ProcessedFileLogger fileLogger = new ProcessedFileLogger(fileConfig(log, tempDir.resolve("out-f")), null);
        fileLogger.markFileAsProcessed(missingFile.toFile(), rec1, "Artist", "Missing Song", "Album",
            "rg-1", migratedTarget.toString(), relId, "L,A");
        fileLogger.markFileAsProcessed(completeFile.toFile(), rec2, "Artist", "Complete Song", "Album",
            "rg-1", null, relId, "NONE");

        ProcessedRecordQuery onlyMissing = new ProcessedRecordQuery();
        onlyMissing.missingMbCreditsOnly = true;
        ProcessedRecordQuery.Page filePage = fileLogger.queryRecords(onlyMissing);
        assertEquals(1, filePage.total, "历史未检记录与 NONE 均不应命中缺幕后筛选");
        assertEquals("L,A", filePage.items.get(0).mbMissingCredits);
        assertEquals(relId, filePage.items.get(0).mbReleaseId);

        // RecordMigration 必须原样透传 mbReleaseId 与 mbMissingCredits
        assertTrue(fileLogger.applyRecordMigrationsAtomically(List.of(
            new ProcessedFileLogger.RecordMigration(
                migratedTarget.toFile(), rec1, "Artist", "Missing Song", "Album",
                "rg-1", migratedTarget.toString(), null, List.of(missingFile.toString()), List.of(),
                relId, "L,A"))));
        List<ProcessedRecord> migratedRecs = fileLogger.findRecordsByPaths(List.of(migratedTarget.toString()));
        assertEquals(1, migratedRecs.size());
        assertEquals(relId, migratedRecs.get(0).mbReleaseId);
        assertEquals("L,A", migratedRecs.get(0).mbMissingCredits);

        // 同步消除缺失标识
        assertEquals(1, fileLogger.updateMbMissingCreditsByPaths(
            java.util.Map.of(migratedTarget.toString(), "NONE"), relId));
        assertEquals(0, fileLogger.queryRecords(onlyMissing).total);

        // 2. SQLite mode: 启动幂等补列 + 筛选 + RecordMigration 透传 + updateMbMissingCreditsByPaths
        MusicConfig sqliteCfg = sqliteConfig(tempDir.resolve("mb-credits.db"), tempDir.resolve("out-db"));
        try (DatabaseService db = new DatabaseService(sqliteCfg)) {
            ProcessedFileLogger dbLogger = new ProcessedFileLogger(sqliteCfg, db);
            assertTrue(dbLogger.isMbReleaseIdColumnAvailable());
            assertTrue(dbLogger.isMbMissingCreditsColumnAvailable());

            // 历史未检记录（mbMissingCredits=null）
            dbLogger.markFileAsProcessed(legacyFile.toFile(), rec1, "Artist", "Legacy Song", "Album", "rg-1", null);
            dbLogger.markFileAsProcessed(missingFile.toFile(), rec1, "Artist", "Missing Song", "Album",
                "rg-1", migratedTarget.toString(), relId, "A");
            dbLogger.markFileAsProcessed(completeFile.toFile(), rec2, "Artist", "Complete Song", "Album",
                "rg-1", null, relId, "NONE");

            ProcessedRecordQuery.Page dbPage = dbLogger.queryRecords(onlyMissing);
            assertEquals(1, dbPage.total);
            assertEquals("A", dbPage.items.get(0).mbMissingCredits);
            assertEquals(relId, dbPage.items.get(0).mbReleaseId);

            assertTrue(dbLogger.applyRecordMigrationsAtomically(List.of(
                new ProcessedFileLogger.RecordMigration(
                    migratedTarget.toFile(), rec1, "Artist", "Missing Song", "Album",
                    "rg-1", migratedTarget.toString(), null, List.of(missingFile.toString()), List.of(),
                    relId, "A"))));
            List<ProcessedRecord> dbMig = dbLogger.findRecordsByPaths(List.of(migratedTarget.toString()));
            assertEquals(1, dbMig.size());
            assertEquals(relId, dbMig.get(0).mbReleaseId);
            assertEquals("A", dbMig.get(0).mbMissingCredits);

            assertEquals(1, dbLogger.updateMbMissingCreditsByPaths(
                java.util.Map.of(migratedTarget.toString(), "NONE"), relId));
            assertEquals(0, dbLogger.queryRecords(onlyMissing).total);
        }
    }

    @Test
    void acoustIdMissingPersistenceFilterMigrationAndStrictClearWorkInFileAndSqliteModes() throws Exception {
        String relId = "44444444-4444-4444-8444-444444444444";
        String rec1 = "77777777-7777-4777-8777-777777777771";
        String rec2 = "77777777-7777-4777-8777-777777777772";
        String wrongRec = "99999999-9999-4999-8999-999999999999";
        Path fLegacy = Files.writeString(tempDir.resolve("aid-legacy.flac"), "a");
        Path fMiss = Files.writeString(tempDir.resolve("aid-miss.flac"), "b");
        Path fHit = Files.writeString(tempDir.resolve("aid-hit.flac"), "c");
        Path fMigrated = Files.writeString(tempDir.resolve("aid-migrated.flac"), "d");

        ProcessedRecordQuery onlyMissingAid = new ProcessedRecordQuery();
        onlyMissingAid.missingAcoustIdOnly = true;

        // 1. File mode (11-column format)
        Path log = tempDir.resolve("acoustid-missing.log");
        ProcessedFileLogger fileLogger = new ProcessedFileLogger(fileConfig(log, tempDir.resolve("out-aid-f")), null);
        fileLogger.markFileAsProcessed(fLegacy.toFile(), rec1, "Artist", "Legacy", "Album", "rg-1", null, relId, "NONE", null);
        fileLogger.markFileAsProcessed(fMiss.toFile(), rec1, "Artist", "Missed", "Album", "rg-1", fMigrated.toString(), relId, "NONE", Boolean.TRUE);
        fileLogger.markFileAsProcessed(fHit.toFile(), rec2, "Artist", "Hit", "Album", "rg-1", null, relId, "NONE", Boolean.FALSE);

        ProcessedRecordQuery.Page fPage = fileLogger.queryRecords(onlyMissingAid);
        assertEquals(1, fPage.total);
        assertEquals(Boolean.TRUE, fPage.items.get(0).acoustIdMissing);

        // RecordMigration preserves acoustIdMissing
        assertTrue(fileLogger.applyRecordMigrationsAtomically(List.of(
            new ProcessedFileLogger.RecordMigration(
                fMigrated.toFile(), rec1, "Artist", "Missed", "Album",
                "rg-1", fMigrated.toString(), null, List.of(fMiss.toString()), List.of(),
                relId, "NONE", Boolean.TRUE))));
        assertEquals(Boolean.TRUE, fileLogger.findRecordsByPaths(List.of(fMigrated.toString())).get(0).acoustIdMissing);

        // Strict clear rejects wrong recordingId, accepts matching recordingId
        assertEquals(0, fileLogger.updateAcoustIdMissingStrict(
            java.util.Map.of(fMigrated.toString(), Boolean.FALSE),
            java.util.Map.of(fMigrated.toString(), wrongRec)));
        assertEquals(1, fileLogger.queryRecords(onlyMissingAid).total);
        assertEquals(1, fileLogger.updateAcoustIdMissingStrict(
            java.util.Map.of(fMigrated.toString(), Boolean.FALSE),
            java.util.Map.of(fMigrated.toString(), rec1)));
        assertEquals(0, fileLogger.queryRecords(onlyMissingAid).total);
        assertEquals(Boolean.FALSE, fileLogger.findRecordsByPaths(List.of(fMigrated.toString())).get(0).acoustIdMissing);

        // 2. SQLite mode
        MusicConfig sqliteCfg = sqliteConfig(tempDir.resolve("acoustid-missing.db"), tempDir.resolve("out-aid-db"));
        try (DatabaseService db = new DatabaseService(sqliteCfg)) {
            ProcessedFileLogger dbLogger = new ProcessedFileLogger(sqliteCfg, db);
            assertTrue(dbLogger.isAcoustIdMissingColumnAvailable());
            dbLogger.markFileAsProcessed(fLegacy.toFile(), rec1, "Artist", "Legacy", "Album", "rg-1", null, relId, "NONE", null);
            dbLogger.markFileAsProcessed(fMiss.toFile(), rec1, "Artist", "Missed", "Album", "rg-1", fMigrated.toString(), relId, "NONE", Boolean.TRUE);
            dbLogger.markFileAsProcessed(fHit.toFile(), rec2, "Artist", "Hit", "Album", "rg-1", null, relId, "NONE", Boolean.FALSE);

            ProcessedRecordQuery.Page dbPage = dbLogger.queryRecords(onlyMissingAid);
            assertEquals(1, dbPage.total);
            assertEquals(Boolean.TRUE, dbPage.items.get(0).acoustIdMissing);

            assertTrue(dbLogger.applyRecordMigrationsAtomically(List.of(
                new ProcessedFileLogger.RecordMigration(
                    fMigrated.toFile(), rec1, "Artist", "Missed", "Album",
                    "rg-1", fMigrated.toString(), null, List.of(fMiss.toString()), List.of(),
                    relId, "NONE", Boolean.TRUE))));
            assertEquals(Boolean.TRUE, dbLogger.findRecordsByPaths(List.of(fMigrated.toString())).get(0).acoustIdMissing);

            assertEquals(0, dbLogger.updateAcoustIdMissingStrict(
                java.util.Map.of(fMigrated.toString(), Boolean.FALSE),
                java.util.Map.of(fMigrated.toString(), wrongRec)));
            assertEquals(1, dbLogger.updateAcoustIdMissingStrict(
                java.util.Map.of(fMigrated.toString(), Boolean.FALSE),
                java.util.Map.of(fMigrated.toString(), rec1)));
            assertEquals(0, dbLogger.queryRecords(onlyMissingAid).total);
            assertEquals(Boolean.FALSE, dbLogger.findRecordsByPaths(List.of(fMigrated.toString())).get(0).acoustIdMissing);
        }
    }

    private MusicConfig sqliteConfig(Path dbPath, Path output) throws Exception {
        Files.createDirectories(output);
        var ctor = MusicConfig.class.getDeclaredConstructor();
        ctor.setAccessible(true);
        MusicConfig config = ctor.newInstance();
        config.setDbType("sqlite");
        config.setDbSqlitePath(dbPath.toString());
        config.setOutputDirectory(output.toString());
        config.setSupportedFormats(new String[] {"flac", "mp3"});
        return config;
    }

    private String[] row(Path log) throws Exception {
        return Files.readString(log).strip().split("\\|", -1);
    }

    private MusicConfig fileConfig(Path log, Path output) throws Exception {
        Files.createDirectories(output);
        MusicConfig config = MusicConfig.getInstance();
        config.setDbType("file");
        config.setProcessedFileLogPath(log.toString());
        config.setOutputDirectory(output.toString());
        config.setSupportedFormats(new String[] {"flac", "mp3"});
        return config;
    }
}
