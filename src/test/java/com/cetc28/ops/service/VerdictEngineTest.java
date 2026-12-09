package com.cetc28.ops.service;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.dto.ProbeReport;
import com.cetc28.ops.dto.Verdict;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class VerdictEngineTest {

    private final VerdictEngine engine = new VerdictEngine(new OpsProperties());

    private static ProbeReport report(boolean up, Integer code) {
        return ProbeReport.builder()
                .resourceId("r1")
                .name("订单服务")
                .type("http")
                .up(up)
                .latencyMs(20)
                .statusCode(code)
                .samples(List.of())
                .build();
    }

    @Test
    void singleFailureIsNotAFault() {
        Verdict verdict = engine.evaluate("t1", List.of(report(false, null)));
        assertFalse(verdict.isFault());
    }

    @Test
    void thirdConsecutiveFailureOpensFault() {
        engine.evaluate("t1", List.of(report(false, null)));
        engine.evaluate("t1", List.of(report(false, null)));
        Verdict verdict = engine.evaluate("t1", List.of(report(false, null)));
        assertTrue(verdict.isFault());
        assertNotNull(verdict.getFingerprint());
        assertTrue(verdict.getFingerprint().contains("t1|r1|down"));
        // 连接失败没有状态码，按"服务不可达"处理，默认 P2
        assertEquals("P2", verdict.getSeverity());
    }

    @Test
    void fiveHundredElevatesSeverity() {
        engine.evaluate("t2", List.of(report(false, 500)));
        engine.evaluate("t2", List.of(report(false, 500)));
        Verdict verdict = engine.evaluate("t2", List.of(report(false, 500)));
        assertTrue(verdict.isFault());
        assertEquals("P2", verdict.getSeverity());
        assertTrue(verdict.getFingerprint().contains("|500"));
    }

    @Test
    void successStreakClearsFailureStreak() {
        engine.evaluate("t3", List.of(report(false, null)));
        engine.evaluate("t3", List.of(report(false, null)));
        engine.evaluate("t3", List.of(report(true, 200)));
        Verdict verdict = engine.evaluate("t3", List.of(report(false, null)));
        assertFalse(verdict.isFault());
    }

    @Test
    void recoveryNeedsConfiguredSuccesses() {
        engine.evaluate("t4", List.of(report(false, null)));
        engine.evaluate("t4", List.of(report(false, null)));
        engine.evaluate("t4", List.of(report(false, null)));
        engine.evaluate("t4", List.of(report(true, 200)));
        assertFalse(engine.recovered("t4", "r1"));
        engine.evaluate("t4", List.of(report(true, 200)));
        assertTrue(engine.recovered("t4", "r1"));
    }

    @Test
    void resetForgetsStreaks() {
        engine.evaluate("t5", List.of(report(false, null)));
        engine.evaluate("t5", List.of(report(false, null)));
        engine.reset("t5", "r1");
        Verdict verdict = engine.evaluate("t5", List.of(report(false, null)));
        assertFalse(verdict.isFault());
    }

    @Test
    void fingerprintsAreStableForSameShape() {
        ProbeReport first = report(false, null);
        ProbeReport second = report(false, null);
        assertEquals(engine.fingerprint("t6", first), engine.fingerprint("t6", second));
        assertTrue(engine.fingerprint("t6", first).contains("no_code"));
    }
}
