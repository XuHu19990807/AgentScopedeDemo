package com.cetc28.ops.util;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JsonExtractorTest {

    @Test
    void extractsPlainObject() {
        String json = JsonExtractor.extractObject("{\"a\":1}");
        assertEquals("{\"a\":1}", json);
    }

    @Test
    void stripsMarkdownFence() {
        String raw = "诊断结果如下：\n```json\n{\"summary\":\"磁盘满\",\"severity\":\"P2\"}\n```\n以上。";
        String json = JsonExtractor.extractObject(raw);
        assertTrue(json.startsWith("{"));
        assertTrue(json.endsWith("}"));
        assertTrue(json.contains("磁盘满"));
    }

    @Test
    void handlesNestedBracesAndStringsWithBraces() {
        String raw = "prefix {\"a\":{\"b\":\"}}\"},\"c\":2} suffix";
        String json = JsonExtractor.extractObject(raw);
        assertEquals("{\"a\":{\"b\":\"}}\"},\"c\":2}", json);
    }

    @Test
    void handlesEscapedQuotes() {
        String raw = "{\"msg\":\"he said \\\"hi\\\"\",\"n\":1}";
        assertEquals(raw, JsonExtractor.extractObject(raw));
    }

    @Test
    void returnsNullWhenNoObject() {
        assertNull(JsonExtractor.extractObject("没有 JSON"));
        assertNull(JsonExtractor.extractObject(null));
        assertNull(JsonExtractor.extractObject("[]"));
    }
}
