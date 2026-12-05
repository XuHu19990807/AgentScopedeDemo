package com.cetc28.plot;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class PlotConfigController {

    private final PlotConfigService configService;
    private final PlotIconService iconService;

    public PlotConfigController(PlotConfigService configService, PlotIconService iconService) {
        this.configService = configService;
        this.iconService = iconService;
    }

    /** 地球前端启动时读取；公开但禁止缓存。 */
    @GetMapping(value = "/plot/config", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> publicConfig() {
        try {
            return ResponseEntity.ok()
                    .cacheControl(CacheControl.noStore())
                    .body(configService.load());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @GetMapping(value = "/admin/plot/config", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> adminConfig() {
        try {
            return ResponseEntity.ok(configService.load());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @PutMapping(value = "/admin/plot/config", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> save(@RequestBody JsonNode body) {
        if (body == null || !body.isObject()) {
            return error(HttpStatus.BAD_REQUEST, "请求体必须是对象");
        }
        JsonNode config = body.get("config");
        String version = body.hasNonNull("version") ? body.get("version").asText() : null;
        if (config == null) {
            return error(HttpStatus.BAD_REQUEST, "缺少 config");
        }
        try {
            return ResponseEntity.ok(configService.save(config, version));
        } catch (PlotConfigService.ConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", e.getMessage(), "version", e.getVersion()));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @PostMapping(value = "/admin/plot/config/reset", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> reset() {
        try {
            return ResponseEntity.ok(configService.reset());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @GetMapping(value = "/admin/plot/icons", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> icons() {
        try {
            return ResponseEntity.ok(Map.of("items", iconService.list()));
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @PostMapping(value = "/admin/plot/icons", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<?> upload(@RequestParam("file") MultipartFile file) {
        try {
            return ResponseEntity.ok(iconService.upload(file));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    @DeleteMapping(value = "/admin/plot/icons/{name}", produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> deleteIcon(@PathVariable String name) {
        try {
            iconService.delete(name);
            return ResponseEntity.ok(Map.of("ok", true));
        } catch (IllegalArgumentException e) {
            return error(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (IllegalStateException e) {
            return error(HttpStatus.CONFLICT, e.getMessage());
        } catch (Exception e) {
            return error(HttpStatus.INTERNAL_SERVER_ERROR, e.getMessage());
        }
    }

    private ResponseEntity<Map<String, Object>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of(
                "error", message == null ? status.getReasonPhrase() : message));
    }
}
