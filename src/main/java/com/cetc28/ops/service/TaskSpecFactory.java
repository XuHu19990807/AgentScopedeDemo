package com.cetc28.ops.service;

import com.cetc28.ops.dto.TaskSpec;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 把用户的自然语言诉求翻译成初始 {@link TaskSpec}。
 *
 * <p>模型只需要抽出"监控什么、目标是哪、多久一次"，即可调用 create_ops_task；
 * 这里给出确定性模板，避免模型生成畸形探测配置（也便于单测）。
 */
@Component
public class TaskSpecFactory {

    private static final Pattern URL = Pattern.compile("(https?://[^\\s，。；、\"']+)");
    private static final Pattern HOST_PORT = Pattern.compile("([A-Za-z0-9][A-Za-z0-9.\\-]*):(\\d{2,5})");
    private static final Pattern IP = Pattern.compile("\\b(\\d{1,3}(?:\\.\\d{1,3}){3})\\b");
    private static final Pattern EVERY = Pattern.compile("每\\s*(\\d+)\\s*(秒|分钟|小时)");

    public TaskSpec fromIntent(String intent, String target, String typeHint, Integer intervalSeconds) {
        String text = ((intent == null ? "" : intent) + " " + (target == null ? "" : target))
                .toLowerCase(Locale.ROOT);
        String type = typeHint != null && !typeHint.isBlank() ? typeHint.trim().toLowerCase(Locale.ROOT)
                : guessType(text);
        String resolvedTarget = target != null && !target.isBlank() ? target.trim() : extractTarget(text, type);

        TaskSpec.ResourceSpec resource = TaskSpec.ResourceSpec.builder()
                .resourceId("r1")
                .name(resolvedTarget)
                .type(type)
                .target(resolvedTarget)
                .build();

        TaskSpec.CheckSpec check = TaskSpec.CheckSpec.builder()
                .metric("up")
                .comparator("==")
                .threshold(1d)
                .forSeconds(0)
                .build();

        int interval = intervalSeconds != null && intervalSeconds > 0 ? intervalSeconds
                : parseInterval(text).orElse(60);
        interval = Math.max(10, Math.min(interval, 86400));

        TaskSpec.ScheduleSpec schedule = TaskSpec.ScheduleSpec.builder()
                .kind("interval")
                .intervalSeconds(interval)
                .jitterSeconds(5)
                .timezone("Asia/Shanghai")
                .build();

        List<String> notifyOn = new ArrayList<>();
        notifyOn.add("OPEN");
        notifyOn.add("RESOLVED");

        return TaskSpec.builder()
                .resources(List.of(resource))
                .checks(List.of(check))
                .schedule(schedule)
                .autoLevel("R1")
                .notify(TaskSpec.NotifySpec.builder().channels(List.of("site")).onReport("ONFAULT").notifyOn(notifyOn).build())
                .build();
    }

    private String guessType(String text) {
        if (text.contains("mock") || text.contains("模拟") || text.contains("演示")) return "mock";
        if (text.contains("ping") || text.contains("丢包") || text.contains("网络连通")) return "icmp";
        if (text.contains("mcp") || text.contains("agentcore")) return "mcp";
        if (text.contains("命令") || text.contains("脚本") || text.contains("systemctl")) return "command";
        if (text.contains("端口") || text.contains("tcp")) return "tcp";
        return "http";
    }

    private String extractTarget(String text, String type) {
        Matcher url = URL.matcher(text);
        if (url.find()) {
            return url.group(1);
        }
        Matcher hostPort = HOST_PORT.matcher(text);
        if (hostPort.find() && ("tcp".equals(type) || "icmp".equals(type) || "mcp".equals(type))) {
            return hostPort.group(1) + ":" + hostPort.group(2);
        }
        Matcher ip = IP.matcher(text);
        if (ip.find()) {
            return ip.group(1);
        }
        return "http://127.0.0.1:8092/api/health";
    }

    private java.util.Optional<Integer> parseInterval(String text) {
        Matcher m = EVERY.matcher(text);
        if (!m.find()) {
            return java.util.Optional.empty();
        }
        int n = Integer.parseInt(m.group(1));
        return java.util.Optional.of(switch (m.group(2)) {
            case "秒" -> n;
            case "分钟" -> n * 60;
            default -> n * 3600;
        });
    }
}
