package com.cetc28.plot;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 动态标绘配置。配置保存在服务端外部目录，管理端保存后地球前端通过
 * {@code /api/plot/config} 读取；Java 端不解释颜色/图标，只做结构与安全校验。
 */
@Service
public class PlotConfigService {

    private static final Logger log = LoggerFactory.getLogger(PlotConfigService.class);

    private static final String DEFAULT_RESOURCE = "static/earth/plot-styles.json";
    private static final String FILE_NAME = "plot-styles.json";
    private static final String BACKUP_NAME = "plot-styles.bak.json";
    private static final long MAX_CONFIG_BYTES = 1024 * 1024;

    private static final Set<String> KINDS = Set.of(
            "point", "line", "polygon", "circle", "ellipse", "sector", "cylinder", "cone");
    private static final Set<String> DIMENSIONS = Set.of("2d", "3d", "both");
    private static final Set<String> FALLBACKS = Set.of("footprint", "skip");
    private static final Set<String> SHAPE_KEYS = Set.of(
            "point", "line", "polygon", "circle", "ellipse", "sector", "cylinder", "cone");

    private final ObjectMapper mapper;
    private final Path configDir;

    public PlotConfigService(ObjectMapper mapper,
                             @Value("${app.plot.config-dir:./plot-config}") String configDir) {
        this.mapper = mapper;
        this.configDir = Paths.get(configDir).toAbsolutePath().normalize();
    }

    public synchronized Map<String, Object> load() throws IOException {
        Path file = file();
        if (!Files.isRegularFile(file)) {
            JsonNode fallback = defaultConfig();
            return envelope("default", null, fallback);
        }
        byte[] bytes = Files.readAllBytes(file);
        if (bytes.length > MAX_CONFIG_BYTES) {
            throw new IOException("标绘配置过大");
        }
        JsonNode config;
        try {
            config = mapper.readTree(bytes);
        } catch (Exception e) {
            throw new IOException("标绘配置不是合法 JSON", e);
        }
        if (config == null || !config.isObject()) {
            throw new IOException("标绘配置必须是 JSON 对象");
        }
        return envelope(version(file), Files.getLastModifiedTime(file).toInstant().toString(), config);
    }

