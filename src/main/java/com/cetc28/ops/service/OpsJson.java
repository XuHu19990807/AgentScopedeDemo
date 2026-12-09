package com.cetc28.ops.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Ops 子系统统一的 JSON 编解码入口，避免各处 new ObjectMapper 造成配置漂移。 */
@Component
public class OpsJson {

    private final ObjectMapper mapper;

    public OpsJson(ObjectMapper mapper) {
        this.mapper = mapper;
    }

    public String write(Object value) {
        if (value == null) return null;
        try {
            return mapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("JSON 序列化失败: " + e.getMessage(), e);
        }
    }

    public <T> T read(String json, Class<T> type) {
        if (json == null || json.isBlank()) return null;
        try {
            return mapper.readValue(json, type);
        } catch (Exception e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> readMap(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return mapper.readValue(json, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    @SuppressWarnings("unchecked")
    public List<Map<String, Object>> readListMap(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return mapper.readValue(json, new TypeReference<List<Map<String, Object>>>() { });
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    public <T> List<T> readList(String json, Class<T> elementType) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return mapper.readValue(json,
                    mapper.getTypeFactory().constructCollectionType(List.class, elementType));
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    /**
     * 把任意对象转成 Map（用于 SSE payload / 审计 params）。
     *
     * <p>事件 payload 有时是列表（例如一次探测多个资源），直接 convertValue 到 Map 会抛
     * {@code MismatchedInputException: from Array value} 并中断整次运行，因此集合/数组统一
     * 放进 {@code items}；普通 POJO 仍按原逻辑转 Map，转不了再放进 {@code value}。
     */
    public Map<String, Object> toMap(Object value) {
        if (value == null) return new LinkedHashMap<>();
        if (value instanceof Map<?, ?> source) {
            Map<String, Object> map = new LinkedHashMap<>();
            source.forEach((k, v) -> map.put(String.valueOf(k), v));
            return map;
        }
        if (value instanceof Collection<?> || value.getClass().isArray()) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("items", value);
            return map;
        }
        try {
            return mapper.convertValue(value, new TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            Map<String, Object> map = new LinkedHashMap<>();
            map.put("value", value);
            return map;
        }
    }
}
