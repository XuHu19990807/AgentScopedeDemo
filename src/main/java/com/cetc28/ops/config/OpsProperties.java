package com.cetc28.ops.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/** 长时任务子系统的全部可调参数，统一前缀 {@code ops.}。 */
@Data
@Component
@ConfigurationProperties(prefix = "ops")
public class OpsProperties {

    private boolean enabled = true;
    private Scheduler scheduler = new Scheduler();
    private Probe probe = new Probe();
    private Dedup dedup = new Dedup();
    private Agent agent = new Agent();
    private Actions actions = new Actions();
    private Notify notify = new Notify();
    private Retention retention = new Retention();

    @Data
    public static class Scheduler {
        /** 同时执行的运行数上限 */
        private int maxConcurrentTasks = 8;
        /** 单次运行租约（秒），超过视为调度器宕机 */
        private long leaseSeconds = 180;
        /** 每次调度扫描的任务数上限 */
        private int claimBatch = 32;
        private int retryBackoffSeconds = 30;
        private int maxAttempts = 3;
    }

    @Data
    public static class Probe {
        private long defaultTimeoutMs = 3000;
        /** 连续失败多少次判定为故障 */
        private int consecutiveFailures = 3;
        /** 连续成功多少次判定为恢复 */
        private int recoverySuccesses = 2;
        /** 延迟高于该值在报告中标记"亚健康" */
        private long latencyWarnMs = 1500;
        /** 探测带保留的最近采样数 */
        private int bandSize = 144;
        /** command 探针允许执行的命令首 token 白名单 */
        private List<String> commandAllowlist = new ArrayList<>(
                List.of("systemctl", "docker", "ping", "curl", "kubectl", "journalctl"));
    }

    @Data
    public static class Dedup {
        /** 同一指纹的抑制窗口（秒） */
        private long windowSeconds = 300;
        /** 指纹参与字段：resource|kind|code */
        private List<String> fingerprintFields = new ArrayList<>(List.of("resource", "kind", "code"));
    }

    @Data
    public static class Agent {
        private String modelProfile;
        private int maxIters = 10;
        private long timeoutSeconds = 180;
        /** 注入提示词的最大证据字符数 */
        private int evidenceMaxChars = 8000;
    }

    @Data
    public static class Actions {
        /** 需要审批的最低级别 */
        private String requireApprovalLevel = "R2";
        /** 审批单有效期（分钟） */
        private int approvalTtlMinutes = 30;
        /** 单个动作超时（秒） */
        private int timeoutSeconds = 30;
        /** 允许自动执行的命令白名单前缀 */
        private List<String> commandAllowlist = new ArrayList<>();
    }

    @Data
    public static class Notify {
        /** 每个用户每天最多推送条数，防止告警风暴 */
        private int maxPerDay = 100;
        /** 免打扰时段，如 "22:00-07:00"；为空表示不启用 */
        private String quietHours = "";
        /** 严重级别为 P1 时忽略免打扰 */
        private boolean p1BypassQuiet = true;
    }

    @Data
    public static class Retention {
        private int runDays = 90;
        private int incidentDays = 365;
        private int eventsPerRun = 2000;
        /** 是否把结果卡片回写到对话 */
        private boolean writeBackToChat = true;
    }
}
