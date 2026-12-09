package com.cetc28.ops.service;

import com.cetc28.ops.action.ActionResult;
import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsApproval;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.domain.OpsResource;
import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsRunStep;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.ActionSpec;
import com.cetc28.ops.dto.Diagnosis;
import com.cetc28.ops.dto.ProbeReport;
import com.cetc28.ops.dto.TaskSpec;
import com.cetc28.ops.dto.Verdict;
import com.cetc28.ops.probe.ProbingService;
import com.cetc28.ops.util.OpsId;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 长任务执行引擎：一次 run 的状态机。
 *
 * <pre>
 * PROBING → VERDICT →[正常]→ 直接结束
 *                  →[故障]→ DIAGNOSING → PLANNING →[需审批]→ 挂起等待审批（线程归还）
 *                                                   →[不需]→ ACTING → VERIFYING → REPORTING → 结束
 * </pre>
 *
 * <p>三个关键设计：
 * <ol>
 *   <li>线程只占"活跃执行"的时间：等待审批、等待下一次调度时 run 落库、线程归还。</li>
 *   <li>每一步都写检查点（checkpoint）+ 事件（OPS_EVENT），服务器重启后可从断点继续、也能回放。</li>
 *   <li>探测阶段零 LLM 消耗；只有确认故障才调用诊断 Agent。</li>
 * </ol>
 */
@Service
public class OpsRunEngine {

    private static final Logger log = LoggerFactory.getLogger(OpsRunEngine.class);

    private final OpsProperties props;
    private final OpsStore store;
    private final OpsJson json;
    private final ProbingService probing;
    private final VerdictEngine verdicts;
    private final OpsDiagnosisService diagnosis;
    private final ActionService actions;
    private final SafetyPolicy safety;
    private final OpsEventService events;
    private final NotificationService notifications;
    private final OpsTaskService tasks;
    private final ConversationPoster poster;

    private final ExecutorService pool;
    private final Set<String> driving = ConcurrentHashMap.newKeySet();
    private final AtomicInteger stepSeq = new AtomicInteger();

    public OpsRunEngine(OpsProperties props, OpsStore store, OpsJson json, ProbingService probing,
                        VerdictEngine verdicts, OpsDiagnosisService diagnosis, ActionService actions,
                        SafetyPolicy safety, OpsEventService events, NotificationService notifications,
                        OpsTaskService tasks, ConversationPoster poster) {
        this.props = props;
        this.store = store;
        this.json = json;
        this.probing = probing;
        this.verdicts = verdicts;
        this.diagnosis = diagnosis;
        this.actions = actions;
        this.safety = safety;
        this.events = events;
        this.notifications = notifications;
        this.tasks = tasks;
        this.poster = poster;
        int size = Math.max(2, props.getScheduler().getMaxConcurrentTasks());
        this.pool = Executors.newFixedThreadPool(size, r -> {
            Thread t = new Thread(r, "ops-run-" + System.nanoTime() % 1000);
            t.setDaemon(true);
            return t;
        });
    }

    /** 提交一次运行（调度触发或手动触发），立即返回 QUEUED 的 run。 */
    public OpsRun submit(OpsTask task, OpsEnums.TriggerType trigger) {
        if (!props.isEnabled()) {
            throw new IllegalStateException("运维长任务模块未启用（ops.enabled=false）");
        }
        long now = System.currentTimeMillis();
        OpsRun run = OpsRun.builder()
                .runId(OpsId.run())
                .taskId(task.getTaskId())
                .triggerType(trigger)
                .status(OpsEnums.RunStatus.QUEUED)
                .stage(OpsEnums.RunStage.PROBING)
                .attempt(0)
                .startedAt(now)
                .heartbeatAt(now)
                .checkpoint(new LinkedHashMap<>())
                .build();
        store.insertRun(run);
        events.emit(run.getRunId(), OpsEventService.RUN_START,
                payload("taskId", task.getTaskId(), "trigger", trigger.name(), "title", task.getTitle()));
        pool.execute(() -> drive(run.getRunId(), task.getTaskId()));
        return run;
    }

