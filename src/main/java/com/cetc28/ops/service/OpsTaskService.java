package com.cetc28.ops.service;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.TaskSpec;
import com.cetc28.ops.util.OpsCron;
import com.cetc28.ops.util.OpsId;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/** 任务生命周期：创建、暂停、恢复、删除、计算下一次触发时间。 */
@Service
public class OpsTaskService {

    private static final Logger log = LoggerFactory.getLogger(OpsTaskService.class);

    private final OpsStore store;
    private final OpsJson json;
    private final OpsProperties props;
    private final ConversationPoster poster;

    public OpsTaskService(OpsStore store, OpsJson json, OpsProperties props, ConversationPoster poster) {
        this.store = store;
        this.json = json;
        this.props = props;
        this.poster = poster;
    }

    public OpsTask create(String userId, String conversationId, String title, TaskSpec spec,
                          String autoLevel, Long expiresAt) {
        TaskSpec normalized = normalize(spec);
        long now = System.currentTimeMillis();
        long effectiveExpiry = expiresAt != null && expiresAt > 0 ? expiresAt : 0L;
        OpsTask task = OpsTask.builder()
                .taskId(OpsId.task())
                .userId(userId)
                .conversationId(conversationId)
                .title(title == null || title.isBlank() ? defaultTitle(normalized) : title.trim())
                .intent(title)
                .template("custom")
                .spec(normalized)
                .scheduleKind(normalized.getSchedule().getKind())
                .intervalSeconds(normalized.getSchedule().getIntervalSeconds())
                .cron(normalized.getSchedule().getCron())
                .nextRunAt(now + 2_000L)
                .status(com.cetc28.ops.domain.OpsEnums.TaskStatus.ACTIVE)
                .resourceIds(String.join(",", normalized.getResources().stream()
                        .map(TaskSpec.ResourceSpec::getResourceId).toList()))
                .autoLevel(autoLevel == null || autoLevel.isBlank() ? normalized.getAutoLevel() : autoLevel)
                .expiresAt(effectiveExpiry)
                .deleted(false)
                .createdAt(now)
                .updatedAt(now)
                .build();
        store.insertTask(task);
        poster.postTaskCreated(conversationId, task.getTaskId(), task.getTitle(),
                normalized.getSchedule().getIntervalSeconds());
        log.info("创建运维任务 {} user={} title={}", task.getTaskId(), userId, task.getTitle());
        return task;
    }

    public TaskSpec normalize(TaskSpec spec) {
        TaskSpec result = spec == null ? TaskSpec.builder().build() : spec;
        if (result.getResources() == null || result.getResources().isEmpty()) {
            throw new IllegalArgumentException("监控任务至少需要一个资源");
        }
        result.getResources().forEach(r -> {
            if (r.getResourceId() == null || r.getResourceId().isBlank()) {
                r.setResourceId(OpsId.resource());
            }
            if (r.getType() == null || r.getType().isBlank()) {
                r.setType("http");
            }
            if (r.getName() == null || r.getName().isBlank()) {
                r.setName(r.getTarget());
            }
        });
        if (result.getSchedule() == null) {
            result.setSchedule(TaskSpec.ScheduleSpec.builder().build());
        }
        TaskSpec.ScheduleSpec schedule = result.getSchedule();
        if (schedule.getKind() == null || schedule.getKind().isBlank()) {
            schedule.setKind("interval");
        }
        if ("cron".equalsIgnoreCase(schedule.getKind())) {
            if (schedule.getCron() == null || !OpsCron.valid(schedule.getCron())) {
                throw new IllegalArgumentException("cron 表达式非法: " + schedule.getCron());
            }
        } else {
            if (schedule.getIntervalSeconds() <= 0) {
                schedule.setIntervalSeconds(60);
            }
            schedule.setIntervalSeconds(Math.max(10, schedule.getIntervalSeconds()));
        }
        if (result.getChecks() == null || result.getChecks().isEmpty()) {
            result.setChecks(List.of(TaskSpec.CheckSpec.builder().metric("up").comparator("==")
                    .threshold(1d).forSeconds(0).build()));
        }
        if (result.getAutoLevel() == null || result.getAutoLevel().isBlank()) {
            result.setAutoLevel("R1");
        }
        if (result.getNotify() == null) {
            result.setNotify(TaskSpec.NotifySpec.builder().channels(List.of("site")).build());
        }
        return result;
    }

    public long nextRunAt(TaskSpec.ScheduleSpec schedule, long after) {
        if (schedule == null) {
            return after + 60_000L;
        }
        if ("cron".equalsIgnoreCase(schedule.getKind())) {
            long next = OpsCron.next(after, schedule.getCron(), schedule.getTimezone());
            return next > after ? next : after + 60_000L;
        }
        int interval = Math.max(10, schedule.getIntervalSeconds());
        long jitter = schedule.getJitterSeconds() > 0
                ? (long) (Math.random() * schedule.getJitterSeconds() * 1000L) : 0L;
        return after + interval * 1000L + jitter;
    }

    public OpsTask pause(String taskId, String userId) {
        OpsTask task = requireOwned(taskId, userId);
        store.updateTaskStatus(taskId, com.cetc28.ops.domain.OpsEnums.TaskStatus.PAUSED);
        return store.findTask(taskId);
    }

    public OpsTask resume(String taskId, String userId) {
        OpsTask task = requireOwned(taskId, userId);
        long next = nextRunAt(task.getSpec() == null ? null : task.getSpec().getSchedule(), System.currentTimeMillis());
        task.setStatus(com.cetc28.ops.domain.OpsEnums.TaskStatus.ACTIVE);
        task.setNextRunAt(next);
        store.updateTask(task);
        return store.findTask(taskId);
    }

    public void delete(String taskId, String userId) {
        requireOwned(taskId, userId);
        store.softDeleteTask(taskId);
    }

    public OpsTask requireOwned(String taskId, String userId) {
        OpsTask task = store.findTask(taskId);
        if (task == null || task.isDeleted()) {
            throw new IllegalArgumentException("任务不存在: " + taskId);
        }
        if (userId != null && !userId.equals(task.getUserId())) {
            throw new IllegalArgumentException("无权访问该任务");
        }
        return task;
    }

    public String specJson(OpsTask task) {
        return json.write(task.getSpec());
    }

    private String defaultTitle(TaskSpec spec) {
        TaskSpec.ResourceSpec r = spec.getResources().get(0);
        return "监控 " + (r.getName() == null ? r.getTarget() : r.getName());
    }
}
