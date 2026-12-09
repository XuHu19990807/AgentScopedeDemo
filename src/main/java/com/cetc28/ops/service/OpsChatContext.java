package com.cetc28.ops.service;

import com.cetc28.ops.config.OpsProperties;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsTask;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 把"这个用户正在跑的长时任务"压缩成一段极简文本，注入对话上下文。
 *
 * <p>设计约束：只注入状态摘要（任务、最近运行结果、活动事件），不注入任务详情的
 * 证据/日志，避免长任务的存在感挤占普通对话的上下文；需要细节时模型应调用
 * {@code get_ops_task} 工具再取。
 */
@Service
public class OpsChatContext {

    private static final int MAX_TASKS = 5;
    private static final int MAX_CHARS = 1200;

    private final OpsProperties props;
    private final OpsStore store;

    public OpsChatContext(OpsProperties props, OpsStore store) {
        this.props = props;
        this.store = store;
    }

    /** @return 注入块；没有活动任务或模块关闭时返回空串。 */
    public String build(String userId, String conversationId) {
        if (!props.isEnabled()) {
            return "";
        }
        try {
            List<OpsTask> tasks = store.listTasks(userId, OpsEnums.TaskStatus.ACTIVE.name(), null, 0, MAX_TASKS);
            if (tasks.isEmpty()) {
                return "";
            }
            StringBuilder sb = new StringBuilder("[长时任务]\n");
            sb.append("用户有 ").append(tasks.size()).append(" 个进行中的监控/长时任务；")
                    .append("需要细节时调用 get_ops_task，新建任务调用 create_ops_task。\n");
            for (OpsTask task : tasks) {
                sb.append("- ").append(task.getTitle())
                        .append("（id=").append(task.getTaskId())
                        .append("，每 ").append(task.getIntervalSeconds()).append("s）");
                OpsRun last = task.getLastRunId() == null ? null : store.findRun(task.getLastRunId());
                if (last != null) {
                    sb.append(" 最近运行=").append(last.getStatus());
                    if (last.getSummary() != null && !last.getSummary().isBlank()) {
                        sb.append("：").append(abbreviate(last.getSummary(), 80));
                    }
                } else {
                    sb.append(" 尚未运行");
                }
                OpsIncident incident = store.findActiveIncident(task.getTaskId());
                if (incident != null) {
                    sb.append("；活动事件 [").append(incident.getSeverity()).append("] ")
                            .append(abbreviate(incident.getTitle(), 60));
                }
                sb.append('\n');
                if (sb.length() > MAX_CHARS) {
                    break;
                }
            }
            return sb.length() > MAX_CHARS ? sb.substring(0, MAX_CHARS) + "…" : sb.toString();
        } catch (Exception e) {
            // 任务上下文属于"可选增强"，任何查询失败都不能影响普通对话
            return "";
        }
    }

    private static String abbreviate(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\n', ' ').trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }
}