    /** 审批通过后继续执行：把线程重新拉起来，从 ACTING 阶段接着跑。 */
    public void resumeFromApproval(String approvalId, String approver) {
        OpsApproval approval = store.findApproval(approvalId);
        if (approval == null) {
            throw new IllegalArgumentException("审批不存在: " + approvalId);
        }
        if (approval.getStatus() != OpsEnums.ApprovalStatus.APPROVED) {
            throw new IllegalStateException("审批尚未通过: " + approvalId);
        }
        OpsRun run = store.findRun(approval.getRunId());
        if (run == null) {
            throw new IllegalArgumentException("运行不存在: " + approval.getRunId());
        }
        run.getCheckpoint().put("approvedActions", json.write(approval.getActions()));
        run.getCheckpoint().put("approvedBy", approver == null ? "unknown" : approver);
        run.setStatus(OpsEnums.RunStatus.RUNNING);
        run.setStage(OpsEnums.RunStage.ACTING);
        run.setHeartbeatAt(System.currentTimeMillis());
        store.updateRun(run);
        String taskId = run.getTaskId();
        pool.execute(() -> drive(run.getRunId(), taskId));
    }

    private void drive(String runId, String taskId) {
        if (!driving.add(runId)) {
            log.debug("run {} 已有执行线程，跳过重复驱动", runId);
            return;
        }
        try {
            OpsRun run = store.findRun(runId);
            OpsTask task = store.findTask(taskId);
            pipeline(run, task);
        } catch (Throwable t) {
            log.error("运维运行失败 run={}", runId, t);
            failRun(runId, t);
        } finally {
            driving.remove(runId);
        }
    }

    private void pipeline(OpsRun run, OpsTask task) {
        if (run == null) {
            return;
        }
        if (task == null || task.isDeleted()) {
            finish(run, OpsEnums.RunStatus.CANCELLED, "任务已删除");
            return;
        }
        long now = System.currentTimeMillis();
        if (task.getExpiresAt() != null && task.getExpiresAt() > 0 && now > task.getExpiresAt()) {
            store.updateTaskStatus(task.getTaskId(), OpsEnums.TaskStatus.EXPIRED);
            finish(run, OpsEnums.RunStatus.CANCELLED, "任务已过期");
            return;
        }
        if (run.getStage() == OpsEnums.RunStage.ACTING) {
            continueAfterApproval(run, task);
            return;
        }

        run.setStatus(OpsEnums.RunStatus.RUNNING);
        run.setStage(OpsEnums.RunStage.PROBING);
        run.setAttempt(run.getAttempt() + 1);
        run.setStartedAt(now);
        run.setHeartbeatAt(now);
        store.updateRun(run);

        OpsRunStep probeStep = startStep(run, "probe", "探测资源状态");
        List<ProbeReport> reports = probeAll(task);
        completeStep(probeStep, reports.isEmpty() ? "ERROR" : "OK", json.write(reports), null);
        run.getCheckpoint().put("reports", json.write(reports));
        events.emit(run.getRunId(), OpsEventService.PROBE, reports);

        Verdict verdict = verdicts.evaluate(task.getTaskId(), reports);
        run.getCheckpoint().put("verdict", json.write(verdict));
        save(run);
        events.emit(run.getRunId(), OpsEventService.VERDICT, verdict);
        if (!verdict.isFault()) {
            handleHealthy(run, task, reports);
            return;
        }

        OpsIncident incident = openIncident(run, task, reports, verdict);
        run.setIncidentId(incident.getIncId());
        run.setStage(OpsEnums.RunStage.DIAGNOSING);
        save(run);

        OpsRunStep diagStep = startStep(run, "diagnose", "根因诊断");
        Diagnosis diagn = diagnosis.diagnose(task, run, incident, reports, collectEvidence(task, reports));
        run.getCheckpoint().put("diagnosis", json.write(diagn));
        run.setDegraded(diagn.isDegraded());
        save(run);
        completeStep(diagStep, diagn.isDegraded() ? "DEGRADED" : "OK", json.write(diagn),
                diagn.isDegraded() ? diagn.getSummary() : null);
        persistDiagnosis(incident, diagn);
        events.emit(run.getRunId(), OpsEventService.DIAGNOSIS, diagn);

        if (diagn.isDegraded()) {
            finish(run, OpsEnums.RunStatus.FAILED, "诊断不可用，需要人工介入: " + diagn.getSummary());
            notifySafe(task.getUserId(), OpsEnums.NotificationType.RUN_FAILED, incident.getSeverity(),
                    "监控任务诊断失败：" + task.getTitle(), diagn.getSummary(),
                    task.getTaskId(), run.getRunId(), incident.getIncId());
            return;
        }

        OpsRunStep planStep = startStep(run, "plan", "生成处置计划");
        List<ActionSpec> plan = buildPlan(diagn);
        run.getCheckpoint().put("plan", json.write(plan));
        run.setStage(OpsEnums.RunStage.ACTING);
        save(run);
        completeStep(planStep, "OK", json.write(plan), null);
        events.emit(run.getRunId(), OpsEventService.PLAN, plan);

        List<ActionSpec> auto = new ArrayList<>();
        List<ActionSpec> pending = new ArrayList<>();
        for (ActionSpec spec : plan) {
            if (safety.needsApproval(spec, task)) {
                pending.add(spec);
            } else {
                auto.add(spec);
            }
        }

        if (!auto.isEmpty()) {
            act(run, task, incident, auto, "auto(R0/R1)");
        }
        if (!pending.isEmpty()) {
            requestApproval(run, task, incident, pending);
            return;
        }
        verifyAndReport(run, task, incident, diagn);
    }

