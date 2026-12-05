package com.cetc28.service;

import com.cetc28.rag.RagProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * embedding 分批引擎：按条数/token 切批、可重试错误重试、整批失败二分拆批、
 * 非 JSON 响应给出可读错误、全局闸门串行化。
 */
class EmbeddingServiceBatchTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;
    private final List<String> bodies = new ArrayList<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger concurrent = new AtomicInteger();
    private final AtomicInteger maxConcurrent = new AtomicInteger();
    private final AtomicInteger sleepMs = new AtomicInteger(0);
    private final AtomicInteger failFirstCalls = new AtomicInteger(0);
    private volatile boolean failMultiItemBatches = false;
    private volatile boolean nonJson = false;
    private final AtomicInteger failedCalls = new AtomicInteger();

    @BeforeEach
    void start() throws IOException {
        bodies.clear();
        calls.set(0);
        concurrent.set(0);
        maxConcurrent.set(0);
        sleepMs.set(0);
        failFirstCalls.set(0);
        failedCalls.set(0);
        failMultiItemBatches = false;
        nonJson = false;
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/embeddings", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1";
    }

    @AfterEach
    void stop() {
        if (server != null) server.stop(0);
    }

    private void handle(HttpExchange exchange) throws IOException {
        int index = calls.incrementAndGet();
        int now = concurrent.incrementAndGet();
        maxConcurrent.accumulateAndGet(now, Math::max);
        try {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            synchronized (bodies) {
                bodies.add(raw);
            }
            if (sleepMs.get() > 0) {
                Thread.sleep(sleepMs.get());
            }
            JsonNode input = JSON.readTree(raw).path("input");
            int count = input.isArray() ? input.size() : 1;
            if (nonJson) {
                byte[] payload = "upstream error".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "application/octet-stream");
                exchange.sendResponseHeaders(200, payload.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
                return;
            }
            boolean fail = failMultiItemBatches && count > 1;
            if (!fail && failedCalls.get() < failFirstCalls.get()) {
                failedCalls.incrementAndGet();
                fail = true;
            }
            if (fail) {
                byte[] payload = "server error".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type", "text/plain");
                exchange.sendResponseHeaders(500, payload.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(payload);
                }
                return;
            }
            StringBuilder sb = new StringBuilder("{\"object\":\"list\",\"data\":[");
            for (int i = 0; i < count; i++) {
                if (i > 0) sb.append(',');
                sb.append("{\"object\":\"embedding\",\"index\":").append(i)
                        .append(",\"embedding\":[0.1,").append(0.2 + i).append(",0.3]}");
            }
            sb.append("],\"model\":\"bge-m3\"}");
            byte[] payload = sb.toString().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            concurrent.decrementAndGet();
        }
    }

    private EmbeddingService service(int batchSize, int tokensPerRequest, int retries, int concurrency) {
        EmbeddingService service = new EmbeddingService();
        ReflectionTestUtils.setField(service, "baseUrl", baseUrl);
        ReflectionTestUtils.setField(service, "model", "bge-m3");
        ReflectionTestUtils.setField(service, "maxTokens", 512);
        RagProperties props = new RagProperties();
        props.getEmbed().setBatchSize(batchSize);
        props.getEmbed().setMaxTokensPerRequest(tokensPerRequest);
        props.getEmbed().setRetries(retries);
        props.getEmbed().setRetryBackoffMs(1);
        props.getEmbed().setThrottleMs(0);
        props.getEmbed().setSplitOnFailure(true);
        props.getEmbed().setMaxConcurrent(concurrency);
        ReflectionTestUtils.setField(service, "props", props);
        return service;
    }

    private static List<String> texts(int count) {
        List<String> list = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            list.add("第" + i + "段文本");
        }
        return list;
    }

    @Test
    void splitsRequestsByBatchSize() {
        EmbeddingService service = service(2, 100_000, 0, 1);

        List<float[]> vectors = service.embedTexts(texts(5), null);

        assertEquals(3, calls.get(), "5 条 / 批大小 2 应发 3 次请求");
        assertEquals(5, vectors.size());
        for (float[] vector : vectors) {
            assertNotNull(vector);
        }
    }

    @Test
    void splitsRequestsByTokenBudget() {
        EmbeddingService service = service(8, 256, 0, 1);
        List<String> longTexts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            longTexts.add("长".repeat(100));
        }

        List<float[]> vectors = service.embedTexts(longTexts, null);

        assertTrue(calls.get() >= 3, "每条约 100 token，单批 256 token 应拆成多批，实际 " + calls.get());
        assertEquals(5, vectors.size());
        for (float[] vector : vectors) {
            assertNotNull(vector);
        }
    }

    @Test
    void retriesTransientFailure() {
        failFirstCalls.set(1);
        EmbeddingService service = service(8, 100_000, 1, 1);

        List<float[]> vectors = service.embedTexts(texts(3), null);

        assertEquals(2, calls.get(), "第一次 500 后应重试一次");
        for (float[] vector : vectors) {
            assertNotNull(vector);
        }
        assertNull(service.getLastError());
    }

    @Test
    void splitsBatchWhenWholeBatchKeepsFailing() {
        failMultiItemBatches = true;
        EmbeddingService service = service(8, 100_000, 0, 1);

        List<float[]> vectors = service.embedTexts(texts(4), null);

        assertTrue(calls.get() > 4, "整批失败后应二分拆批，实际请求数 " + calls.get());
        for (float[] vector : vectors) {
            assertNotNull(vector, "拆批后每条都应成功");
        }
        assertNull(service.getLastError());
    }

    @Test
    void nonJsonResponseProducesReadableError() {
        nonJson = true;
        EmbeddingService service = service(8, 100_000, 0, 1);

        List<float[]> vectors = service.embedTexts(texts(2), null);

        assertEquals(2, vectors.size());
        for (float[] vector : vectors) {
            assertNull(vector);
        }
        String error = service.getLastError();
        assertNotNull(error);
        assertTrue(error.contains("非 JSON"), "错误应说明响应不是 JSON：" + error);
        assertTrue(error.contains("octet-stream"), "错误应包含 Content-Type：" + error);
    }

    @Test
    void gateSerializesBatches() throws Exception {
        sleepMs.set(120);
        EmbeddingService service = service(1, 100_000, 0, 1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        List<Float> results = new ArrayList<>();
        try {
            for (int i = 0; i < 2; i++) {
                pool.submit(() -> {
                    try {
                        start.await(2, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    List<float[]> vectors = service.embedTexts(texts(2), null);
                    synchronized (results) {
                        for (float[] vector : vectors) {
                            if (vector != null) results.add(1f);
                        }
                    }
                });
            }
            start.countDown();
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS), "两个线程应在超时内完成");
        } finally {
            pool.shutdownNow();
        }
        assertEquals(1, maxConcurrent.get(), "并发 1 时假服务端不应同时收到两个请求");
        assertEquals(4, results.size());
    }
}
