package com.cetc28.ops.probe;

import com.cetc28.ops.domain.OpsResource;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 演示/自测探针：不依赖真实网络。
 *
 * <p>参数：{@code up}（固定状态，默认 true）、{@code failAfterN}（第 N 次探测后转为故障，用于
 * 端到端演示"监控→故障→诊断→处置→恢复"）、{@code latencyMs}、{@code message}。
 */
@Component
public class MockProbeAdapter implements ProbeAdapter {

    private final Map<String, AtomicInteger> counters = new ConcurrentHashMap<>();

    @Override
    public String type() {
        return "mock";
    }

    @Override
    public ProbeResult probe(OpsResource resource, Map<String, Object> params) {
        int calls = counters.computeIfAbsent(resource.getResId(), k -> new AtomicInteger()).incrementAndGet();
        long latency = params.get("latencyMs") instanceof Number n ? n.longValue() : 12L;
        boolean configuredUp = !(params.get("up") instanceof Boolean b) || b;
        int failAfter = params.get("failAfterN") instanceof Number n ? n.intValue() : -1;
        String message = params.get("message") == null ? "mock 探测正常" : String.valueOf(params.get("message"));

        if (failAfter > 0 && calls > failAfter) {
            return ProbeResult.down(latency, 500, "mock 故障（第 " + calls + " 次探测，failAfterN=" + failAfter + "）");
        }
        if (!configuredUp) {
            return ProbeResult.down(latency, 500, message);
        }
        return ProbeResult.up(latency, 200, message + "（第 " + calls + " 次）");
    }

    public void reset(String resourceId) {
        counters.remove(resourceId);
    }
}
