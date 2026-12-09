package com.cetc28.ops.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运行事件：一次运行一条持久化事件流（seq 单调），是 SSE 断点续传
 * （GET /api/ops/runs/{id}/feed?after=seq）与审计回放的唯一事实来源。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsEventRecord {

    private String evtId;
    private String runId;
    private long seq;
    private String type;
    @Builder.Default
    private Map<String, Object> payload = new LinkedHashMap<>();
    private long createdAt;
}
