package com.cetc28.ops.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 判定结果：既包含"是否故障"，也包含防抖/去重所需的观测轨迹，
 * 便于任务详情页画出 144 点探测带。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class Verdict {

    private boolean fault;
    private String severity;
    private String reason;
    private String fingerprint;
    @Builder.Default
    private List<ProbeSample> samples = new ArrayList<>();
    /** 连续失败/成功计数（防抖） */
    private int streak;
    private long since;
}
