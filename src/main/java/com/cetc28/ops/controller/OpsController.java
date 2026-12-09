package com.cetc28.ops.controller;

import com.cetc28.chat.SsePublisher;
import com.cetc28.chat.UserContext;
import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsApproval;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsEventRecord;
import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.domain.OpsNotification;
import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsRunStep;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.TaskSpec;
import com.cetc28.ops.service.OpsJson;
import com.cetc28.ops.service.OpsLiveHub;
import com.cetc28.ops.service.OpsRunEngine;
import com.cetc28.ops.service.OpsStore;
import com.cetc28.ops.service.OpsTaskService;
import com.cetc28.ops.probe.ProbingService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务中心 API：概览、任务、运行、事件、事件流、审批、通知、资源采样带。
 *
 * <p>全部按 {@link UserContext} 做数据隔离；跨用户访问一律 404（不泄露存在性）。
 */
@RestController
@RequestMapping("/api/ops")
public class OpsController {

    private final OpsProperties props;
    private final OpsStore store;
    private final OpsJson json;
    private final OpsTaskService taskService;
    private final OpsRunEngine engine;
    private final OpsLiveHub hub;
    private final SsePublisher publisher;
    private final ProbingService probing;

    public OpsController(OpsProperties props, OpsStore store, OpsJson json, OpsTaskService taskService,
                         OpsRunEngine engine, OpsLiveHub hub, SsePublisher publisher, ProbingService probing) {
        this.props = props;
        this.store = store;
        this.json = json;
        this.taskService = taskService;
        this.engine = engine;
        this.hub = hub;
        this.publisher = publisher;
        this.probing = probing;
    }

    // ---------- 概览 ----------

    @GetMapping("/summary")
    public Map<String, Object> summary(HttpServletRequest http) {
        String userId = UserContext.from(http);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("activeTasks", store.countTasks(userId, OpsEnums.TaskStatus.ACTIVE.name(), null));
        map.put("pausedTasks", store.countTasks(userId, OpsEnums.TaskStatus.PAUSED.name(), null));
        map.put("openIncidents", store.openIncidentCount(userId));
        map.put("pendingApprovals", store.listApprovals(userId, OpsEnums.ApprovalStatus.PENDING.name(), 0, 200).size());
        map.put("unreadNotifications", store.unreadNotificationCount(userId));
        map.put("enabled", props.isEnabled());
        return map;
    }

    // ---------- 任务 ----------

    @GetMapping("/tasks")
    public Map<String, Object> tasks(@RequestParam(required = false) String status,
                                     @RequestParam(required = false) String q,
                                     @RequestParam(defaultValue = "0") int offset,
                                     @RequestParam(defaultValue = "20") int limit,
                                     HttpServletRequest http) {
        String userId = UserContext.from(http);
        int size = Math.min(Math.max(limit, 1), 100);
        List<OpsTask> list = store.listTasks(userId, status, q, Math.max(offset, 0), size);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("total", store.countTasks(userId, status, q));
        map.put("items", list.stream().map(this::taskView).toList());
        return map;
    }

