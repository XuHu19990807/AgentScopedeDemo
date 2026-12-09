package com.cetc28.ops.action;

import com.cetc28.ops.domain.OpsEnums;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 通知动作：R0，把结论发给用户/值班渠道。
 * 站内通知由 NotificationService 统一落库；这里只负责确认"通知这件事被执行"。
 */
@Component
public class NotifyAction implements OpsAction {

    @Override
    public String type() {
        return "notify";
    }

    @Override
    public ActionResult execute(ActionContext context) {
        Map<String, Object> params = context.getSpec().getParams() == null ? Map.of() : context.getSpec().getParams();
        String title = params.get("title") == null ? "长时任务通知" : String.valueOf(params.get("title"));
        String body = params.get("body") == null ? "" : String.valueOf(params.get("body"));
        return ActionResult.ok(title + (body.isEmpty() ? "" : "：" + body)
                + "（通知类型 " + OpsEnums.NotificationType.REPORT + "）");
    }
}
