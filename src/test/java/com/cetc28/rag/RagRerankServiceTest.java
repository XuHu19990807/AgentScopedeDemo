package com.cetc28.rag;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * rerank 内网适配：平铺请求体、可选鉴权、根级 results、score 兜底、失败重试与降级。
 */
class RagRerankServiceTest {

    private HttpServer server;
    private final List<String> bodies = new CopyOnWriteArrayList<>();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile int failStatus = 0;
    private volatile int failTimes = 0;
    private volatile String responseJson = "{\"results\":[]}";

    @BeforeEach
    void start() throws IOException {
        bodies.clear();
        authorizations.clear();
        calls.set(0);
        failStatus = 0;
        failTimes = 0;
        responseJson = "{\"results\":[]}";
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/rerank", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            bodies.add(body);
            String auth = exchange.getRequestHeaders().getFirst("Authorization");
            authorizations.add(auth == null ? "" : auth);
            int index = calls.incrementAndGet();
            int status = 200;
            String payload = responseJson;
            if (failStatus > 0 && index <= failTimes) {
                status = failStatus;
                payload = "upstream error";
            }
            byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private RagProperties props(String bodyStyle, String apiKey, int batchSize, int retries) {
        RagProperties props = new RagProperties();
        props.getRerank().setEnabled(true);
        props.getRerank().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rerank");
        props.getRerank().setApiKey(apiKey);
        props.getRerank().setBodyStyle(bodyStyle);
        props.getRerank().setModel("BAAI/bge-reranker-v2-m3");
        props.getRerank().setBatchSize(batchSize);
        props.getRerank().setRetries(retries);
        props.getRerank().setTimeoutMs(5000);
        props.getRerank().setTopN(100);
        props.getRerank().setMaxCandidates(200);
        return props;
    }

    private static List<ChunkView> chunks(int count) {
        List<ChunkView> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add(new ChunkView("doc:knowledge:abc:" + i, "abc", i, "content-" + i, "parent-" + i,
                    "plan.docx", "# 标题", i + 1, i + 2, 0.01, "default"));
        }
        return list;
    }

    @Test
    void flatBodyWithoutApiKeySendsNoAuthorization() {
        responseJson = "{\"results\":[{\"index\":0,\"relevance_score\":0.8},{\"index\":1,\"relevance_score\":0.2}]}";
        RagRerankService service = new RagRerankService(props("flat", "", 20, 0), new ObjectMapper(), "");

        RagRerankService.RerankResult result = service.rerank("query", chunks(2), 10);

        assertTrue(result.applied());
        assertEquals(1, bodies.size());
        String body = bodies.get(0);
        assertTrue(body.contains("\"query\":\"query\""), body);
        assertTrue(body.contains("\"documents\""), body);
        assertTrue(body.contains("\"top_n\":2"), body);
        assertFalse(body.contains("\"input\""), "flat 模式不应再包一层 input：" + body);
        assertNull(result.reason());
        assertEquals("", authorizations.get(0), "未配置 key 时不应发送 Authorization");
    }

    @Test
    void sendsBearerWhenKeyConfigured() {
        responseJson = "{\"results\":[{\"index\":0,\"relevance_score\":0.8},{\"index\":1,\"relevance_score\":0.2}]}";
        RagRerankService service = new RagRerankService(props("flat", "secret-key", 20, 0), new ObjectMapper(), "");

        service.rerank("query", chunks(2), 10);

        assertEquals("Bearer secret-key", authorizations.get(0));
    }

    @Test
    void parsesRootLevelResultsWithScoreField() {
        // TEI / 部分实现用 score 而不是 relevance_score
        responseJson = "{\"results\":[{\"index\":1,\"score\":0.95},{\"index\":0,\"score\":0.1}]}";
        RagRerankService service = new RagRerankService(props("flat", "", 20, 0), new ObjectMapper(), "");

        RagRerankService.RerankResult result = service.rerank("query", chunks(2), 10);

        assertTrue(result.applied());
        assertEquals(2, result.chunks().size());
        assertEquals("doc:knowledge:abc:1", result.chunks().get(0).chunkId());
        assertEquals(0.95, result.chunks().get(0).score(), 1e-9);
    }

    @Test
    void supportsDashscopeNestedBodyStyle() {
        responseJson = "{\"output\":{\"results\":[{\"index\":0,\"relevance_score\":0.7},{\"index\":1,\"relevance_score\":0.3}]}}";
        RagRerankService service = new RagRerankService(props("dashscope", "", 20, 0), new ObjectMapper(), "");

        RagRerankService.RerankResult result = service.rerank("query", chunks(2), 10);

        assertTrue(result.applied());
        assertTrue(bodies.get(0).contains("\"input\""), bodies.get(0));
        assertTrue(bodies.get(0).contains("\"parameters\""), bodies.get(0));
    }

    @Test
    void retriesRetryableStatusThenDegradesToOriginalOrder() {
        failStatus = 500;
        failTimes = 10;
        RagRerankService service = new RagRerankService(props("flat", "", 20, 1), new ObjectMapper(), "");

        RagRerankService.RerankResult result = service.rerank("query", chunks(2), 10);

        assertFalse(result.applied());
        assertNotNull(result.reason());
        assertTrue(result.reason().contains("500"), result.reason());
        assertEquals(2, calls.get(), "retries=1 表示总计 2 次尝试");
        assertEquals(2, result.chunks().size(), "失败时必须原样返回候选");
    }

    @Test
    void retriesTransientFailureThenSucceeds() {
        failStatus = 429;
        failTimes = 1;
        responseJson = "{\"results\":[{\"index\":0,\"relevance_score\":0.8},{\"index\":1,\"relevance_score\":0.2}]}";
        RagRerankService service = new RagRerankService(props("flat", "", 20, 2), new ObjectMapper(), "");

        RagRerankService.RerankResult result = service.rerank("query", chunks(2), 10);

        assertTrue(result.applied());
        assertEquals(2, calls.get());
    }

    @Test
    void batchIndexesAreMappedWithinEachBatch() {
        // 3 条候选、批大小 2：响应 index 是"批内下标"，第二批复用同一响应也必须映射到第三块
        responseJson = "{\"results\":[{\"index\":0,\"relevance_score\":0.9},{\"index\":1,\"relevance_score\":0.1}]}";
        RagRerankService service = new RagRerankService(props("flat", "", 2, 0), new ObjectMapper(), "");

        RagRerankService.RerankResult result = service.rerank("query", chunks(3), 10);

        assertTrue(result.applied());
        assertEquals(2, bodies.size(), "3 条 / 批大小 2 应发两次请求");
        ChunkView third = result.chunks().stream()
                .filter(chunk -> "doc:knowledge:abc:2".equals(chunk.chunkId()))
                .findFirst().orElseThrow();
        assertEquals(0.9, third.score(), 1e-9, "第二批的 index=0 必须映射到第三条候选");
    }

    @Test
    void skipsWhenBaseUrlMissing() {
        RagProperties props = props("flat", "", 20, 0);
        props.getRerank().setBaseUrl("");
        RagRerankService service = new RagRerankService(props, new ObjectMapper(), "");

        RagRerankService.RerankResult result = service.rerank("query", chunks(2), 10);

        assertFalse(result.applied());
        assertEquals(0, calls.get());
        assertTrue(result.reason().contains("base-url"), result.reason());
    }
}
