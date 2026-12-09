package com.cetc28.ops.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.LinkedHashMap;
import java.util.Map;

/** 一个候选动作：由诊断产出，经安全分级后由动作执行器或审批流程消费。 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ActionSpec {

    private String actionId;
    /** R0..R4，缺省按 R1 处理 */
    @Builder.Default
    private String level = "R1";
    private String title;
    /** 执行器标识：restartService/logCollect/script/http/mcp/notify/manual */
    private String command;
    @Builder.Default
    private Map<String, Object> params = new LinkedHashMap<>();
    private String expected;
    @Builder.Default
    private int timeoutSeconds = 30;
}
