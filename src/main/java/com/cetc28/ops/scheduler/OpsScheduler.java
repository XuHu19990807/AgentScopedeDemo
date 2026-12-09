package com.cetc28.ops.scheduler;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.service.OpsEventService;
import com.cetc28.ops.service.OpsRunEngine;
import com.cetc28.ops.service.OpsStore;
import com.cetc28.ops.service.OpsTaskService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 调度器：只做"发现到点的任务并抢占"，真正的执行在线程池里。
 *
 * <p>抢占用条件更新 {@code OPS_TASK NEXT_RUN_AT=? WHERE NEXT_RUN_AT=?}：
 * 多实例部署时只有一个实例能改成功，另一个自然跳过——这就是最小可行的分布式互斥。
 */
@Component
public class OpsScheduler {

    private static final Logger log = LoggerFactory.getLogger(OpsScheduler.class);

    private final OpsProperties props;
    private final OpsStore store;
    private final OpsTaskService taskService;
    private final OpsRunEngine engine;

    public OpsScheduler(OpsProperties props, OpsStore store, OpsTaskService taskService, OpsRunEngine engine) {
        this.props = props;
        this.store = store;
        this.taskService = taskService;
        this.engine = engine;
    }

    @Scheduled(fixedDelayString = "${ops.scheduler.tick-ms:15000}", initialDelayString = "${ops.scheduler.initial-delay-ms:20000}")
    public void tick() {
        if (!props.isEnabled()) {
            return;
        }
        long now = System.currentTimeMillis();
        try {
            expireApprovals(now);
            recoverStaleRuns(now);
            dispatchDueTasks(now);
        } catch (Exception e) {
            log.warn("运维调度心跳异常: {}", e.toString());
        }
    }

    private void dispatchDueTasks(long now) {
        List<OpsTask> due = store.dueTasks(now, Math.max(1, props.getScheduler().getClaimBatch()));
        for (OpsTask task : due) {
            Long expected = task.getNextRunAt();
            long next = taskService.nextRunAt(task.getSpec() == null ? null : task.getSpec().getSchedule(), now);
            if (!store.claimTask(task.getTaskId(), expected, next)) {
                continue;
            }
            try {
                engine.submit(task, com.cetc28.ops.domain.OpsEnums.TriggerType.SCHEDULE);
            } catch (Exception e) {
                log.warn("任务 {} 提交运行失败: {}", task.getTaskId(), e.toString());
                store.claimTask(task.getTaskId(), next, now + 30_000L);
            }
        }
    }

    /** 心跳超时的 run 视为执行实例已死：标记失败，让任务按退避重试。 */
    private void recoverStaleRuns(long now) {
        long deadline = now - Math.max(30, props.getScheduler().getLeaseSeconds()) * 1000L;
        List<OpsRun> stale = store.staleRuns(deadline);
        for (OpsRun run : stale) {
            run.setStatus(com.cetc28.ops.domain.OpsEnums.RunStatus.FAILED);
            run.setError("执行实例心跳超时（租约 " + props.getScheduler().getLeaseSeconds() + "s）");
            run.setFinishedAt(now);
            run.setHeartbeatAt(now);
            run.setSummary("运行中断：执行实例失联，已释放租约");
            store.updateRun(run);
            log.warn("回收失联运行 run={} task={}", run.getRunId(), run.getTaskId());
            OpsTask task = store.findTask(run.getTaskId());
            if (task != null) {
                long retryAt = now + Math.max(10, props.getScheduler().getRetryBackoffSeconds()) * 1000L;
                store.claimTask(task.getTaskId(), task.getNextRunAt(), retryAt);
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("status", "FAILED");
            payload.put("summary", "运行中断：执行实例失联");
            try {
                store.appendEvent(run.getRunId(), OpsEventService.RUN_FAILED, payload);
            } catch (Exception e) {
                log.debug("记录失联事件失败: {}", e.toString());
            }
        }
    }

    private void expireApprovals(long now) {
        int expired = store.expireApprovals(now);
        if (expired > 0) {
            log.info("过期处置审批 {} 条", expired);
        }
    }
}
