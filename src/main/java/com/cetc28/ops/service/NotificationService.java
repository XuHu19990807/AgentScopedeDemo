package com.cetc28.ops.service;

import com.cetc28.identity.IdentityIds;
import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.LocalTime;

/**
 * 站内通知：落库 + 用户级 SSE 推送，并执行免打扰与"每天上限"的降噪策略。
 *
 * <p>通知只是"提醒"，不承担事实来源；事实永远可在任务/事件/审批页回查。
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final OpsStore store;
    private final OpsLiveHub hub;
    private final OpsProperties props;

    public NotificationService(OpsStore store, OpsLiveHub hub, OpsProperties props) {
        this.store = store;
        this.hub = hub;
        this.props = props;
    }

    public OpsNotification notify(String userId, OpsEnums.NotificationType type, String severity,
                                  String title, String body, String taskId, String runId, String incidentId) {
        if (inQuietHours(severity)) {
            log.debug("免打扰时段，跳过站内推送: {}", title);
            return null;
        }
        long since = System.currentTimeMillis() - 24L * 3600 * 1000;
        if (store.countNotificationsSince(userId, since) >= props.getNotify().getMaxPerDay()) {
            log.warn("用户 {} 今日通知已达上限 {}，丢弃: {}", userId, props.getNotify().getMaxPerDay(), title);
            return null;
        }
        OpsNotification n = OpsNotification.builder()
                .ntfId(IdentityIds.of("opsn"))
                .userId(userId)
                .type(type.name())
                .title(title)
                .body(body)
                .severity(severity)
                .taskId(taskId)
                .runId(runId)
                .incidentId(incidentId)
                .createdAt(System.currentTimeMillis())
                .build();
        store.insertNotification(n);
        hub.publishUser(userId, n);
        return n;
    }

    private boolean inQuietHours(String severity) {
        String window = props.getNotify().getQuietHours();
        if (window == null || window.isBlank() || window.indexOf('-') < 0) return false;
        if ("P1".equalsIgnoreCase(severity) && props.getNotify().isP1BypassQuiet()) return false;
        try {
            String[] parts = window.split("-", 2);
            LocalTime start = LocalTime.parse(parts[0].trim());
            LocalTime end = LocalTime.parse(parts[1].trim());
            LocalTime now = LocalTime.now();
            if (start.isBefore(end)) {
                return !now.isBefore(start) && now.isBefore(end);
            }
            // 跨零点，如 22:00-07:00
            return !now.isBefore(start) || now.isBefore(end);
        } catch (Exception e) {
            return false;
        }
    }
}
