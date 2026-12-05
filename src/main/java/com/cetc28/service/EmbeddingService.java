package com.cetc28.service;

import com.cetc28.modelconfig.EmbeddingProfile;
import com.cetc28.modelconfig.ModelRuntime;
import com.cetc28.modelconfig.ModelTrafficService;
import com.cetc28.modelconfig.TrafficCall;
import com.cetc28.rag.RagProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BiConsumer;

/**
 * Embedding 服务 — 调用 OpenAI 兼容的 embedding API（bge-m3 / DashScope / TEI / Xinference 等）。
 *
 * <p>配置来源优先取管理控制台里的「默认 Embedding 配置」（{@link ModelRuntime#defaultEmbedding()}），
 * 未初始化/未配置时回退到 yml 的 {@code agentscope.embedding.*}，保证老部署零改动可用。
 *
 * <p>调用策略（为本地低算力模型设计）：
 * <ul>
 *   <li>分批：单请求条数 + 估算 token 双约束（默认 8 条 / 4096 token）；</li>
 *   <li>闸门：全局在途请求数受限（默认 1），查询侧优先于入库批量；</li>
 *   <li>节流：批间可配等待（默认 100ms）；</li>
 *   <li>重试：仅对 5xx/429/超时等可重试错误按指数退避重试；4xx 立即失败；</li>
 *   <li>拆批：整批最终失败时二分拆批，定位坏块并保住其它块；</li>
 *   <li>超时分离：入库批量用长读超时，查询单条用短读超时。</li>
 * </ul>
 *
 * <p>HTTP 响应按字节读取再自行解析：服务端返回非 JSON（如网关超时的
 * {@code application/octet-stream}）时给出「HTTP 状态 + Content-Type + 响应片段」，
 * 而不是抛出难以理解的类型转换异常。
 */
@Service
public class EmbeddingService {

