package com.cetc28.ops.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 单次采样点：探测带的最小单元。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProbeSample {

    private long ts;
    private boolean up;
    private long latencyMs;
    private Integer statusCode;
    private String message;
}
