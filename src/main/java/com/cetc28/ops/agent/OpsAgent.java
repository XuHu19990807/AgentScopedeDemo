package com.cetc28.ops.agent;

import com.cetc28.agentchat.base.AgentBase;
import io.agentscope.core.model.Model;
import io.agentscope.core.tool.Toolkit;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 运维诊断 Agent：长时任务专用，只在"确认故障"后被唤醒做根因分析与处置规划。
 *
 * <p>它是无状态 worker（createWorkerAgent），每次运行使用独立 session，
 * 因而不会污染普通对话的 AgentScope 记忆，也不会互相串味。
 */
@Component
public class OpsAgent extends AgentBase {

    private static final String FALLBACK_PROMPT = """
            你是运维诊断 Agent，负责在监控任务确认故障后做根因分析并给出处置建议。
            约束：
            1. 只依据提供的证据推理，不得编造日志、指标或设备状态；证据不足时明确说明。
            2. 处置动作必须分级：R0 只读、R1 低风险、R2 服务重启、R3 变更、R4 破坏性。
            3. 不得建议绕过审批、删除审计、关闭告警等动作。
            4. 必须输出一个 JSON 对象，字段见用户消息中的契约，不要输出额外文字。
            """;

    public OpsAgent(@Qualifier("chatModel") Model chatModel,
                    @Value("${agent.system.agents.ops.temperature:0.2}") double temperature) {
        super("ops", "运维诊断Agent", "长时任务的故障诊断与处置规划", chatModel, temperature);
    }

    @Override
    public ToolGroup getToolGroup() {
        return ToolGroup.OPS;
    }

    @Override
    public void initialize(Toolkit toolkit) {
        setToolkit(toolkit);
        String prompt = loadAgentPrompt(toolkit, FALLBACK_PROMPT);
        this.harnessAgent = createWorkerAgent("OpsAgent", prompt, toolkit);
        log.info("运维诊断Agent initialized — tools={}", toolkit != null ? toolkit.getToolNames().size() : 0);
        watchNacosPrompt(() -> initialize(toolkit));
    }
}
