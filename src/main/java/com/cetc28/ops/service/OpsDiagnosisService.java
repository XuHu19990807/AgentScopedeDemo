package com.cetc28.ops.service;

import com.cetc28.ops.agent.OpsAgent;
import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.ActionSpec;
import com.cetc28.ops.dto.Diagnosis;
import com.cetc28.ops.dto.ProbeReport;
import com.cetc28.ops.util.JsonExtractor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * 故障诊断：把探测证据整理成提示词交给 {@link OpsAgent}，再把模型输出解析成结构化结论。
 *
 * <p>解析失败不抛异常，而是返回 {@code degraded=true} 的安全结论：宁可"降级为人工"，
 * 也不让管线因为模型多写一句话而卡死。
 */
@Service
public class OpsDiagnosisService {

    private static final Logger log = LoggerFactory.getLogger(OpsDiagnosisService.class);

    private static final String CONTRACT = """
            请输出 JSON（不要输出任何其它文字），结构如下：
            {
              "summary": "一句话结论",
              "severity": "P1|P2|P3|P4",
              "probableCause": "最可能的根因",
              "confidence": 0.0-1.0,
              "evidence": [{"source":"probe|log|trace|metric|runbook|device","ref":"来源标识","detail":"证据要点"}],
              "impact": "影响面",
              "actions": [{"actionId":"a1","level":"R0|R1|R2|R3|R4","title":"动作名","command":"logCollect|restartService|http|mcp|notify|manual","params":{},"expected":"预期结果","timeoutSeconds":30}],
              "needHuman": true/false,
              "questions": ["需要人工确认的问题"]
            }
            动作分级约束：只读= R0；低风险自愈= R1；重启服务= R2；配置/版本变更= R3；删数据/停机= R4。
            如果证据不足以定位根因，needHuman 置 true 并在 questions 中说明还需要什么信息。
            """;

    private final OpsAgent opsAgent;
    private final OpsProperties props;
    private final OpsJson json;

    public OpsDiagnosisService(OpsAgent opsAgent, OpsProperties props, OpsJson json) {
        this.opsAgent = opsAgent;
        this.props = props;
        this.json = json;
    }

    public Diagnosis diagnose(OpsTask task, OpsRun run, OpsIncident incident,
                              List<ProbeReport> reports, String extraEvidence) {
        String prompt = buildPrompt(task, run, incident, reports, extraEvidence);
        String raw;
        try {
            raw = opsAgent.process(prompt, "ops", "ops-run-" + run.getRunId(), null, null);
        } catch (Exception e) {
            log.warn("运维诊断调用失败 run={}: {}", run.getRunId(), e.toString());
            return degraded("诊断模型调用失败: " + e.getMessage());
        }
        if (raw == null || raw.isBlank()) {
            return degraded("诊断模型返回空结果");
        }
        String jsonText = JsonExtractor.extractObject(raw);
        if (jsonText == null) {
            // 模型偶尔会先写一段解释再给 JSON、或干脆只写解释：先要一次"只输出 JSON"的重试。
            log.warn("诊断输出不含 JSON，重试一次 run={} raw={}", run.getRunId(), abbreviate(raw));
            raw = retryOnce(run, prompt, raw);
            if (raw == null) {
                return degraded("诊断模型重试失败");
            }
            jsonText = JsonExtractor.extractObject(raw);
        }
        if (jsonText == null) {
            return degradedWithRaw("模型输出不含 JSON 对象", raw);
        }
        Diagnosis diagnosis = json.read(jsonText, Diagnosis.class);
        if (diagnosis == null) {
            return degradedWithRaw("诊断 JSON 解析失败", raw);
        }
        normalize(diagnosis, task);
        return diagnosis;
    }

    private void normalize(Diagnosis diagnosis, OpsTask task) {
        if (diagnosis.getSummary() == null || diagnosis.getSummary().isBlank()) {
            diagnosis.setSummary("模型未给出结论");
        }
        if (diagnosis.getSeverity() == null || diagnosis.getSeverity().isBlank()) {
            diagnosis.setSeverity("P3");
        }
        if (diagnosis.getConfidence() == null) {
            diagnosis.setConfidence(0.5);
        }
        if (diagnosis.getActions() == null) {
            diagnosis.setActions(new ArrayList<>());
        }
        for (ActionSpec action : diagnosis.getActions()) {
            if (action.getLevel() == null || action.getLevel().isBlank()) {
                action.setLevel("R1");
            }
            if (action.getTimeoutSeconds() <= 0) {
                action.setTimeoutSeconds(props.getActions().getTimeoutSeconds());
            }
        }
        if (task != null && task.getAutoLevel() != null && diagnosis.getActions().isEmpty()) {
            log.debug("任务 {} 诊断未给出动作，按只分析处理", task.getTaskId());
        }
    }

    private String buildPrompt(OpsTask task, OpsRun run, OpsIncident incident,
                               List<ProbeReport> reports, String extraEvidence) {
        StringBuilder sb = new StringBuilder();
        sb.append("监控任务：").append(task.getTitle()).append('\n');
        if (task.getSpec() != null) {
            sb.append("监控目标：").append(json.write(task.getSpec().getResources())).append('\n');
        }
        sb.append("运行ID：").append(run.getRunId()).append("，第 ").append(run.getAttempt() + 1).append(" 次尝试\n");
        sb.append("探测结果：").append(json.write(reports)).append('\n');
        if (incident != null) {
            sb.append("事件严重度：").append(incident.getSeverity()).append('\n');
            sb.append("事件现象：").append(incident.getSymptom()).append('\n');
        }
        String evidence = extraEvidence == null ? "" : extraEvidence;
        int max = Math.max(1000, props.getAgent().getEvidenceMaxChars());
        if (evidence.length() > max) {
            evidence = evidence.substring(0, max) + "\n...(证据已截断)";
        }
        if (!evidence.isBlank()) {
            sb.append("补充证据：\n").append(evidence).append('\n');
        }
        sb.append('\n').append(CONTRACT);
        return sb.toString();
    }

    /** 第二次机会：带上原始证据再要一次，明确要求只输出 JSON。 */
    private String retryOnce(OpsRun run, String prompt, String previous) {
        String reminder = prompt + "\n\n【重要】上一次输出不是合法 JSON（摘录见下），请重新只输出一个 JSON 对象，"
                + "不要任何解释、前后缀或代码围栏。\n上一次输出摘录：\n" + abbreviate(previous);
        try {
            return opsAgent.process(reminder, "ops", "ops-run-" + run.getRunId() + "-retry", null, null);
        } catch (Exception e) {
            log.warn("诊断重试调用失败 run={}: {}", run.getRunId(), e.toString());
            return null;
        }
    }

    private static String abbreviate(String raw) {
        if (raw == null) return "";
        return raw.length() > 800 ? raw.substring(0, 800) + "…" : raw;
    }

    private Diagnosis degraded(String reason) {        return Diagnosis.builder()
                .summary(reason)
                .severity("P3")
                .confidence(0d)
                .needHuman(true)
                .degraded(true)
                .questions(List.of("诊断不可用，请人工确认故障原因"))
                .build();
    }

    private Diagnosis degradedWithRaw(String reason, String raw) {
        Diagnosis d = degraded(reason);
        d.setRaw(raw.length() > 2000 ? raw.substring(0, 2000) : raw);
        return d;
    }
}