    /** 审批通过后的续跑：执行已批准动作 → 验证 → 报告。 */
    private void continueAfterApproval(OpsRun run, OpsTask task) {
        String approvedJson = stringOf(run.getCheckpoint().get("approvedActions"));
        if (approvedJson == null || approvedJson.isBlank()) {
            finish(run, OpsEnums.RunStatus.FAILED, "审批已通过但缺少已批准动作");
            return;
        }
        List<ActionSpec> approved = json.readList(approvedJson, ActionSpec.class);
        String approver = stringOf(run.getCheckpoint().get("approvedBy"));
        OpsIncident incident = run.getIncidentId() == null ? null : store.findIncident(run.getIncidentId());
        if (incident == null) {
            incident = openIncidentFromRun(run, task);
        }
        events.emit(run.getRunId(), OpsEventService.STEP,
                payload("stage", "ACTING", "approvedBy", approver, "actions", approved.size()));
        boolean ok = act(run, task, incident, approved, approver == null ? "unknown" : approver);
        if (!ok) {
            log.warn("run {} 部分动作未成功，仍进入验证阶段", run.getRunId());
        }
        Diagnosis diagn = null;
        String diagnJson = stringOf(run.getCheckpoint().get("diagnosis"));
        if (diagnJson != null && !diagnJson.isBlank()) {
            diagn = json.read(diagnJson, Diagnosis.class);
        }
        verifyAndReport(run, task, incident, diagn);
    }

    private void handleHealthy(OpsRun run, OpsTask task, List<ProbeReport> reports) {
        long now = System.currentTimeMillis();
        OpsIncident active = store.findActiveIncident(task.getTaskId());
        String summary = "监控正常：" + reports.size() + " 个资源全部可用";
        run.setStage(OpsEnums.RunStage.REPORTING);
        if (active != null) {
            active.setStatus(OpsEnums.IncidentStatus.RESOLVED);
            active.setResolvedAt(now);
            store.updateIncident(active);
            verdicts.reset(task.getTaskId(), active.getResourceId());
            summary = "监控已恢复：" + (active.getTitle() == null ? task.getTitle() : active.getTitle());
            notifySafe(task.getUserId(), OpsEnums.NotificationType.RECOVERED, active.getSeverity(),
                    "监控已恢复：" + task.getTitle(), summary, task.getTaskId(), run.getRunId(), active.getIncId());
            poster.postReport(task.getConversationId(), task.getTaskId(), run.getRunId(), summary);
        }
        events.emit(run.getRunId(), OpsEventService.REPORT, payload("summary", summary, "healthy", true));
        finish(run, OpsEnums.RunStatus.DONE, summary);
    }

