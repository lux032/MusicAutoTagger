package com.lux032.musicautotagger.service;

import com.lux032.musicautotagger.util.AudioFileOrdering;
import com.lux032.musicautotagger.util.FileSystemUtils;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 文件夹级高规格音频降级（标准化）计划协调器（从 AudioFileProcessorService 抽离）。
 * 负责整夹预处理缓存、单曲散落文件隔离、重试前文件存活校验以及终态临时文件清理。
 */
public class FolderNormalizationCoordinator {

    private final AudioFormatNormalizer audioFormatNormalizer;
    private final FileSystemUtils fileSystemUtils;
    private final Map<String, Plan> folderPlans = new ConcurrentHashMap<>();

    public FolderNormalizationCoordinator(AudioFormatNormalizer audioFormatNormalizer,
                                          FileSystemUtils fileSystemUtils) {
        this.audioFormatNormalizer = audioFormatNormalizer;
        this.fileSystemUtils = fileSystemUtils;
    }

    public void cleanupPlan(String folderPath) {
        if (folderPath == null) {
            return;
        }
        Plan removed = folderPlans.remove(folderPath);
        if (removed != null) {
            removed.cleanupAll(audioFormatNormalizer);
        }
    }

    public int activePlanCount() {
        return folderPlans.size();
    }

    public Plan getOrPreparePlan(File originalAudioFile, File albumRootDir, boolean isLooseFileInMonitorRoot) {
        return getOrPreparePlan(originalAudioFile, albumRootDir, isLooseFileInMonitorRoot, null, null);
    }

    public Plan getOrPreparePlan(File originalAudioFile, File albumRootDir, boolean isLooseFileInMonitorRoot,
                                 FileSystemUtils.FolderAudioSnapshot snapshot, List<File> currentAudioFiles) {
        if (isLooseFileInMonitorRoot) {
            Map<String, AudioFormatNormalizer.NormalizationResult> singleResult = new HashMap<>();
            AudioFormatNormalizer.NormalizationResult normalized = audioFormatNormalizer.normalizeIfNeeded(originalAudioFile);
            singleResult.put(originalAudioFile.getAbsolutePath(), normalized);
            return new Plan(singleResult, new ArrayList<>(List.of(originalAudioFile)), snapshot);
        }

        String folderPath = albumRootDir.getAbsolutePath();
        Plan existing = folderPlans.get(folderPath);
        if (existing != null) {
            if (snapshot != null && !java.util.Objects.equals(existing.getSnapshot(), snapshot)) {
                List<File> refreshed = resolveCurrentAudioFiles(albumRootDir, currentAudioFiles);
                existing.syncAudioFiles(refreshed, snapshot, audioFormatNormalizer);
            }
            existing.ensureFilePrepared(originalAudioFile, audioFormatNormalizer);
            return existing;
        }

        List<File> audioFiles = resolveCurrentAudioFiles(albumRootDir, currentAudioFiles);
        AudioFileOrdering.sort(audioFiles);

        Map<String, AudioFormatNormalizer.NormalizationResult> results = new HashMap<>();
        Map<String, String> signatures = new HashMap<>();
        List<File> orderedOriginalFiles = new ArrayList<>(audioFiles.size());
        for (File file : audioFiles) {
            AudioFormatNormalizer.NormalizationResult result = audioFormatNormalizer.normalizeIfNeeded(file);
            String key = file.getAbsolutePath();
            results.put(key, result);
            signatures.put(key, fileSignature(file));
            orderedOriginalFiles.add(file);
        }

        Plan plan = new Plan(results, signatures, orderedOriginalFiles, snapshot);
        Plan raced = folderPlans.putIfAbsent(folderPath, plan);
        if (raced != null) {
            plan.cleanupAll(audioFormatNormalizer);
            if (snapshot != null && !java.util.Objects.equals(raced.getSnapshot(), snapshot)) {
                raced.syncAudioFiles(audioFiles, snapshot, audioFormatNormalizer);
            }
            raced.ensureFilePrepared(originalAudioFile, audioFormatNormalizer);
            return raced;
        }
        plan.ensureFilePrepared(originalAudioFile, audioFormatNormalizer);
        return plan;
    }

    private static String fileSignature(File file) {
        return file == null ? "" : (file.length() + "|" + file.lastModified());
    }

    private List<File> resolveCurrentAudioFiles(File albumRootDir, List<File> currentAudioFiles) {
        if (currentAudioFiles != null && !currentAudioFiles.isEmpty()) {
            return new ArrayList<>(currentAudioFiles);
        }
        List<File> collected = new ArrayList<>();
        fileSystemUtils.collectAudioFilesForMarking(albumRootDir, collected);
        return collected;
    }

    public static class Plan {
        private final Map<String, AudioFormatNormalizer.NormalizationResult> results;
        private final Map<String, String> fileSignatures;
        private final List<File> orderedOriginalFiles;
        private FileSystemUtils.FolderAudioSnapshot snapshot;
        private List<Integer> durationSequence;
        private boolean orderDirty;

        Plan(Map<String, AudioFormatNormalizer.NormalizationResult> results,
             List<File> orderedOriginalFiles,
             FileSystemUtils.FolderAudioSnapshot snapshot) {
            this(results, buildSignatures(orderedOriginalFiles), orderedOriginalFiles, snapshot);
        }

