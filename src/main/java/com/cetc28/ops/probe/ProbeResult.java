package com.cetc28.ops.probe;

/** 一次探测的原始结果（不含历史轨迹，历史由 ProbingService 维护）。 */
public record ProbeResult(boolean up, long latencyMs, Integer statusCode, String message) {

    public static ProbeResult up(long latencyMs, Integer code, String message) {
        return new ProbeResult(true, latencyMs, code, message);
    }

    public static ProbeResult down(long latencyMs, Integer code, String message) {
        return new ProbeResult(false, latencyMs, code, message);
    }

    public static ProbeResult fail(String message) {
        return new ProbeResult(false, 0L, null, message);
    }
}
