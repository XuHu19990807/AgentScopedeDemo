package com.cetc28.ops.action;

import com.cetc28.mcp.McpHubService;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** 证据收集：调用 MCP 只读工具拉日志/指标/设备状态，零副作用。 */
@Component
public class LogCollectAction implements OpsAction {

    private final McpHubService mcpHubService;

    public LogCollectAction(McpHubService mcpHubService) {
        this.mcpHubService = mcpHubService;
    }

    @Override
    public String type() {
        return "logCollect";
    }

    @Override
    @SuppressWarnings("unchecked")
    public ActionResult execute(ActionContext context) {
        Map<String, Object> params = context.getSpec().getParams() == null
                ? new LinkedHashMap<>() : context.getSpec().getParams();
        String serverId = params.get("serverId") == null ? null : String.valueOf(params.get("serverId"));
        String tool = params.get("tool") == null ? null : String.valueOf(params.get("tool"));
        if (serverId == null || tool == null) {
            return ActionResult.ok(params.get("message") == null
                    ? "（无外部日志源，跳过证据收集）" : String.valueOf(params.get("message")));
        }
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> raw
                ? new LinkedHashMap<>((Map<String, Object>) raw) : new LinkedHashMap<>();
        McpClientWrapper client = mcpHubService.getClients().stream()
                .filter(c -> serverId.equals(c.getName())).findFirst().orElse(null);
        if (client == null) {
            return ActionResult.fail("MCP Server 未连接: " + serverId);
        }
        try {
            McpSchema.CallToolResult result = client.callTool(tool, args)
                    .block(Duration.ofSeconds(Math.max(5, context.getSpec().getTimeoutSeconds())));
            if (result == null) return ActionResult.fail("MCP 返回空结果");
            StringBuilder sb = new StringBuilder();
            if (result.content() != null) {
                for (McpSchema.Content content : result.content()) {
                    if (content instanceof McpSchema.TextContent text) {
                        sb.append(text.text()).append('\n');
                    }
                }
            }
            return ActionResult.ok(sb.toString().trim());
        } catch (Exception e) {
            return ActionResult.fail("证据收集失败: " + e.getMessage());
        }
    }
}
