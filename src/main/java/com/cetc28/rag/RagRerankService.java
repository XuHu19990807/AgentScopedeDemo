package com.cetc28.rag;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 检索结果重排（可选）。
 *
 * <p>混合检索召回的是"块"，rerank 用交叉编码器直接对 query-块 打分，能把
 * "关键词命中但语义无关"的块压下去，是召回质量提升里性价比最高的一步。
 *
 * <p>支持两种请求体（{@code rag.rerank.body-style}）：
 * <ul>
 *   <li>{@code flat}：{@code {"model","query","documents":[...],"top_n":N}}，适配
 *       BAAI/bge-reranker-v2-m3、TEI、Xinference 等 OpenAI 兼容重排服务；</li>
 *   <li>{@code dashscope}：{@code {"model","input":{...},"parameters":{...}}}，兼容旧部署。</li>
 * </ul>
 *
 * <p>鉴权可选：内网服务不配 api-key 时不发送 Authorization 头；只有 base-url 为空才跳过精排。
 * 任何失败都原样返回候选，绝不阻断检索；失败原因写入 {@code RerankResult.reason}。
 */
@Component
public class RagRerankService {

    private static final Logger log = LoggerFactory.getLogger(RagRerankService.class);

    /** rerank 结果：chunks 已按重排分降序（失败时为原列表）。 */
    public record RerankResult(List<ChunkView> chunks, boolean applied, String reason) {
        static RerankResult unchanged(List<ChunkView> chunks, String reason) {
            return new RerankResult(chunks, false, reason);
        }
    }

    private final RagProperties props;
    private final ObjectMapper mapper;
    private final RestClient client;
    private final String defaultApiKey;
    private volatile String lastError;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cetc28.modelconfig.ModelTrafficService traffic;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.cetc28.modelconfig.ModelRuntime modelRuntime;

    public RagRerankService(RagProperties props,
                            ObjectMapper mapper,
                            @Value("${agentscope.embedding.api-key:}") String defaultApiKey) {
        this.props = props;
        this.mapper = mapper;
        this.defaultApiKey = defaultApiKey;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        int timeout = (int) Math.max(200L, props.getRerank().getTimeoutMs());
        factory.setConnectTimeout(Duration.ofMillis(Math.min(2000, timeout)));
        factory.setReadTimeout(Duration.ofMillis(timeout));
        this.client = RestClient.builder().requestFactory(factory).build();
    }

    public RerankResult rerank(String query, List<ChunkView> candidates, int topN) {
        if (candidates == null || candidates.size() <= 1 || !props.getRerank().isEnabled()) {
            return RerankResult.unchanged(candidates, null);
        }
        String url = props.getRerank().getBaseUrl();
        if (isBlank(url)) {
            return RerankResult.unchanged(candidates, "rerank 未配置 base-url");
        }
        String key = firstNonBlank(props.getRerank().getApiKey(), defaultApiKey, configuredEmbeddingApiKey());

        int maxCandidates = Math.max(1, props.getRerank().getMaxCandidates());
        int batchSize = Math.max(1, props.getRerank().getBatchSize());
        List<ChunkView> limited = candidates.size() > maxCandidates
                ? new ArrayList<>(candidates.subList(0, maxCandidates))
                : new ArrayList<>(candidates);

        Map<String, Double> scores = new LinkedHashMap<>();
        String firstError = null;
        int succeededBatches = 0;
        int totalBatches = 0;
        long startedAt = System.nanoTime();
        for (int start = 0; start < limited.size(); start += batchSize) {
            totalBatches++;
            List<ChunkView> batch = limited.subList(start, Math.min(limited.size(), start + batchSize));
            List<String> documents = new ArrayList<>(batch.size());
            for (ChunkView chunk : batch) documents.add(ChunkView.textOf(chunk));
            try {
                JsonNode results = callWithRetry(url, key, query, documents);
                Map<String, Double> batchScores = parseBatchScores(batch, results);
                if (batchScores.isEmpty()) {
                    firstError = firstError == null ? "rerank 结果为空" : firstError;
                    continue;
                }
                scores.putAll(batchScores);
                succeededBatches++;
            } catch (Exception e) {
                firstError = firstError == null ? e.getMessage() : firstError;
                log.warn("rerank 分批调用失败（该批保留原分数）：{}", e.getMessage());
            }
        }

        if (succeededBatches == 0) {
            lastError = firstError == null ? "rerank 调用失败" : firstError;
            recordTraffic(false, startedAt, lastError);
            return RerankResult.unchanged(candidates, lastError);
        }

        List<ChunkView> merged = new ArrayList<>(limited.size());
        for (ChunkView chunk : limited) {
            Double score = scores.get(chunk.chunkId());
            merged.add(score == null ? chunk : withScore(chunk, score));
        }
        merged.sort(Comparator.comparingDouble(ChunkView::score).reversed());
        int keep = topN > 0 ? Math.min(topN, merged.size()) : merged.size();
        if (merged.size() > keep) merged = new ArrayList<>(merged.subList(0, keep));

        lastError = null;
        boolean partial = succeededBatches < totalBatches && firstError != null;
        recordTraffic(true, startedAt, partial ? firstError : null);
        return new RerankResult(merged, true, partial ? "部分批次精排失败，已保留原分数：" + firstError : null);
    }

