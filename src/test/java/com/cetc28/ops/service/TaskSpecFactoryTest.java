package com.cetc28.ops.service;

import com.cetc28.ops.dto.TaskSpec;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class TaskSpecFactoryTest {

    private final TaskSpecFactory factory = new TaskSpecFactory();

    @Test
    void httpUrlInIntentProducesHttpResource() {
        TaskSpec spec = factory.fromIntent("帮我盯着 https://example.com/health 挂了告诉我", null, null, null);
        TaskSpec.ResourceSpec resource = spec.getResources().get(0);
        assertEquals("http", resource.getType());
        assertEquals("https://example.com/health", resource.getTarget());
    }

    @Test
    void chineseIntervalIsParsed() {
        TaskSpec spec = factory.fromIntent("每 10 分钟检查一次 mysql 端口", null, null, null);
        assertEquals(600, spec.getSchedule().getIntervalSeconds());
    }

    @Test
    void secondsIntervalIsParsed() {
        TaskSpec spec = factory.fromIntent("每30秒看一次", null, null, null);
        assertEquals(30, spec.getSchedule().getIntervalSeconds());
    }

    @Test
    void intervalIsClampedToSafeRange() {
        TaskSpec tooFast = factory.fromIntent("每 1 秒检查", null, null, null);
        assertEquals(10, tooFast.getSchedule().getIntervalSeconds());

        TaskSpec explicit = factory.fromIntent("随便", null, null, 5);
        assertEquals(10, explicit.getSchedule().getIntervalSeconds());
    }

    @Test
    void mockHintWins() {
        TaskSpec spec = factory.fromIntent("模拟一个数据库故障做演示", null, "mock", null);
        assertEquals("mock", spec.getResources().get(0).getType());
    }

    @Test
    void tcpHintUsesHostPort() {
        TaskSpec spec = factory.fromIntent("检查 10.0.0.8:3306 是否可达", "10.0.0.8:3306", "tcp", 60);
        assertEquals("tcp", spec.getResources().get(0).getType());
        assertEquals("10.0.0.8:3306", spec.getResources().get(0).getTarget());
    }

    @Test
    void fallbackTargetIsLocalHealthEndpoint() {
        TaskSpec spec = factory.fromIntent("监控一下服务", null, null, null);
        String target = spec.getResources().get(0).getTarget();
        assertNotNull(target);
        assertEquals("http://127.0.0.1:8092/api/health", target);
    }

    @Test
    void defaultScheduleIsSixtySeconds() {
        TaskSpec spec = factory.fromIntent("盯着订单服务", null, null, null);
        assertEquals("interval", spec.getSchedule().getKind());
        assertEquals(60, spec.getSchedule().getIntervalSeconds());
        assertEquals("R1", spec.getAutoLevel());
    }
}
