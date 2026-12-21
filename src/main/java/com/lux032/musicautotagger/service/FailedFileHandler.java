package com.lux032.musicautotagger.service;

import lombok.extern.slf4j.Slf4j;
import com.lux032.musicautotagger.config.MusicConfig;
import com.lux032.musicautotagger.service.llm.LlmArtistSplitter;
import com.lux032.musicautotagger.util.ArtistCreditSupport;
import com.lux032.musicautotagger.util.FileNameSanitizer;
import com.lux032.musicautotagger.util.FileSystemUtils;
import com.lux032.musicautotagger.util.I18nUtil;
import com.lux032.musicautotagger.util.TagQualityEvaluator;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 失败文件处理服务
 * 负责处理识别失败的文件和部分识别文件
 */
@Slf4j
public class FailedFileHandler {

    /**
     * 部分识别是失败处置中的一个更具体状态，而不是和 FAILED 并列的第二份副本。
     * STORED/ARCHIVED 表示文件已经有明确去向，调用方不应再复制到失败目录。
     */
    public enum PartialHandlingResult {
        NOT_HANDLED,
        STORED,
        ARCHIVED
    }

    private static final ThreadLocal<Boolean> SUPPRESS_LLM_AUTO_ARCHIVE = new ThreadLocal<>();

    public static AutoCloseable suppressLlmAutoArchive() {
        Boolean previous = SUPPRESS_LLM_AUTO_ARCHIVE.get();
        SUPPRESS_LLM_AUTO_ARCHIVE.set(Boolean.TRUE);
        return () -> {
            if (previous == null) {
                SUPPRESS_LLM_AUTO_ARCHIVE.remove();
            } else {
                SUPPRESS_LLM_AUTO_ARCHIVE.set(previous);
            }
        };
    }

    private final MusicConfig config;
    private final TagWriterService tagWriter;
    private final CoverArtService coverArtService;
    private final ProcessedFileLogger processedLogger;
    private final FileSystemUtils fileSystemUtils;
    private final AudioFormatNormalizer audioFormatNormalizer;
    private final ArtistMatchingService artistMatchingService;
    private final AlbumArtistPolicy albumArtistPolicy;
    private final AutoArchiveRegistry autoArchiveRegistry;
    private final ReidentifyReplacementRegistry replacementRegistry;
    private final RecoveryOriginRegistry originRegistry;
    private final ArchiveDuplicateDetector duplicateDetector;
    private final LlmArtistSplitter artistSplitter;
    private volatile TelegramNotificationService telegramNotificationService;

    public void setTelegramNotificationService(TelegramNotificationService telegramNotificationService) {
        this.telegramNotificationService = telegramNotificationService;
    }
    
    public FailedFileHandler(MusicConfig config, TagWriterService tagWriter,
                             CoverArtService coverArtService, ProcessedFileLogger processedLogger,
                             FileSystemUtils fileSystemUtils) {
        this(config, tagWriter, coverArtService, processedLogger, fileSystemUtils,
            new ArtistMatchingService(config), new LlmArtistSplitter(config));
    }

    FailedFileHandler(MusicConfig config, TagWriterService tagWriter,
                      CoverArtService coverArtService, ProcessedFileLogger processedLogger,
                      FileSystemUtils fileSystemUtils, ArtistMatchingService artistMatchingService,
                      LlmArtistSplitter artistSplitter) {
        this.config = config;
        this.tagWriter = tagWriter;
        this.coverArtService = coverArtService;
        this.processedLogger = processedLogger;
        this.fileSystemUtils = fileSystemUtils;
        this.audioFormatNormalizer = new AudioFormatNormalizer(config);
        this.artistMatchingService = artistMatchingService;
        this.albumArtistPolicy = new AlbumArtistPolicy(config);
        this.autoArchiveRegistry = AutoArchiveRegistry.forReviewQueuePath(config.getReviewQueuePath());
        this.replacementRegistry = ReidentifyReplacementRegistry.forReviewQueuePath(config.getReviewQueuePath());
        this.originRegistry = RecoveryOriginRegistry.forReviewQueuePath(config.getReviewQueuePath());
        this.duplicateDetector = new ArchiveDuplicateDetector(this::isAudioFile);
        this.artistSplitter = artistSplitter;
    }

    private Path monitorRootPath() {
        String dir = config == null ? null : config.getMonitorDirectory();
        return (dir == null || dir.isBlank()) ? null : Path.of(dir.trim());
    }

    /**
     * 处理部分识别的文件(有标签或封面但指纹识别失败)
     * 将文件复制到部分识别目录，保留原始的文件夹结构，并尝试内嵌文件夹封面
     */
    public PartialHandlingResult handlePartialRecognitionFile(File audioFile) {
        return handlePartialRecognitionFile(audioFile, null);
    }

    /**
     * 处理部分识别的文件(有标签或封面但指纹识别失败)
     * 将文件复制到部分识别目录，保留原始的文件夹结构，并尝试内嵌文件夹封面
     */
    public PartialHandlingResult handlePartialRecognitionFile(File audioFile, File processingFile) {
        return handlePartialRecognitionFile(audioFile, processingFile, archived -> { });
    }

