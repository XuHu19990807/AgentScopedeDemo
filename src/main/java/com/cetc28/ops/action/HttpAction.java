package com.cetc28.ops.action;

import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.TaskSpec;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/** 调用运维平台的补救/工单接口（R1，凭据通过 secretRef 在配置中解析）。 */
@Component
public class HttpAction implements OpsAction {

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3)).build();

    @Override
    public String type() {
        return "http";
    }

    @Override
    public ActionResult execute(ActionContext context) {
        Map<String, Object> params = context.getSpec().getParams() == null ? Map.of() : context.getSpec().getParams();
        String url = params.get("url") == null ? null : String.valueOf(params.get("url"));
        if (url == null || url.isBlank()) {
            // 模型可能只给动作名不给 url：回退到本次事件对应的被监控资源地址。
            url = fallbackUrl(context);
        }
        if (url == null || url.isBlank()) return ActionResult.fail("http 动作缺少 url");
        // 兜底地址可能是 "host:port"（探测目标原样），补上 scheme；其它非 http(s) scheme 直接判失败。
        if (!url.contains("://")) {
            url = "http://" + url;
        }
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return ActionResult.fail("http 动作只支持 http/https: " + url);
        }
        String method = String.valueOf(params.getOrDefault("method", "POST")).toUpperCase();
        String body = params.get("body") == null ? "" : String.valueOf(params.get("body"));
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(Math.max(3, context.getSpec().getTimeoutSeconds())))
                    .header("Content-Type", "application/json");
            if (params.get("headers") instanceof Map<?, ?> headers) {
                headers.forEach((k, v) -> builder.header(String.valueOf(k), String.valueOf(v)));
            }
            if ("GET".equals(method)) {
                builder.GET();
            } else {
                builder.method(method, HttpRequest.BodyPublishers.ofString(body));
            }
            HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            boolean ok = response.statusCode() >= 200 && response.statusCode() < 300;
            return ok ? ActionResult.ok("HTTP " + response.statusCode() + " " + response.body())
                    : ActionResult.fail("HTTP " + response.statusCode() + " " + response.body());
        } catch (Exception e) {
            return ActionResult.fail("http 动作失败: " + e.getMessage());
        }
    }

    /** 未显式给 url 时，用任务里被监控资源的地址兜底（优先事件对应的资源）。 */
    private String fallbackUrl(ActionContext context) {
        OpsTask task = context.getTask();
        if (task == null || task.getSpec() == null || task.getSpec().getResources() == null
                || task.getSpec().getResources().isEmpty()) {
            return null;
        }
        String resourceId = context.getIncident() == null ? null : context.getIncident().getResourceId();
        for (TaskSpec.ResourceSpec resource : task.getSpec().getResources()) {
            if (resourceId != null && resourceId.equals(resource.getResourceId()) && resource.getTarget() != null) {
                return resource.getTarget();
            }
        }
        return task.getSpec().getResources().get(0).getTarget();
    }
}
