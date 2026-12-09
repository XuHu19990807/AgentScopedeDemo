package com.cetc28.ops.probe;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsResource;
import com.cetc28.ops.dto.ProbeReport;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 探测带必须按 (resourceId, target) 隔离：不同任务里都叫 r1 的资源不能混采样。 */
class ProbingServiceTest {

    private static final ProbeAdapter STUB = new ProbeAdapter() {
        @Override
        public String type() {
            return "stub";
        }

        @Override
        public ProbeResult probe(OpsResource resource, Map<String, Object> params) {
            return ProbeResult.up(5, 200, "ok " + resource.getTarget());
        }
    };

    private ProbingService service() {
        return new ProbingService(List.of(STUB), new OpsProperties());
    }

    private OpsResource resource(String resId, String target) {
        return OpsResource.builder().resId(resId).resName(target).resType("stub").target(target).build();
    }

    @Test
    void bandsAreIsolatedByTarget() {
        ProbingService probing = service();
        probing.probe(resource("r1", "127.0.0.1:9"), null);
        probing.probe(resource("r1", "127.0.0.1:9"), null);
        probing.probe(resource("r1", "127.0.0.1:8092"), null);

        assertEquals(2, probing.band("r1", "127.0.0.1:9").size());
        assertEquals(1, probing.band("r1", "127.0.0.1:8092").size());
        // 兼容接口按时间合并两条目标
        assertEquals(3, probing.band("r1").size());
    }

    @Test
    void reportCarriesOnlyItsOwnSamples() {
        ProbingService probing = service();
        probing.probe(resource("r1", "a"), null);
        probing.probe(resource("r1", "b"), null);
        ProbeReport report = probing.probe(resource("r1", "b"), null);
        assertEquals(2, report.getSamples().size());
        assertTrue(report.getSamples().stream().allMatch(s -> s.getMessage().endsWith("b")));
    }

    @Test
    void unknownTypeFailsInsteadOfThrowing() {
        ProbingService probing = service();
        ProbeReport report = probing.probe(
                OpsResource.builder().resId("r9").resType("no-such").target("x").build(), null);
        assertFalse(report.isUp());
        assertTrue(report.getMessage().contains("不支持的探测类型"));
        assertEquals(1, report.getSamples().size());
    }
}