    public synchronized Map<String, Object> save(JsonNode config, String expectedVersion) throws IOException {
        if (config == null || !config.isObject()) {
            throw new IllegalArgumentException("config 必须是 JSON 对象");
        }
        validate(config);

        Path file = file();
        if (Files.isRegularFile(file)) {
            String current = version(file);
            if (expectedVersion != null && !expectedVersion.isBlank()
                    && !expectedVersion.equals(current) && !"default".equals(expectedVersion)) {
                throw new ConflictException(current);
            }
            Files.copy(file, configDir.resolve(BACKUP_NAME), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.createDirectories(configDir);
        Path tmp = configDir.resolve(FILE_NAME + ".tmp");
        byte[] bytes = mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(config);
        Files.write(tmp, bytes);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        return load();
    }

    public synchronized Map<String, Object> reset() throws IOException {
        Files.createDirectories(configDir);
        Path file = file();
        if (Files.isRegularFile(file)) {
            Files.copy(file, configDir.resolve(BACKUP_NAME), StandardCopyOption.REPLACE_EXISTING);
        }
        Files.write(file, mapper.writerWithDefaultPrettyPrinter().writeValueAsBytes(defaultConfig()));
        return load();
    }

    /** 给 map_styles 工具用的精简清单；只暴露语义信息，不返回完整配置。 */
    public Map<String, Object> styleHints() throws IOException {
        JsonNode config = (JsonNode) load().get("config");
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocol", "agentchat.plot/v2");

        List<Map<String, Object>> styles = new ArrayList<>();
        JsonNode stylesNode = config.get("styles");
        if (stylesNode != null && stylesNode.isObject()) {
            Iterator<Map.Entry<String, JsonNode>> it = stylesNode.fields();
            while (it.hasNext()) {
                Map.Entry<String, JsonNode> e = it.next();
                JsonNode value = e.getValue();
                if (value == null || !value.isObject()) continue;
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", e.getKey());
                item.put("label", text(value, "label"));
                item.put("kind", text(value, "kind"));
                item.put("prompt", text(value, "prompt"));
                styles.add(item);
            }
        }
        result.put("styles", styles);

        JsonNode shapes = config.get("shapes");
        result.put("shapes", shapes == null ? mapper.createObjectNode() : shapes);
        return result;
    }

    private Map<String, Object> envelope(String version, String updatedAt, JsonNode config) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("version", version);
        result.put("updatedAt", updatedAt);
        result.put("config", config);
        return result;
    }

    private Path file() {
        return configDir.resolve(FILE_NAME);
    }

    private String version(Path file) throws IOException {
        return String.valueOf(Files.getLastModifiedTime(file).toMillis());
    }

    private JsonNode defaultConfig() throws IOException {
        ClassPathResource resource = new ClassPathResource(DEFAULT_RESOURCE);
        if (!resource.exists()) {
            throw new IOException("缺少默认标绘配置 " + DEFAULT_RESOURCE);
        }
        try (InputStream in = resource.getInputStream()) {
            JsonNode node = mapper.readTree(in);
            return node == null ? mapper.createObjectNode() : node;
        }
    }

    // ==================== 校验 ====================

    private void validate(JsonNode config) {
        JsonNode styles = config.get("styles");
        if (styles == null || !styles.isObject()) {
            throw new IllegalArgumentException("styles 必须是对象");
        }
        if (styles.size() > 200) {
            throw new IllegalArgumentException("样式数量不能超过 200");
        }
        Iterator<Map.Entry<String, JsonNode>> it = styles.fields();
        while (it.hasNext()) {
            Map.Entry<String, JsonNode> e = it.next();
            String id = e.getKey();
            if (!id.matches("[a-z0-9][a-z0-9._-]{0,63}")) {
                throw new IllegalArgumentException("样式 id 非法: " + id);
            }
            JsonNode style = e.getValue();
            if (style == null || !style.isObject()) {
                throw new IllegalArgumentException("样式 " + id + " 必须是对象");
            }
            String kind = text(style, "kind");
            if (kind == null || !KINDS.contains(kind)) {
                throw new IllegalArgumentException("样式 " + id + " 的 kind 非法");
            }
            String base = text(style, "base");
            if (base != null && !base.isBlank() && !styles.has(base)) {
                throw new IllegalArgumentException("样式 " + id + " 的 base 不存在: " + base);
            }
            String icon = text(style, "icon");
            if (icon != null && !icon.isBlank() && !safeIcon(icon)) {
                throw new IllegalArgumentException("样式 " + id + " 的 icon 不被允许: " + icon);
            }
            checkColor(style, id, "color");
            checkColor(style, id, "strokeColor");
            checkColor(style, id, "labelColor");
            checkColor(style, id, "labelBackground");
            checkDash(style, id);
        }
        checkCycles(styles);

        JsonNode shapes = config.get("shapes");
        if (shapes != null && !shapes.isNull()) {
            if (!shapes.isObject()) throw new IllegalArgumentException("shapes 必须是对象");
            Iterator<Map.Entry<String, JsonNode>> sit = shapes.fields();
            while (sit.hasNext()) {
                Map.Entry<String, JsonNode> e = sit.next();
                if (!SHAPE_KEYS.contains(e.getKey())) {
                    throw new IllegalArgumentException("未知形状: " + e.getKey());
                }
                JsonNode shape = e.getValue();
                if (shape == null || !shape.isObject()) {
                    throw new IllegalArgumentException("形状 " + e.getKey() + " 必须是对象");
                }
                String dimension = text(shape, "dimension");
                if (dimension != null && !DIMENSIONS.contains(dimension)) {
                    throw new IllegalArgumentException("形状 " + e.getKey() + " 的 dimension 非法");
                }
                String fallback = text(shape, "fallback2d");
                if (fallback != null && !FALLBACKS.contains(fallback)) {
                    throw new IllegalArgumentException("形状 " + e.getKey() + " 的 fallback2d 非法");
                }
            }
        }
    }

    private void checkCycles(JsonNode styles) {
        Iterator<String> it = styles.fieldNames();
        while (it.hasNext()) {
            String id = it.next();
            Set<String> seen = new java.util.HashSet<>();
            String current = id;
            for (int depth = 0; depth < 6 && current != null && !current.isBlank(); depth++) {
                if (!seen.add(current)) {
                    throw new IllegalArgumentException("样式继承存在环: " + id);
                }
                JsonNode node = styles.get(current);
                current = node == null ? null : text(node, "base");
            }
        }
    }

    private void checkColor(JsonNode style, String id, String field) {
        String value = text(style, field);
        if (value == null || value.isBlank()) return;
        String v = value.trim();
        boolean ok = v.matches("#[0-9a-fA-F]{3}")
                || v.matches("#[0-9a-fA-F]{6}")
                || v.matches("#[0-9a-fA-F]{8}")
                || v.matches("rgba?\\([^)]*\\)");
        if (!ok) throw new IllegalArgumentException("样式 " + id + " 的 " + field + " 颜色非法");
    }

    private void checkDash(JsonNode style, String id) {
        JsonNode dash = style.get("dash");
        if (dash == null || dash.isNull()) return;
        if (!dash.isArray() || dash.size() != 2) {
            throw new IllegalArgumentException("样式 " + id + " 的 dash 必须是两个正数");
        }
        for (JsonNode n : dash) {
            if (!n.isNumber() || n.asDouble() <= 0) {
                throw new IllegalArgumentException("样式 " + id + " 的 dash 必须是两个正数");
            }
        }
    }

    private boolean safeIcon(String icon) {
        if (icon.startsWith("http://") || icon.startsWith("https://")
                || icon.startsWith("data:image/") || icon.startsWith("/plot-images/")
                || icon.startsWith("/earth/plot-icons/")) {
            return !icon.contains("..");
        }
        return icon.matches("[A-Za-z0-9._-]+\\.(svg|png|jpg|jpeg|webp|gif)")
                && !icon.contains("..");
    }

    private String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }

    public static class ConflictException extends RuntimeException {
        private final String version;

        public ConflictException(String version) {
            super("配置已被其他人修改");
            this.version = version;
        }

        public String getVersion() {
            return version;
        }
    }
}