    /** @param onArchived LLM 自动归档成功时回调归档后的输出路径 */
    private PartialHandlingResult handlePartialRecognitionFile(File audioFile, File processingFile,
                                                               java.util.function.Consumer<Path> onArchived) {
        if (config.getPartialDirectory() == null || config.getPartialDirectory().isEmpty()) {
            return PartialHandlingResult.NOT_HANDLED; // 未配置部分识别目录，跳过
        }

        try {
            // 检查是否有内嵌封面
            boolean hasEmbeddedCover = tagWriter.hasEmbeddedCover(audioFile);
            
            // 检查文件夹中是否有封面（包含专辑根目录回退）
            byte[] folderCover = findFolderCoverWithAlbumFallback(audioFile);
            boolean hasFolderCover = (folderCover != null && folderCover.length > 0);
            
            // 封面是必需条件：如果既没有内嵌封面也没有文件夹封面，不处理
            if (!hasEmbeddedCover && !hasFolderCover) {
                log.info(I18nUtil.getMessage("main.partial.recognition.no.cover"));
                LogCollector.addLog("INFO", "  " + I18nUtil.getMessage("main.partial.recognition.no.cover"));
                return PartialHandlingResult.NOT_HANDLED;
            }
            
            // 检查是否有部分标签信息
            boolean hasPartialTags = tagWriter.hasPartialTags(audioFile);

            // 阶段八 #23/#24：封面不能单独决定准入。
            // cover.jpg + 「Track 01 / Unknown Artist」的种子非常常见，
            // 放进 partialDirectory 后 Plex 会读出一堆 Unknown Artist，反而污染音乐库。
            if (!isTagsUsableForPartial(Collections.singletonList(audioFile), hasPartialTags, audioFile.getName())) {
                return PartialHandlingResult.NOT_HANDLED;
            }

            log.info("========================================");
            log.info(I18nUtil.getMessage("main.partial.recognition.detected"));
            LogCollector.addLog("INFO", I18nUtil.getMessage("main.partial.recognition.detected") + ": " + audioFile.getName());
            log.info(I18nUtil.getMessage("main.partial.recognition.has.embedded.cover") + ": {}", hasEmbeddedCover);
            log.info(I18nUtil.getMessage("main.partial.recognition.has.folder.cover") + ": {}", hasFolderCover);
            log.info(I18nUtil.getMessage("main.partial.recognition.has.tags") + ": {}", hasPartialTags);
            
            // 获取相对路径
            String relativePath = fileSystemUtils.getRelativePath(audioFile);
            
            // 构建目标文件路径，保留文件夹结构
            File targetFile = new File(config.getPartialDirectory(), relativePath);
            File sourceFile = (processingFile != null && processingFile.exists()) ? processingFile : audioFile;
            if (isFlacFile(sourceFile)) {
                targetFile = withFlacExtension(targetFile);
            }
            
            // 创建目标目录
            if (!targetFile.getParentFile().exists()) {
                targetFile.getParentFile().mkdirs();
            }
            
            // 目标路径已有内容时无法证明它就是本次源文件的有效副本。
            // 不能仅凭同名就吞掉 FAILED 入口，否则历史撞名/旧半成品会被误判为成功存储。
            if (targetFile.exists()) {
                log.warn("部分识别目标已存在，保留失败副本供复核: {}", targetFile.getAbsolutePath());
                LogCollector.addLog("WARN", "部分识别目标已存在，已同时保留失败副本: " + relativePath);
                return PartialHandlingResult.NOT_HANDLED;
            }
            
            // 复制文件到部分识别目录
            log.info(I18nUtil.getMessage("main.partial.recognition.copying") + ": {}", targetFile.getAbsolutePath());
            LogCollector.addLog("INFO", "  -> " + I18nUtil.getMessage("main.partial.recognition.copying") + ": " + relativePath);
            Files.copy(sourceFile.toPath(), targetFile.toPath());
            replacementRegistry.recordAlias(audioFile.toPath(), targetFile.toPath());
            originRegistry.recordFromMonitor(targetFile.toPath(), audioFile.toPath(), monitorRootPath());
            
            // 如果使用了转码文件，尽量保留原始标签
            if (sourceFile != audioFile) {
                com.lux032.musicautotagger.model.MusicMetadata sourceTags = tagWriter.readTags(audioFile);
                if (sourceTags != null) {
                    tagWriter.updateTagsOnExistingFile(targetFile, sourceTags, null);
                }
            }

            // 处理封面：优先文件夹封面，否则使用源文件内嵌封面
            byte[] embeddedCover = null;
            if (!hasFolderCover && hasEmbeddedCover) {
                embeddedCover = coverArtService.extractEmbeddedCover(audioFile);
            }
            byte[] coverToEmbed = hasFolderCover ? folderCover : embeddedCover;
            if (coverToEmbed != null && !tagWriter.hasEmbeddedCover(targetFile)) {
                log.info(I18nUtil.getMessage("main.partial.recognition.embedding.cover"));
                LogCollector.addLog("INFO", "  -> " + I18nUtil.getMessage("main.partial.recognition.embedding.cover"));
                boolean embedSuccess = tagWriter.embedFolderCover(targetFile, coverToEmbed);
                if (embedSuccess) {
                    log.info(I18nUtil.getMessage("main.partial.recognition.embed.success"));
                    LogCollector.addLog("SUCCESS", "  " + I18nUtil.getMessage("main.partial.recognition.embed.success"));
                } else {
                    log.warn(I18nUtil.getMessage("main.partial.recognition.embed.failed"));
                    LogCollector.addLog("WARN", "  " + I18nUtil.getMessage("main.partial.recognition.embed.failed"));
                }
            }

            // LLM 匹配逻辑：如果启用且源文件有艺术家标签，尝试匹配并移动到 outputDirectory
            boolean llmAllowed = config.isEnableLLMMatching() && !Boolean.TRUE.equals(SUPPRESS_LLM_AUTO_ARCHIVE.get());
            Path archivedFile = llmAllowed ? tryLLMMatchAndMove(audioFile, targetFile, true) : null;
            if (archivedFile != null) {
                log.info("LLM 匹配成功，文件已移动到 outputDirectory");
                onArchived.accept(archivedFile);
                return PartialHandlingResult.ARCHIVED;
            }

            log.info(I18nUtil.getMessage("main.partial.recognition.complete") + ": {}", targetFile.getAbsolutePath());
            LogCollector.addLog("SUCCESS", I18nUtil.getMessage("main.partial.recognition.complete") + ": " + relativePath);
            log.info("========================================");
            return PartialHandlingResult.STORED;
            
        } catch (Exception e) {
            log.error(I18nUtil.getMessage("main.partial.recognition.failed") + ": {}", audioFile.getName(), e);
            LogCollector.addLog("WARN", "部分识别副本处理不完整，已同时保留失败副本: " + audioFile.getName());
            return PartialHandlingResult.NOT_HANDLED;
        }
    }
    
    /**
     * 处理部分识别的专辑（整个专辑文件夹）
     * 将整个专辑文件夹复制到部分识别目录，并为每个文件内嵌封面
     */
    public PartialHandlingResult handlePartialRecognitionAlbum(File albumRootDir) {
        return handlePartialRecognitionAlbum(albumRootDir, archived -> { });
    }

