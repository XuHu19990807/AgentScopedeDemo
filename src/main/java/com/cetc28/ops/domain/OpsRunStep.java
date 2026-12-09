package com.cetc28.ops.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 运行步骤：状态机每推进一格写一条，供时间线、审计与排障。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsRunStep {

    private String stepId;
    private String runId;
    private int seq;
    private String name;
    private String status;
    private Long startedAt;
    private Long finishedAt;
    private Long durationMs;
    private String input;
    private String output;
    private String error;
}