    /** 单批调用（含可重试错误的重试），返回 results 数组。 */
    private JsonNode callWithRetry(String url, String key, String query, List<String> documents) {
        int retries = Math.max(0, props.getRerank().getRetries());
        RuntimeException last = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                if (attempt > 0) {
                    sleep(Math.min(5000L, 400L * (1L << Math.min(4, attempt - 1))));
                }
                return callOnce(url, key, query, documents);
            } catch (RetryableException e) {
                last = e;
                log.warn("rerank 可重试失败（第 {}/{} 次，{} 条）：{}",
                        attempt + 1, retries + 1, documents.size(), e.getMessage());
            } catch (NonRetryableException e) {
                throw e;
            }
        }
        throw last != null ? last : new IllegalStateException("rerank 调用失败");
    }

    private JsonNode callOnce(String url, String key, String query, List<String> documents) {
        Map<String, Object> body = buildBody(query, documents);
        RawResponse raw;
        try {
            raw = client.post()
                    .uri(url)
                    .headers(headers -> {
                        if (!isBlank(key)) headers.set("Authorization", "Bearer " + key);
                    })
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(body)
                    .exchange((request, response) -> new RawResponse(
                            response.getStatusCode().value(),
                            response.getHeaders().getContentType() == null
                                    ? "unknown" : response.getHeaders().getContentType().toString(),
                            response.getBody().readAllBytes()));
        } catch (Exception e) {
            throw new RetryableException("请求 rerank 服务失败：" + e.getClass().getSimpleName()
                    + " - " + e.getMessage());
        }

        if (raw.status() < 200 || raw.status() >= 300) {
            String message = "HTTP " + raw.status() + "（Content-Type=" + raw.contentType()
                    + "）；前 300 字：" + snippet(raw);
            if (isRetryableStatus(raw.status())) throw new RetryableException(message);
            throw new NonRetryableException(message);
        }

        String text = new String(raw.body(), StandardCharsets.UTF_8);
        String cleaned = text.startsWith("\uFEFF") ? text.substring(1) : text;
        JsonNode root;
        try {
            root = mapper.readTree(cleaned);
        } catch (Exception e) {
            throw new NonRetryableException("rerank 响应非 JSON（HTTP " + raw.status()
                    + "，Content-Type=" + raw.contentType() + "）；前 300 字：" + snippet(raw));
        }

        JsonNode results = root.path("results");
        if (!results.isArray()) results = root.path("output").path("results");
        if (!results.isArray()) {
            throw new NonRetryableException("rerank 响应缺少 results；内容：" + snippet(raw));
        }
        return results;
    }

    private Map<String, Object> buildBody(String query, List<String> documents) {
        if ("flat".equalsIgnoreCase(props.getRerank().getBodyStyle())) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", props.getRerank().getModel());
            body.put("query", query);
            body.put("documents", documents);
            body.put("top_n", documents.size());
            return body;
        }
        // DashScope text-rerank（旧格式）
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", props.getRerank().getModel());
        body.put("input", Map.of("query", query, "documents", documents));
        body.put("parameters", Map.of("return_documents", false, "top_n", documents.size()));
        return body;
    }

    /**
     * 把单批响应映射成 chunkId → 精排分。响应里的 index 是"批内下标"，
     * 必须用批的局部列表做映射，否则多批合并会串位。
     *
     * <p>分数兼容两种字段：OpenAI 兼容服务用 {@code relevance_score}，TEI/部分实现用 {@code score}。
     */
    Map<String, Double> parseBatchScores(List<ChunkView> batch, JsonNode results) {
        Map<String, Double> scores = new LinkedHashMap<>();
        for (JsonNode item : results) {
            int index = item.path("index").asInt(-1);
            if (index < 0 || index >= batch.size()) continue;
            double score = item.has("relevance_score")
                    ? item.path("relevance_score").asDouble(0.0)
                    : item.path("score").asDouble(0.0);
            scores.put(batch.get(index).chunkId(), score);
        }
        return scores;
    }

    private static ChunkView withScore(ChunkView chunk, double score) {
        return new ChunkView(chunk.chunkId(), chunk.docId(), chunk.chunkIndex(), chunk.content(),
                chunk.parentText(), chunk.filename(), chunk.headingPath(), chunk.lineStart(),
                chunk.lineEnd(), score, chunk.effectiveDomain());
    }

    public String getLastError() {
        return lastError;
    }

    private void recordTraffic(boolean ok, long startedAtNanos, String error) {
        if (traffic == null) return;
        long latencyMs = Math.max(0, (System.nanoTime() - startedAtNanos) / 1_000_000L);
        String model = props.getRerank().getModel();
        if (ok) {
            traffic.record(com.cetc28.modelconfig.TrafficCall.ok("rerank", "rerank", model, null, 0, 0, 0, latencyMs));
        } else {
            traffic.record(com.cetc28.modelconfig.TrafficCall.failed("rerank", "rerank", model, null, latencyMs, error));
        }
    }

    /** rerank 未单独配 key 时，沿用当前默认 Embedding 配置里的 key（同一内网服务常共用）。 */
    private String configuredEmbeddingApiKey() {
        if (modelRuntime == null) return null;
        try {
            return modelRuntime.defaultEmbedding()
                    .map(com.cetc28.modelconfig.EmbeddingProfile::apiKey)
                    .filter(key -> !isBlank(key))
                    .orElse(null);
        } catch (Exception e) {
            return null;
        }
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (!isBlank(value)) return value;
        }
        return null;
    }

    private static boolean isRetryableStatus(int status) {
        return status == 408 || status == 425 || status == 429 || status >= 500;
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static String snippet(RawResponse raw) {
        String text = raw.body() == null ? "" : new String(raw.body(), StandardCharsets.UTF_8);
        return text.length() <= 300 ? text : text.substring(0, 300) + "...";
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private record RawResponse(int status, String contentType, byte[] body) {
    }

    private static class RetryableException extends RuntimeException {
        RetryableException(String message) {
            super(message);
        }
    }

    private static class NonRetryableException extends RuntimeException {
        NonRetryableException(String message) {
            super(message);
        }
    }
}