    /** @param onArchived LLM 自动归档成功时回调归档后的专辑目录 */
    private PartialHandlingResult handlePartialRecognitionAlbum(File albumRootDir,
                                                                java.util.function.Consumer<Path> onArchived) {
        if (config.getPartialDirectory() == null || config.getPartialDirectory().isEmpty()) {
            return PartialHandlingResult.NOT_HANDLED; // 未配置部分识别目录，跳过
        }
        
        if (albumRootDir == null || !albumRootDir.exists()) {
            return PartialHandlingResult.NOT_HANDLED;
        }

        try {
            // 检查文件夹中是否有封面（优先专辑根目录，必要时回退到子目录）
            byte[] folderCover = coverArtService.findCoverInDirectory(albumRootDir);
            boolean hasFolderCover = (folderCover != null && folderCover.length > 0);
            
            // 收集专辑中的所有音频文件
            List<File> audioFiles = new ArrayList<>();
            fileSystemUtils.collectAudioFilesForMarking(albumRootDir, audioFiles);
            
            if (audioFiles.isEmpty()) {
                return PartialHandlingResult.NOT_HANDLED;
            }
            
            if (folderCover == null || folderCover.length == 0) {
                folderCover = findCoverInAudioParents(audioFiles);
                hasFolderCover = (folderCover != null && folderCover.length > 0);
            }
            
            // 检查是否有任何文件有内嵌封面
            boolean anyHasEmbeddedCover = false;
            for (File audioFile : audioFiles) {
                if (tagWriter.hasEmbeddedCover(audioFile)) {
                    anyHasEmbeddedCover = true;
                    break;
                }
            }
            
            // 封面是必需条件：如果既没有内嵌封面也没有文件夹封面，不处理
            if (!anyHasEmbeddedCover && !hasFolderCover) {
                log.info(I18nUtil.getMessage("main.partial.recognition.no.cover"));
                LogCollector.addLog("INFO", "  " + I18nUtil.getMessage("main.partial.recognition.no.cover"));
                return PartialHandlingResult.NOT_HANDLED;
            }
            
            // 是否有可用标签：不能只看第一个文件（它可能恰好是唯一带标签的那个），
            // 改为「任意一个文件有核心标签」+ 下面的覆盖率判定双重把关
            boolean hasPartialTags = false;
            for (File audioFile : audioFiles) {
                if (tagWriter.hasPartialTags(audioFile)) {
                    hasPartialTags = true;
                    break;
                }
            }

            // 阶段八 #23/#24：封面 + 标签可读性双门槛
            if (!isTagsUsableForPartial(audioFiles, hasPartialTags, albumRootDir.getName())) {
                return PartialHandlingResult.NOT_HANDLED;
            }

            log.info("========================================");
            log.info(I18nUtil.getMessage("main.partial.recognition.album.detected", albumRootDir.getName()));
            LogCollector.addLog("INFO", I18nUtil.getMessage("main.partial.recognition.album.detected", albumRootDir.getName()));
            log.info(I18nUtil.getMessage("main.partial.recognition.has.folder.cover") + ": {}", hasFolderCover);
            log.info(I18nUtil.getMessage("main.partial.recognition.has.tags") + ": {}", hasPartialTags);
            log.info("专辑文件数: {}", audioFiles.size());
            
            // 构建目标文件夹路径
            String folderName = albumRootDir.getName();
            File targetFolder = new File(config.getPartialDirectory(), folderName);

            // 同名目录可能是升级前遗留副本、半成品或另一张撞名专辑。
            // 无法证明内容一致时按不确定状态处理，保留 FAILED 复核入口。
            if (targetFolder.exists()) {
                log.warn("部分识别专辑目标已存在，保留失败副本供复核: {}", targetFolder.getAbsolutePath());
                LogCollector.addLog("WARN", "部分识别专辑目标已存在，已同时保留失败副本: " + folderName);
                return PartialHandlingResult.NOT_HANDLED;
            }
            
            // 复制整个专辑文件夹到部分识别目录
            log.info(I18nUtil.getMessage("main.partial.recognition.copying.album") + ": {}", targetFolder.getAbsolutePath());
            LogCollector.addLog("INFO", "  -> " + I18nUtil.getMessage("main.partial.recognition.copying.album") + ": " + folderName);
            
            Files.createDirectories(targetFolder.toPath().toAbsolutePath().getParent());
            Files.createDirectory(targetFolder.toPath());
            Set<Path> copiedFiles = new HashSet<>();
            int[] counts = fileSystemUtils.copyDirectoryRecursively(albumRootDir.toPath(), targetFolder.toPath(),
                (source, copy) -> copiedFiles.add(source.toAbsolutePath().normalize()));
            int copiedCount = counts[0];
            int skippedCount = counts[1];
            
            log.info("专辑文件夹复制完成: 成功 {} 个文件, 跳过 {} 个", copiedCount, skippedCount);
            int embedSuccessCount = 0;
            int embedSkipCount = 0;
            int embedFailCount = 0;
            int normalizedCount = 0;

            // 遍历源文件并定位目标文件（必要时转码，并恢复标签/封面）
            Path albumRootPath = albumRootDir.toPath();
            java.util.Map<Path, Path> originBatch = new java.util.LinkedHashMap<>();
            for (File audioFile : audioFiles) {
                Path relative = albumRootPath.relativize(audioFile.toPath());
                File targetAudioFile = new File(targetFolder, relative.toString());
                File flacTargetFile = withFlacExtension(targetAudioFile);

                if (!copiedFiles.contains(audioFile.toPath().toAbsolutePath().normalize())) {
                    continue;
                }

                boolean converted = audioFormatNormalizer.normalizeToTargetIfNeeded(audioFile, targetAudioFile);
                if (converted) {
                    normalizedCount++;
                    if (!targetAudioFile.equals(flacTargetFile)) {
                        try {
                            try (var libraryWrite = LibraryWriteGuard.acquire()) {
                                Files.deleteIfExists(targetAudioFile.toPath());
                            }
                        } catch (IOException e) {
                            log.debug("Failed to delete non-flac target file: {} - {}", targetAudioFile.getAbsolutePath(), e.getMessage());
                        }
                        targetAudioFile = flacTargetFile;
                    }
                    com.lux032.musicautotagger.model.MusicMetadata sourceTags = tagWriter.readTags(audioFile);
                    if (sourceTags != null) {
                        tagWriter.updateTagsOnExistingFile(targetAudioFile, sourceTags, null);
                    }
                }

                replacementRegistry.recordAlias(audioFile.toPath(), targetAudioFile.toPath());
                originBatch.put(targetAudioFile.toPath(), audioFile.toPath());

                byte[] coverToEmbed = null;
                if (hasFolderCover) {
                    coverToEmbed = folderCover;
                } else if (tagWriter.hasEmbeddedCover(audioFile)) {
                    coverToEmbed = coverArtService.extractEmbeddedCover(audioFile);
                }

                if (coverToEmbed != null) {
                    if (!tagWriter.hasEmbeddedCover(targetAudioFile)) {
                        boolean embedSuccess = tagWriter.embedFolderCover(targetAudioFile, coverToEmbed);
                        if (embedSuccess) {
                            embedSuccessCount++;
                        } else {
                            embedFailCount++;
                        }
                    } else {
                        embedSkipCount++;
                    }
                }
            }
            originRegistry.recordAllFromMonitor(originBatch, monitorRootPath());

            if (normalizedCount > 0) {
                log.info("部分识别专辑已转码 {} 个文件", normalizedCount);
            }

            if (embedSuccessCount + embedSkipCount + embedFailCount > 0) {
                log.info("封面内嵌完成: 成功 {} 个, 跳过 {} 个(已有封面), 失败 {} 个",
                    embedSuccessCount, embedSkipCount, embedFailCount);
                LogCollector.addLog("SUCCESS", "  " + I18nUtil.getMessage("main.partial.recognition.embed.album.complete", embedSuccessCount, embedSkipCount));
            }

            // LLM 匹配逻辑：如果启用且源文件有艺术家标签，尝试匹配并移动到 outputDirectory
            log.info("LLM 匹配配置检查: enabled={}", config.isEnableLLMMatching());
            boolean llmAllowed = config.isEnableLLMMatching()
                && !Boolean.TRUE.equals(SUPPRESS_LLM_AUTO_ARCHIVE.get());
            Path archivedFolder = llmAllowed && !audioFiles.isEmpty()
                ? tryLLMMatchAndMoveAlbum(audioFiles.get(0), targetFolder, true) : null;
            if (archivedFolder != null) {
                log.info("LLM 匹配成功，专辑已移动到 outputDirectory");
                onArchived.accept(archivedFolder);
                return PartialHandlingResult.ARCHIVED;
            }

            log.info(I18nUtil.getMessage("main.partial.recognition.album.complete") + ": {}", targetFolder.getAbsolutePath());
            LogCollector.addLog("SUCCESS", I18nUtil.getMessage("main.partial.recognition.album.complete") + ": " + folderName);
            log.info("========================================");
            return PartialHandlingResult.STORED;
            
        } catch (Exception e) {
            log.error(I18nUtil.getMessage("main.partial.recognition.album.failed") + ": {}", albumRootDir.getName(), e);
            LogCollector.addLog("WARN", "部分识别专辑处理不完整，已同时保留失败副本: " + albumRootDir.getName());
            return PartialHandlingResult.NOT_HANDLED;
        }
    }

    /**
     * 第 2 筐的标签门槛（阶段八 #23/#24）。
     *
     * #23：{@code hasPartialTags} 原本「算了但没用」（只打了一行日志），现在真正参与决策。
     * #24：在此基础上还要求 Plex 可读（album / 曲目号 / artist 覆盖率）。
     *
     * 可用 {@code file.partial.requireReadableTags=false} 关掉，回到「只看封面」的旧行为。
     *
     * @return true 表示允许进入 partialDirectory
     */
    private boolean isTagsUsableForPartial(List<File> audioFiles, boolean hasPartialTags, String label) {
        if (!config.isPartialRequireReadableTags()) {
            return true;
        }

        if (!hasPartialTags) {
            log.info("部分识别跳过（{}）：有封面但没有任何可用的核心标签（artist / albumArtist / album 均为空或占位值）", label);
            LogCollector.addLog("INFO", "  部分识别跳过：标签均为空或占位值 - " + label);
            return false;
        }

        TagQualityEvaluator.Readiness readiness = TagQualityEvaluator.evaluate(
            audioFiles, tagWriter::readTags, config.getPartialMinTagCoverage());

        if (!readiness.isReadable()) {
            log.info("部分识别跳过（{}）：有封面但标签达不到 Plex 可读标准 -> {}",
                label, readiness.describe());
            LogCollector.addLog("INFO", "  部分识别跳过（标签不足以供 Plex 使用）: " + label
                + " - " + String.join("; ", readiness.getReasons()));
            return false;
        }

        log.info("部分识别标签检查通过（{}）: {}", label, readiness.describe());
        return true;
    }

    private static boolean isFlacFile(File file) {
        return file.getName().toLowerCase(Locale.ROOT).endsWith(".flac");
    }

    private static File withFlacExtension(File file) {
        String name = file.getName();
        int dotIndex = name.lastIndexOf('.');
        String baseName = dotIndex > 0 ? name.substring(0, dotIndex) : name;
        return new File(file.getParentFile(), baseName + ".flac");
    }

