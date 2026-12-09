package com.cetc28.ops.service;

import com.cetc28.ops.domain.OpsEventRecord;
import org.springframework.stereotype.Service;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 运行事件写入：先落库（保证可回放），再向在线订阅者扇出（保证低延迟）。
 * 事件类型集中在此处以常量声明，前端按同一份清单分支渲染。
 */
@Service
public class OpsEventService {

    public static final String RUN_START = "run_start";
    public static final String PROBE = "probe";
    public static final String VERDICT = "verdict";
    public static final String DIAGNOSIS = "diagnosis";
    public static final String PLAN = "plan";
    public static final String APPROVAL_REQUIRED = "approval_required";
    public static final String ACTION = "action";
    public static final String VERIFY = "verify";
    public static final String REPORT = "report";
    public static final String RUN_DONE = "run_done";
    public static final String RUN_FAILED = "run_failed";
    public static final String STEP = "step";

    private final OpsStore store;
    private final OpsLiveHub hub;
    private final OpsJson json;

    public OpsEventService(OpsStore store, OpsLiveHub hub, OpsJson json) {
        this.store = store;
        this.hub = hub;
        this.json = json;
    }

    public OpsEventRecord emit(String runId, String type, Object payload) {
        Map<String, Object> data = payload == null ? new LinkedHashMap<>() : json.toMap(payload);
        OpsEventRecord record = store.appendEvent(runId, type, data);
        hub.publishRun(runId, record);
        return record;
    }

    public OpsEventRecord emit(String runId, String type, String key, Object value) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put(key, value);
        return emit(runId, type, data);
    }
}