    private static final Logger log = LoggerFactory.getLogger(EmbeddingService.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Value("${agentscope.embedding.api-key:}")
    private String apiKey;

    @Value("${agentscope.embedding.base-url:}")
    private String baseUrl;

    @Value("${agentscope.embedding.model:}")
    private String model;

    @Value("${agentscope.embedding.dimension:0}")
    private int configuredDimension;

    /** 模型最大上下文长度（tokens），超长输入会被截断 */
    @Value("${agentscope.embedding.max-tokens:512}")
    private int maxTokens;

    @Autowired(required = false)
    private ModelRuntime modelRuntime;

    @Autowired(required = false)
    private ModelTrafficService traffic;

    @Autowired(required = false)
    private RagProperties props;

    private volatile int detectedDimension = 0;
    /** 已探测维度的 profile id；切换 embedding 配置时重置探测值 */
    private volatile String detectedProfileId;

    /** 连续失败计数：用于"首次失败打 ERROR、后续降噪"以及让上传流程判断语义检索是否可用 */
    private final AtomicLong failureCount = new AtomicLong();
    private volatile String lastError;

    private final AtomicLong truncationWarnCount = new AtomicLong();
    private final AtomicInteger interactiveWaiting = new AtomicInteger();

    /** 单次调用的并发闸门（懒初始化，配置变更时按新值重建）。 */
    private volatile Semaphore gate;

    /** 客户端缓存：配置/超时不变时复用，避免每次请求新建连接工厂。 */
    private volatile RestClient bulkClient;
    private volatile RestClient interactiveClient;
    private volatile String clientKey;

    /** 一次调用实际使用的 embedding 目标。 */
    private record Effective(String profileId, String baseUrl, String apiKey, String model,
                             int maxTokens, int dimension) {
    }

    /** 原始 HTTP 响应（按字节读，自行判断内容类型）。 */
    private record RawResponse(int status, String contentType, byte[] body) {
    }

    private Effective effective() {
        if (modelRuntime != null) {
            try {
                Optional<EmbeddingProfile> profile = modelRuntime.defaultEmbedding();
                if (profile.isPresent()) {
                    EmbeddingProfile p = profile.get();
                    int limit = p.maxTokens() > 0 ? p.maxTokens() : maxTokens;
                    return new Effective(p.id(), p.baseUrl(), p.apiKey(), p.modelName(), limit, p.dimension());
                }
            } catch (Exception e) {
                log.debug("读取动态 Embedding 配置失败，回退 yml：{}", e.getMessage());
            }
        }
        return new Effective("default", baseUrl, apiKey, model, maxTokens, configuredDimension);
    }

    private RagProperties.Embed embedProps() {
        return props == null ? new RagProperties.Embed() : props.getEmbed();
    }

    @PostConstruct
    void initGate() {
        gate = new Semaphore(Math.max(1, embedProps().getMaxConcurrent()), true);
    }

    /** 当前生效的 embedding token 上限（供切块预算自检）。 */
    public int maxTokens() {
        return effective().maxTokens();
    }

    /**
     * 是否可用：只看 base-url 与 model。
     *
     * <p>api-key 允许为空 —— 内网自建的 embedding 服务（Ollama / vLLM / TEI / Xinference 等）
     * 通常不做鉴权，强制要求密钥会把这些部署挡在门外。
     */
    private static boolean enabled(Effective eff) {
        return eff.baseUrl() != null && !eff.baseUrl().isBlank()
                && eff.model() != null && !eff.model().isBlank();
    }

    private RestClient client(Effective eff, boolean bulk) {
        String key = eff.baseUrl() + "|" + eff.apiKey() + "|" + bulk;
        if (key.equals(clientKey) && (bulk ? bulkClient != null : interactiveClient != null)) {
            return bulk ? bulkClient : interactiveClient;
        }
        synchronized (this) {
            if (key.equals(clientKey) && (bulk ? bulkClient != null : interactiveClient != null)) {
                return bulk ? bulkClient : interactiveClient;
            }
            RestClient built = buildClient(eff, bulk);
            if (bulk) {
                bulkClient = built;
            } else {
                interactiveClient = built;
            }
            clientKey = key;
            return built;
        }
    }

    private RestClient buildClient(Effective eff, boolean bulk) {
        RagProperties.Embed cfg = embedProps();
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(Math.max(1000, cfg.getConnectTimeoutMs()));
        factory.setReadTimeout(Math.max(1000, bulk ? cfg.getReadTimeoutMs() : cfg.getQueryTimeoutMs()));
        RestClient.Builder builder = RestClient.builder()
                .requestFactory(factory)
                .defaultHeader("Content-Type", MediaType.APPLICATION_JSON_VALUE);
        // 仅在配置了密钥时携带认证头：给不鉴权的本地服务发 "Bearer " 有些实现会直接 401
        if (eff.apiKey() != null && !eff.apiKey().isBlank()) {
            builder.defaultHeader("Authorization", "Bearer " + eff.apiKey());
        }
        return builder.build();
    }

    /**
     * 将单段文本转为 embedding 向量（查询侧：短超时、优先占用闸门）。
     *
     * @return float[] 向量，未配置或失败时返回 null
     */
    public float[] embed(String text) {
        Effective eff = effective();
        if (!enabled(eff)) return null;
        String truncated = truncateToMaxTokens(text, eff.maxTokens());
        if (truncated == null || truncated.isBlank()) return null;

        long start = System.nanoTime();
        try {
            float[] vec = withSlot(true, () -> callSingle(truncated, eff));
            recordTraffic(eff, true, start, null);
            return vec;
        } catch (Exception e) {
            recordFailure(e.getMessage());
            recordTraffic(eff, false, start, e.getMessage());
            return null;
        }
    }

    /**
     * 核心批量接口：分批向量化，失败位置为 null。
     *
     * @param progress 进度回调（已完成条数, 总条数），可为 null
     */
    public List<float[]> embedTexts(List<String> texts, BiConsumer<Integer, Integer> progress) {
        List<float[]> results = new ArrayList<>();
        if (texts == null || texts.isEmpty()) return results;

        int total = texts.size();
        float[][] out = new float[total][];
        Effective eff = effective();
        if (!enabled(eff)) {
            return Arrays.asList(out);
        }

        List<String> prepared = new ArrayList<>(total);
        List<Integer> toSend = new ArrayList<>(total);
        for (int i = 0; i < total; i++) {
            String truncated = truncateToMaxTokens(texts.get(i), eff.maxTokens());
            prepared.add(truncated == null ? "" : truncated);
            if (prepared.get(i).isBlank()) {
                out[i] = null;
            } else {
                toSend.add(i);
            }
        }

        long start = System.nanoTime();
        int done = total - toSend.size();
        if (progress != null) progress.accept(done, total);

        List<int[]> batches = plan(prepared, toSend, eff);
        int failedBatches = 0;
        String firstError = null;
        for (int[] batch : batches) {
            if (done >= total) break;
            try {
                sleepThrottle();
                List<float[]> vecs = withSlot(false, () -> embedBatchWithRetry(prepared, toSend, batch[0], batch[1], eff, 0));
                for (int k = 0; k < vecs.size(); k++) {
                    float[] v = vecs.get(k);
                    out[toSend.get(batch[0] + k)] = v;
                    if (v != null) recordDimension(eff, v.length);
                }
            } catch (Exception e) {
                failedBatches++;
                if (firstError == null) firstError = e.getMessage();
                log.warn("Embedding 批次失败（{} 条）：{}", batch[1] - batch[0], e.getMessage());
            }
            done += (batch[1] - batch[0]);
            if (progress != null) progress.accept(Math.min(done, total), total);
        }

        int failed = 0;
        for (float[] v : out) {
            if (v == null) failed++;
        }
        if (failed == 0 && failedBatches == 0) {
            failureCount.set(0);
            lastError = null;
            recordTraffic(eff, true, start, null);
        } else {
            String message = failedBatches > 0
                    ? "批量向量化失败：" + firstError
                    : failed + "/" + total + " 条向量生成失败";
            recordFailure(message);
            recordTraffic(eff, false, start, message);
        }
        return Arrays.asList(out);
    }

    /** 兼容旧调用：与 {@link #embedTexts(List, BiConsumer)} 等价。 */
    public List<float[]> embedBatch(List<String> texts) {
        return embedTexts(texts, null);
    }

    /** 兼容旧调用。 */
    public List<float[]> embedAll(List<String> texts) {
        return embedTexts(texts, null);
    }

    /** 按「条数 + 估算 token」双约束切批，返回的是 toSend 上的下标区间 [from, to)。 */
    private List<int[]> plan(List<String> prepared, List<Integer> toSend, Effective eff) {
        RagProperties.Embed cfg = embedProps();
        int maxItems = Math.max(1, cfg.getBatchSize());
        int maxTokens = Math.max(256, cfg.getMaxTokensPerRequest());
        List<int[]> batches = new ArrayList<>();
        int from = 0;
        while (from < toSend.size()) {
            int to = from;
            double tokens = 0;
            while (to < toSend.size() && (to - from) < maxItems) {
                double t = estimateTokens(prepared.get(toSend.get(to)));
                if (to > from && tokens + t > maxTokens) break;
                tokens += t;
                to++;
            }
            batches.add(new int[]{from, to});
            from = to;
        }
        return batches;
    }

    private List<float[]> embedBatchWithRetry(List<String> prepared, List<Integer> toSend,
                                              int from, int to, Effective eff, int depth) {
        RagProperties.Embed cfg = embedProps();
        int retries = Math.max(0, cfg.getRetries());
        RuntimeException last = null;
        for (int attempt = 0; attempt <= retries; attempt++) {
            try {
                if (attempt > 0) sleepBackoff(cfg.getRetryBackoffMs(), attempt);
                return callBatch(prepared, toSend, from, to, eff);
            } catch (RetryableException e) {
                last = e;
                log.warn("Embedding 批次可重试失败（第 {}/{} 次，{} 条）：{}",
                        attempt + 1, retries + 1, to - from, e.getMessage());
            } catch (NonRetryableException e) {
                last = e;
                break;
            }
        }

        if (cfg.isSplitOnFailure() && (to - from) > 1 && depth < 3) {
            int mid = from + (to - from) / 2;
            List<float[]> left = embedBatchWithRetry(prepared, toSend, from, mid, eff, depth + 1);
            List<float[]> right = embedBatchWithRetry(prepared, toSend, mid, to, eff, depth + 1);
            List<float[]> merged = new ArrayList<>(left.size() + right.size());
            merged.addAll(left);
            merged.addAll(right);
            return merged;
        }
        throw last != null ? last : new IllegalStateException("Embedding 批次失败");
    }

    private List<float[]> callBatch(List<String> prepared, List<Integer> toSend,
                                    int from, int to, Effective eff) {
        List<String> inputs = new ArrayList<>(to - from);
        for (int i = from; i < to; i++) {
            inputs.add(prepared.get(toSend.get(i)));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", eff.model());
        body.put("input", inputs);

        RawResponse raw = post(eff, body, true);
        checkStatus(raw, to - from);
        JsonNode data = parseData(raw);
        float[][] parsed = new float[inputs.size()][];
        int next = 0;
        int idxOnResponse = 0;
        for (JsonNode item : data) {
            JsonNode embedding = item.path("embedding");
            if (!embedding.isArray() || embedding.size() == 0) continue;
            float[] vec = toVector(embedding);
            int idx = item.has("index") ? item.path("index").asInt(-1) : idxOnResponse;
            idxOnResponse++;
            if (idx < 0 || idx >= parsed.length || parsed[idx] != null) {
                while (next < parsed.length && parsed[next] != null) next++;
                idx = next < parsed.length ? next : -1;
            }
            if (idx >= 0) parsed[idx] = vec;
        }
        List<float[]> out = new ArrayList<>(inputs.size());
        out.addAll(Arrays.asList(parsed));
        return out;
    }

    private float[] callSingle(String text, Effective eff) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", eff.model());
        body.put("input", text);
        RawResponse raw = post(eff, body, false);
        checkStatus(raw, 1);
        JsonNode data = parseData(raw);
        for (JsonNode item : data) {
            JsonNode embedding = item.path("embedding");
            if (embedding.isArray() && embedding.size() > 0) {
                float[] vec = toVector(embedding);
                recordDimension(eff, vec.length);
                failureCount.set(0);
                lastError = null;
                return vec;
            }
        }
        throw new NonRetryableException("响应中没有 embedding 数组：" + snippet(raw));
    }

    private RawResponse post(Effective eff, Map<String, Object> body, boolean bulk) {
        String json;
        try {
            json = JSON.writeValueAsString(body);
        } catch (Exception e) {
            throw new NonRetryableException("构造 embedding 请求失败：" + e.getMessage());
        }
        try {
            RestClient client = client(eff, bulk);
            return client.post()
                    .uri(eff.baseUrl() + "/embeddings")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(json)
                    .exchange((request, response) -> new RawResponse(
                            response.getStatusCode().value(),
                            response.getHeaders().getContentType() == null
                                    ? "unknown" : response.getHeaders().getContentType().toString(),
                            response.getBody().readAllBytes()));
        } catch (RetryableException | NonRetryableException e) {
            throw e;
        } catch (Exception e) {
            // 连接失败/读超时/连接被重置：属于可重试（也可能是服务过载，交给退避与闸门处理）
            throw new RetryableException("请求 embedding 服务失败：" + e.getClass().getSimpleName()
                    + " - " + e.getMessage());
        }
    }

    private void checkStatus(RawResponse raw, int batchSize) {
        int status = raw.status();
        if (status >= 200 && status < 300) return;
        String message = "HTTP " + status + "（Content-Type=" + raw.contentType() + "，请求 " + batchSize
                + " 条）；前 300 字：" + snippet(raw);
        if (isRetryableStatus(status)) {
            throw new RetryableException(message);
        }
        throw new NonRetryableException(message);
    }

    private JsonNode parseData(RawResponse raw) {
        String text = text(raw.body());
        String cleaned = text.startsWith("\uFEFF") ? text.substring(1) : text;
        JsonNode root;
        try {
            root = JSON.readTree(cleaned);
        } catch (Exception e) {
            throw new NonRetryableException("响应非 JSON（HTTP " + raw.status()
                    + "，Content-Type=" + raw.contentType() + "）；前 300 字：" + snippet(raw));
        }
        JsonNode data = root.path("data");
        if (!data.isArray() || data.isEmpty()) {
            throw new NonRetryableException("响应中没有 data 数组（HTTP " + raw.status()
                    + "，Content-Type=" + raw.contentType() + "）；前 300 字：" + snippet(raw));
        }
        return data;
    }

    private static float[] toVector(JsonNode embedding) {
        float[] vec = new float[embedding.size()];
        for (int i = 0; i < embedding.size(); i++) {
            vec[i] = (float) embedding.get(i).asDouble();
        }
        return vec;
    }

    private static boolean isRetryableStatus(int status) {
        return status == 408 || status == 425 || status == 429 || status >= 500;
    }

    /** 查询侧优先：入库批量在拿到闸门前，若已有查询在等，先让行（最多 5s，避免饿死）。 */
    private <T> T withSlot(boolean interactive, CallableWithException<T> action) throws Exception {
        Semaphore sem = gate;
        if (sem == null) {
            sem = new Semaphore(1, true);
            gate = sem;
        }
        if (interactive) interactiveWaiting.incrementAndGet();
        try {
            if (!interactive) {
                long deadline = System.currentTimeMillis() + 5000;
                while (interactiveWaiting.get() > 0 && System.currentTimeMillis() < deadline) {
                    Thread.sleep(50);
                }
            }
            sem.acquire();
            try {
                return action.call();
            } finally {
                sem.release();
            }
        } finally {
            if (interactive) interactiveWaiting.decrementAndGet();
        }
    }

    private void sleepThrottle() {
        long ms = embedProps().getThrottleMs();
        if (ms > 0) sleep(ms);
    }

    private void sleepBackoff(long baseMs, int attempt) {
        long delay = Math.min(10_000L, Math.max(0L, baseMs) * (1L << Math.min(5, attempt - 1)));
        if (delay > 0) sleep(delay);
    }

    private void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RetryableException("Embedding 等待被中断");
        }
    }

    /**
     * 用指定配置做一次维度探测（不改变默认配置），失败返回 0。
     * 用于「应用 Embedding 配置」前的兼容性校验：维度变了就必须重建索引。
     */
    public int probeDimension(EmbeddingProfile profile) {
        if (profile == null) return 0;
        Effective eff = new Effective(profile.id(), profile.baseUrl(), profile.apiKey(), profile.modelName(),
                profile.maxTokens() > 0 ? profile.maxTokens() : maxTokens, profile.dimension());
        if (!enabled(eff)) return 0;
        long start = System.nanoTime();
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", eff.model());
            body.put("input", "维度探测");
            RawResponse raw = post(eff, body, false);
            checkStatus(raw, 1);
            JsonNode data = parseData(raw);
            int size = data.get(0).path("embedding").size();
            recordTraffic(eff, true, start, null);
            return size;
        } catch (Exception e) {
            recordFailure("维度探测失败：" + e.getMessage());
            recordTraffic(eff, false, start, e.getMessage());
            return 0;
        }
    }

    /**
     * 记录一次失败。首次失败打 ERROR（带上配置目标，便于定位 key/model 配错或内网不通），
     * 之后只每 50 次汇总一次，避免逐块上传时刷屏；成功的调用会重置计数。
     */
    private void recordFailure(String message) {
        lastError = message;
        long n = failureCount.incrementAndGet();
        if (n == 1) {
            log.error("Embedding 调用失败（后续同类失败只计数不刷屏）：{}；请检查管理控制台的 Embedding 配置（{}）",
                    message, describeTarget());
        } else if (n % 50 == 0) {
            log.error("Embedding 已连续失败 {} 次，最后一次：{}", n, message);
        }
    }

    private void recordDimension(Effective eff, int dimension) {
        if (dimension <= 0) return;
        if (!eff.profileId().equals(detectedProfileId)) {
            detectedProfileId = eff.profileId();
            detectedDimension = 0;
        }
        if (detectedDimension == 0) {
            detectedDimension = dimension;
            log.info("Embedding 维度探测为 {}（模型 {}，配置 {}）", dimension, eff.model(), eff.profileId());
        }
    }

    private void recordTraffic(Effective eff, boolean ok, long startNanos, String error) {
        if (traffic == null) return;
        long latencyMs = Math.max(0, (System.nanoTime() - startNanos) / 1_000_000L);
        if (ok) {
            traffic.record(TrafficCall.ok("embedding", eff.profileId(), eff.model(), null, 0, 0, 0, latencyMs));
        } else {
            traffic.record(TrafficCall.failed("embedding", eff.profileId(), eff.model(), null, latencyMs, error));
        }
    }

    private static String text(byte[] body) {
        return body == null ? "" : new String(body, StandardCharsets.UTF_8);
    }

    private static String snippet(RawResponse raw) {
        return abbreviate(text(raw.body()));
    }

    private static String abbreviate(String text) {
        if (text == null) return "null";
        return text.length() <= 300 ? text : text.substring(0, 300) + "...";
    }

    /** 当前 embedding 目标描述（日志/报错用，不含密钥） */
    public String describeTarget() {
        Effective eff = effective();
        return "base-url=" + eff.baseUrl() + ", model=" + eff.model()
                + ", api-key=" + (eff.apiKey() == null || eff.apiKey().isBlank() ? "无（不发送认证头）" : "已配置");
    }

    /** 最近一次失败原因；成功调用后会清空 */
    public String getLastError() {
        return lastError;
    }

    /** 连续失败次数（成功调用后归零） */
    public long getFailureCount() {
        return failureCount.get();
    }

    public boolean isEnabled() {
        return enabled(effective());
    }

    public int getDimension() {
        Effective eff = effective();
        int configured = eff.dimension();
        return configured > 0 ? configured : detectedDimension;
    }

    private double estimateTokens(String text) {
        if (text == null) return 0;
        double tokens = 0;
        for (int i = 0; i < text.length(); i++) {
            tokens += estimateTokenWeight(text.charAt(i));
        }
        return tokens;
    }

    /**
     * 将文本截断到指定 token 数以内
     *
     * 采用保守估算（bge-embedding 等 BERT 系分词器实测比旧算法更密）：
     *   CJK/数字/标点/符号/非 ASCII ≈ 1 token/字符
     *   ASCII 字母 ≈ 0.5 token/字符，空白 ≈ 0.5
     * 保证估算值 ≥ 真实 token 数，从而输入不超模型上下文上限（如 512 tokens）
     */
    private String truncateToMaxTokens(String text, int maxTokens) {
        if (text == null || text.isEmpty()) return text;
        if (maxTokens <= 0) return text;

        // 预留安全余量：旧算法 492 估算实测 → 530 实际（bge 分词更密），故加大到 60
        double budget = maxTokens - 60;

        double tokens = 0;
        int end = text.length();
        for (int i = 0; i < text.length(); i++) {
            tokens += estimateTokenWeight(text.charAt(i));
            if (tokens > budget) {
                end = i;
                break;
            }
        }
        if (end < text.length()) {
            long n = truncationWarnCount.incrementAndGet();
            if (n == 1 || n % 500 == 0) {
                log.warn("Embedding 输入超长，已截断 {} → {} 字符（估算 {} tokens，限 {}；累计 {} 次）",
                        text.length(), end, Math.round(tokens), maxTokens, n);
            }
            return text.substring(0, end);
        }
        return text;
    }

    /**
     * 单字符 token 数保守估算（宁多勿少，避免 bge 等 BERT 系分词器超限）
     */
    private double estimateTokenWeight(char c) {
        if (isCjk(c)) return 1.0;              // CJK：约 1 token/字符
        if (c > 0x7F) return 1.0;              // 非 ASCII（全角/中文标点/emoji/其他符号）：保守 1 token
        if (Character.isLetter(c)) return 0.5; // ASCII 字母：BERT 子词约 0.33-0.5，取 0.5
        if (Character.isDigit(c)) return 1.0;  // ASCII 数字：孤立数字常 1 token/个
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') return 0.5; // 空白
        return 1.0;                            // ASCII 标点/特殊字符：1 token/个
    }

    private boolean isCjk(char c) {
        Character.UnicodeBlock b = Character.UnicodeBlock.of(c);
        return b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS
                || b == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A
                || b == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS
                || b == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION
                || b == Character.UnicodeBlock.HIRAGANA
                || b == Character.UnicodeBlock.KATAKANA
                || b == Character.UnicodeBlock.HANGUL_SYLLABLES
                || b == Character.UnicodeBlock.HANGUL_JAMO;
    }

    @FunctionalInterface
    private interface CallableWithException<T> {
        T call() throws Exception;
    }

    /** 可重试错误（5xx/429/超时/网络中断）：走退避重试。 */
    private static class RetryableException extends RuntimeException {
        RetryableException(String message) {
            super(message);
        }
    }

    /** 不可重试错误（4xx/协议不匹配/非 JSON）：立即失败，避免放大压力。 */
    private static class NonRetryableException extends RuntimeException {
        NonRetryableException(String message) {
            super(message);
        }
    }
}
