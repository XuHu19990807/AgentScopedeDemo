package com.cetc28.ops.probe;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsResource;
import org.springframework.stereotype.Component;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 命令探针：执行白名单内的只读命令并以退出码判定。
 *
 * <p>不经过 shell，避免命令拼接注入；首 token 必须在 {@code ops.probe.command-allowlist} 中。
 */
@Component
public class CommandProbeAdapter implements ProbeAdapter {

    private final OpsProperties props;

    public CommandProbeAdapter(OpsProperties props) {
        this.props = props;
    }

    @Override
    public String type() {
        return "command";
    }

    @Override
    public ProbeResult probe(OpsResource resource, Map<String, Object> params) {
        String raw = params.get("command") == null ? resource.getTarget() : String.valueOf(params.get("command"));
        if (raw == null || raw.isBlank()) return ProbeResult.fail("命令探针缺少 command");
        List<String> argv = split(raw);
        if (argv.isEmpty()) return ProbeResult.fail("命令为空");
        String head = argv.get(0);
        boolean allowed = props.getProbe().getCommandAllowlist().stream()
                .anyMatch(prefix -> head.equals(prefix) || head.startsWith(prefix + "/") || head.startsWith(prefix + "\\"));
        if (!allowed) {
            return ProbeResult.fail("命令不在白名单内，拒绝执行: " + head);
        }
        long timeoutMs = params.get("timeoutMs") instanceof Number n ? n.longValue() : 5000L;
        long started = System.nanoTime();
        try {
            ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
            Process process = pb.start();
            boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
            long latency = (System.nanoTime() - started) / 1_000_000;
            if (!finished) {
                process.destroyForcibly();
                return ProbeResult.down(latency, null, "命令超时(" + timeoutMs + "ms): " + head);
            }
            String output = read(process);
            int exit = process.exitValue();
            boolean up = exit == 0;
            String snippet = output.length() > 300 ? output.substring(0, 300) + "..." : output;
            return new ProbeResult(up, latency, exit, "exit=" + exit + " " + snippet);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.fail("命令探针被中断");
        } catch (Exception e) {
            return ProbeResult.fail("命令探针失败: " + HttpProbeAdapter.rootMessage(e));
        }
    }

    private static List<String> split(String raw) {
        List<String> out = new ArrayList<>();
        for (String token : raw.trim().split("\\s+")) {
            if (!token.isBlank()) out.add(token);
        }
        return out;
    }

    private static String read(Process process) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null && sb.length() < 4000) {
                sb.append(line).append('\n');
            }
        }
        return sb.toString().trim();
    }
}