        Plan(Map<String, AudioFormatNormalizer.NormalizationResult> results,
             Map<String, String> fileSignatures,
             List<File> orderedOriginalFiles,
             FileSystemUtils.FolderAudioSnapshot snapshot) {
            this.results = results;
            this.fileSignatures = fileSignatures;
            this.orderedOriginalFiles = orderedOriginalFiles;
            this.snapshot = snapshot;
        }

        private static Map<String, String> buildSignatures(List<File> files) {
            Map<String, String> sigs = new HashMap<>();
            if (files != null) {
                for (File f : files) {
                    if (f != null) {
                        sigs.put(f.getAbsolutePath(), fileSignature(f));
                    }
                }
            }
            return sigs;
        }

        public synchronized FileSystemUtils.FolderAudioSnapshot getSnapshot() {
            return snapshot;
        }

        /** 目录快照变化时同步完整音频文件列表（补齐新增曲目、重建被修改源文件的转码结果、移除消失曲目并失效旧时长序列）。 */
        public synchronized void syncAudioFiles(List<File> currentFiles,
                                                FileSystemUtils.FolderAudioSnapshot newSnapshot,
                                                AudioFormatNormalizer normalizer) {
            java.util.Set<String> validPaths = new java.util.LinkedHashSet<>();
            for (File f : currentFiles) {
                validPaths.add(f.getAbsolutePath());
            }
            java.util.Iterator<Map.Entry<String, AudioFormatNormalizer.NormalizationResult>> it = results.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, AudioFormatNormalizer.NormalizationResult> entry = it.next();
                if (!validPaths.contains(entry.getKey())) {
                    if (entry.getValue() != null && entry.getValue().isConverted()) {
                        normalizer.cleanup(entry.getValue());
                    }
                    it.remove();
                    fileSignatures.remove(entry.getKey());
                }
            }
            orderedOriginalFiles.clear();
            for (File file : currentFiles) {
                String key = file.getAbsolutePath();
                String currentSig = fileSignature(file);
                AudioFormatNormalizer.NormalizationResult existing = results.get(key);
                boolean modified = !currentSig.equals(fileSignatures.get(key));
                if (existing == null || modified || (existing.isConverted() && !existing.getProcessingFile().exists())) {
                    if (existing != null && existing.isConverted()) {
                        normalizer.cleanup(existing);
                    }
                    results.put(key, normalizer.normalizeIfNeeded(file));
                    fileSignatures.put(key, currentSig);
                }
                orderedOriginalFiles.add(file);
            }
            this.snapshot = newSnapshot;
            this.orderDirty = true;
            this.durationSequence = null;
        }

        public synchronized AudioFormatNormalizer.NormalizationResult getResult(File originalFile) {
            AudioFormatNormalizer.NormalizationResult result = results.get(originalFile.getAbsolutePath());
            if (result == null || (result.isConverted() && !result.getProcessingFile().exists())) {
                return AudioFormatNormalizer.NormalizationResult.noop(originalFile);
            }
            return result;
        }

        public synchronized void invalidateFile(File originalFile) {
            if (originalFile == null) {
                return;
            }
            results.remove(originalFile.getAbsolutePath());
            fileSignatures.remove(originalFile.getAbsolutePath());
        }

        public synchronized void cleanupAll(AudioFormatNormalizer normalizer) {
            for (AudioFormatNormalizer.NormalizationResult r : results.values()) {
                if (r != null && r.isConverted()) {
                    normalizer.cleanup(r);
                }
            }
            results.clear();
            fileSignatures.clear();
        }

        public synchronized void ensureFilePrepared(File originalFile, AudioFormatNormalizer normalizer) {
            String key = originalFile.getAbsolutePath();
            String currentSig = fileSignature(originalFile);
            AudioFormatNormalizer.NormalizationResult existing = results.get(key);
            boolean modified = !currentSig.equals(fileSignatures.get(key));
            if (existing != null && !modified && (!existing.isConverted() || existing.getProcessingFile().exists())) {
                return;
            }
            if (existing != null && existing.isConverted()) {
                normalizer.cleanup(existing);
            }
            AudioFormatNormalizer.NormalizationResult result = normalizer.normalizeIfNeeded(originalFile);
            results.put(key, result);
            fileSignatures.put(key, currentSig);
            if (orderedOriginalFiles.stream().noneMatch(f -> key.equals(f.getAbsolutePath()))) {
                orderedOriginalFiles.add(originalFile);
                orderDirty = true;
            }
            durationSequence = null;
        }

        public synchronized List<Integer> getOrComputeDurationSequence(AudioFingerprintService fingerprintService) {
            if (durationSequence != null && !durationSequence.isEmpty()) {
                return durationSequence;
            }
            if (orderDirty) {
                AudioFileOrdering.sort(orderedOriginalFiles);
                orderDirty = false;
            }
            List<File> processingFiles = new ArrayList<>(orderedOriginalFiles.size());
            for (File originalFile : orderedOriginalFiles) {
                AudioFormatNormalizer.NormalizationResult result = results.get(originalFile.getAbsolutePath());
                File candidate = (result != null && result.getProcessingFile().exists())
                    ? result.getProcessingFile() : originalFile;
                processingFiles.add(candidate);
            }
            durationSequence = fingerprintService.extractDurationSequence(processingFiles);
            return durationSequence;
        }
    }
}
