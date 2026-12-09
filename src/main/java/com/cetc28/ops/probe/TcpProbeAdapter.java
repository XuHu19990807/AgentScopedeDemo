package com.cetc28.ops.probe;

import com.cetc28.ops.domain.OpsResource;
import org.springframework.stereotype.Component;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.Map;

/** TCP 端口连通性：host:port 或 params.host/params.port。 */
@Component
public class TcpProbeAdapter implements ProbeAdapter {

    @Override
    public String type() {
        return "tcp";
    }

    @Override
    public ProbeResult probe(OpsResource resource, Map<String, Object> params) {
        String host = params.get("host") == null ? null : String.valueOf(params.get("host"));
        Integer port = params.get("port") instanceof Number n ? n.intValue() : null;
        String target = resource.getTarget() == null ? "" : resource.getTarget().trim();
        if (host == null && target.contains(":")) {
            int idx = target.lastIndexOf(':');
            host = target.substring(0, idx).trim();
            port = parsePort(target.substring(idx + 1));
        }
        if (host == null) host = target;
        if (port == null) return ProbeResult.fail("TCP 探测缺少端口：" + target);
        long timeoutMs = params.get("timeoutMs") instanceof Number n ? n.longValue() : 3000L;

        long started = System.nanoTime();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), (int) timeoutMs);
            long latency = (System.nanoTime() - started) / 1_000_000;
            return ProbeResult.up(latency, null, "TCP " + host + ":" + port + " 可连接");
        } catch (Exception e) {
            long latency = (System.nanoTime() - started) / 1_000_000;
            return ProbeResult.down(latency, null, "TCP 连接失败: " + HttpProbeAdapter.rootMessage(e));
        }
    }

    private Integer parsePort(String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