    private OpsIncident openIncident(OpsRun run, OpsTask task, List<ProbeReport> reports, Verdict verdict) {
        OpsIncident existing = store.findOpenIncident(task.getTaskId(), verdict.getFingerprint());
        if (existing != null) {
            existing.setRunId(run.getRunId());
            store.updateIncident(existing);
            return existing;
        }
        long now = System.currentTimeMillis();
        String title = task.getTitle();
        if (!reports.isEmpty() && reports.get(0).getName() != null) {
            title = reports.get(0).getName() + " 异常";
        }
        OpsIncident incident = OpsIncident.builder()
                .incId(OpsId.incident())
                .taskId(task.getTaskId())
                .resourceId(reports.isEmpty() ? null : reports.get(0).getResourceId())
                .userId(task.getUserId())
                .severity(verdict.getSeverity() == null ? "P3" : verdict.getSeverity())
                .title(title)
                .symptom(verdict.getReason())
                .fingerprint(verdict.getFingerprint())
                .status(OpsEnums.IncidentStatus.OPEN)
                .openedAt(now)
                .runId(run.getRunId())
                .build();
        incident.setEvidence(evidenceOf(reports));
        store.insertIncident(incident);
        events.emit(run.getRunId(), "incident_open",
                payload("incidentId", incident.getIncId(), "severity", incident.getSeverity(),
                        "title", incident.getTitle()));
        notifySafe(task.getUserId(), OpsEnums.NotificationType.INCIDENT_OPEN, incident.getSeverity(),
                "检测到故障：" + incident.getTitle(), verdict.getReason(),
                task.getTaskId(), run.getRunId(), incident.getIncId());
        poster.postIncident(task.getConversationId(), task.getTaskId(), run.getRunId(),
                incident.getIncId(), incident.getTitle(), incident.getSeverity());
        return incident;
    }

    private OpsIncident openIncidentFromRun(OpsRun run, OpsTask task) {
        OpsIncident incident = OpsIncident.builder()
                .incId(OpsId.incident())
                .taskId(task.getTaskId())
                .userId(task.getUserId())
                .severity("P3")
                .title(task.getTitle())
                .symptom("审批恢复时缺少事件记录")
                .status(OpsEnums.IncidentStatus.OPEN)
                .openedAt(System.currentTimeMillis())
                .runId(run.getRunId())
                .build();
        store.insertIncident(incident);
        run.setIncidentId(incident.getIncId());
        save(run);
        return incident;
    }

    private boolean act(OpsRun run, OpsTask task, OpsIncident incident, List<ActionSpec> plan, String approvedBy) {
        boolean allOk = true;
        for (ActionSpec spec : plan) {
            String name = spec.getCommand() == null ? "action" : spec.getCommand();
            OpsRunStep step = startStep(run, "action:" + name,
                    spec.getTitle() == null ? "执行 " + name : spec.getTitle());
            ActionResult result = actions.execute(run.getRunId(), task, incident, spec, step.getStepId(), approvedBy);
            if (result.skipped()) {
                // 参数不全的动作不执行，也不计为失败：保持处置链继续，最终由验证步骤给出结论。
                completeStep(step, "SKIPPED", null, result.error());
                events.emit(run.getRunId(), OpsEventService.ACTION,
                        payload("action", spec, "ok", false, "skipped", true,
                                "error", result.error() == null ? "" : result.error(),
                                "approvedBy", approvedBy));
                continue;
            }
            completeStep(step, result.ok() ? "OK" : "FAILED", result.ok() ? result.output() : null,
                    result.ok() ? null : result.error());
            events.emit(run.getRunId(), OpsEventService.ACTION,
                    payload("action", spec, "ok", result.ok(),
                            "output", result.output() == null ? "" : result.output(),
                            "error", result.error() == null ? "" : result.error(),
                            "approvedBy", approvedBy));
            if (!result.ok()) {
                allOk = false;
                if ("R0".equalsIgnoreCase(spec.getLevel())) {
                    continue;
                }
                break;
            }
        }
        return allOk;
    }

