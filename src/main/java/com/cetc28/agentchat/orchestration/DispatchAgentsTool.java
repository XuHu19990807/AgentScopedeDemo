package com.cetc28.agentchat.orchestration;

import com.cetc28.agentchat.base.AgentBase;
import com.cetc28.agentchat.base.AgentRegistry;
import com.cetc28.agentchat.middleware.ContextInjectionMiddleware;
import com.cetc28.dto.StreamEvent;
import com.cetc28.rag.CitationCollector;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 模型驱动的多 Agent 编排工具。
 *
 * <p>orchestrator 通过一次 tool call 明确“把哪些子任务交给哪个 Agent”。工具内部
 * 用 {@link AgentBase#processStreaming} 执行 worker：既让 worker 使用会话级模型，
 * 又把 worker 的工具进度、token 用量、引用实时回传主 SSE 流。
 *
 * <p>worker 的开始/结束/进度事件通过 {@link RunEventSink} 合并进 SSE 流，
 * 因此前端仍能看到 {@code agent_start}/{@code agent_result}/{@code agent_tool}。
 */
@Component
public class DispatchAgentsTool implements AgentTool {

    private static final Logger log = LoggerFactory.getLogger(DispatchAgentsTool.class);
    private static final Set<String> EXCLUDED = Set.of("orchestrator", "chat", "deep");
    private static final int MAX_PRIOR_CHARS = 4000;

    private final AgentRegistry registry;
    private final ObjectMapper objectMapper;

    @Value("${agent.orchestration.parallel-max-agents:6}")
    private int maxAgents;

    @Value("${agent.orchestration.parallel-worker-timeout-seconds:300}")
    private int workerTimeoutSeconds;

    @Value("${agent.orchestration.worker-output-max-chars:12000}")
    private int workerOutputMaxChars;

    @Value("${agent.orchestration.dispatch-heartbeat-seconds:10}")
    private int heartbeatSeconds;

    public DispatchAgentsTool(AgentRegistry registry, ObjectMapper objectMapper) {
        this.registry = registry;
        this.objectMapper = objectMapper;
    }

    @Override
    public String getName() {
        return "dispatch_agents";
    }

    @Override
    public String getDescription() {
        return "把用户请求拆成若干子任务，分派给具备相应能力的子智能体执行，并返回每个子智能体的结果。"
                + "只用于需要多领域协作或需要并行处理的任务；简单问题或可直接用基础工具/MCP 完成的，"
                + "不要调用本工具。子智能体看不到本对话历史，因此 instruction 必须自包含"
                + "（写清目标、输入、期望输出）。可用 agentId 见系统提示中的子智能体清单。";
    }

    @Override
    public Map<String, Object> getParameters() {
        Map<String, Object> task = Map.of(
                "type", "object",
                "properties", Map.of(
                        "agentId", Map.of("type", "string", "description", "子智能体 id"),
                        "instruction", Map.of("type", "string",
                                "description", "自包含的子任务说明：目标、已知信息、期望输出格式")),
                "required", List.of("agentId", "instruction"));
        return Map.of(
                "type", "object",
                "properties", Map.of(
                        "tasks", Map.of("type", "array", "items", task,
                                "description", "要执行的子任务列表"),
                        "parallel", Map.of("type", "boolean",
                                "description", "true=并发执行（默认）；false=按顺序执行并把前序结果带给后续")),
                "required", List.of("tasks"));
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        return Mono.fromCallable(() -> execute(param))
                .subscribeOn(Schedulers.boundedElastic())
                .onErrorResume(e -> {
                    log.warn("dispatch_agents failed: {}", e.toString());
                    return Mono.just(ToolResultBlock.error("编排执行失败: " + e.getMessage()));
                });
    }

    private ToolResultBlock execute(ToolCallParam param) throws Exception {
        RuntimeContext rc = param.getRuntimeContext();
        String userId = rc == null || rc.getUserId() == null ? "anonymous" : rc.getUserId();
        String sessionId = rc == null || rc.getSessionId() == null ? "default" : rc.getSessionId();
        RunEventSink sink = rc == null ? null : rc.get(RunEventSink.KEY, RunEventSink.class);
        String sharedContext = rc == null ? null
                : rc.get(ContextInjectionMiddleware.CONTEXT_KEY, String.class);
        String modelProfileId = rc == null ? null
                : rc.get(OrchestrationService.ATTR_MODEL_PROFILE, String.class);
        CitationCollector collector = rc == null ? null
                : rc.get(CitationCollector.KEY, CitationCollector.class);

        List<TaskSpec> specs = parse(param.getInput());
        if (specs.isEmpty()) {
            return ToolResultBlock.error("tasks 不能为空");
        }
        if (specs.size() > maxAgents) {
            String message = "一次最多调度 " + maxAgents + " 个子任务（当前 " + specs.size()
                    + " 个），请拆分为多次 dispatch_agents 调用。";
            if (sink != null) {
                sink.emit("agent_error", Map.of("error", message));
            }
            return ToolResultBlock.error(message);
        }

        Boolean requestedParallel = param.getInput() == null ? null
                : asBoolean(param.getInput().get("parallel"));
        Boolean defaultParallel = rc == null ? null
                : rc.get(OrchestrationService.ATTR_PARALLEL, Boolean.class);
        boolean parallel = requestedParallel != null
                ? requestedParallel
                : !Boolean.FALSE.equals(defaultParallel);

        // worker 可能阻塞很久，周期事件既给前端“仍在执行”的反馈，也避免主 Flux 触发 idle timeout。
        Disposable heartbeat = startHeartbeat(sink, userId, sessionId, specs.size());
        List<TaskResult> results;
        try {
            results = parallel
                    ? runParallel(specs, userId, sessionId, sharedContext, sink, modelProfileId, collector)
                    : runSequential(specs, userId, sessionId, sharedContext, sink, modelProfileId, collector);
        } finally {
            if (heartbeat != null) heartbeat.dispose();
        }

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("results", results == null ? List.of() : results);
        String json = objectMapper.writeValueAsString(payload);
        return ToolResultBlock.text("以下是各子智能体的原始输出（JSON）。请基于它们综合回答用户，"
                + "不要逐字复述内部结构：\n" + json);
    }

    private List<TaskResult> runParallel(List<TaskSpec> specs, String userId, String sessionId,
                                         String sharedContext, RunEventSink sink,
                                         String modelProfileId, CitationCollector collector) {
        int concurrency = Math.min(specs.size(), Math.max(1, maxAgents));
        List<TaskResult> results = Flux.fromIterable(specs)
                .flatMapSequential(spec -> Mono.fromCallable(
                                () -> runOne(spec, userId, sessionId, sharedContext, sink,
                                        modelProfileId, collector, ""))
                        .subscribeOn(Schedulers.boundedElastic()), concurrency)
                .collectList()
                .block();
        return results == null ? List.of() : results;
    }

    private List<TaskResult> runSequential(List<TaskSpec> specs, String userId, String sessionId,
                                           String sharedContext, RunEventSink sink,
                                           String modelProfileId, CitationCollector collector) {
        List<TaskResult> results = new ArrayList<>();
        String prior = "";
        for (TaskSpec spec : specs) {
            TaskResult result = runOne(spec, userId, sessionId, sharedContext, sink,
                    modelProfileId, collector, prior);
            results.add(result);
            if (result.ok() && result.output() != null && !result.output().isBlank()) {
                prior = truncate(prior + "\n\n[" + result.name() + " 的结果]\n" + result.output(),
                        MAX_PRIOR_CHARS);
            }
        }
        return results;
    }

    private TaskResult runOne(TaskSpec spec, String userId, String sessionId,
                              String sharedContext, RunEventSink sink, String modelProfileId,
                              CitationCollector collector, String prior) {
        AgentBase worker = registry.getAgent(spec.agentId()).orElse(null);
        if (worker == null || EXCLUDED.contains(spec.agentId()) || !worker.isEnabled()) {
            String error = "未知或不可调度的 agentId: " + spec.agentId();
            if (sink != null) {
                sink.emit("agent_error", Map.of(
                        "index", spec.index(),
                        "agentId", spec.agentId(),
                        "agentName", spec.agentId(),
                        "error", error));
            }
            return TaskResult.failed(spec, spec.agentId(), error);
        }

        String instruction = spec.instruction();
        if (prior != null && !prior.isBlank()) {
            instruction = instruction + "\n\n[前序任务结果]\n" + prior;
        }
        if (sink != null) {
            sink.emit("agent_start", Map.of(
                    "index", spec.index(),
                    "agentId", spec.agentId(),
                    "agentName", worker.getAgentName(),
                    "task", truncate(instruction, 200)));
        }

        Map<String, Object> attributes = new HashMap<>();
        if (collector != null) {
            attributes.put(CitationCollector.KEY, collector);
        }

        try {
            String output = worker.processStreaming(instruction, userId, sessionId, sharedContext,
                    attributes, modelProfileId, Duration.ofSeconds(Math.max(1, workerTimeoutSeconds)),
                    event -> forwardWorkerEvent(sink, spec, worker.getAgentName(), event));
            String safeOutput = output == null ? "" : output;
            if (sink != null) {
                sink.emit("agent_result", Map.of(
                        "index", spec.index(),
                        "agentId", spec.agentId(),
                        "agentName", worker.getAgentName(),
                        "status", "ok",
                        "output", truncate(safeOutput, 4000)));
            }
            return TaskResult.ok(spec, worker.getAgentName(), truncate(safeOutput, workerOutputMaxChars));
        } catch (Exception e) {
            worker.interrupt(userId, sessionId);
            String error = e.getMessage() == null ? e.toString() : e.getMessage();
            if (sink != null) {
                sink.emit("agent_result", Map.of(
                        "index", spec.index(),
                        "agentId", spec.agentId(),
                        "agentName", worker.getAgentName(),
                        "status", "error",
                        "error", error));
                sink.emit("agent_error", Map.of(
                        "index", spec.index(),
                        "agentId", spec.agentId(),
                        "agentName", worker.getAgentName(),
                        "error", error));
            }
            return TaskResult.failed(spec, worker.getAgentName(), error);
        }
    }

    private void forwardWorkerEvent(RunEventSink sink, TaskSpec spec, String agentName,
                                    StreamEvent event) {
        if (sink == null || event == null) return;
        String type = event.type();
        Map<?, ?> data = event.data() instanceof Map<?, ?> map ? map : Map.of();
        switch (type) {
            case "tool_call" -> sink.emit("agent_tool", toolEvent(spec, agentName, "call", data));
            case "tool_call_end" -> sink.emit("agent_tool", toolEvent(spec, agentName, "call_end", data));
            case "tool_result_start" ->
                    sink.emit("agent_tool", toolEvent(spec, agentName, "result_start", data));
            case "tool_result_end" ->
                    sink.emit("agent_tool", toolEvent(spec, agentName, "done", data));
            case "model_usage" -> {
                Map<String, Object> usage = new LinkedHashMap<>();
                data.forEach((key, value) -> {
                    if (key != null) usage.put(key.toString(), value);
                });
                usage.put("index", spec.index());
                usage.put("agentId", spec.agentId());
                usage.put("agentName", agentName);
                // 沿用 model_usage 事件名，ChatService 会把它累加进本轮 token 统计。
                sink.emit("model_usage", usage);
            }
            case "error" -> {
                Object message = data.get("message");
                sink.emit("agent_error", Map.of(
                        "index", spec.index(),
                        "agentId", spec.agentId(),
                        "agentName", agentName,
                        "error", message == null ? "worker 执行失败" : message.toString()));
            }
            default -> {
                // thinking / tool_result 文本 / agent_end 不转发：文本由 agent_result 汇总，
                // tool_result 可能很大，agent_end 会提前结束制流。
            }
        }
    }

    private Map<String, Object> toolEvent(TaskSpec spec, String agentName, String phase,
                                          Map<?, ?> data) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("index", spec.index());
        payload.put("agentId", spec.agentId());
        payload.put("agentName", agentName);
        payload.put("phase", phase);
        payload.put("tool", text(data.get("name")));
        payload.put("callId", text(data.get("callId")));
        payload.put("state", text(data.get("state")));
        return payload;
    }

    private Disposable startHeartbeat(RunEventSink sink, String userId, String sessionId, int tasks) {
        if (sink == null) return null;
        long seconds = Math.max(1, heartbeatSeconds);
        return Flux.interval(Duration.ofSeconds(seconds))
                .subscribe(ignored -> sink.emit("agent_progress", Map.of(
                        "userId", userId,
                        "sessionId", sessionId,
                        "tasks", tasks)));
    }

    private List<TaskSpec> parse(Map<String, Object> input) {
        List<TaskSpec> specs = new ArrayList<>();
        Object raw = input == null ? null : input.get("tasks");
        if (!(raw instanceof List<?> list)) {
            return specs;
        }
        int index = 0;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Object id = map.get("agentId");
            Object instruction = map.get("instruction");
            if (id == null || instruction == null || instruction.toString().isBlank()) {
                continue;
            }
            specs.add(new TaskSpec(index++, id.toString(), instruction.toString()));
        }
        return specs;
    }

    private static Boolean asBoolean(Object value) {
        if (value instanceof Boolean bool) return bool;
        if (value == null) return null;
        String text = value.toString().trim();
        if ("true".equalsIgnoreCase(text)) return true;
        if ("false".equalsIgnoreCase(text)) return false;
        return null;
    }

    private static String text(Object value) {
        return value == null ? "" : value.toString();
    }

    private String truncate(String text, int max) {
        if (text == null) return "";
        if (max <= 0 || text.length() <= max) return text;
        return text.substring(0, max) + "…（已截断）";
    }

    private record TaskSpec(int index, String agentId, String instruction) {
    }

    public record TaskResult(int index, String agentId, String name, boolean ok,
                             String output, String error) {
        static TaskResult ok(TaskSpec spec, String name, String output) {
            return new TaskResult(spec.index(), spec.agentId(), name, true, output, null);
        }

        static TaskResult failed(TaskSpec spec, String name, String error) {
            return new TaskResult(spec.index(), spec.agentId(), name, false, null, error);
        }
    }
}
