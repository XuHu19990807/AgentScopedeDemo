package com.cetc28.ops.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 事件 payload 既有 Map 也有 List（多资源探测），toMap 不能对列表抛异常。 */
class OpsJsonTest {

    private final OpsJson json = new OpsJson(new ObjectMapper());

    @Test
    void mapPayloadPassesThrough() {
        Map<String, Object> out = json.toMap(Map.of("fault", true, "count", 2));
        assertEquals(true, out.get("fault"));
        assertEquals(2, out.get("count"));
    }

    @Test
    void listPayloadWrappedAsItems() {
        Map<String, Object> out = json.toMap(List.of(Map.of("resourceId", "r1"), Map.of("resourceId", "r2")));
        assertEquals(1, out.size());
        assertTrue(out.get("items") instanceof List<?> items && items.size() == 2);
    }

    @Test
    void scalarPayloadWrappedAsValue() {
        assertEquals("boom", json.toMap("boom").get("value"));
    }

    @Test
    void nullPayloadIsEmptyMap() {
        assertTrue(json.toMap(null).isEmpty());
    }

    @Test
    void arrayPayloadWrappedAsItems() {
        Map<String, Object> out = json.toMap(new String[]{"a", "b"});
        assertTrue(out.get("items") instanceof String[] arr && arr.length == 2);
    }
}
