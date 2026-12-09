package com.cetc28.ops.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/** 一次运行：调度、手动触发或审批恢复各产生一条。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsRun {

    private String runId;
    private String taskId;
    @Builder.Default
    private OpsEnums.TriggerType triggerType = OpsEnums.TriggerType.SCHEDULE;
    @Builder.Default
    private OpsEnums.RunStatus status = OpsEnums.RunStatus.QUEUED;
    private OpsEnums.RunStage stage;
    @Builder.Default
    private int attempt = 0;
    private Long startedAt;
    private Long finishedAt;
    private Long heartbeatAt;

    /** 检查点：阶段、探测结果、诊断、计划、已执行动作 */
    @Builder.Default
    private Map<String, Object> checkpoint = new LinkedHashMap<>();

    private String summary;
    private String incidentId;
    @Builder.Default
    private int tokensIn = 0;
    @Builder.Default
    private int tokensOut = 0;
    @Builder.Default
    private double cost = 0d;
    private String error;
    @Builder.Default
    private boolean degraded = false;
}
