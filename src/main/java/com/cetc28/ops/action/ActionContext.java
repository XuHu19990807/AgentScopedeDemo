package com.cetc28.ops.action;

import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.dto.ActionSpec;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 动作执行上下文：把运行、任务、事件与具体动作串起来。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ActionContext {

    private OpsRun run;
    private OpsTask task;
    private OpsIncident incident;
    private ActionSpec spec;

    /** 当前步骤 ID，用于动作审计关联 */
    private String stepId;

    /** 审批人（自动执行时为 null） */
    private String approvedBy;
}
