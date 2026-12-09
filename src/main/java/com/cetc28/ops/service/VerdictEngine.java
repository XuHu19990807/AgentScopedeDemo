package com.cetc28.ops.service;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.dto.ProbeReport;
import com.cetc28.ops.dto.ProbeSample;
import com.cetc28.ops.dto.Verdict;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 判定与防抖：把"一次探测失败"变成"确认故障"，把"一次恢复"变成"确认恢复"。
 *
 * <p>核心规则：
 * <ul>
 *   <li>连续 {@code consecutiveFailures} 次探测失败才判定故障（默认 3 次）；</li>
 *   <li>连续 {@code recoverySuccesses} 次探测成功才判定恢复（默认 2 次）；</li>
 *   <li>指纹 = taskId + 资源 + 失败类型，供事件去重；</li>
 *   <li>延迟超阈值但未失败 → 记"亚健康"，不告警，写进报告。</li>
 * </ul>
 */
@Service
public class VerdictEngine {

    private final OpsProperties props;
    private final Map<String, Integer> failureStreak = new ConcurrentHashMap<>();
    private final Map<String, Integer> successStreak = new ConcurrentHashMap<>();

    public VerdictEngine(OpsProperties props) {
        this.props = props;
    }

    public Verdict evaluate(String taskId, List<ProbeReport> reports) {
        boolean fault = false;
        StringBuilder reason = new StringBuilder();
        List<ProbeSample> failingSamples = new ArrayList<>();
        String fingerprint = null;
        String severity = "P3";

        for (ProbeReport report : reports) {
            String key = taskId + "|" + report.getResourceId();
            if (!report.isUp()) {
                int streak = failureStreak.merge(key, 1, Integer::sum);
                successStreak.remove(key);
                int need = Math.max(1, props.getProbe().getConsecutiveFailures());
                if (streak >= need) {
                    fault = true;
                    reason.append(report.getName()).append(" 连续 ").append(streak).append(" 次探测失败；");
                    severity = highest(severity, severityOf(report));
                    if (fingerprint == null) {
                        fingerprint = fingerprint(taskId, report);
                    }
                    failingSamples.addAll(report.getSamples());
                } else {
                    reason.append(report.getName()).append(" 第 ").append(streak).append("/").append(need)
                            .append(" 次失败（待确认）；");
                }
            } else {
                int streak = successStreak.merge(key, 1, Integer::sum);
                failureStreak.remove(key);
                if (report.getLatencyMs() > props.getProbe().getLatencyWarnMs()) {
                    reason.append(report.getName()).append(" 响应偏慢 ").append(report.getLatencyMs()).append("ms；");
                }
                if (streak >= Math.max(1, props.getProbe().getRecoverySuccesses())) {
                    reason.append(report.getName()).append(" 已连续 ").append(streak).append(" 次恢复；");
                }
            }
        }

        if (fault) {
            // 故障期间采样较多，只保留最近的 144 个点
            if (failingSamples.size() > props.getProbe().getBandSize()) {
                failingSamples = new ArrayList<>(
                        failingSamples.subList(failingSamples.size() - props.getProbe().getBandSize(), failingSamples.size()));
            }
            return Verdict.builder()
                    .fault(true)
                    .severity(severity)
                    .reason(reason.toString().trim())
                    .fingerprint(fingerprint)
                    .samples(failingSamples)
                    .build();
        }
        return Verdict.builder()
                .fault(false)
                .severity("P4")
                .reason(reason.toString().trim())
                .samples(failingSamples)
                .build();
    }

    public boolean recovered(String taskId, String resourceId) {
        int streak = successStreak.getOrDefault(taskId + "|" + resourceId, 0);
        return streak >= Math.max(1, props.getProbe().getRecoverySuccesses());
    }

    public void reset(String taskId, String resourceId) {
        failureStreak.remove(taskId + "|" + resourceId);
        successStreak.remove(taskId + "|" + resourceId);
    }

    /** 指纹只在同一任务、同一资源、同一失败形态下稳定。 */
    public String fingerprint(String taskId, ProbeReport report) {
        String code = report.getStatusCode() == null ? "no_code" : String.valueOf(report.getStatusCode());
        String upHint = report.isUp() ? "up" : "down";
        return taskId + "|" + report.getResourceId() + "|" + upHint + "|" + code;
    }

    private String severityOf(ProbeReport report) {
        Integer code = report.getStatusCode();
        if (code != null && code >= 500) return "P2";
        if (code != null && code >= 400) return "P3";
        return "P2";
    }

    private String highest(String a, String b) {
        return a.compareTo(b) <= 0 ? a : b;
    }
}
