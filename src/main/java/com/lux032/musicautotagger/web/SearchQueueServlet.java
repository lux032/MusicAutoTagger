package com.lux032.musicautotagger.web;

import com.google.gson.Gson;
import com.lux032.musicautotagger.model.MbContributionItem;
import com.lux032.musicautotagger.model.ProcessedRecord;
import com.lux032.musicautotagger.service.MusicBrainzArtistCache;
import com.lux032.musicautotagger.service.MusicBrainzContributionService;
import com.lux032.musicautotagger.service.MusicBrainzCreditsEnrichmentService;
import com.lux032.musicautotagger.service.OnlineSearchQueueService;
import com.lux032.musicautotagger.service.ProcessedRecordService;
import com.lux032.musicautotagger.service.RecoveryService;
import com.lux032.musicautotagger.util.MbMissingCreditsEvaluator;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
import lombok.extern.slf4j.Slf4j;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 统一 LLM 联网搜索队列 API（/api/search-queue/*）。
 *
 * 路由：
 *   GET  /api/search-queue/status          -> 获取当前运行中 / 排队中 / 近期历史快照
 *   POST /api/search-queue/enqueue-review  -> 单个或批量加入待确认条目
 *   POST /api/search-queue/enqueue-recovery-> 单个或批量加入重新识别条目
 *   POST /api/search-queue/prioritize      -> 将排队中任务置顶优先
 *   POST /api/search-queue/cancel          -> 移出等待队列或中止运行中任务
 *   POST /api/search-queue/retry           -> 重试失败或中止的任务
 *   POST /api/search-queue/clear-queued    -> 清空所有等待中的任务
 *   POST /api/search-queue/clear-finished  -> 清空近期已完成 / 失败记录
 */
@Slf4j
public class SearchQueueServlet extends HttpServlet {

    private static final String SESSION_CSRF_KEY = "csrfToken";

    private final OnlineSearchQueueService queueService;
    private final RecoveryService recoveryService;
    private final ProcessedRecordService processedRecordService;
    private final MusicBrainzCreditsEnrichmentService creditsEnrichmentService;
    private final MusicBrainzContributionService contributionService;
    private final Gson gson = new Gson();

    public SearchQueueServlet(OnlineSearchQueueService queueService, RecoveryService recoveryService) {
        this(queueService, recoveryService, null, null, null);
    }

    public SearchQueueServlet(OnlineSearchQueueService queueService,
                              RecoveryService recoveryService,
                              ProcessedRecordService processedRecordService,
                              MusicBrainzCreditsEnrichmentService creditsEnrichmentService,
                              MusicBrainzContributionService contributionService) {
        this.queueService = queueService;
        this.recoveryService = recoveryService;
        this.processedRecordService = processedRecordService;
        this.creditsEnrichmentService = creditsEnrichmentService;
        this.contributionService = contributionService;
    }

    @Override
    protected void doGet(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        String action = action(req);
        if ("status".equals(action) || action.isEmpty()) {
            respond(resp, 200, queueService.getSnapshot());
            return;
        }
        respond(resp, 404, Map.of("error", "unknown.action"));
    }

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws IOException {
        if (!isCsrfValid(req)) {
            respond(resp, 403, Map.of("error", "csrf.invalid"));
            return;
        }
        String action = action(req);
        Map<String, Object> body = readBody(req);
        try {
            switch (action) {
                case "enqueue-review" -> handleEnqueueReview(body, resp);
                case "enqueue-recovery" -> handleEnqueueRecovery(body, resp);
                case "enqueue-mb-credits" -> handleEnqueueMbCredits(body, resp);
                case "prioritize" -> {
                    Map<String, Object> task = queueService.prioritize(str(body.get("taskId")));
                    if (task == null) {
                        respond(resp, 404, Map.of("error", "search.task.not.found"));
                    } else {
                        respond(resp, 200, Map.of("success", true, "task", task));
                    }
                }
                case "cancel" -> {
                    boolean ok = queueService.cancel(str(body.get("taskId")));
                    if (!ok) {
                        respond(resp, 404, Map.of("error", "search.task.not.found"));
                    } else {
                        respond(resp, 200, Map.of("success", true));
                    }
                }
                case "retry" -> {
                    OnlineSearchQueueService.EnqueueResult result = queueService.retry(str(body.get("taskId")));
                    if (result == null || result.task() == null) {
                        respond(resp, 503, Map.of("error", "search.queue.closed"));
                    } else {
                        respond(resp, 202, Map.of("success", true, "task", result.task()));
                    }
                }
                case "clear-queued" -> {
                    int cleared = queueService.clearQueued();
                    respond(resp, 200, Map.of("success", true, "cleared", cleared));
                }
                case "clear-finished" -> {
                    int cleared = queueService.clearFinished();
                    respond(resp, 200, Map.of("success", true, "cleared", cleared));
                }
                default -> respond(resp, 404, Map.of("error", "unknown.action"));
            }
        } catch (IOException e) {
            String message = e.getMessage() == null ? "search.queue.failed" : e.getMessage();
            int status = switch (message) {
                case "llm.web.search.unavailable", "cover.search.unavailable", "mb.credits.enrich.unavailable", "search.queue.closed" -> 503;
                case "item.not.found", "recovery.item.not.found", "search.task.not.found" -> 404;
                case "item.already.resolved", "recovery.already.running" -> 409;
                default -> 400;
            };
            respond(resp, status, Map.of("error", message));
        } catch (Exception e) {
            log.error("搜索队列操作失败: {}", action, e);
            respond(resp, 500, Map.of("error", String.valueOf(e.getMessage())));
        }
    }

