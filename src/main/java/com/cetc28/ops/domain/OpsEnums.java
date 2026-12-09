package com.cetc28.ops.domain;

/**
 * 长时任务域枚举集合。
 *
 * <p>集中在一个文件里是为了让"状态机取值"只有一处定义：数据库列、HTTP 接口、
 * SSE 事件、前端展示都引用同一份枚举，避免字符串漂移。
 */
public final class OpsEnums {

    private OpsEnums() {
    }

    /** 任务生命周期：ACTIVE 才会被调度；PAUSED 保留下次执行时间但跳过。 */
    public enum TaskStatus { DRAFT, ACTIVE, PAUSED, EXPIRED }

    /** 一次运行的状态：RUNNING 覆盖探测→诊断→处置的整个过程。 */
    public enum RunStatus { QUEUED, RUNNING, WAITING_APPROVAL, DONE, FAILED, CANCELLED, SKIPPED }

    /** 运行阶段：用于崩溃恢复时从正确阶段续跑。 */
    public enum RunStage { PROBING, VERDICT, DIAGNOSING, PLANNING, ACTING, VERIFYING, REPORTING }

    /** 事件状态：OPEN 才计入"未恢复事件"。 */
    public enum IncidentStatus { OPEN, ACK, MITIGATING, RESOLVED, CLOSED, FALSE_POSITIVE }

    public enum ApprovalStatus { PENDING, APPROVED, REJECTED, EXPIRED }

    /**
     * 动作风险分级：R0 只读分析；R1 低风险自愈；R2 服务重启；R3 变更；R4 破坏性。
     * 默认 R2 及以上需要审批（见 ops.actions.require-approval-level）。
     */
    public enum ActionLevel {
        R0, R1, R2, R3, R4;

        public int rank() {
            return ordinal();
        }

        public static ActionLevel parse(String raw) {
            if (raw == null || raw.isBlank()) return R1;
            try {
                return ActionLevel.valueOf(raw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                return R1;
            }
        }

        public boolean atLeast(ActionLevel other) {
            return other != null && rank() >= other.rank();
        }
    }

    public enum Severity { P1, P2, P3, P4 }

    public enum TriggerType { SCHEDULE, MANUAL, EVENT, RESUME }

    public enum NotificationType {
        TASK_STARTED, PROBE_FAIL, INCIDENT_OPEN, APPROVAL_PENDING,
        ACTION_DONE, RECOVERED, REPORT, RUN_FAILED
    }

    public static <E extends Enum<E>> E parse(Class<E> type, String raw, E fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return Enum.valueOf(type, raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return fallback;
        }
    }
}