    private byte[] findFolderCoverWithAlbumFallback(File audioFile) {
        if (audioFile == null) {
            return null;
        }

        File parentDir = audioFile.getParentFile();
        if (parentDir != null) {
            log.info("部分识别封面检测(同目录): {}", parentDir.getAbsolutePath());
        }
        byte[] cover = coverArtService.findCoverInDirectory(parentDir);
        if (cover != null && cover.length > 0) {
            log.info("部分识别封面命中(同目录)");
            return cover;
        }

        File albumRootDir = fileSystemUtils.getAlbumRootDirectory(audioFile);
        if (albumRootDir == null) {
            return null;
        }

        log.info("部分识别封面检测(专辑根目录): {}", albumRootDir.getAbsolutePath());
        if (parentDir != null && parentDir.equals(albumRootDir)) {
            return null;
        }

        cover = coverArtService.findCoverInDirectory(albumRootDir);
        if (cover != null && cover.length > 0) {
            log.info("部分识别封面命中(专辑根目录)");
        }
        return cover;
    }

    private byte[] findCoverInAudioParents(List<File> audioFiles) {
        if (audioFiles == null || audioFiles.isEmpty()) {
            return null;
        }

        List<String> checked = new ArrayList<>();
        for (File audioFile : audioFiles) {
            if (audioFile == null) {
                continue;
            }
            File parent = audioFile.getParentFile();
            if (parent == null) {
                continue;
            }
            String parentPath = parent.getAbsolutePath();
            if (checked.contains(parentPath)) {
                continue;
            }
            log.info("部分识别封面检测(音轨父目录): {}", parentPath);
            checked.add(parentPath);
            byte[] cover = coverArtService.findCoverInDirectory(parent);
            if (cover != null && cover.length > 0) {
                log.info("部分识别封面命中(音轨父目录)");
                return cover;
            }
        }

        return null;
    }

    /** LLM 艺术家匹配成功移动后的单个文件结果（供恢复服务统一回写处理记录）。 */
    public record MovedArchiveFile(Path partialFile, Path finalFile, String artist, String title, String album) { }

    /**
     * 对部分识别目录中的现有文件/文件夹手动执行一次 LLM 艺术家辅助匹配。
     * 与自动流程共用同一套封闭候选匹配逻辑，不允许模型自由编造艺术家目录。
     */
    public boolean retryPartialWithLlm(File partialItem) {
        return !retryPartialWithLlmDetailed(partialItem).isEmpty();
    }

    /**
     * 对部分识别目录中的现有文件/文件夹手动执行 LLM 艺术家辅助匹配，返回移动后的逐曲路径与元数据映射。
     */
    public List<MovedArchiveFile> retryPartialWithLlmDetailed(File partialItem) {
        if (partialItem == null || !partialItem.exists()) {
            return List.of();
        }
        if (partialItem.isFile()) {
            Path partialPath = partialItem.toPath().toAbsolutePath().normalize();
            Path finalFile = tryLLMMatchAndMove(partialItem, partialItem, false);
            if (finalFile == null) {
                return List.of();
            }
            return List.of(buildMovedArchiveFile(partialPath, finalFile.toAbsolutePath().normalize(),
                finalFile.getParent() != null && finalFile.getParent().getParent() != null
                    ? finalFile.getParent().getParent().getFileName().toString() : "Unknown Artist",
                finalFile.getParent() != null ? finalFile.getParent().getFileName().toString() : "Unknown Album"));
        }
        List<File> audioFiles = new ArrayList<>();
        collectAudioFiles(partialItem, audioFiles);
        if (audioFiles.isEmpty()) {
            return List.of();
        }
        Path partialRoot = partialItem.toPath().toAbsolutePath().normalize();
        List<Path> relativePaths = audioFiles.stream()
            .map(f -> partialRoot.relativize(f.toPath().toAbsolutePath().normalize()))
            .sorted()
            .toList();
        Path finalFolder = tryLLMMatchAndMoveAlbum(audioFiles.get(0), partialItem, false);
        if (finalFolder == null) {
            return List.of();
        }
        Path normalizedFinalFolder = finalFolder.toAbsolutePath().normalize();
        String fallbackArtist = normalizedFinalFolder.getParent() != null && normalizedFinalFolder.getParent().getFileName() != null
            ? normalizedFinalFolder.getParent().getFileName().toString() : "Unknown Artist";
        String fallbackAlbum = normalizedFinalFolder.getFileName() != null
            ? normalizedFinalFolder.getFileName().toString() : "Unknown Album";
        List<MovedArchiveFile> moved = new ArrayList<>(relativePaths.size());
        for (Path rel : relativePaths) {
            Path origPartial = partialRoot.resolve(rel).toAbsolutePath().normalize();
            Path movedFile = normalizedFinalFolder.resolve(rel).toAbsolutePath().normalize();
            if (!Files.isRegularFile(movedFile)) {
                continue;
            }
            moved.add(buildMovedArchiveFile(origPartial, movedFile, fallbackArtist, fallbackAlbum));
        }
        return moved;
    }

