package com.cetc28.ops.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 诊断结论：由 OpsAgent 按提示词输出 JSON，应用侧解析后归一化。
 * 解析失败时 {@code raw} 保留原文、{@code degraded=true}，其余字段给安全默认值。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Diagnosis {

    private String summary;
    private String severity;
    private String probableCause;
    private Double confidence;
    @Builder.Default
    private List<Evidence> evidence = new ArrayList<>();
    private String impact;
    @Builder.Default
    private List<ActionSpec> actions = new ArrayList<>();
    @Builder.Default
    private boolean needHuman = false;
    @Builder.Default
    private List<String> questions = new ArrayList<>();
    @Builder.Default
    private boolean degraded = false;
    private String raw;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class Evidence {
        /** probe | log | trace | metric | runbook | device */
        private String source;
        private String ref;
        private String detail;
    }
}
