package com.cetc28.agentchat.orchestration;

import com.cetc28.agentchat.base.AgentBase;
import com.cetc28.agentchat.base.AgentRegistry;
import com.cetc28.dto.StreamEvent;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.message.TextBlock;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.ToolCallParam;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DispatchAgentsToolTest {

    private DispatchAgentsTool tool;
    private AgentBase worker;

    @BeforeEach
    void setUp() throws Exception {
        AgentRegistry registry = mock(AgentRegistry.class);
        worker = mock(AgentBase.class);
        when(registry.getAgent("knowledge")).thenReturn(Optional.of(worker));
        when(worker.isEnabled()).thenReturn(true);
        when(worker.getAgentName()).thenReturn("知识Agent");
        tool = new DispatchAgentsTool(registry, new ObjectMapper());
        ReflectionTestUtils.setField(tool, "maxAgents", 6);
        ReflectionTestUtils.setField(tool, "workerTimeoutSeconds", 5);
        ReflectionTestUtils.setField(tool, "workerOutputMaxChars", 12000);
        ReflectionTestUtils.setField(tool, "heartbeatSeconds", 10);
    }

    private static String textOf(ToolResultBlock block) {
        return block.getOutput().stream()
                .filter(TextBlock.class::isInstance)
                .map(TextBlock.class::cast)
                .map(TextBlock::getText)
                .reduce("", String::concat);
    }

    private static Map<String, Object> task(String instruction) {
        return Map.of("agentId", "knowledge", "instruction", instruction);
    }

    @Test
    void sequentialDispatchFeedsPriorResultIntoNextInstruction() throws Exception {
        when(worker.processStreaming(anyString(), anyString(), anyString(), any(), any(), any(),
                any(Duration.class), any(Consumer.class)))
                .thenReturn("R1", "R2");
        RuntimeContext rc = RuntimeContext.builder().userId("u_1").sessionId("c_1").build();
        ToolCallParam param = ToolCallParam.builder()
                .input(Map.of("parallel", false, "tasks", List.of(task("t1"), task("t2"))))
                .runtimeContext(rc)
                .build();

        ToolResultBlock result = tool.callAsync(param).block();

        assertTrue(textOf(result).contains("R2"));
        ArgumentCaptor<String> instructions = ArgumentCaptor.forClass(String.class);
        verify(worker, times(2)).processStreaming(instructions.capture(), anyString(), anyString(),
                any(), any(), any(), any(Duration.class), any(Consumer.class));
        assertEquals("t1", instructions.getAllValues().get(0));
        assertTrue(instructions.getAllValues().get(1).contains("[前序任务结果]"));
        assertTrue(instructions.getAllValues().get(1).contains("R1"));
    }

    @Test
    void rejectsTooManyTasksInsteadOfSilentTruncation() {
        ReflectionTestUtils.setField(tool, "maxAgents", 1);
        ToolCallParam param = ToolCallParam.builder()
                .input(Map.of("tasks", List.of(task("t1"), task("t2"))))
                .runtimeContext(RuntimeContext.builder().userId("u_1").build())
                .build();

        ToolResultBlock result = tool.callAsync(param).block();

        assertTrue(textOf(result).contains("一次最多调度"));
        assertTrue(textOf(result).contains("拆分为多次"));
    }

    @Test
    void forwardsWorkerUsageWithAgentIdentity() throws Exception {
        when(worker.processStreaming(anyString(), anyString(), anyString(), any(), any(), any(),
                any(Duration.class), any(Consumer.class)))
                .thenAnswer(invocation -> {
                    Consumer<StreamEvent> forward = invocation.getArgument(7);
                    forward.accept(new StreamEvent("model_usage", Map.of("totalTokens", 12)));
                    return "ok";
                });
        RunEventSink sink = mock(RunEventSink.class);
        RuntimeContext rc = RuntimeContext.builder().userId("u_1").sessionId("c_1")
                .put(RunEventSink.KEY, RunEventSink.class, sink)
                .build();
        ToolCallParam param = ToolCallParam.builder()
                .input(Map.of("tasks", List.of(task("t1"))))
                .runtimeContext(rc)
                .build();

        tool.callAsync(param).block();

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(sink).emit(org.mockito.ArgumentMatchers.eq("model_usage"), payload.capture());
        Map<?, ?> usage = (Map<?, ?>) payload.getValue();
        assertEquals("knowledge", usage.get("agentId"));
        assertEquals("知识Agent", usage.get("agentName"));
        assertEquals(12, usage.get("totalTokens"));
    }
}