    private void handleEnqueueReview(Map<String, Object> body, HttpServletResponse resp) throws IOException {
        if (!queueService.isAvailable()) {
            respond(resp, 503, Map.of("error", "llm.web.search.unavailable"));
            return;
        }
        boolean analyzeCover = bool(body.get("analyzeCover"));
        List<String> ids = new ArrayList<>();
        if (body.get("ids") instanceof List<?> list) {
            for (Object el : list) {
                String id = str(el);
                if (id != null && !id.isBlank()) ids.add(id.trim());
            }
        } else {
            String single = str(body.get("id"));
            if (single != null && !single.isBlank()) ids.add(single.trim());
        }
        if (ids.isEmpty()) {
            respond(resp, 400, Map.of("error", "missing.id"));
            return;
        }

        List<Map<String, Object>> enqueued = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (String id : ids) {
            try {
                OnlineSearchQueueService.EnqueueResult res = queueService.enqueueReviewItem(id, analyzeCover);
                if (res.alreadyActive()) {
                    skipped.add(Map.of("id", id, "reason", "recovery.already.running"));
                } else {
                    enqueued.add(res.task());
                }
            } catch (IOException e) {
                if (ids.size() == 1) {
                    throw e;
                }
                skipped.add(Map.of("id", id, "reason", e.getMessage() == null ? "search.queue.failed" : e.getMessage()));
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", true);
        payload.put("enqueued", enqueued);
        payload.put("skipped", skipped);
        if (enqueued.size() == 1 && ids.size() == 1) {
            payload.put("task", enqueued.get(0));
        }
        respond(resp, 202, payload);
    }

    private void handleEnqueueRecovery(Map<String, Object> body, HttpServletResponse resp) throws IOException {
        if (recoveryService == null) {
            respond(resp, 501, Map.of("error", "recovery.unavailable"));
            return;
        }
        if (!queueService.isAvailable()) {
            respond(resp, 503, Map.of("error", "llm.web.search.unavailable"));
            return;
        }
        boolean analyzeCover = bool(body.get("analyzeCover"));
        List<Map<?, ?>> targets = new ArrayList<>();
        if (body.get("items") instanceof List<?> list) {
            for (Object el : list) {
                if (el instanceof Map<?, ?> m) targets.add(m);
            }
        } else if (body.containsKey("sourceType") && body.containsKey("relativePath")) {
            targets.add(body);
        }
        if (targets.isEmpty()) {
            respond(resp, 400, Map.of("error", "recovery.path.required"));
            return;
        }

        List<Map<String, Object>> enqueued = new ArrayList<>();
        List<Map<String, Object>> skipped = new ArrayList<>();
        for (Map<?, ?> target : targets) {
            String src = str(target.get("sourceType"));
            String rel = str(target.get("relativePath"));
            try {
                RecoveryService.SourceType type = RecoveryService.SourceType.valueOf(src);
                OnlineSearchQueueService.EnqueueResult res =
                    recoveryService.enqueueOnlineSearch(type, rel, analyzeCover);
                if (res.alreadyActive()) {
                    skipped.add(Map.of("sourceType", src, "relativePath", rel == null ? "" : rel,
                        "reason", "recovery.already.running"));
                } else {
                    enqueued.add(res.task());
                }
            } catch (IllegalArgumentException e) {
                if (targets.size() == 1) {
                    respond(resp, 400, Map.of("error", "recovery.source.invalid"));
                    return;
                }
                skipped.add(Map.of("sourceType", src == null ? "" : src, "relativePath", rel == null ? "" : rel,
                    "reason", "recovery.source.invalid"));
            } catch (IOException e) {
                if (targets.size() == 1) {
                    throw e;
                }
                skipped.add(Map.of("sourceType", src == null ? "" : src, "relativePath", rel == null ? "" : rel,
                    "reason", e.getMessage() == null ? "recovery.submit.failed" : e.getMessage()));
            }
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", true);
        payload.put("enqueued", enqueued);
        payload.put("skipped", skipped);
        if (enqueued.size() == 1 && targets.size() == 1) {
            payload.put("task", enqueued.get(0));
        }
        respond(resp, 202, payload);
    }

    private void handleEnqueueMbCredits(Map<String, Object> body, HttpServletResponse resp) throws IOException {
        if (creditsEnrichmentService == null || !queueService.isMbCreditsEnrichAvailable()) {
            respond(resp, 503, Map.of("error", "llm.web.search.unavailable"));
            return;
        }
        String contributionId = str(body.get("contributionId"));
        String folderPath = str(body.get("folderPath"));
        String filePath = str(body.get("filePath"));

        MusicBrainzCreditsEnrichmentService.EnrichmentRequest request;
        if (contributionId != null && !contributionId.isBlank()) {
            if (contributionService == null) {
                respond(resp, 503, Map.of("error", "mb.credits.enrich.unavailable"));
                return;
            }
            var detailOpt = contributionService.getDetailView(contributionId.trim());
            if (detailOpt.isEmpty()) {
                respond(resp, 404, Map.of("error", "item.not.found"));
                return;
            }
            MbContributionItem item = detailOpt.get().item();
            if (!item.isCreditsEnrichment()) {
                respond(resp, 400, Map.of("error", "mb.contribution.kind.unsupported"));
                return;
            }
            if (item.isTerminal()) {
                respond(resp, 409, Map.of("error", "item.already.resolved"));
                return;
            }
            String relId = MusicBrainzArtistCache.normalizeValidMbid(item.getLinkedReleaseId());
            if (relId == null) {
                respond(resp, 400, Map.of("error", "mb.credits.release.missing"));
                return;
            }
            Map<String, List<ProcessedRecord>> siblingRecsByRecId = collectSiblingRecordsForRelease(item, relId);
            Set<String> claimedSourcePaths = new LinkedHashSet<>();
            if (item.getDraft() != null && item.getDraft().getTracks() != null) {
                for (MbContributionItem.ContributionTrack tr : item.getDraft().getTracks()) {
                    if (tr != null && tr.getSourceRecordPath() != null && !tr.getSourceRecordPath().isBlank()) {
                        claimedSourcePaths.add(tr.getSourceRecordPath());
                    }
                }
            }
            List<MusicBrainzCreditsEnrichmentService.TargetTrackSpec> specs = new ArrayList<>();
            if (item.getDraft() != null && item.getDraft().getTracks() != null) {
                for (MbContributionItem.ContributionTrack tr : item.getDraft().getTracks()) {
                    if (tr == null) continue;
                    String srcPath = tr.getSourceRecordPath();
                    String localPath = tr.getLocalFilePath();
                    String recId = MusicBrainzArtistCache.normalizeValidMbid(tr.getExistingRecordingId());
                    if ((srcPath == null || srcPath.isBlank() || localPath == null || localPath.isBlank()) && recId != null) {
                        List<ProcessedRecord> candidates = siblingRecsByRecId.get(recId);
                        if (candidates != null) {
                            for (ProcessedRecord cand : candidates) {
                                if (cand == null || cand.filePath == null || claimedSourcePaths.contains(cand.filePath)) {
                                    continue;
                                }
                                if (srcPath == null || srcPath.isBlank()) {
                                    srcPath = cand.filePath;
                                }
                                if (localPath == null || localPath.isBlank()) {
                                    localPath = cand.targetFilePath;
                                }
                                claimedSourcePaths.add(cand.filePath);
                                break;
                            }
                        }
                    }
                    specs.add(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                        srcPath, localPath, tr.getExistingRecordingId(),
                        tr.getTitle(), tr.getMbMissingRoles()));
                }
            }
            String label = item.getDraft() != null && item.getDraft().getTitle() != null
                ? item.getDraft().getTitle() : item.getLinkedReleaseTitle();
            request = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
                relId, item.getArchivedOutputDir(), label, specs, false);
        } else if (folderPath != null && !folderPath.isBlank()) {
            if (processedRecordService == null) {
                respond(resp, 503, Map.of("error", "mb.credits.enrich.unavailable"));
                return;
            }
            List<ProcessedRecord> allInFolder = processedRecordService.listFolderFiles(folderPath.trim());
            List<ProcessedRecord> successRecs = allInFolder.stream()
                .filter(r -> r != null && r.status == ProcessedRecord.Status.SUCCESS)
                .toList();
            if (successRecs.isEmpty()) {
                respond(resp, 404, Map.of("error", "item.not.found"));
                return;
            }
            List<ProcessedRecord> missingRecs = successRecs.stream()
                .filter(r -> MbMissingCreditsEvaluator.isMissing(r.mbMissingCredits))
                .toList();
            List<ProcessedRecord> releaseSource = missingRecs.isEmpty() ? successRecs : missingRecs;
            String releaseId = creditsEnrichmentService.resolveReleaseIdForRecords(releaseSource);
            if (releaseId == null) {
                releaseId = creditsEnrichmentService.resolveReleaseIdForRecords(successRecs);
            }
            if (releaseId == null) {
                respond(resp, 400, Map.of("error", "mb.credits.release.missing"));
                return;
            }
            final String resolvedReleaseId = releaseId;
            List<ProcessedRecord> scope = successRecs.stream()
                .filter(r -> r.mbReleaseId == null || r.mbReleaseId.isBlank()
                    || resolvedReleaseId.equalsIgnoreCase(r.mbReleaseId.trim()))
                .toList();
            List<MusicBrainzCreditsEnrichmentService.TargetTrackSpec> specs = new ArrayList<>(scope.size());
            String label = null;
            for (ProcessedRecord r : scope) {
                if (label == null && r.album != null && !r.album.isBlank() && !"Unknown Album".equalsIgnoreCase(r.album)) {
                    label = r.album;
                }
                specs.add(new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                    r.filePath, r.targetFilePath, r.recordingId, r.title, r.mbMissingCredits));
            }
            if (label == null) {
                label = new java.io.File(folderPath.trim()).getName();
            }
            request = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
                releaseId, folderPath.trim(), label, specs, false);
        } else if (filePath != null && !filePath.isBlank()) {
            if (processedRecordService == null) {
                respond(resp, 503, Map.of("error", "mb.credits.enrich.unavailable"));
                return;
            }
            List<ProcessedRecord> found = processedRecordService.resolveTargets(List.of(filePath.trim()), null, null);
            if (found.isEmpty()) {
                respond(resp, 404, Map.of("error", "item.not.found"));
                return;
            }
            ProcessedRecord rec = found.get(0);
            if (rec.status != ProcessedRecord.Status.SUCCESS) {
                respond(resp, 400, Map.of("error", "mb.credits.release.missing"));
                return;
            }
            String releaseId = creditsEnrichmentService.resolveReleaseIdForRecords(List.of(rec));
            if (releaseId == null) {
                respond(resp, 400, Map.of("error", "mb.credits.release.missing"));
                return;
            }
            String label = (rec.title != null && !rec.title.isBlank()) ? rec.title : rec.fileName;
            if (rec.album != null && !rec.album.isBlank() && !"Unknown Album".equalsIgnoreCase(rec.album)) {
                label = rec.album + " · " + label;
            }
            MusicBrainzCreditsEnrichmentService.TargetTrackSpec spec =
                new MusicBrainzCreditsEnrichmentService.TargetTrackSpec(
                    rec.filePath, rec.targetFilePath, rec.recordingId, rec.title, rec.mbMissingCredits);
            request = new MusicBrainzCreditsEnrichmentService.EnrichmentRequest(
                releaseId, rec.folderPath, label, List.of(spec), true);
        } else {
            respond(resp, 400, Map.of("error", "records.no.target"));
            return;
        }

