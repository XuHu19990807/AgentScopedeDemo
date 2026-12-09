package com.cetc28.ops.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 任务规格（TaskSpec）：对话里"帮我盯着 X"最终被翻译成的可执行描述。
 *
 * <p>它同时是 create_ops_task 工具的参数结构、OPS_TASK.SPEC 的 JSON 内容、
 * 以及任务详情页"配置"Tab 的渲染来源。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TaskSpec {

    @Builder.Default
    private List<ResourceSpec> resources = new ArrayList<>();

    @Builder.Default
    private List<CheckSpec> checks = new ArrayList<>();

    @Builder.Default
    private ScheduleSpec schedule = new ScheduleSpec();

    /** 自动执行上限：R0/R1/R2；超过该级别的动作默认转人工 */
    @Builder.Default
    private String autoLevel = "R1";

    @Builder.Default
    private NotifySpec notify = new NotifySpec();

    // ------------------------------------------------------------------
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ResourceSpec {
        private String resourceId;
        private String name;
        /** http | tcp | icmp | command | mcp */
        private String type;
        private String target;
        @Builder.Default
        private Map<String, Object> params = new LinkedHashMap<>();
        private String secretRef;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CheckSpec {
        /** up | latency | status_code | body_contains | command_exit */
        @Builder.Default
        private String metric = "up";
        @Builder.Default
        private String comparator = "==";
        @Builder.Default
        private double threshold = 1d;
        private String value;
        /** 连续满足多少秒才判定（0 使用全局默认） */
        @Builder.Default
        private long forSeconds = 0L;
        @Builder.Default
        private boolean enabled = true;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ScheduleSpec {
        /** interval | cron */
        @Builder.Default
        private String kind = "interval";
        @Builder.Default
        private int intervalSeconds = 60;
        private String cron;
        @Builder.Default
        private String timezone = "Asia/Shanghai";
        @Builder.Default
        private int jitterSeconds = 0;
        private Long expiresAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NotifySpec {
        @Builder.Default
        private List<String> channels = new ArrayList<>(List.of("site"));
        /** ALWAYS | ONFAULT | OFF */
        @Builder.Default
        private String onReport = "ONFAULT";
        @Builder.Default
        private List<String> notifyOn = new ArrayList<>(List.of("OPEN", "RESOLVED"));
    }
}
