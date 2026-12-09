package com.cetc28.ops.probe;

import com.cetc28.ops.domain.OpsResource;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.util.Map;

/** ICMP 可达性。注意：容器/受限网络下 isReachable 可能始终失败，建议优先用 tcp/http。 */
@Component
public class IcmpProbeAdapter implements ProbeAdapter {

    @Override
    public String type() {
        return "icmp";
    }

    @Override
    public ProbeResult probe(OpsResource resource, Map<String, Object> params) {
        int timeoutMs = params.get("timeoutMs") instanceof Number n ? n.intValue() : 3000;
        long started = System.nanoTime();
        try {
            InetAddress address = InetAddress.getByName(resource.getTarget());
            boolean reachable = address.isReachable(timeoutMs);
            long latency = (System.nanoTime() - started) / 1_000_000;
            return new ProbeResult(reachable, latency, null,
                    (reachable ? "ICMP 可达 " : "ICMP 不可达 ") + address.getHostAddress());
        } catch (Exception e) {
            return ProbeResult.fail("ICMP 探测失败: " + HttpProbeAdapter.rootMessage(e));
        }
    }
}