    private void requestApproval(OpsRun run, OpsTask task, OpsIncident incident, List<ActionSpec> pending) {
        long now = System.currentTimeMillis();
        OpsApproval approval = OpsApproval.builder()
                .aprId(OpsId.approval())
                .runId(run.getRunId())
                .incidentId(incident == null ? null : incident.getIncId())
                .actionLevel(highestLevel(pending))
                .actions(pending)
                .status(OpsEnums.ApprovalStatus.PENDING)
                .requestedAt(now)
                .expiresAt(now + Math.max(1, props.getActions().getApprovalTtlMinutes()) * 60_000L)
                .build();
        store.insertApproval(approval);
        run.setStatus(OpsEnums.RunStatus.WAITING_APPROVAL);
        run.getCheckpoint().put("approvalId", approval.getAprId());
        save(run);
        events.emit(run.getRunId(), OpsEventService.APPROVAL_REQUIRED,
                payload("approvalId", approval.getAprId(), "actions", pending));
        String summary = pending.size() + " 个动作等待确认（最高 " + approval.getActionLevel() + "）";
        notifySafe(task.getUserId(), OpsEnums.NotificationType.APPROVAL_PENDING,
                incident == null ? "P3" : incident.getSeverity(),
                "处置审批待确认：" + task.getTitle(), summary,
                task.getTaskId(), run.getRunId(), incident == null ? null : incident.getIncId());
        poster.postApproval(task.getConversationId(), task.getTaskId(), run.getRunId(),
                incident == null ? null : incident.getIncId(), approval.getAprId(), summary);
    }

    private void verifyAndReport(OpsRun run, OpsTask task, OpsIncident incident, Diagnosis diagn) {
        run.setStage(OpsEnums.RunStage.VERIFYING);
        run.setHeartbeatAt(System.currentTimeMillis());
        save(run);
        OpsRunStep verifyStep = startStep(run, "verify", "验证恢复");
        List<ProbeReport> after = probeAll(task);
        boolean recovered = !after.isEmpty() && after.stream().allMatch(ProbeReport::isUp);
        run.getCheckpoint().put("after", json.write(after));
        completeStep(verifyStep, recovered ? "OK" : "FAILED", json.write(after),
                recovered ? null : "动作执行后仍有资源不可用");
        events.emit(run.getRunId(), OpsEventService.VERIFY, after);

        long now = System.currentTimeMillis();
        String summary = buildSummary(task, incident, diagn, after, recovered);
        if (incident != null) {
            incident.setStatus(recovered ? OpsEnums.IncidentStatus.RESOLVED : OpsEnums.IncidentStatus.MITIGATING);
            if (recovered) {
                incident.setResolvedAt(now);
            }
            store.updateIncident(incident);
        }
        run.setStage(OpsEnums.RunStage.REPORTING);
        events.emit(run.getRunId(), OpsEventService.REPORT, payload("summary", summary, "recovered", recovered));
        poster.postReport(task.getConversationId(), task.getTaskId(), run.getRunId(), summary);
        if (recovered) {
            verdicts.reset(task.getTaskId(), after.isEmpty() ? null : after.get(0).getResourceId());
            notifySafe(task.getUserId(), OpsEnums.NotificationType.RECOVERED,
                    incident == null ? "P3" : incident.getSeverity(),
                    "故障已处置：" + task.getTitle(), summary,
                    task.getTaskId(), run.getRunId(), incident == null ? null : incident.getIncId());
            finish(run, OpsEnums.RunStatus.DONE, summary);
        } else {
            notifySafe(task.getUserId(), OpsEnums.NotificationType.ACTION_DONE,
                    incident == null ? "P2" : incident.getSeverity(),
                    "处置未完全恢复：" + task.getTitle(), summary,
                    task.getTaskId(), run.getRunId(), incident == null ? null : incident.getIncId());
            finish(run, OpsEnums.RunStatus.FAILED, summary);
        }
    }

