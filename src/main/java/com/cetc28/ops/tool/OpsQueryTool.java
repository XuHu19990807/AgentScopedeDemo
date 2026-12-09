package com.cetc28.ops.tool;

import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.service.OpsJson;
import com.cetc28.ops.service.OpsRunEngine;
import com.cetc28.ops.service.OpsStore;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 查询与手动触发：让用户在对话里就能看任务状态、立即跑一次。 */
@Component
public class OpsQueryTool {

    private final OpsStore store;
    private final OpsJson json;
    private final OpsRunEngine engine;

    public OpsQueryTool(OpsStore store, OpsJson json, OpsRunEngine engine) {
        this.store = store;
        this.json = json;
        this.engine = engine;
    }

    @Tool(name = "list_ops_tasks",
            description = "列出当前用户的监控任务及最近一次运行状态（任务ID、状态、下次探测时间、最近运行结果）。")
    public String listOpsTasks(
            @ToolParam(name = "status", description = "可选状态过滤：ACTIVE/PAUSED/EXPIRED", required = false) String status,
            @ToolParam(name = "limit", description = "条数，默认 10", required = false) Integer limit,
            RuntimeContext context) {
        String userId = context == null ? "anonymous" : context.getUserId();
        int size = limit == null || limit <= 0 ? 10 : Math.min(limit, 50);
        List<OpsTask> tasks = store.listTasks(userId, status, null, 0, size);
        List<Map<String, Object>> list = new ArrayList<>();
        for (OpsTask task : tasks) {
            list.add(view(task));
        }
        return json.write(list);
    }

    @Tool(name = "get_ops_task",
            description = "查看某个监控任务的详情：配置、最近运行、最近事件。")
    public String getOpsTask(
            @ToolParam(name = "taskId", description = "任务ID，形如 opst_xxx") String taskId,
            RuntimeContext context) {
        String userId = context == null ? "anonymous" : context.getUserId();
        OpsTask task = store.findTask(taskId);
        if (task == null || task.isDeleted()) {
            return error("任务不存在: " + taskId);
        }
        if (!userId.equals(task.getUserId())) {
            return error("无权访问该任务");
        }
        Map<String, Object> detail = view(task);
        List<OpsRun> runs = store.listRuns(taskId, null, 0, 5);
        detail.put("runs", runs.stream().map(this::runView).toList());
        OpsIncident incident = store.findActiveIncident(taskId);
        detail.put("activeIncident", incident == null ? null : incidentView(incident));
        return json.write(detail);
    }

    @Tool(name = "run_ops_task_now",
            description = "立即触发一次探测（不必等下一个调度周期）。适合用户说'现在就检查一下'。")
    public String runOpsTaskNow(
            @ToolParam(name = "taskId", description = "任务ID") String taskId,
            RuntimeContext context) {
        String userId = context == null ? "anonymous" : context.getUserId();
        OpsTask task = store.findTask(taskId);
        if (task == null || task.isDeleted()) {
            return error("任务不存在: " + taskId);
        }
        if (!userId.equals(task.getUserId())) {
            return error("无权操作该任务");
        }
        try {
            OpsRun run = engine.submit(task, com.cetc28.ops.domain.OpsEnums.TriggerType.MANUAL);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("runId", run.getRunId());
            result.put("taskId", taskId);
            result.put("message", "已触发一次探测，结果会写入任务中心（#/ops/tasks/" + taskId + "）。");
            return json.write(result);
        } catch (Exception e) {
            return error("触发失败: " + e.getMessage());
        }
    }

    private Map<String, Object> view(OpsTask task) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("taskId", task.getTaskId());
        map.put("title", task.getTitle());
        map.put("status", task.getStatus() == null ? null : task.getStatus().name());
        map.put("intervalSeconds", task.getIntervalSeconds());
        map.put("cron", task.getCron());
        map.put("nextRunAt", task.getNextRunAt());
        map.put("autoLevel", task.getAutoLevel());
        map.put("lastRunId", task.getLastRunId());
        map.put("createdAt", task.getCreatedAt());
        return map;
    }

    private Map<String, Object> runView(OpsRun run) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("runId", run.getRunId());
        map.put("status", run.getStatus() == null ? null : run.getStatus().name());
        map.put("stage", run.getStage() == null ? null : run.getStage().name());
        map.put("startedAt", run.getStartedAt());
        map.put("finishedAt", run.getFinishedAt());
        map.put("summary", run.getSummary());
        map.put("incidentId", run.getIncidentId());
        return map;
    }

    private Map<String, Object> incidentView(OpsIncident incident) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("incidentId", incident.getIncId());
        map.put("title", incident.getTitle());
        map.put("severity", incident.getSeverity());
        map.put("status", incident.getStatus() == null ? null : incident.getStatus().name());
        map.put("symptom", incident.getSymptom());
        map.put("openedAt", incident.getOpenedAt());
        return map;
    }

    private String error(String message) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("ok", false);
        map.put("error", message);
        return json.write(map);
    }
}
