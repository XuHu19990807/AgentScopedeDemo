package com.cetc28.ops.tool;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.TaskSpec;
import com.cetc28.ops.service.OpsJson;
import com.cetc28.ops.service.OpsTaskService;
import com.cetc28.ops.service.TaskSpecFactory;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 对话侧入口：把"帮我盯着 XX，坏了就处理"变成一条真实的监控任务。
 *
 * <p>工具只做三件事：解析意图 → 落库 → 立即返回。真正的探测/诊断在后台 run 里执行，
 * 因此对话不会被长任务拖住（这也是为什么它是一个工具，而不是让模型在会话里死循环）。
 */
@Component
public class OpsTaskTool {

    private static final Logger log = LoggerFactory.getLogger(OpsTaskTool.class);

    private final TaskSpecFactory specFactory;
    private final OpsTaskService taskService;
    private final OpsJson json;
    private final OpsProperties props;

    public OpsTaskTool(TaskSpecFactory specFactory, OpsTaskService taskService,
                       OpsJson json, OpsProperties props) {
        this.specFactory = specFactory;
        this.taskService = taskService;
        this.json = json;
        this.props = props;
    }

    @Tool(name = "create_ops_task",
            description = "创建长时监控任务：持续探测设备/服务状态，故障时自动诊断并在必要时申请审批后处置。"
                    + "适用于'帮我盯着某设备/服务，坏了就处理'这类需要长时间运行的诉求。创建后立即返回任务ID，"
                    + "探测与诊断在后台进行，结果会写入任务中心并通知用户。")
    public String createOpsTask(
            @ToolParam(name = "title", description = "任务标题，例如'监控产线网关'") String title,
            @ToolParam(name = "target", description = "监控目标：URL、host:port、IP 或 MCP serverId:toolName；可留空由意图推断",
                    required = false) String target,
            @ToolParam(name = "type", description = "探测类型：http|tcp|icmp|mcp|command|mock，留空自动推断",
                    required = false) String type,
            @ToolParam(name = "intervalSeconds", description = "探测间隔（秒），默认 60，最小 10", required = false) Integer intervalSeconds,
            @ToolParam(name = "autoLevel", description = "自动执行上限：R0 只读/R1 低风险/R2 重启/R3 变更/R4 破坏，默认 R1",
                    required = false) String autoLevel,
            @ToolParam(name = "intent", description = "用户原始诉求，用于推断探测方式，可留空", required = false) String intent,
            RuntimeContext context) {
        if (!props.isEnabled()) {
            return error("长时任务模块未启用，请联系管理员开启 ops.enabled");
        }
        String userId = context == null ? "anonymous" : context.getUserId();
        String conversationId = context == null ? null : context.getSessionId();
        try {
            TaskSpec spec = specFactory.fromIntent(intent, target, type, intervalSeconds);
            OpsTask task = taskService.create(userId, conversationId, title, spec, autoLevel, null);
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("taskId", task.getTaskId());
            result.put("title", task.getTitle());
            result.put("status", task.getStatus().name());
            result.put("intervalSeconds", spec.getSchedule().getIntervalSeconds());
            result.put("autoLevel", task.getAutoLevel());
            result.put("link", "#/ops/tasks/" + task.getTaskId());
            result.put("message", "监控任务已创建，下一次探测在数秒内开始；故障时会自动诊断并通知你。");
            log.info("对话创建监控任务 task={} user={} target={}", task.getTaskId(), userId, spec.getResources().get(0).getTarget());
            return json.write(result);
        } catch (Exception e) {
            log.warn("创建监控任务失败 user={}: {}", userId, e.toString());
            return error("创建监控任务失败：" + e.getMessage());
        }
    }

    private String error(String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("ok", false);
        result.put("error", message);
        return json.write(result);
    }
}
