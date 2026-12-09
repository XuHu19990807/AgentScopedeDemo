package com.cetc28.ops.action;

/**
 * 可执行动作：每个实现对应诊断输出里的一种 {@code command}。
 *
 * <p>约定：实现方只负责"怎么执行"，风险分级、审批、超时、审计、幂等由
 * {@link com.cetc28.ops.service.ActionService} 统一兜底。
 */
public interface OpsAction {

    /** 与 ActionSpec.command 对应：logCollect/restartService/http/mcp/notify/manual */
    String type();

    ActionResult execute(ActionContext context);

    /** 动作后的验证：默认视为执行成功即验证通过，具体动作可重写。 */
    default boolean verify(ActionContext context) {
        return true;
    }
}
