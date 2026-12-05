package com.cetc28.tool;

import com.cetc28.plot.PlotConfigService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.tool.Tool;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 让模型在标绘前读取当前动态样式/形状清单，避免把样式 id 写死在提示词里。
 */
@Component
public class MapStyleTool {

    private final PlotConfigService configService;
    private final ObjectMapper mapper;

    public MapStyleTool(PlotConfigService configService, ObjectMapper mapper) {
        this.configService = configService;
        this.mapper = mapper;
    }

    @Tool(name = "map_styles",
            description = "列出当前管理端配置的标绘样式、形状类型和默认参数。"
                    + "需要画地图但不确定 style id 或可用形状时，先调用本工具，再调用 map_render。")
    public String mapStyles() {
        try {
            Map<String, Object> hints = configService.styleHints();
            return mapper.writeValueAsString(hints);
        } catch (Exception e) {
            return "{\"ok\":false,\"error\":\"读取标绘配置失败\"}";
        }
    }
}