    private List<ProbeReport> probeAll(OpsTask task) {
        List<ProbeReport> reports = new ArrayList<>();
        if (task.getSpec() == null || task.getSpec().getResources() == null) {
            return reports;
        }
        for (TaskSpec.ResourceSpec spec : task.getSpec().getResources()) {
            OpsResource resource = OpsResource.builder()
                    .resId(spec.getResourceId())
                    .userId(task.getUserId())
                    .resName(spec.getName())
                    .resType(spec.getType())
                    .target(spec.getTarget())
                    .params(spec.getParams())
                    .secretRef(spec.getSecretRef())
                    .enabled(true)
                    .build();
            try {
                reports.add(probing.probe(resource, null));
            } catch (Exception e) {
                log.warn("探测失败 task={} resource={}: {}", task.getTaskId(), spec.getResourceId(), e.toString());
                reports.add(ProbeReport.builder()
                        .resourceId(spec.getResourceId())
                        .name(spec.getName())
                        .type(spec.getType())
                        .up(false)
                        .message("探测异常: " + e.getMessage())
                        .checkedAt(System.currentTimeMillis())
                        .build());
            }
        }
        return reports;
    }

    private List<ActionSpec> buildPlan(Diagnosis diagn) {
        List<ActionSpec> plan = new ArrayList<>();
        if (diagn != null && diagn.getActions() != null) {
            for (ActionSpec spec : diagn.getActions()) {
                if (spec != null && spec.getCommand() != null && actions.supported(spec.getCommand())) {
                    plan.add(spec);
                }
            }
        }
        if (plan.isEmpty()) {
            plan.add(ActionSpec.builder()
                    .actionId("manual-1")
                    .level("R0")
                    .title("人工介入")
                    .command("manual")
                    .expected("由人工确认处置方案")
                    .timeoutSeconds(props.getActions().getTimeoutSeconds())
                    .build());
        }
        return plan;
    }

    private void persistDiagnosis(OpsIncident incident, Diagnosis diagn) {
        if (incident == null || diagn == null) {
            return;
        }
        Map<String, Object> diagnosisMap = json.toMap(diagn);
        incident.setDiagnosis(diagnosisMap);
        List<Map<String, Object>> evidence = json.readListMap(json.write(diagn.getEvidence() == null
                ? List.of() : diagn.getEvidence()));
        incident.setEvidence(evidence);
        store.updateIncident(incident);
    }

    private List<Map<String, Object>> evidenceOf(List<ProbeReport> reports) {
        List<Map<String, Object>> list = new ArrayList<>();
        for (ProbeReport r : reports) {
            list.add(payload("source", "probe", "ref", r.getResourceId(),
                    "detail", (r.isUp() ? "OK " : "FAIL ") + (r.getMessage() == null ? "" : r.getMessage())));
        }
        return list;
    }

    private String collectEvidence(OpsTask task, List<ProbeReport> reports) {
        StringBuilder sb = new StringBuilder();
        sb.append("【探测结果】\n").append(json.write(reports)).append('\n');
        sb.append("【历史采样】\n");
        for (ProbeReport r : reports) {
            List<?> band = probing.band(r.getResourceId());
            sb.append(r.getResourceId()).append(": ").append(json.write(band)).append('\n');
        }
        if (task.getSpec() != null && task.getSpec().getChecks() != null) {
            sb.append("【判定阈值】\n").append(json.write(task.getSpec().getChecks())).append('\n');
        }
        return sb.toString();
    }

