package com.cetc28.ops.service;

import com.cetc28.chat.ChatMessage;
import com.cetc28.chat.ConversationStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.Map;

/**
 * 把长任务的"卡片消息"写回原会话：任务创建、故障事件、待审批。
 *
 * <p>写回的是普通 assistant 消息（带 kind/refs），因此会话列表、导出、审计天然覆盖；
 * 前端按 kind 渲染成卡片，点击 refs 深链到任务中心。
 */
@Service
public class ConversationPoster {

    private static final Logger log = LoggerFactory.getLogger(ConversationPoster.class);

    private final ConversationStore conversationStore;

    public ConversationPoster(ConversationStore conversationStore) {
        this.conversationStore = conversationStore;
    }

    public void postTaskCreated(String conversationId, String taskId, String title, int intervalSeconds) {
        String content = "已创建监控任务「" + title + "」，每 " + intervalSeconds + " 秒探测一次。"
                + "故障时会自动分析并通知你；可在任务中心查看运行轨迹与处置记录。";
        postCard(conversationId, ChatMessage.KIND_TASK_CARD, content, refs(taskId, null, null, null));
    }

    public void postIncident(String conversationId, String taskId, String runId, String incidentId,
                             String title, String severity) {
        String content = "检测到故障（" + severity + "）：" + title + "。已进入自动诊断流程，必要时会向你申请处置审批。";
        postCard(conversationId, ChatMessage.KIND_INCIDENT_CARD, content, refs(taskId, runId, incidentId, null));
    }

    public void postApproval(String conversationId, String taskId, String runId, String incidentId,
                             String approvalId, String summary) {
        String content = "处置审批待确认：" + summary + "。确认前不会执行变更类动作。";
        postCard(conversationId, ChatMessage.KIND_APPROVAL_CARD, content, refs(taskId, runId, incidentId, approvalId));
    }

    public void postReport(String conversationId, String taskId, String runId, String report) {
        postCard(conversationId, ChatMessage.KIND_TASK_CARD, report, refs(taskId, runId, null, null));
    }

    private Map<String, Object> refs(String taskId, String runId, String incidentId, String approvalId) {
        Map<String, Object> refs = new java.util.LinkedHashMap<>();
        if (taskId != null) refs.put("taskId", taskId);
        if (runId != null) refs.put("runId", runId);
        if (incidentId != null) refs.put("incidentId", incidentId);
        if (approvalId != null) refs.put("approvalId", approvalId);
        return refs;
    }

    private void postCard(String conversationId, String kind, String content, Map<String, Object> refs) {
        if (conversationId == null || conversationId.isBlank()) {
            return;
        }
        try {
            ChatMessage message = ChatMessage.builder()
                    .role(ChatMessage.ROLE_ASSISTANT)
                    .content(content)
                    .kind(kind)
                    .refs(refs)
                    .status(ChatMessage.STATUS_COMPLETED)
                    .mode("chat")
                    .createdAt(System.currentTimeMillis())
                    .build();
            conversationStore.appendMessage(conversationId, message);
        } catch (Exception e) {
            // 会话可能已被删除；回写失败不影响任务执行
            log.debug("任务卡片回写会话失败 conversation={}: {}", conversationId, e.toString());
        }
    }
}
