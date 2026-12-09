package com.cetc28.ops.action;

/** 动作执行结果。skipped 表示"前置条件不满足，未执行"，既不算成功也不应让整次运行失败。 */
public record ActionResult(boolean ok, boolean skipped, String output, String error) {

    public static ActionResult ok(String output) {
        return new ActionResult(true, false, output, null);
    }

    public static ActionResult fail(String error) {
        return new ActionResult(false, false, null, error);
    }

    public static ActionResult skipped(String reason) {
        return new ActionResult(false, true, null, reason);
    }
}