    private MovedArchiveFile buildMovedArchiveFile(Path partialFile, Path finalFile,
                                                   String fallbackArtist, String fallbackAlbum) {
        com.lux032.musicautotagger.model.MusicMetadata md = null;
        try {
            if (tagWriter != null && Files.isRegularFile(finalFile)) {
                md = tagWriter.readTags(finalFile.toFile());
            }
        } catch (Exception e) {
            log.debug("读取 LLM 移动后文件标签失败: {} - {}", finalFile, e.getMessage());
        }
        String artist = firstNonBlank(
            md == null ? null : md.getArtist(),
            md == null ? null : md.getAlbumArtist(),
            fallbackArtist,
            "Unknown Artist");
        String title = firstNonBlank(
            md == null ? null : md.getTitle(),
            finalFile.getFileName() != null ? finalFile.getFileName().toString() : "Unknown Title");
        String album = firstNonBlank(
            md == null ? null : md.getAlbum(),
            fallbackAlbum,
            "Unknown Album");
        return new MovedArchiveFile(partialFile, finalFile, artist, title, album);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v.trim();
            }
        }
        return "";
    }

    /** @return 归档后的文件路径；未匹配或无法安全归档时返回 null，文件保持原位 */
    private Path tryLLMMatchAndMove(File sourceFile, File partialFile, boolean isAutoArchive) {
        try {
            if (isAutoArchive) {
                Path existingArchive = findLiveReplacementArchive(List.of(sourceFile, partialFile));
                if (existingArchive != null) {
                    log.warn("源文件已有历史归档，跳过 LLM 自动归档以免重复入库: {} (现有归档: {})",
                        sourceFile.getName(), existingArchive);
                    LogCollector.addLog("WARN", "已有历史归档，跳过 LLM 自动归档以免重复入库: " + sourceFile.getName());
                    return null;
                }
            }

            // 读取源文件的艺术家标签
            com.lux032.musicautotagger.model.MusicMetadata metadata = tagWriter.readTags(sourceFile);
            if ((metadata == null || metadata.getArtist() == null || metadata.getArtist().trim().isEmpty())
                && partialFile != null && !partialFile.equals(sourceFile)) {
                metadata = tagWriter.readTags(partialFile);
            }
            if (metadata == null || metadata.getArtist() == null || metadata.getArtist().trim().isEmpty()) {
                log.debug("源文件没有艺术家标签，跳过 LLM 匹配");
                return null;
            }

            String sourceArtist = metadata.getArtist().trim();
            log.info("检测到源文件艺术家标签: {}", sourceArtist);
            List<String> trackArtists = resolveTrackArtists(metadata);
            boolean multiple = trackArtists.size() > 1;

            String folderArtist;
            List<String> albumArtists;
            if (multiple) {
                folderArtist = albumArtistPolicy.shouldCollapse() ? AlbumArtistPolicy.VARIOUS_ARTISTS : sourceArtist;
                albumArtists = albumArtistPolicy.shouldCollapse() ? null : trackArtists;
                log.info("检测到单文件多艺术家，保留结构化署名: {} -> {}", folderArtist, albumArtists);
            } else {
                String singleArtist = trackArtists.isEmpty() ? sourceArtist : trackArtists.get(0);
                // 调用 LLM 匹配
                ArtistMatchingService.MatchResult matchResult = artistMatchingService.matchArtist(singleArtist);
                if (matchResult == null) {
                    log.info("LLM 未找到匹配的艺术家");
                    return null;
                }
                folderArtist = matchResult.getMatchedArtist();
                albumArtists = List.of(folderArtist);
                log.info("LLM 匹配到艺术家: {}", folderArtist);
            }

            // 构建目标路径：outputDirectory/艺术家/专辑/文件
            // 专辑名直接来自文件自带标签,可能含路径分隔符或超长,必须清洗后才能当目录名
            String albumName = FileNameSanitizer.sanitize(metadata.getAlbum(), "Unknown Album");

            File artistDir = new File(config.getOutputDirectory(), FileNameSanitizer.sanitize(folderArtist));
            File albumDir = new File(artistDir, albumName);
            File finalFile = new File(albumDir, partialFile.getName());

            // 同名文件可能是另一首歌或用户整理过的版本，自动流程不能覆盖它。
            if (finalFile.exists()) {
                log.warn("LLM 匹配目标文件已存在，放弃自动归档以免覆盖: {}", finalFile.getAbsolutePath());
                LogCollector.addLog("WARN", "LLM 匹配目标已存在，未自动归档: " + folderArtist + "/" + albumName
                    + "/" + partialFile.getName());
                return null;
            }
            List<Path> excluded = isAutoArchive ? List.of() : collectReplacementTargets(List.of(sourceFile, partialFile));
            List<ArchiveDuplicateDetector.DuplicateGroup> duplicates =
                findDuplicateAudioInArtistDir(List.of(partialFile.toPath()), artistDir, excluded);
            if (!duplicates.isEmpty()) {
                String existing = formatDuplicatePaths(duplicates);
                log.warn("LLM 匹配目标艺术家目录内已存在相同音频，放弃自动归档以免重复入库: {} -> {}",
                    folderArtist, existing);
                LogCollector.addLog("WARN", "目标艺术家目录已有相同音频，未自动归档: " + folderArtist + "/" + albumName
                    + " (已存在: " + existing + ")");
                return null;
            }
            albumDir.mkdirs();

            // 移动文件（不覆盖）并同步写入结构化艺术家标签
            try (var libraryWrite = LibraryWriteGuard.acquire()) {
                Files.move(partialFile.toPath(), finalFile.toPath());
                if (multiple) {
                    ArtistCreditSupport.applyTrackArtistCredit(metadata, sourceArtist, trackArtists);
                    ArtistCreditSupport.applyAlbumArtistCredit(metadata, folderArtist, albumArtists, albumArtistPolicy);
                } else {
                    ArtistCreditSupport.applyTrackArtistCredit(metadata, folderArtist, List.of(folderArtist));
                    ArtistCreditSupport.applyAlbumArtistCredit(metadata, folderArtist, List.of(folderArtist), albumArtistPolicy);
                }
                tagWriter.updateTagsOnExistingFile(finalFile, metadata, null);
            }
            log.info("文件已移动到: {}", finalFile.getAbsolutePath());
            LogCollector.addLog("SUCCESS", "LLM 匹配成功，文件移动到: " + folderArtist + "/" + albumName);

            return finalFile.toPath();
        } catch (Exception e) {
            log.error("LLM 匹配处理失败: {}", e.getMessage(), e);
            return null;
        }
    }

    /**
     * 尝试使用 LLM 匹配艺术家并移动整个专辑到 outputDirectory
     * @return 归档后的专辑目录路径；未匹配或存在重复归档风险时返回 null
     */
    private Path tryLLMMatchAndMoveAlbum(File sourceFile, File partialFolder, boolean isAutoArchive) {
        try {
            // 收集专辑中所有音频文件
            List<File> audioFiles = new ArrayList<>();
            collectAudioFiles(partialFolder, audioFiles);

            if (audioFiles.isEmpty()) {
                return null;
            }

            if (isAutoArchive) {
                List<File> checkFiles = new ArrayList<>(audioFiles.size() + 1);
                if (sourceFile != null) {
                    checkFiles.add(sourceFile);
                }
                checkFiles.addAll(audioFiles);
                Path existingArchive = findLiveReplacementArchive(checkFiles);
                if (existingArchive != null) {
                    log.warn("专辑已有历史归档，跳过 LLM 自动归档以免制造重复副本: {} (现有归档: {})",
                        partialFolder.getName(), existingArchive);
                    LogCollector.addLog("WARN", "专辑已有历史归档，跳过 LLM 自动归档以免重复入库: " + partialFolder.getName());
                    return null;
                }
            }

            // 检查是否有多个不同的艺术家
            ArtistSummary artistSummary = summarizeArtists(audioFiles);

            if (artistSummary == null) {
                // 没有艺术家标签，跳过
                log.debug("源文件没有艺术家标签，跳过 LLM 匹配");
                return null;
            }

            String matchedArtist;
            if (artistSummary.multiple()) {
                matchedArtist = artistSummary.albumArtist();
                log.info("检测到多艺术家专辑，专辑艺术家使用: {}", matchedArtist);
            } else {
                // 单一艺术家，进行 LLM 匹配
                log.info("检测到源文件艺术家标签: {}", artistSummary.albumArtist());
                ArtistMatchingService.MatchResult matchResult = artistMatchingService.matchArtist(artistSummary.albumArtist());
                if (matchResult == null) {
                    log.info("LLM 未找到匹配的艺术家");
                    return null;
                }
                matchedArtist = matchResult.getMatchedArtist();
                log.info("LLM 匹配到艺术家: {}", matchedArtist);
            }

            com.lux032.musicautotagger.model.MusicMetadata metadata = tagWriter.readTags(sourceFile);
            // 专辑名直接来自文件自带标签,可能含路径分隔符或超长,必须清洗后才能当目录名
            String albumName = FileNameSanitizer.sanitize(metadata.getAlbum(), "Unknown Album");

            File artistDir = new File(config.getOutputDirectory(), FileNameSanitizer.sanitize(matchedArtist));
            File finalFolder = new File(artistDir, albumName);

            // 已存在的同名专辑目录可能是另一个版本或用户整理过的内容。
            // 以前会直接把文件合并/覆盖进去，这里改为放弃自动归档，留给人工恢复处理。
            if (finalFolder.exists()) {
                log.warn("LLM 匹配目标专辑目录已存在，放弃自动归档以免合并: {}", finalFolder.getAbsolutePath());
                LogCollector.addLog("WARN", "LLM 匹配目标目录已存在，未自动归档: " + matchedArtist + "/" + albumName);
                return null;
            }

            // 即使目录名不同（例如已存在带版本后缀的 "VAMPY (Japanese digital EP)"），
            // 只要同一艺术家目录下已有相同 FLAC 音频 MD5，也必须放弃自动归档，避免制造两份副本。
            List<Path> incomingPaths = audioFiles.stream().map(File::toPath).toList();
            List<Path> excluded = isAutoArchive ? List.of() : collectReplacementTargets(audioFiles);
            List<ArchiveDuplicateDetector.DuplicateGroup> duplicates =
                findDuplicateAudioInArtistDir(incomingPaths, artistDir, excluded);
            if (!duplicates.isEmpty()) {
                String existing = formatDuplicatePaths(duplicates);
                log.warn("LLM 匹配目标艺术家目录内已存在相同音频，放弃自动归档以免重复入库: {} -> {}",
                    matchedArtist, existing);
                LogCollector.addLog("WARN", "目标艺术家目录已有相同音频，未自动归档: " + matchedArtist + "/" + albumName
                    + " (已存在: " + existing + ")");
                return null;
            }

            // 复制整个文件夹；有文件没复制成功时撤销，避免留下半张专辑后又删掉部分识别副本
            int[] counts = fileSystemUtils.copyDirectoryRecursively(partialFolder.toPath(), finalFolder.toPath());
            if (counts[1] > 0) {
                log.warn("LLM 归档复制不完整（失败 {} 个），已撤销: {}", counts[1], finalFolder.getAbsolutePath());
                deleteDirectory(finalFolder);
                return null;
            }

            // 更新标签
            if (artistSummary.multiple()) {
                // 多艺术家：补全逐曲结构化 ARTISTS，并按策略写 ALBUM_ARTIST / ALBUM_ARTISTS。
                updateMultiArtistTagsInFolder(finalFolder, matchedArtist, artistSummary.albumArtists());
            } else {
                // 单艺术家：规范化所有文件的艺术家与专辑艺术家标签
                updateArtistTagsInFolder(finalFolder, matchedArtist);
            }

            // 删除 partialDirectory 中的文件夹
            deleteDirectory(partialFolder);

            log.info("专辑已移动到: {}", finalFolder.getAbsolutePath());
            LogCollector.addLog("SUCCESS", "LLM 匹配成功，专辑移动到: " + matchedArtist + "/" + albumName);

            return finalFolder.toPath();
        } catch (Exception e) {
            log.error("LLM 匹配处理失败: {}", e.getMessage(), e);
            return null;
        }
    }

    /** 检查输入文件是否已登记待替换的既有输出归档，防止自动 LLM 匹配在原归档旁再写一份未补全副本。 */
    private Path findLiveReplacementArchive(java.util.Collection<File> candidateFiles) {
        List<Path> targets = collectReplacementTargets(candidateFiles);
        return targets.isEmpty() ? null : targets.get(0);
    }

    private List<Path> collectReplacementTargets(java.util.Collection<File> candidateFiles) {
        if (replacementRegistry == null || candidateFiles == null || candidateFiles.isEmpty()) {
            return List.of();
        }
        String outDir = config == null ? null : config.getOutputDirectory();
        if (outDir == null || outDir.isBlank()) {
            return List.of();
        }
        Path outputRoot = Path.of(outDir.trim()).toAbsolutePath().normalize();
        java.util.LinkedHashSet<Path> liveTargets = new java.util.LinkedHashSet<>();
        for (File f : candidateFiles) {
            if (f == null) continue;
            replacementRegistry.findOldTarget(f).ifPresent(target -> {
                Path norm = target.toAbsolutePath().normalize();
                if (norm.startsWith(outputRoot) && !norm.equals(outputRoot) && Files.isRegularFile(norm)) {
                    liveTargets.add(norm);
                }
            });
        }
        return List.copyOf(liveTargets);
    }

    private List<ArchiveDuplicateDetector.DuplicateGroup> findDuplicateAudioInArtistDir(
            java.util.Collection<Path> incomingAudio, File artistDir, java.util.Collection<Path> excluded) {
        if (duplicateDetector == null || incomingAudio == null || incomingAudio.isEmpty()
                || artistDir == null || !artistDir.isDirectory()) {
            return List.of();
        }
        String outDir = config == null ? null : config.getOutputDirectory();
        if (outDir == null || outDir.isBlank()) {
            return List.of();
        }
        return duplicateDetector.find(incomingAudio, Path.of(outDir.trim()), List.of(artistDir.toPath()), excluded);
    }

    private String formatDuplicatePaths(List<ArchiveDuplicateDetector.DuplicateGroup> duplicates) {
        String outDir = config == null ? null : config.getOutputDirectory();
        Path outputRoot = (outDir == null || outDir.isBlank()) ? null : Path.of(outDir.trim()).toAbsolutePath().normalize();
        return duplicates.stream()
            .map(d -> {
                if (outputRoot != null) {
                    try {
                        return outputRoot.relativize(d.path().toAbsolutePath().normalize()).toString();
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                return d.path().toString();
            })
            .collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * 自动归档后仍保留了 FAILED 复核副本时，记下它们的对应关系。
     * 之后人工恢复成功会替换这份自动归档，而不是在音乐库里再放一份。
     */
    private void recordAutoArchiveLink(String failedRelativePath, Path archivedPath) {
        try {
            List<String> audio = new ArrayList<>();
            if (Files.isDirectory(archivedPath)) {
                List<File> files = new ArrayList<>();
                collectAudioFiles(archivedPath.toFile(), files);
                for (File file : files) {
                    audio.add(archivedPath.relativize(file.toPath()).toString());
                }
            } else {
                audio.add(archivedPath.getFileName().toString());
            }
            autoArchiveRegistry.record(failedRelativePath, archivedPath, audio);
            log.info("已记录自动归档与失败副本的对应关系: {} -> {}", failedRelativePath, archivedPath);
        } catch (Exception e) {
            log.warn("记录自动归档对应关系失败: {} - {}", failedRelativePath, e.getMessage());
        }
    }

    void deleteDirectory(File dir) {
        if (dir == null) {
            return;
        }
        Path root = dir.toPath();
        if (!Files.exists(root, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        try {
            if (Files.isSymbolicLink(root)) {
                Files.deleteIfExists(root);
                return;
            }
            // Files.walkFileTree 默认不跟随符号链接：符号链接仅删除自身，绝不越界删除目标目录
            Files.walkFileTree(root, new java.nio.file.SimpleFileVisitor<Path>() {
                @Override
                public java.nio.file.FileVisitResult visitFile(Path file, java.nio.file.attribute.BasicFileAttributes attrs)
                        throws IOException {
                    Files.deleteIfExists(file);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }

                @Override
                public java.nio.file.FileVisitResult postVisitDirectory(Path directory, IOException exc)
                        throws IOException {
                    Files.deleteIfExists(directory);
                    return java.nio.file.FileVisitResult.CONTINUE;
                }
            });
        } catch (IOException e) {
            log.warn("删除目录失败: {} - {}", dir.getAbsolutePath(), e.getMessage());
        }
    }

    /** 汇总专辑中的逐曲艺术家（必要时做 LLM 语义拆分），并按配置生成专辑艺术家。 */
    private ArtistSummary summarizeArtists(List<File> audioFiles) {
        java.util.LinkedHashSet<String> individualArtists = new java.util.LinkedHashSet<>();
        java.util.LinkedHashSet<String> displayArtists = new java.util.LinkedHashSet<>();
        for (File file : audioFiles) {
            try {
                com.lux032.musicautotagger.model.MusicMetadata metadata = tagWriter.readTags(file);
                if (metadata != null && metadata.getArtist() != null && !metadata.getArtist().trim().isEmpty()) {
                    displayArtists.add(metadata.getArtist().trim());
                    List<String> resolved = resolveTrackArtists(metadata);
                    if (!resolved.isEmpty()) {
                        individualArtists.addAll(resolved);
                    } else {
                        individualArtists.add(metadata.getArtist().trim());
                    }
                }
            } catch (Exception e) {
                log.debug("读取标签失败: {}", file.getName());
            }
        }
        if (displayArtists.isEmpty()) return null;
        boolean multiple = individualArtists.size() > 1 || displayArtists.size() > 1;
        if (!multiple) {
            String single = !individualArtists.isEmpty()
                ? individualArtists.iterator().next() : displayArtists.iterator().next();
            return new ArtistSummary(single, List.of(single), false);
        }
        if (displayArtists.size() == 1 && !albumArtistPolicy.shouldCollapse()) {
            String display = displayArtists.iterator().next();
            List<String> list = individualArtists.isEmpty()
                || (individualArtists.size() == 1 && ArtistCreditSupport.looksComposite(display))
                ? null : List.copyOf(individualArtists);
            return new ArtistSummary(display, list, true);
        }
        List<String> basis = !individualArtists.isEmpty()
            ? new ArrayList<>(individualArtists) : new ArrayList<>(displayArtists);
        String albumArtist = albumArtistPolicy.collapseOrJoin(basis, true);
        List<String> albumArtists = (!albumArtistPolicy.shouldCollapse() && !individualArtists.isEmpty()
            && !(individualArtists.size() == 1 && ArtistCreditSupport.looksComposite(albumArtist)))
            ? List.copyOf(individualArtists) : null;
        return new ArtistSummary(albumArtist, albumArtists, true);
    }

    private List<String> resolveTrackArtists(com.lux032.musicautotagger.model.MusicMetadata metadata) {
        if (metadata == null || metadata.getArtist() == null || metadata.getArtist().isBlank()) {
            return List.of();
        }
        if (metadata.getArtists() != null && !metadata.getArtists().isEmpty()) {
            return ArtistCreditSupport.cleanNames(metadata.getArtists());
        }
        if (artistSplitter != null) {
            LlmArtistSplitter.SplitResult split = artistSplitter.split(metadata.getArtist());
            if (split.hasStructuredArtists()) {
                return split.artists();
            }
        }
        return ArtistCreditSupport.looksComposite(metadata.getArtist())
            ? List.of() : List.of(metadata.getArtist().trim());
    }

    private record ArtistSummary(String albumArtist, List<String> albumArtists, boolean multiple) { }

    /**
     * 递归收集文件夹中的所有音频文件
     */
    private void collectAudioFiles(File folder, List<File> result) {
        File[] files = folder.listFiles();
        if (files == null) return;
        java.util.Arrays.sort(files, java.util.Comparator.comparing(File::getName));

        for (File file : files) {
            if (file.isDirectory()) {
                collectAudioFiles(file, result);
            } else if (file.isFile() && isAudioFile(file)) {
                result.add(file);
            }
        }
    }

    /**
     * 更新文件夹中所有音频文件的艺术家与专辑艺术家标签（单艺术家规范化）。
     */
    private void updateArtistTagsInFolder(File folder, String newArtist) {
        File[] files = folder.listFiles();
        if (files == null) return;

        for (File file : files) {
            if (file.isDirectory()) {
                updateArtistTagsInFolder(file, newArtist);
            } else if (file.isFile() && isAudioFile(file)) {
                try {
                    com.lux032.musicautotagger.model.MusicMetadata metadata = tagWriter.readTags(file);
                    if (metadata != null) {
                        ArtistCreditSupport.applyTrackArtistCredit(metadata, newArtist, List.of(newArtist));
                        ArtistCreditSupport.applyAlbumArtistCredit(
                            metadata, newArtist, List.of(newArtist), albumArtistPolicy);
                        tagWriter.updateTagsOnExistingFile(file, metadata, null);
                        log.debug("已更新艺术家标签: {} -> {}", file.getName(), newArtist);
                    }
                } catch (Exception e) {
                    log.warn("更新标签失败: {} - {}", file.getName(), e.getMessage());
                }
            }
        }
    }

    /**
     * 更新多艺术家专辑中所有音频文件的结构化单曲与专辑艺术家标签。
     */
    private void updateMultiArtistTagsInFolder(File folder, String albumArtist, List<String> albumArtists) {
        File[] files = folder.listFiles();
        if (files == null) return;

        for (File file : files) {
            if (file.isDirectory()) {
                updateMultiArtistTagsInFolder(file, albumArtist, albumArtists);
            } else if (file.isFile() && isAudioFile(file)) {
                try {
                    com.lux032.musicautotagger.model.MusicMetadata metadata = tagWriter.readTags(file);
                    if (metadata != null) {
                        if (metadata.getArtist() != null && !metadata.getArtist().isBlank()) {
                            List<String> trackArtists = resolveTrackArtists(metadata);
                            ArtistCreditSupport.applyTrackArtistCredit(metadata, metadata.getArtist(), trackArtists);
                        }
                        ArtistCreditSupport.applyAlbumArtistCredit(
                            metadata, albumArtist, albumArtists, albumArtistPolicy);
                        tagWriter.updateTagsOnExistingFile(file, metadata, null);
                        log.debug("已更新多艺术家标签: {} -> {} ({})", file.getName(), albumArtist, albumArtists);
                    }
                } catch (Exception e) {
                    log.warn("更新标签失败: {} - {}", file.getName(), e.getMessage());
                }
            }
        }
    }

    private boolean isAudioFile(File file) {
        if (fileSystemUtils != null) {
            return fileSystemUtils.isMusicFile(file);
        }
        return FileSystemUtils.isDefaultAudioFile(file);
    }

    private String resolveFailedRelativePath(File source) throws IOException {
        String rel = fileSystemUtils != null ? fileSystemUtils.getRelativePath(source) : source.getName();
        if (rel == null || rel.isBlank()) {
            return source.getName();
        }
        Path normalized = Path.of(rel).normalize();
        if (normalized.isAbsolute() || normalized.startsWith("..")) {
            return source.getName();
        }
        return normalized.toString();
    }

    /**
     * 复制失败的单个文件到失败目录（在监控目录内时保留相对路径，避免不同子目录同名文件碰撞）
     */
    public void copyFailedFileToFailedDirectory(File audioFile) throws IOException {
        if (audioFile == null || !audioFile.exists()) {
            log.warn("文件不存在，无法复制");
            return;
        }
        
        String relativePath = resolveFailedRelativePath(audioFile);
        File targetFile = new File(config.getFailedDirectory(), relativePath);
        
        // 检查是否已经复制过该文件
        if (targetFile.exists()) {
            log.debug("失败文件已存在，跳过复制: {}", targetFile.getAbsolutePath());
            return;
        }
        
        log.info("========================================");
        log.info("识别失败，复制单个文件到失败目录");
        log.info("源文件: {}", audioFile.getAbsolutePath());
        log.info("目标位置: {}", targetFile.getAbsolutePath());
        
        try {
            Path parent = targetFile.toPath().toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.copy(audioFile.toPath(), targetFile.toPath());
            replacementRegistry.recordAlias(audioFile.toPath(), targetFile.toPath());
            originRegistry.recordFromMonitor(targetFile.toPath(), audioFile.toPath(), monitorRootPath());
            log.info("文件复制完成: {}", targetFile.getAbsolutePath());
        } catch (IOException e) {
            log.error("复制文件失败: {} - {}", relativePath, e.getMessage());
            throw e;
        }
        
        log.info("========================================");
    }
    
    /**
     * 复制失败的专辑根目录到失败目录
     * 在监控目录内时保留相对路径（如 ArtistA/Greatest Hits），避免不同艺人同名专辑碰撞丢弃；
     * 监控目录外的暂存路径沿用目录名以保持兼容。
     */
    public void copyFailedFolderToFailedDirectory(File albumRootFolder) throws IOException {
        if (albumRootFolder == null || !albumRootFolder.exists()) {
            log.warn("专辑根目录不存在，无法复制");
            return;
        }
        
        String relativePath = resolveFailedRelativePath(albumRootFolder);
        File targetFolder = new File(config.getFailedDirectory(), relativePath);
        
        // 检查是否已经复制过该文件夹
        if (targetFolder.exists()) {
            log.debug("失败文件夹已存在，跳过复制: {}", targetFolder.getAbsolutePath());
            return;
        }
        
        log.info("========================================");
        log.info("识别失败，复制整个专辑根目录到失败目录");
        log.info("源文件夹: {}", albumRootFolder.getAbsolutePath());
        log.info("目标位置: {}", targetFolder.getAbsolutePath());
        
        // 递归复制整个专辑根目录（包括所有子文件夹）
        Files.createDirectories(targetFolder.toPath().toAbsolutePath().getParent());
        Files.createDirectory(targetFolder.toPath());
        java.util.Map<Path, Path> originBatch = new java.util.LinkedHashMap<>();
        int[] counts = fileSystemUtils.copyDirectoryRecursively(albumRootFolder.toPath(), targetFolder.toPath(),
            (source, copy) -> {
                replacementRegistry.recordAlias(source, copy);
                if (isAudioFile(source.toFile())) {
                    originBatch.put(copy, source);
                }
            });
        originRegistry.recordAllFromMonitor(originBatch, monitorRootPath());
        int copiedCount = counts[0];
        int skippedCount = counts[1];
        
        log.info("文件夹复制完成: 成功 {} 个文件, 跳过 {} 个", copiedCount, skippedCount);
        log.info("失败文件夹位置: {}", targetFolder.getAbsolutePath());
        log.info("========================================");
    }
    
    /**
     * 标记专辑根目录下的所有音频文件为已处理
     * 用于识别失败后，避免继续处理同一专辑的其他文件
     */
    public void markAlbumAsProcessed(File albumRootDir, String reason) {
        if (albumRootDir == null || !albumRootDir.exists()) {
            return;
        }
        
        log.info("========================================");
        log.info("标记整个专辑为已处理: {}", albumRootDir.getName());
        
        int markedCount = 0;
        try {
            // 递归收集专辑根目录下的所有音频文件
            List<File> audioFiles = new ArrayList<>();
            fileSystemUtils.collectAudioFilesForMarking(albumRootDir, audioFiles);
            
            // 标记所有音频文件为已处理（若属于重新识别失败，保留原归档 target_file_path）
            for (File audioFile : audioFiles) {
                try {
                    String oldTarget = replacementRegistry == null ? null
                        : replacementRegistry.findOldTarget(audioFile).map(Path::toString).orElse(null);
                    processedLogger.markFileAsProcessed(
                        audioFile,
                        "UNKNOWN",
                        reason,
                        audioFile.getName(),
                        "Unknown Album",
                        null,
                        oldTarget
                    );
                    markedCount++;
                } catch (Exception e) {
                    log.warn("标记文件失败: {} - {}", audioFile.getName(), e.getMessage());
                }
            }
            
            log.info("已标记 {} 个音频文件为已处理，队列中的其他文件将被跳过", markedCount);
            log.info("========================================");
            
        } catch (Exception e) {
            log.error("标记专辑文件时出错: {}", e.getMessage());
        }
    }
    
    /**
     * 处理识别失败的散落文件
     */
    public void handleLooseFileFailed(File audioFile) {
        handleLooseFileFailed(audioFile, null);
    }

    public void handleLooseFileFailed(File audioFile, File processingFile) {
        log.warn("散落文件识别失败: {}", audioFile.getName());
        LogCollector.addLog("WARN", I18nUtil.getMessage("main.recognition.failed.loose", audioFile.getName()));
        
        // PARTIAL 是比 FAILED 更具体的处置结果。已进入部分识别（或已自动归档）后，
        // 不再额外制造一份 FAILED 副本，避免恢复页面出现同一项目的双重状态。
        Path[] archived = new Path[1];
        PartialHandlingResult partialResult = handlePartialRecognitionFile(audioFile, processingFile,
            path -> archived[0] = path);
        
        // 未进入部分识别，或 LLM 已自动归档时仍保留 FAILED 副本作为复核/重试入口。
        // 自动归档不是人工确认，不能因为一次目录匹配就让项目从恢复页面彻底消失。
        if (partialResult != PartialHandlingResult.STORED
            && config.getFailedDirectory() != null && !config.getFailedDirectory().isEmpty()) {
            try {
                copyFailedFileToFailedDirectory(audioFile);
                if (archived[0] != null) {
                    recordAutoArchiveLink(resolveFailedRelativePath(audioFile).replace('\\', '/'), archived[0]);
                }
            } catch (Exception e) {
                log.error("复制失败文件到失败目录时出错: {}", e.getMessage());
            }
        }
        
        String oldTarget = replacementRegistry == null ? null
            : replacementRegistry.findOldTarget(audioFile).map(Path::toString).orElse(null);
        processedLogger.markFileAsProcessed(
            audioFile,
            "UNKNOWN",
            "识别失败 - 散落文件",
            audioFile.getName(),
            "Unknown Album",
            null,
            oldTarget
        );

        TelegramNotificationService notifier = this.telegramNotificationService;
        if (notifier != null) {
            if (partialResult == PartialHandlingResult.ARCHIVED) {
                com.lux032.musicautotagger.model.MusicMetadata tags = archived[0] != null
                    ? tagWriter.readTags(archived[0].toFile()) : tagWriter.readTags(audioFile);
                String title = tags != null && tags.getTitle() != null && !tags.getTitle().isBlank()
                    ? tags.getTitle() : audioFile.getName();
                String artist = tags != null ? tags.getArtist() : null;
                String album = tags != null ? tags.getAlbum() : null;
                notifier.notifyLooseTrackSuccess(title, artist, album,
                    TelegramNotificationService.ArchiveSource.LLM_AUTO);
            } else if (partialResult == PartialHandlingResult.STORED) {
                notifier.notifyQuarantined(audioFile.getName(), audioFile.getAbsolutePath(), false,
                    TelegramNotificationService.FailureBucket.PARTIAL,
                    "telegram.notify.failure.reason.partial");
            } else {
                notifier.notifyQuarantined(audioFile.getName(), audioFile.getAbsolutePath(), false,
                    TelegramNotificationService.FailureBucket.FAILED,
                    "telegram.notify.failure.reason.unmatched");
            }
        }
    }
    
    /**
     * 处理识别失败的专辑文件
     */
    public void handleAlbumFileFailed(File audioFile, File albumRootDir) {
        log.warn("专辑识别失败: {}", albumRootDir.getName());
        LogCollector.addLog("WARN", I18nUtil.getMessage("main.recognition.failed.album", albumRootDir.getName(), audioFile.getName()));
        
        // 尝试处理整个专辑的部分识别。PARTIAL 与 FAILED 互斥，不能同时保留两份副本。
        Path[] archived = new Path[1];
        PartialHandlingResult partialResult = handlePartialRecognitionAlbum(albumRootDir, path -> archived[0] = path);
        
        // 未进入部分识别，或 LLM 已自动归档时仍保留 FAILED 副本作为复核/重试入口。
        if (partialResult != PartialHandlingResult.STORED
            && config.getFailedDirectory() != null && !config.getFailedDirectory().isEmpty()) {
            try {
                copyFailedFolderToFailedDirectory(albumRootDir);
                if (archived[0] != null) {
                    recordAutoArchiveLink(resolveFailedRelativePath(albumRootDir).replace('\\', '/'), archived[0]);
                }
            } catch (Exception e) {
                log.error("复制失败文件夹到失败目录时出错: {}", e.getMessage());
            }
        }

        // 标记整个专辑根目录下的所有文件为"已处理"，避免继续识别
        markAlbumAsProcessed(albumRootDir, "识别失败 - 整个专辑");

        TelegramNotificationService notifier = this.telegramNotificationService;
        if (notifier != null) {
            if (partialResult == PartialHandlingResult.ARCHIVED) {
                List<File> archivedFiles = new ArrayList<>();
                File archivedDir = archived[0] != null ? archived[0].toFile() : null;
                if (archivedDir != null && archivedDir.isDirectory()) {
                    fileSystemUtils.collectAudioFilesForMarking(archivedDir, archivedFiles);
                } else if (archivedDir != null && archivedDir.isFile()) {
                    archivedFiles.add(archivedDir);
                }
                if (archivedFiles.isEmpty()) {
                    fileSystemUtils.collectAudioFilesForMarking(albumRootDir, archivedFiles);
                }
                int count = Math.max(1, archivedFiles.size());
                String albumTitle = archivedDir != null && archivedDir.isDirectory()
                    ? archivedDir.getName() : albumRootDir.getName();
                String albumArtist = archivedDir != null && archivedDir.isDirectory() && archivedDir.getParentFile() != null
                    ? archivedDir.getParentFile().getName() : null;
                if (!archivedFiles.isEmpty()) {
                    com.lux032.musicautotagger.model.MusicMetadata sampleTags = tagWriter.readTags(archivedFiles.get(0));
                    if (sampleTags != null) {
                        if (sampleTags.getAlbum() != null && !sampleTags.getAlbum().isBlank()) {
                            albumTitle = sampleTags.getAlbum();
                        }
                        if (sampleTags.getAlbumArtist() != null && !sampleTags.getAlbumArtist().isBlank()) {
                            albumArtist = sampleTags.getAlbumArtist();
                        } else if (sampleTags.getArtist() != null && !sampleTags.getArtist().isBlank()) {
                            albumArtist = sampleTags.getArtist();
                        }
                    }
                }
                notifier.recordAlbumTrackOutcome(
                    albumRootDir.getAbsolutePath(),
                    albumTitle,
                    albumArtist,
                    TelegramNotificationService.ArchiveSource.LLM_AUTO,
                    count,
                    0,
                    true
                );
            } else if (partialResult == PartialHandlingResult.STORED) {
                notifier.notifyQuarantined(albumRootDir.getName(), albumRootDir.getAbsolutePath(), true,
                    TelegramNotificationService.FailureBucket.PARTIAL,
                    "telegram.notify.failure.reason.partial");
            } else {
                notifier.notifyQuarantined(albumRootDir.getName(), albumRootDir.getAbsolutePath(), true,
                    TelegramNotificationService.FailureBucket.FAILED,
                    "telegram.notify.failure.reason.unmatched");
            }
        }
    }
}

