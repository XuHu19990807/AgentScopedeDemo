package com.cetc28.ops.action;

import org.springframework.stereotype.Component;

/**
 * 人工动作：R4 或系统无法代劳的处置（更换硬件、现场操作）。
 * 它不"执行"，只把动作登记进审批与事件流，由人处理后回填结果。
 */
@Component
public class ManualAction implements OpsAction {

    @Override
    public String type() {
        return "manual";
    }

    @Override
    public ActionResult execute(ActionContext context) {
        String title = context.getSpec().getTitle() == null ? "人工处置" : context.getSpec().getTitle();
        return ActionResult.fail("需人工执行：" + title
                + (context.getSpec().getExpected() == null ? "" : "（预期：" + context.getSpec().getExpected() + "）"));
    }
}
