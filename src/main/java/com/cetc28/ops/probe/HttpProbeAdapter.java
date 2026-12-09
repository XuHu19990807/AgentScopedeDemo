package com.cetc28.ops.probe;

import com.cetc28.ops.domain.OpsResource;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/** HTTP/HTTPS 健康检查：状态码区间 + 期望状态码 + 响应体包含 + 响应耗时。 */
@Component
public class HttpProbeAdapter implements ProbeAdapter {

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Override
    public String type() {
        return "http";
    }

    @Override
    public ProbeResult probe(OpsResource resource, Map<String, Object> params) {
        long timeoutMs = longValue(params, "timeoutMs", 3000L);
        String method = String.valueOf(params.getOrDefault("method", "GET")).toUpperCase();
        List<Integer> expect = expectedStatuses(params);
        String bodyContains = params.get("bodyContains") == null ? null : String.valueOf(params.get("bodyContains"));

        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(resource.getTarget()))
                .timeout(Duration.ofMillis(timeoutMs));
        if ("HEAD".equals(method)) {
            builder.method("HEAD", HttpRequest.BodyPublishers.noBody());
        } else {
            builder.GET();
        }
        Object headers = params.get("headers");
        if (headers instanceof Map<?, ?> map) {
            map.forEach((k, v) -> builder.header(String.valueOf(k), String.valueOf(v)));
        }

        long started = System.nanoTime();
        try {
            HttpResponse<String> response = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            long latency = (System.nanoTime() - started) / 1_000_000;
            int code = response.statusCode();
            String body = response.body() == null ? "" : response.body();
            boolean codeOk = expect.isEmpty() ? code >= 200 && code < 400 : expect.contains(code);
            boolean bodyOk = bodyContains == null || body.contains(bodyContains);
            boolean up = codeOk && bodyOk;
            String message = "HTTP " + code + (bodyOk ? "" : "，响应体未命中 '" + bodyContains + "'");
            return new ProbeResult(up, latency, code, message);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ProbeResult.fail("HTTP 探测被中断");
        } catch (Exception e) {
            long latency = (System.nanoTime() - started) / 1_000_000;
            return ProbeResult.down(latency, null, "HTTP 探测失败: " + rootMessage(e));
        }
    }

    private List<Integer> expectedStatuses(Map<String, Object> params) {
        Object raw = params.get("expectedStatus");
        if (raw == null) raw = params.get("expectStatus");
        if (raw == null) return List.of();
        if (raw instanceof Number n) return List.of(n.intValue());
        if (raw instanceof Collection<?> c) {
            return c.stream().filter(Number.class::isInstance).map(o -> ((Number) o).intValue()).toList();
        }
        try {
            return List.of(Integer.parseInt(String.valueOf(raw).trim()));
        } catch (NumberFormatException e) {
            return List.of();
        }
    }

    private long longValue(Map<String, Object> params, String key, long fallback) {
        Object raw = params.get(key);
        if (raw instanceof Number n) return n.longValue();
        try {
            return raw == null ? fallback : Long.parseLong(String.valueOf(raw));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    static String rootMessage(Throwable e) {
        Throwable cursor = e;
        while (cursor.getCause() != null && cursor.getCause() != cursor) cursor = cursor.getCause();
        return cursor.getMessage() == null ? cursor.getClass().getSimpleName() : cursor.getMessage();
    }
}