        OnlineSearchQueueService.EnqueueResult res = queueService.enqueueMbCreditsEnrich(request);
        if (res == null || res.task() == null) {
            respond(resp, 503, Map.of("error", "search.queue.closed"));
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("success", true);
        payload.put("task", res.task());
        payload.put("alreadyActive", res.alreadyActive());
        respond(resp, 202, payload);
    }

    private Map<String, List<ProcessedRecord>> collectSiblingRecordsForRelease(MbContributionItem item, String relId) {
        Map<String, List<ProcessedRecord>> byRecId = new LinkedHashMap<>();
        if (processedRecordService == null || item == null || relId == null) {
            return byRecId;
        }
        Set<String> folders = new LinkedHashSet<>();
        if (item.getArchivedOutputDir() != null && !item.getArchivedOutputDir().isBlank()) {
            folders.add(item.getArchivedOutputDir().trim());
        }
        if (item.getSourceRecordPaths() != null) {
            for (String sp : item.getSourceRecordPaths()) {
                if (sp == null || sp.isBlank()) continue;
                File parent = new File(sp).getParentFile();
                if (parent != null) folders.add(parent.getPath());
            }
        }
        if (item.getDraft() != null && item.getDraft().getTracks() != null) {
            for (MbContributionItem.ContributionTrack tr : item.getDraft().getTracks()) {
                if (tr == null) continue;
                if (tr.getSourceRecordPath() != null && !tr.getSourceRecordPath().isBlank()) {
                    File parent = new File(tr.getSourceRecordPath()).getParentFile();
                    if (parent != null) folders.add(parent.getPath());
                }
                if (tr.getLocalFilePath() != null && !tr.getLocalFilePath().isBlank()) {
                    File parent = new File(tr.getLocalFilePath()).getParentFile();
                    if (parent != null) folders.add(parent.getPath());
                }
            }
        }
        Set<String> seenFilePaths = new LinkedHashSet<>();
        for (String folder : folders) {
            List<ProcessedRecord> recs = processedRecordService.listFolderFiles(folder);
            if (recs == null) continue;
            for (ProcessedRecord r : recs) {
                if (r == null || r.status != ProcessedRecord.Status.SUCCESS || r.filePath == null) continue;
                String recRel = MusicBrainzArtistCache.normalizeValidMbid(r.mbReleaseId);
                if (recRel != null && !relId.equals(recRel)) continue;
                String recId = MusicBrainzArtistCache.normalizeValidMbid(r.recordingId);
                if (recId == null) continue;
                if (seenFilePaths.add(r.filePath)) {
                    byRecId.computeIfAbsent(recId, k -> new ArrayList<>()).add(r);
                }
            }
        }
        return byRecId;
    }

    private String action(HttpServletRequest req) {
        String path = req.getPathInfo();
        return path == null || path.length() <= 1 ? "" : path.substring(1).split("/")[0];
    }

    private boolean isCsrfValid(HttpServletRequest req) {
        HttpSession session = req.getSession(false);
        return session != null && session.getAttribute(SESSION_CSRF_KEY) != null
            && session.getAttribute(SESSION_CSRF_KEY).equals(req.getHeader("X-CSRF-Token"));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readBody(HttpServletRequest req) throws IOException {
        try (BufferedReader reader = req.getReader()) {
            Map<String, Object> data = gson.fromJson(reader, Map.class);
            return data == null ? new HashMap<>() : data;
        } catch (Exception e) {
            return new HashMap<>();
        }
    }

    private String str(Object value) { return value == null ? null : String.valueOf(value); }
    private boolean bool(Object value) { return value != null && Boolean.parseBoolean(String.valueOf(value)); }

    private void respond(HttpServletResponse resp, int status, Map<String, Object> body) throws IOException {
        resp.setStatus(status);
        resp.setContentType("application/json; charset=UTF-8");
        resp.setCharacterEncoding("UTF-8");
        resp.getWriter().write(gson.toJson(body));
    }
}
