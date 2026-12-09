package com.cetc28.ops.service;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.ActionSpec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SafetyPolicyTest {

    private final SafetyPolicy policy = new SafetyPolicy(new OpsProperties());

    @Test
    void readOnlyFloorIsR0() {
        ActionSpec spec = ActionSpec.builder().actionId("a1").command("logCollect").level("R0").build();
        assertEquals(OpsEnums.ActionLevel.R0, policy.levelOf(spec));
    }

    @Test
    void restartCannotBeDowngradedByModel() {
        ActionSpec spec = ActionSpec.builder().actionId("a1").command("restartService").level("R1").build();
        assertEquals(OpsEnums.ActionLevel.R2, policy.levelOf(spec));
    }

    @Test
    void declaredHigherLevelIsKept() {
        ActionSpec spec = ActionSpec.builder().actionId("a1").command("logCollect").level("R3").build();
        assertEquals(OpsEnums.ActionLevel.R3, policy.levelOf(spec));
    }

    @Test
    void unknownCommandDefaultsToR2() {
        ActionSpec spec = ActionSpec.builder().actionId("a1").command("rm -rf /").level("R0").build();
        assertEquals(OpsEnums.ActionLevel.R2, policy.levelOf(spec));
    }

    @Test
    void restartNeedsApprovalEvenWhenTaskAllowsR1() {
        OpsTask task = OpsTask.builder().taskId("t1").autoLevel("R1").build();
        ActionSpec spec = ActionSpec.builder().actionId("a1").command("restartService").build();
        assertTrue(policy.needsApproval(spec, task));
    }

    @Test
    void lowRiskActionOnTrustingTaskNeedsNoApproval() {
        OpsTask task = OpsTask.builder().taskId("t1").autoLevel("R3").build();
        ActionSpec spec = ActionSpec.builder().actionId("a1").command("http").level("R1").build();
        assertFalse(policy.needsApproval(spec, task));
    }

    @Test
    void defaultAutoLevelIsR1AndRestartIsBlocked() {
        OpsTask task = OpsTask.builder().taskId("t1").build();
        assertEquals(OpsEnums.ActionLevel.R1, policy.autoLevelOf(task));
        ActionSpec spec = ActionSpec.builder().actionId("a1").command("restartService").build();
        assertTrue(policy.needsApproval(spec, task));
    }
}
