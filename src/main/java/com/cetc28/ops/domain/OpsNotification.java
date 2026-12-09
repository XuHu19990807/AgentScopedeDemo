package com.cetc28.ops.domain;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 站内通知：铃铛抽屉的数据源，同时经用户级 SSE 推送。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class OpsNotification {

    private String ntfId;
    private String userId;
    private String type;
    private String title;
    private String body;
    private String severity;
    private String taskId;
    private String runId;
    private String incidentId;
    @Builder.Default
    private boolean read = false;
    @Builder.Default
    private boolean delivered = false;
    private long createdAt;
}
