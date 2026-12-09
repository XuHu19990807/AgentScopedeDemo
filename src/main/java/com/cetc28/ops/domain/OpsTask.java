package com.cetc28.ops.domain;

import com.cetc28.ops.dto.TaskSpec;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * 长时任务：用户需求的可执行化结果（监控对象 + 周期 + 判定策略 + 处置边界）。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsTask {

    private String taskId;
    private String userId;
    private String conversationId;
    private String title;
    private String intent;
    private String template;

    /** 完整规格（资源、检查、调度、通知） */
    private TaskSpec spec;

    /** once | interval | cron */
    @Builder.Default
    private String scheduleKind = "interval";

    @Builder.Default
    private int intervalSeconds = 60;

    private String cron;
    private Long nextRunAt;

    @Builder.Default
    private OpsEnums.TaskStatus status = OpsEnums.TaskStatus.ACTIVE;

    private String resourceIds;

    @Builder.Default
    private String autoLevel = "R1";

    private Long expiresAt;
    private String lastRunId;
    private boolean deleted;
    private long createdAt;
    private long updatedAt;
}
