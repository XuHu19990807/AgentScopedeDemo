package com.cetc28.ops.action;

import com.cetc28.mcp.McpHubService;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/** 调用 MCP 恢复工具（如重启容器、清理缓存的低风险封装，R2 需审批）。 */
@Component
public class McpAction implements OpsAction {

    private final McpHubService mcpHubService;

    public McpAction(McpHubService mcpHubService) {
        this.mcpHubService = mcpHubService;
    }

    @Override
    public String type() {
        return "mcp";
    }

    @Override
    @SuppressWarnings("unchecked")
    public ActionResult execute(ActionContext context) {
        Map<String, Object> params = context.getSpec().getParams() == null ? Map.of() : context.getSpec().getParams();
        String serverId = params.get("serverId") == null ? null : String.valueOf(params.get("serverId"));
        String tool = params.get("tool") == null ? null : String.valueOf(params.get("tool"));
        if (serverId == null || tool == null) return ActionResult.fail("mcp 动作缺少 serverId/tool");
        Map<String, Object> args = params.get("arguments") instanceof Map<?, ?> raw
                ? new LinkedHashMap<>((Map<String, Object>) raw) : new LinkedHashMap<>();
        McpClientWrapper client = mcpHubService.getClients().stream()
                .filter(c -> serverId.equals(c.getName())).findFirst().orElse(null);
        if (client == null) return ActionResult.fail("MCP Server 未连接: " + serverId);
        try {
            McpSchema.CallToolResult result = client.callTool(tool, args)
                    .block(Duration.ofSeconds(Math.max(5, context.getSpec().getTimeoutSeconds())));
            if (result == null) return ActionResult.fail("MCP 返回空结果");
            String text = "";
            if (result.content() != null) {
                StringBuilder sb = new StringBuilder();
                for (McpSchema.Content content : result.content()) {
                    if (content instanceof McpSchema.TextContent t) sb.append(t.text()).append('\n');
                }
                text = sb.toString().trim();
            }
            return Boolean.TRUE.equals(result.isError())
                    ? ActionResult.fail("MCP 工具报错: " + text)
                    : ActionResult.ok(text);
        } catch (Exception e) {
            return ActionResult.fail("MCP 动作失败: " + e.getMessage());
        }
    }
}
