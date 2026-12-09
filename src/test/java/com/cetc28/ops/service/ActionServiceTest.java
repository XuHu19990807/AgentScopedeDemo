package com.cetc28.ops.service;

import com.cetc28.ops.action.ActionContext;
import com.cetc28.ops.action.ActionResult;
import com.cetc28.ops.action.OpsAction;
import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.dto.ActionSpec;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 参数不全的动作应"跳过"而不是让整次运行失败。 */
class ActionServiceTest {

    private ActionService service(OpsStore store) {
        SafetyPolicy policy = mock(SafetyPolicy.class);
        when(policy.levelOf(any())).thenReturn(OpsEnums.ActionLevel.R2);
        when(policy.needsApproval(any(), any())).thenReturn(false);
        return new ActionService(List.of(new NoopAction()), store, new OpsJson(new ObjectMapper()),
                policy, new OpsProperties());
    }

    @Test
    void restartServiceWithoutUnitIsSkipped() {
        OpsStore store = mock(OpsStore.class);
        ActionSpec spec = ActionSpec.builder().command("restartService").level("R2").title("重启订单服务").build();
        ActionResult result = service(store).execute("run1", null, null, spec, "step1", "opsverify");
        assertTrue(result.skipped());
        assertTrue(result.error().contains("unit") || result.error().contains("container"));
    }

    @Test
    void mcpWithoutToolIsSkipped() {
        OpsStore store = mock(OpsStore.class);
        ActionSpec spec = ActionSpec.builder().command("restartService").level("R2")
                .params(Map.of("serverId", "s1")).build();
        assertTrue(service(store).execute("run1", null, null, spec, "step1", "opsverify").skipped());
    }

    @Test
    void completeActionStillExecutes() {
        OpsStore store = mock(OpsStore.class);
        when(store.actionLogExists(any())).thenReturn(false);
        ActionSpec spec = ActionSpec.builder().command("restartService").level("R2")
                .params(Map.of("unit", "order.service")).build();
        ActionResult result = service(store).execute("run1", null, null, spec, "step1", "opsverify");
        assertTrue(result.ok());
        assertEquals("noop", result.output());
    }

    /** 只用于验证参数校验分支：真实动作不在此测试范围内。 */
    private static final class NoopAction implements OpsAction {
        @Override
        public String type() {
            return "restartService";
        }

        @Override
        public ActionResult execute(ActionContext context) {
            return ActionResult.ok("noop");
        }
    }
}
