package com.cetc28.ops.probe;

import com.cetc28.mcp.McpHubService;
import com.cetc28.ops.domain.OpsResource;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * MCP 工具探针：直接调用已注册 MCP Server 的只读工具（如设备状态查询、日志检索）。
 * target 形如 {@code serverId:toolName}，参数放在 params.arguments。
 */
@Component
public class McpProbeAdapter implements ProbeAdapter {

    private final McpHubService mcpHubService;

    public McpProbeAdapter(McpHubService mcpHubService) {
        this.mcpHubService = mcpHubService;
    }

    @Override
    public String type() {
        return "mcp";
    }

    @Override
    @SuppressWarnings("unchecked")
    public ProbeResult probe(OpsResource resource, Map<String, Object> params) {
        String serverId = params.get("serverId") == null ? null : String.valueOf(params.get("serverId"));
        String tool = params.get("tool") == null ? null : String.valueOf(params.get("tool"));
        String target = resource.getTarget() == null ? "" : resource.getTarget();
        if ((serverId == null || tool == null) && target.contains(":")) {
            int idx = target.indexOf(':');
            serverId = target.substring(0, idx).trim();
            tool = target.substring(idx + 1).trim();
        }
        if (serverId == null || tool == null || serverId.isBlank() || tool.isBlank()) {
            return ProbeResult.fail("MCP 探针缺少 serverId:tool");
        }
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> raw
                ? new LinkedHashMap<>((Map<String, Object>) raw) : new LinkedHashMap<>();
        long timeoutMs = params.get("timeoutMs") instanceof Number n ? n.longValue() : 5000L;

        String sid = serverId;
        McpClientWrapper client = mcpHubService.getClients().stream()
                .filter(c -> sid.equals(c.getName()))
                .findFirst().orElse(null);
        if (client == null) {
            return ProbeResult.fail("MCP Server 未连接: " + sid);
        }
        long started = System.nanoTime();
        try {
            McpSchema.CallToolResult result = client.callTool(tool, args)
                    .block(Duration.ofMillis(timeoutMs));
            long latency = (System.nanoTime() - started) / 1_000_000;
            if (result == null) return ProbeResult.down(latency, null, "MCP 返回空结果");
            boolean error = Boolean.TRUE.equals(result.isError());
            String text = extractText(result);
            return new ProbeResult(!error, latency, null,
                    (error ? "MCP 工具报错: " : "MCP 工具返回: ") + abbreviate(text));
        } catch (Exception e) {
            long latency = (System.nanoTime() - started) / 1_000_000;
            return ProbeResult.down(latency, null, "MCP 调用失败: " + HttpProbeAdapter.rootMessage(e));
        }
    }

    private static String extractText(McpSchema.CallToolResult result) {
        if (result.content() == null) return "";
        StringBuilder sb = new StringBuilder();
        for (McpSchema.Content content : result.content()) {
            if (content instanceof McpSchema.TextContent text) {
                sb.append(text.text()).append('\n');
            }
        }
        return sb.toString().trim();
    }

    private static String abbreviate(String text) {
        if (text == null) return "";
        return text.length() > 400 ? text.substring(0, 400) + "..." : text;
    }
}
