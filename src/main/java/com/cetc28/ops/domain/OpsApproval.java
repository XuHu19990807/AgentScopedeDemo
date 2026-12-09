package com.cetc28.ops.domain;

import com.cetc28.ops.dto.ActionSpec;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/** 审批单：R2 及以上动作在真正执行前必须有一张处于 APPROVED 的审批单。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsApproval {

    private String aprId;
    private String runId;
    private String incidentId;
    private String actionLevel;

    @Builder.Default
    private List<ActionSpec> actions = new ArrayList<>();

    @Builder.Default
    private OpsEnums.ApprovalStatus status = OpsEnums.ApprovalStatus.PENDING;
    private long requestedAt;
    private Long decidedAt;
    private String decidedBy;
    private String comment;
    private Long expiresAt;
}
