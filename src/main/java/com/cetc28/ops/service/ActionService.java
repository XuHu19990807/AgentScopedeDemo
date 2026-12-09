package com.cetc28.ops.service;

import com.cetc28.identity.IdentityIds;
import com.cetc28.ops.action.ActionContext;
import com.cetc28.ops.action.ActionResult;
import com.cetc28.ops.action.OpsAction;
import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsActionLog;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.ActionSpec;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * 动作执行统一入口：分级 → 审批校验 → 幂等 → 超时 → 审计。
 *
 * <p>任何绕过本类直接调用 {@link OpsAction} 的代码都视为安全缺陷。
 */
@Service
public class ActionService {

    private static final Logger log = LoggerFactory.getLogger(ActionService.class);

    private final Map<String, OpsAction> actions = new LinkedHashMap<>();
    private final OpsStore store;
    private final OpsJson json;
    private final SafetyPolicy policy;
    private final OpsProperties props;
    private final ExecutorService executor = Executors.newFixedThreadPool(4, r -> {
        Thread t = new Thread(r, "ops-action");
        t.setDaemon(true);
        return t;
    });

    public ActionService(List<OpsAction> actionList, OpsStore store, OpsJson json,
                         SafetyPolicy policy, OpsProperties props) {
        this.store = store;
        this.json = json;
        this.policy = policy;
        this.props = props;
        for (OpsAction action : actionList) {
            actions.put(action.type(), action);
        }
    }

    public OpsEnums.ActionLevel levelOf(ActionSpec spec) {
        return policy.levelOf(spec);
    }

    public boolean needsApproval(ActionSpec spec, OpsTask task) {
        return policy.needsApproval(spec, task);
    }

    public boolean supported(String command) {
        return command != null && actions.containsKey(command);
    }

    /**
     * 执行一个动作。返回 ok=false 不代表系统异常，而是"该动作没有成功"，由引擎决定升级/回滚/告警。
     */
    public ActionResult execute(String runId, OpsTask task, OpsIncident incident,
                                ActionSpec spec, String stepId, String approvedBy) {
        if (spec == null || spec.getCommand() == null) {
            return ActionResult.fail("动作缺少 command");
        }
        OpsEnums.ActionLevel level = policy.levelOf(spec);
        if (policy.needsApproval(spec, task) && (approvedBy == null || approvedBy.isBlank())) {
            return ActionResult.fail("动作级别 " + level + " 需要审批后才能执行：" + title(spec));
        }
        OpsAction action = actions.get(spec.getCommand());
        if (action == null) {
            return ActionResult.fail("未注册的动作类型: " + spec.getCommand());
        }
        String missing = missingParams(spec);
        if (missing != null) {
            // 模型偶尔只给动作名不给参数（例如 http 未带 url）：跳过而不是让整次运行失败。
            log.info("动作缺少必要参数，跳过: {} {} ({})", spec.getCommand(), title(spec), missing);
            return ActionResult.skipped("缺少必要参数： " + missing);
        }
        String idem = idempotencyKey(runId, stepId, spec);
        if (store.actionLogExists(idem)) {
            log.info("动作已执行（幂等命中）: {} {}", idem, title(spec));
            return ActionResult.ok("幂等命中：该动作此前已执行");
        }

        OpsActionLog entry = OpsActionLog.builder()
                .logId(IdentityIds.of("opsl"))
                .runId(runId)
                .stepId(stepId)
                .actionType(spec.getCommand())
                .actionLevel(level.name())
                .target(targetOf(spec))
                .params(spec.getParams() == null ? new LinkedHashMap<>() : spec.getParams())
                .result("STARTED")
                .startedAt(System.currentTimeMillis())
                .idempotencyKey(idem)
                .approvedBy(approvedBy)
                .build();
        store.insertActionLog(entry);

        ActionContext context = ActionContext.builder()
                .task(task)
                .incident(incident)
                .spec(spec)
                .stepId(stepId)
                .approvedBy(approvedBy)
                .build();
        ActionResult result;
        CompletableFuture<ActionResult> future = CompletableFuture.supplyAsync(() -> {
            try {
                return action.execute(context);
            } catch (Exception e) {
                log.warn("动作执行异常 {}: {}", spec.getCommand(), e.toString());
                return ActionResult.fail("动作异常: " + e.getMessage());
            }
        }, executor);
        try {
            result = future.get(Math.max(3, props.getActions().getTimeoutSeconds()), TimeUnit.SECONDS);
        } catch (Exception e) {
            future.cancel(true);
            result = ActionResult.fail("动作超时或中断: " + e.getMessage());
        }
        long finishedAt = System.currentTimeMillis();
        String finalResult = result.ok() ? "DONE" : "FAILED";
        store.updateActionLog(entry.getLogId(), finalResult, result.output(), result.error(), finishedAt);
        return result;
    }

    private String title(ActionSpec spec) {
        return spec.getTitle() == null ? spec.getCommand() : spec.getTitle();
    }

    /** 返回缺失的必要参数名；无缺失返回 null。http 的 url 允许回退到被监控资源地址。 */
    private String missingParams(ActionSpec spec) {
        Map<String, Object> params = spec.getParams() == null ? Map.of() : spec.getParams();
        switch (String.valueOf(spec.getCommand())) {
            case "restartService":
                if (blank(params.get("unit")) && blank(params.get("container"))
                        && blank(params.get("service")) && blank(params.get("name"))) {
                    return "unit/container";
                }
                return null;
            case "mcp":
                return blank(params.get("tool")) ? "tool" : null;
            default:
                return null;
        }
    }

    private static boolean blank(Object value) {
        return value == null || String.valueOf(value).isBlank();
    }

    private String targetOf(ActionSpec spec) {
        Map<String, Object> params = spec.getParams();
        if (params == null) return null;
        Object target = params.get("unit");
        if (target == null) target = params.get("container");
        if (target == null) target = params.get("url");
        return target == null ? null : String.valueOf(target);
    }

    private String idempotencyKey(String runId, String stepId, ActionSpec spec) {
        String raw = runId + "|" + stepId + "|" + spec.getCommand() + "|" + json.write(spec.getParams());
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest).substring(0, 48);
        } catch (Exception e) {
            return raw.length() > 120 ? raw.substring(0, 120) : raw;
        }
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }
}
