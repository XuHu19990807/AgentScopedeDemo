package com.cetc28.ops.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/** 动作执行审计：每一次 R1 及以上的真实动作都留痕，幂等键唯一。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsActionLog {

    private String logId;
    private String runId;
    private String stepId;
    private String actionType;
    private String actionLevel;
    private String target;
    @Builder.Default
    private Map<String, Object> params = new LinkedHashMap<>();
    /** STARTED | DONE | FAILED | DENIED */
    private String result;
    private String output;
    private Long startedAt;
    private Long finishedAt;
    private String idempotencyKey;
    private String approvedBy;
}
