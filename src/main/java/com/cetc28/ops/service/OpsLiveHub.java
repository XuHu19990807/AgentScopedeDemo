package com.cetc28.ops.service;

import com.cetc28.chat.SsePublisher;
import com.cetc28.ops.domain.OpsEventRecord;
import com.cetc28.ops.domain.OpsNotification;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 运行中的实时事件扇出：运行详情订阅、任务中心增量、通知抽屉都走这里。
 *
 * <p>持久化的事实来源永远是 OPS_EVENT 表；本类只负责"当前在线连接"的低延迟推送。
 * 订阅方先用 after=seq 拉历史，再挂到本类上收增量，因此断线/刷新不会丢事件。
 */
@Component
public class OpsLiveHub {

    private static final Logger log = LoggerFactory.getLogger(OpsLiveHub.class);

    private final Map<String, List<SseEmitter>> byRun = new ConcurrentHashMap<>();
    private final Map<String, List<SseEmitter>> byUser = new ConcurrentHashMap<>();

    private final SsePublisher publisher;

    public OpsLiveHub(SsePublisher publisher) {
        this.publisher = publisher;
    }

    public void addRunSubscriber(String runId, SseEmitter emitter) {
        byRun.computeIfAbsent(runId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> remove(byRun, runId, emitter));
        emitter.onTimeout(() -> {
            remove(byRun, runId, emitter);
            publisher.complete(emitter);
        });
    }

    public void addUserSubscriber(String userId, SseEmitter emitter) {
        byUser.computeIfAbsent(userId, k -> new CopyOnWriteArrayList<>()).add(emitter);
        emitter.onCompletion(() -> remove(byUser, userId, emitter));
        emitter.onTimeout(() -> {
            remove(byUser, userId, emitter);
            publisher.complete(emitter);
        });
    }

    public void publishRun(String runId, OpsEventRecord event) {
        List<SseEmitter> list = byRun.get(runId);
        if (list == null || list.isEmpty()) return;
        for (SseEmitter emitter : list) {
            publisher.send(emitter, event.getType(), event);
        }
    }

    public void publishUser(String userId, OpsNotification notification) {
        List<SseEmitter> list = byUser.get(userId);
        if (list == null || list.isEmpty()) return;
        for (SseEmitter emitter : list) {
            publisher.send(emitter, "notification", notification);
        }
    }

    public int runSubscriberCount(String runId) {
        List<SseEmitter> list = byRun.get(runId);
        return list == null ? 0 : list.size();
    }

    private void remove(Map<String, List<SseEmitter>> map, String key, SseEmitter emitter) {
        List<SseEmitter> list = map.get(key);
        if (list == null) return;
        list.remove(emitter);
        if (list.isEmpty()) map.remove(key);
    }

    public void closeAll() {
        byRun.values().forEach(list -> list.forEach(publisher::complete));
        byUser.values().forEach(list -> list.forEach(publisher::complete));
        byRun.clear();
        byUser.clear();
    }
}
