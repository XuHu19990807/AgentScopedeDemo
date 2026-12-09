package com.cetc28.ops.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/** 一次探测的结果快照。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProbeReport {

    private String resourceId;
    private String name;
    private String type;
    private boolean up;
    private long latencyMs;
    private Integer statusCode;
    private String message;
    @Builder.Default
    private List<ProbeSample> samples = new ArrayList<>();
    private long checkedAt;
}
