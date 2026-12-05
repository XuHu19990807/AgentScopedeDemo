package com.cetc28.plot;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/** 标绘图标上传/列表/删除；文件放在 jar 外部目录，由 /plot-images/** 暴露。 */
@Service
public class PlotIconService {

    private static final long MAX_BYTES = 2 * 1024 * 1024;

    private final Path imagesDir;
    private final PlotConfigService configService;

    public PlotIconService(@Value("${app.plot.images-dir:./plot-images}") String imagesDir,
                           PlotConfigService configService) {
        this.imagesDir = Paths.get(imagesDir).toAbsolutePath().normalize();
        this.configService = configService;
    }

    public List<Map<String, Object>> list() throws IOException {
        List<Map<String, Object>> items = new ArrayList<>();
        if (!Files.isDirectory(imagesDir)) return items;
        try (var stream = Files.list(imagesDir)) {
            stream.filter(Files::isRegularFile)
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .forEach(p -> {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("name", p.getFileName().toString());
                        item.put("url", "/plot-images/" + p.getFileName());
                        try {
                            item.put("size", Files.size(p));
                            item.put("modifiedAt", Files.getLastModifiedTime(p).toInstant().toString());
                        } catch (IOException ignored) {
                            item.put("size", 0);
                        }
                        items.add(item);
                    });
        }
        return items;
    }

    public Map<String, Object> upload(MultipartFile file) throws IOException {
        if (file == null || file.isEmpty()) {
            throw new IllegalArgumentException("文件为空");
        }
        if (file.getSize() > MAX_BYTES) {
            throw new IllegalArgumentException("图标不能超过 2MB");
        }
        String original = file.getOriginalFilename();
        String ext = extension(original);
        if (!List.of("png", "jpg", "jpeg", "webp", "svg").contains(ext)) {
            throw new IllegalArgumentException("只支持 PNG/JPG/JPEG/WebP/SVG");
        }
        byte[] bytes = file.getBytes();
        validateMagic(ext, bytes);

        Files.createDirectories(imagesDir);
        String name = "icon-" + UUID.randomUUID().toString().replace("-", "") + "." + ext;
        Path target = imagesDir.resolve(name).normalize();
        if (!target.startsWith(imagesDir)) {
            throw new IllegalArgumentException("非法文件名");
        }
        Path tmp = imagesDir.resolve(name + ".tmp");
        Files.write(tmp, bytes);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("name", name);
        result.put("url", "/plot-images/" + name);
        result.put("size", bytes.length);
        return result;
    }

    public void delete(String name) throws IOException {
        if (name == null || !name.matches("[A-Za-z0-9._-]+") || name.contains("..")) {
            throw new IllegalArgumentException("非法文件名");
        }
        Path target = imagesDir.resolve(name).normalize();
        if (!target.startsWith(imagesDir) || !Files.isRegularFile(target)) {
            throw new IllegalArgumentException("图标不存在");
        }
        String url = "/plot-images/" + name;
        JsonNode config = (JsonNode) configService.load().get("config");
        if (config != null && config.toString().contains(url)) {
            throw new IllegalStateException("图标仍被样式引用，请先解绑");
        }
        Files.delete(target);
    }

    private String extension(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        return dot < 0 ? "" : filename.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private void validateMagic(String ext, byte[] bytes) {
        if ("svg".equals(ext)) {
            String text = new String(bytes, StandardCharsets.UTF_8).toLowerCase(Locale.ROOT);
            if (text.contains("<script") || text.matches("(?s).*\\son\\w+\\s*=.*")
                    || text.contains("javascript:") || text.contains("xlink:href=\"http")
                    || text.contains("href=\"http")) {
                throw new IllegalArgumentException("SVG 不能包含脚本或外部链接");
            }
            return;
        }
        if (bytes.length < 12) throw new IllegalArgumentException("图片内容不完整");
        boolean ok;
        if ("png".equals(ext)) {
            ok = (bytes[0] & 0xFF) == 0x89 && bytes[1] == 'P' && bytes[2] == 'N' && bytes[3] == 'G';
        } else if ("jpg".equals(ext) || "jpeg".equals(ext)) {
            ok = (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8 && (bytes[2] & 0xFF) == 0xFF;
        } else if ("webp".equals(ext)) {
            ok = bytes[0] == 'R' && bytes[1] == 'I' && bytes[2] == 'F' && bytes[3] == 'F'
                    && bytes[8] == 'W' && bytes[9] == 'E' && bytes[10] == 'B' && bytes[11] == 'P';
        } else {
            ok = false;
        }
        if (!ok) throw new IllegalArgumentException("图片内容与扩展名不匹配");
    }
}
