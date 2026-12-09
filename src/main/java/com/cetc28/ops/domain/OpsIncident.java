package com.cetc28.ops.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 故障事件：同一指纹在抑制窗口内不重复开单。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsIncident {

    private String incId;
    private String taskId;
    private String resourceId;
    private String userId;
    @Builder.Default
    private String severity = "P3";
    private String title;
    private String symptom;

    /** 结构化诊断（Diagnosis JSON） */
    @Builder.Default
    private Map<String, Object> diagnosis = new LinkedHashMap<>();

    /** 证据链（来源/引用/详情） */
    @Builder.Default
    private List<Map<String, Object>> evidence = new ArrayList<>();

    private String fingerprint;
    @Builder.Default
    private OpsEnums.IncidentStatus status = OpsEnums.IncidentStatus.OPEN;
    private long openedAt;
    private Long ackedAt;
    private Long resolvedAt;
    private String runId;
    @Builder.Default
    private boolean escalated = false;
}