    private String buildSummary(OpsTask task, OpsIncident incident, Diagnosis diagn,
                                List<ProbeReport> after, boolean recovered) {
        StringBuilder sb = new StringBuilder();
        sb.append("## ").append(recovered ? "故障处置完成" : "故障处置未完全恢复").append('\n');
        sb.append("- 任务：").append(task.getTitle()).append('\n');
        if (incident != null) {
            sb.append("- 事件：").append(incident.getTitle()).append("（").append(incident.getSeverity()).append("）\n");
        }
        if (diagn != null && diagn.getSummary() != null) {
            sb.append("- 诊断：").append(diagn.getSummary()).append('\n');
            if (diagn.getProbableCause() != null) {
                sb.append("- 根因：").append(diagn.getProbableCause()).append('\n');
            }
        }
        sb.append("- 验证：").append(recovered ? "全部资源已恢复" : "仍有资源不可用").append('\n');
        for (ProbeReport r : after) {
            sb.append("  - ").append(r.getName()).append(": ").append(r.isUp() ? "up" : "down");
            if (r.getMessage() != null) {
                sb.append(" (").append(r.getMessage()).append(')');
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private OpsRunStep startStep(OpsRun run, String name, String input) {
        OpsRunStep step = OpsRunStep.builder()
                .stepId(OpsId.step())
                .runId(run.getRunId())
                .seq(stepSeq.incrementAndGet())
                .name(name)
                .status("RUNNING")
                .startedAt(System.currentTimeMillis())
                .input(input)
                .build();
        store.insertStep(step);
        run.setHeartbeatAt(System.currentTimeMillis());
        store.updateRun(run);
        return step;
    }

    private void completeStep(OpsRunStep step, String status, String output, String error) {
        long now = System.currentTimeMillis();
        Long started = step.getStartedAt();
        store.finishStep(step.getStepId(), status, output, error, now);
        events.emit(step.getRunId(), OpsEventService.STEP,
                payload("stepId", step.getStepId(), "name", step.getName(), "status", status,
                        "durationMs", started == null ? 0 : now - started,
                        "error", error == null ? "" : error));
    }

    private void finish(OpsRun run, OpsEnums.RunStatus status, String summary) {
        long now = System.currentTimeMillis();
        run.setStatus(status);
        run.setFinishedAt(now);
        run.setHeartbeatAt(now);
        run.setSummary(summary);
        store.updateRun(run);
        Map<String, Object> payload = payload("status", status.name(), "summary", summary == null ? "" : summary,
                "taskId", run.getTaskId());
        events.emit(run.getRunId(), status == OpsEnums.RunStatus.DONE
                ? OpsEventService.RUN_DONE : OpsEventService.RUN_FAILED, payload);
        log.info("运维运行结束 run={} status={} summary={}", run.getRunId(), status, summary);
    }

    private void failRun(String runId, Throwable t) {
        try {
            OpsRun run = store.findRun(runId);
            if (run == null || run.getFinishedAt() != null) {
                return;
            }
            run.setError(t.toString());
            finish(run, OpsEnums.RunStatus.FAILED, "运行异常: " + t.getMessage());
            OpsTask task = store.findTask(run.getTaskId());
            if (task != null) {
                notifySafe(task.getUserId(), OpsEnums.NotificationType.RUN_FAILED, "P3",
                        "监控运行失败：" + task.getTitle(), t.toString(),
                        task.getTaskId(), runId, run.getIncidentId());
            }
        } catch (Exception e) {
            log.warn("记录运行失败时出错 run={}: {}", runId, e.toString());
        }
    }

    private void notifySafe(String userId, OpsEnums.NotificationType type, String severity,
                            String title, String body, String taskId, String runId, String incidentId) {
        if (userId == null) {
            return;
        }
        try {
            notifications.notify(userId, type, severity, title, body, taskId, runId, incidentId);
        } catch (Exception e) {
            log.warn("发送运维通知失败 user={} title={}: {}", userId, title, e.toString());
        }
    }

    private void save(OpsRun run) {
        run.setHeartbeatAt(System.currentTimeMillis());
        store.updateRun(run);
    }

    private String highestLevel(List<ActionSpec> specs) {
        OpsEnums.ActionLevel max = OpsEnums.ActionLevel.R0;
        for (ActionSpec spec : specs) {
            OpsEnums.ActionLevel level = safety.levelOf(spec);
            if (level.atLeast(max)) {
                max = level;
            }
        }
        return max.name();
    }

    private static Map<String, Object> payload(Object... kv) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i + 1 < kv.length; i += 2) {
            map.put(String.valueOf(kv[i]), kv[i + 1]);
        }
        return map;
    }

    private static String stringOf(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    @PreDestroy
    public void shutdown() {
        pool.shutdownNow();
    }
}