    @PostMapping("/tasks")
    public Map<String, Object> createTask(@RequestBody Map<String, Object> body, HttpServletRequest http) {
        if (!props.isEnabled()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "长时任务模块未启用");
        }
        String userId = UserContext.from(http);
        String title = str(body.get("title"));
        String target = str(body.get("target"));
        String type = str(body.get("type"));
        Integer interval = body.get("intervalSeconds") instanceof Number n ? n.intValue() : null;
        String autoLevel = str(body.get("autoLevel"));
        TaskSpec spec = new com.cetc28.ops.service.TaskSpecFactory().fromIntent(str(body.get("intent")), target, type, interval);
        OpsTask task = taskService.create(userId, str(body.get("conversationId")), title, spec, autoLevel, null);
        Map<String, Object> map = taskView(task);
        map.put("ok", true);
        return map;
    }

    @GetMapping("/tasks/{taskId}")
    public Map<String, Object> task(@PathVariable String taskId, HttpServletRequest http) {
        String userId = UserContext.from(http);
        OpsTask task = requireTask(taskId, userId);
        Map<String, Object> map = taskView(task);
        map.put("spec", task.getSpec());
        map.put("runs", store.listRuns(taskId, null, 0, 20).stream().map(this::runView).toList());
        OpsIncident active = store.findActiveIncident(taskId);
        map.put("activeIncident", active == null ? null : incidentView(active));
        map.put("approvalPending", store.findPendingApproval(
                task.getLastRunId() == null ? "" : task.getLastRunId()) != null);
        return map;
    }

    @PostMapping("/tasks/{taskId}/pause")
    public Map<String, Object> pause(@PathVariable String taskId, HttpServletRequest http) {
        OpsTask task = taskService.pause(taskId, UserContext.from(http));
        return Map.of("ok", true, "status", task.getStatus().name());
    }

    @PostMapping("/tasks/{taskId}/resume")
    public Map<String, Object> resume(@PathVariable String taskId, HttpServletRequest http) {
        OpsTask task = taskService.resume(taskId, UserContext.from(http));
        return Map.of("ok", true, "status", task.getStatus().name(), "nextRunAt", task.getNextRunAt());
    }

    @PostMapping("/tasks/{taskId}/run")
    public Map<String, Object> runNow(@PathVariable String taskId, HttpServletRequest http) {
        OpsTask task = requireTask(taskId, UserContext.from(http));
        OpsRun run = engine.submit(task, OpsEnums.TriggerType.MANUAL);
        return Map.of("ok", true, "runId", run.getRunId());
    }

    @DeleteMapping("/tasks/{taskId}")
    public Map<String, Object> delete(@PathVariable String taskId, HttpServletRequest http) {
        taskService.delete(taskId, UserContext.from(http));
        return Map.of("ok", true);
    }

    /** 探测采样带（任务详情页顶部色条）。 */
    @GetMapping("/tasks/{taskId}/band")
    public Map<String, Object> band(@PathVariable String taskId, HttpServletRequest http) {
        OpsTask task = requireTask(taskId, UserContext.from(http));
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("thresholds", probing.thresholds());
        map.put("bandSize", props.getProbe().getBandSize());
        List<Map<String, Object>> bands = new ArrayList<>();
        if (task.getSpec() != null && task.getSpec().getResources() != null) {
            for (TaskSpec.ResourceSpec r : task.getSpec().getResources()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("resourceId", r.getResourceId());
                item.put("name", r.getName());
                item.put("samples", probing.band(r.getResourceId(), r.getTarget()));
                bands.add(item);
            }
        }
        map.put("bands", bands);
        return map;
    }

    // ---------- 运行 ----------

    @GetMapping("/runs")
    public Map<String, Object> runs(@RequestParam(required = false) String taskId,
                                    @RequestParam(required = false) String status,
                                    @RequestParam(defaultValue = "0") int offset,
                                    @RequestParam(defaultValue = "20") int limit,
                                    HttpServletRequest http) {
        String userId = UserContext.from(http);
        List<OpsRun> list;
        int total;
        if (taskId != null && !taskId.isBlank()) {
            requireTask(taskId, userId);
            list = store.listRuns(taskId, status, Math.max(offset, 0), Math.min(limit, 100));
            total = store.countRuns(taskId, status);
        } else {
            list = new ArrayList<>();
            total = 0;
            for (OpsTask task : store.listTasks(userId, null, null, 0, 200)) {
                for (OpsRun run : store.listRuns(task.getTaskId(), status, 0, 10)) {
                    list.add(run);
                }
            }
            list.sort((a, b) -> Long.compare(nz(b.getStartedAt()), nz(a.getStartedAt())));
            total = list.size();
            list = list.stream().skip(Math.max(offset, 0)).limit(Math.min(limit, 100)).toList();
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("total", total);
        map.put("items", list.stream().map(this::runView).toList());
        return map;
    }

    @GetMapping("/runs/{runId}")
    public Map<String, Object> getRun(@PathVariable String runId, HttpServletRequest http) {
        String userId = UserContext.from(http);
        OpsRun run = store.findRun(runId);
        if (run == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "运行不存在");
        }
        requireTask(run.getTaskId(), userId);
        Map<String, Object> map = runView(run);
        List<OpsRunStep> steps = store.listSteps(runId);
        map.put("steps", steps);
        map.put("events", store.eventsAfter(runId, Math.max(0, lastSeq(steps) - 200), 200));
        map.put("incident", run.getIncidentId() == null ? null : incidentView(store.findIncident(run.getIncidentId())));
        OpsApproval approval = store.findPendingApproval(runId);
        map.put("pendingApproval", approval);
        return map;
    }

    @GetMapping("/runs/{runId}/events")
    public Map<String, Object> events(@PathVariable String runId,
                                      @RequestParam(defaultValue = "0") long afterSeq,
                                      @RequestParam(defaultValue = "200") int limit,
                                      HttpServletRequest http) {
        OpsRun run = requireRun(runId, UserContext.from(http));
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("runId", run.getRunId());
        map.put("items", store.eventsAfter(runId, Math.max(afterSeq, 0), Math.min(limit, 500)));
        map.put("lastSeq", store.lastEventSeq(runId));
        return map;
    }

    /** 运行实时流：先补历史（afterSeq 之后），再挂增量；客户端断线用 afterSeq 续传。 */
    @GetMapping(value = "/runs/{runId}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamRun(@PathVariable String runId,
                                @RequestParam(defaultValue = "0") long afterSeq,
                                HttpServletRequest http) {
        String userId = UserContext.from(http);
        OpsRun run = requireRun(runId, userId);
        SseEmitter emitter = new SseEmitter(0L);
        hub.addRunSubscriber(runId, emitter);
        for (OpsEventRecord event : store.eventsAfter(runId, Math.max(afterSeq, 0), 500)) {
            publisher.send(emitter, event.getType(), event);
        }
        if (run.getFinishedAt() != null) {
            publisher.complete(emitter);
        }
        return emitter;
    }

    // ---------- 事件 ----------

    @GetMapping("/incidents")
    public Map<String, Object> incidents(@RequestParam(required = false) String status,
                                         @RequestParam(defaultValue = "0") int offset,
                                         @RequestParam(defaultValue = "20") int limit,
                                         HttpServletRequest http) {
        String userId = UserContext.from(http);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("total", store.countIncidents(userId, status));
        map.put("items", store.listIncidents(userId, status, Math.max(offset, 0), Math.min(limit, 100))
                .stream().map(this::incidentView).toList());
        return map;
    }

    @GetMapping("/incidents/{incId}")
    public Map<String, Object> incident(@PathVariable String incId, HttpServletRequest http) {
        String userId = UserContext.from(http);
        OpsIncident incident = store.findIncident(incId);
        if (incident == null || !userId.equals(incident.getUserId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "事件不存在");
        }
        Map<String, Object> map = incidentView(incident);
        if (incident.getRunId() != null) {
            map.put("run", runView(store.findRun(incident.getRunId())));
            map.put("steps", store.listSteps(incident.getRunId()));
            map.put("events", store.listEvents(incident.getRunId()));
        }
        map.put("task", taskView(store.findTask(incident.getTaskId())));
        return map;
    }

    // ---------- 审批 ----------

    @GetMapping("/approvals")
    public Map<String, Object> approvals(@RequestParam(required = false) String status,
                                         @RequestParam(defaultValue = "0") int offset,
                                         @RequestParam(defaultValue = "20") int limit,
                                         HttpServletRequest http) {
        String userId = UserContext.from(http);
        Map<String, Object> map = new LinkedHashMap<>();
        List<OpsApproval> list = store.listApprovals(userId, status, Math.max(offset, 0), Math.min(limit, 100));
        map.put("items", list.stream().map(a -> {
            Map<String, Object> view = approvalView(a);
            OpsRun run = store.findRun(a.getRunId());
            view.put("task", run == null ? null : taskView(store.findTask(run.getTaskId())));
            return view;
        }).toList());
        return map;
    }

    @PostMapping("/approvals/{aprId}/approve")
    public Map<String, Object> approve(@PathVariable String aprId,
                                       @RequestBody(required = false) Map<String, Object> body,
                                       HttpServletRequest http) {
        return decide(aprId, OpsEnums.ApprovalStatus.APPROVED, body, http);
    }

    @PostMapping("/approvals/{aprId}/reject")
    public Map<String, Object> reject(@PathVariable String aprId,
                                      @RequestBody(required = false) Map<String, Object> body,
                                      HttpServletRequest http) {
        return decide(aprId, OpsEnums.ApprovalStatus.REJECTED, body, http);
    }

    private Map<String, Object> decide(String aprId, OpsEnums.ApprovalStatus decision,
                                       Map<String, Object> body, HttpServletRequest http) {
        String userId = UserContext.from(http);
        OpsApproval approval = store.findApproval(aprId);
        if (approval == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "审批不存在");
        }
        OpsRun run = store.findRun(approval.getRunId());
        if (run == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "运行不存在");
        }
        OpsTask task = requireTask(run.getTaskId(), userId);
        if (!"anonymous".equals(userId) || task.getUserId().equals(userId)) {
            // 任务归属校验已由 requireTask 完成
        }
        if (approval.getStatus() != OpsEnums.ApprovalStatus.PENDING) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "审批已处理: " + approval.getStatus());
        }
        String comment = body == null ? "" : str(body.get("comment"));
        store.decideApproval(aprId, decision, userId, comment);
        if (decision == OpsEnums.ApprovalStatus.APPROVED) {
            engine.resumeFromApproval(aprId, userId);
        } else {
            OpsIncident incident = approval.getIncidentId() == null ? null : store.findIncident(approval.getIncidentId());
            if (incident != null) {
                incident.setStatus(OpsEnums.IncidentStatus.ACK);
                incident.setAckedAt(System.currentTimeMillis());
                store.updateIncident(incident);
            }
            OpsRun current = store.findRun(run.getRunId());
            if (current != null && current.getStatus() == OpsEnums.RunStatus.WAITING_APPROVAL) {
                current.setStatus(OpsEnums.RunStatus.FAILED);
                current.setError("处置审批被拒绝");
                current.setFinishedAt(System.currentTimeMillis());
                current.setSummary("处置审批被拒绝：" + comment);
                store.updateRun(current);
            }
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", true);
        result.put("status", decision.name());
        return result;
    }

    // ---------- 通知 ----------

    @GetMapping("/notifications")
    public Map<String, Object> notifications(@RequestParam(defaultValue = "false") boolean unread,
                                             @RequestParam(defaultValue = "20") int limit,
                                             HttpServletRequest http) {
        String userId = UserContext.from(http);
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("unread", store.unreadNotificationCount(userId));
        map.put("items", store.listNotifications(userId, unread, Math.min(Math.max(limit, 1), 100)));
        return map;
    }

    @PostMapping("/notifications/{ntfId}/read")
    public Map<String, Object> readNotification(@PathVariable String ntfId, HttpServletRequest http) {
        store.markNotificationRead(UserContext.from(http), ntfId);
        return Map.of("ok", true);
    }

    @PostMapping("/notifications/read-all")
    public Map<String, Object> readAll(HttpServletRequest http) {
        return Map.of("ok", true, "updated", store.markAllNotificationsRead(UserContext.from(http)));
    }

    /** 用户级通知流（顶栏铃铛）。 */
    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamUser(HttpServletRequest http) {
        String userId = UserContext.from(http);
        SseEmitter emitter = new SseEmitter(0L);
        hub.addUserSubscriber(userId, emitter);
        publisher.send(emitter, "hello", Map.of("userId", userId));
        return emitter;
    }

    // ---------- 内部 ----------

    private OpsTask requireTask(String taskId, String userId) {
        OpsTask task = store.findTask(taskId);
        if (task == null || task.isDeleted() || !userId.equals(task.getUserId())) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "任务不存在");
        }
        return task;
    }

    private OpsRun requireRun(String runId, String userId) {
        OpsRun run = store.findRun(runId);
        if (run == null) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "运行不存在");
        }
        requireTask(run.getTaskId(), userId);
        return run;
    }

    private Map<String, Object> taskView(OpsTask task) {
        if (task == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskId", task.getTaskId());
        map.put("title", task.getTitle());
        map.put("status", task.getStatus() == null ? null : task.getStatus().name());
        map.put("intervalSeconds", task.getIntervalSeconds());
        map.put("cron", task.getCron());
        map.put("nextRunAt", task.getNextRunAt());
        map.put("autoLevel", task.getAutoLevel());
        map.put("lastRunId", task.getLastRunId());
        OpsRun last = task.getLastRunId() == null ? null : store.findRun(task.getLastRunId());
        map.put("lastRunStatus", last == null ? null : (last.getStatus() == null ? null : last.getStatus().name()));
        map.put("lastRunStage", last == null ? null : (last.getStage() == null ? null : last.getStage().name()));
        OpsIncident active = store.findActiveIncident(task.getTaskId());
        map.put("activeIncidentId", active == null ? null : active.getIncId());
        map.put("activeIncidentSeverity", active == null ? null : active.getSeverity());
        map.put("lastRunAt", last == null ? null : last.getStartedAt());
        map.put("conversationId", task.getConversationId());
        map.put("expiresAt", task.getExpiresAt());
        map.put("createdAt", task.getCreatedAt());
        map.put("updatedAt", task.getUpdatedAt());
        return map;
    }

    private Map<String, Object> runView(OpsRun run) {
        if (run == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("runId", run.getRunId());
        map.put("taskId", run.getTaskId());
        map.put("status", run.getStatus() == null ? null : run.getStatus().name());
        map.put("stage", run.getStage() == null ? null : run.getStage().name());
        map.put("triggerType", run.getTriggerType() == null ? null : run.getTriggerType().name());
        map.put("attempt", run.getAttempt());
        map.put("startedAt", run.getStartedAt());
        map.put("finishedAt", run.getFinishedAt());
        map.put("summary", run.getSummary());
        map.put("incidentId", run.getIncidentId());
        map.put("tokensIn", run.getTokensIn());
        map.put("tokensOut", run.getTokensOut());
        map.put("degraded", run.isDegraded());
        map.put("error", run.getError());
        return map;
    }

    private Map<String, Object> incidentView(OpsIncident incident) {
        if (incident == null) {
            return null;
        }
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("incidentId", incident.getIncId());
        map.put("taskId", incident.getTaskId());
        map.put("severity", incident.getSeverity());
        map.put("title", incident.getTitle());
        map.put("symptom", incident.getSymptom());
        map.put("diagnosis", incident.getDiagnosis());
        map.put("evidence", incident.getEvidence());
        map.put("status", incident.getStatus() == null ? null : incident.getStatus().name());
        map.put("openedAt", incident.getOpenedAt());
        map.put("resolvedAt", incident.getResolvedAt());
        map.put("runId", incident.getRunId());
        return map;
    }

    private Map<String, Object> approvalView(OpsApproval approval) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("approvalId", approval.getAprId());
        map.put("runId", approval.getRunId());
        map.put("incidentId", approval.getIncidentId());
        map.put("actionLevel", approval.getActionLevel());
        map.put("actions", approval.getActions());
        map.put("status", approval.getStatus() == null ? null : approval.getStatus().name());
        map.put("requestedAt", approval.getRequestedAt());
        map.put("expiresAt", approval.getExpiresAt());
        map.put("decidedAt", approval.getDecidedAt());
        map.put("decidedBy", approval.getDecidedBy());
        map.put("comment", approval.getComment());
        return map;
    }

    private int lastSeq(List<OpsRunStep> steps) {
        return steps.isEmpty() ? 0 : steps.get(steps.size() - 1).getSeq();
    }

    private long nz(Long value) {
        return value == null ? 0L : value;
    }

    private String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
