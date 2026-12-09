package com.cetc28.ops.service;

import com.cetc28.identity.IdentityIds;
import com.cetc28.ops.domain.OpsActionLog;
import com.cetc28.ops.domain.OpsApproval;
import com.cetc28.ops.domain.OpsEnums;
import com.cetc28.ops.domain.OpsEventRecord;
import com.cetc28.ops.domain.OpsIncident;
import com.cetc28.ops.domain.OpsNotification;
import com.cetc28.ops.domain.OpsResource;
import com.cetc28.ops.domain.OpsRun;
import com.cetc28.ops.domain.OpsRunStep;
import com.cetc28.ops.domain.OpsTask;
import com.cetc28.ops.dto.ActionSpec;
import com.cetc28.ops.dto.TaskSpec;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 长时任务的全部持久化入口（达梦）。
 *
 * <p>刻意不引入 ORM：表很少、SQL 很直白，且与现有 AUTH_* 表的访问方式保持一致。
 * 所有 JSON 列在写入前由 {@link OpsJson} 序列化，读出时反序列化。
 */
@Repository
public class OpsStore {

    private final JdbcTemplate jdbc;
    /** 非 final：RowMapper 字段初始化器里的 lambda 引用它，final 会触发 javac 的明确赋值检查。 */
    private OpsJson json;

    public OpsStore(JdbcTemplate jdbc, OpsJson json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    // ==================================================================
    // 资源
    // ==================================================================

    private static final RowMapper<OpsResource> RESOURCE_MAPPER = (rs, i) -> OpsResource.builder()
            .resId(rs.getString("RES_ID"))
            .userId(rs.getString("USER_ID"))
            .resName(rs.getString("RES_NAME"))
            .resType(rs.getString("RES_TYPE"))
            .target(rs.getString("TARGET"))
            .params(parseMap(rs.getString("PARAMS")))
            .secretRef(rs.getString("SECRET_REF"))
            .enabled(rs.getInt("ENABLED") == 1)
            .tags(rs.getString("TAGS"))
            .createdAt(rs.getLong("CREATED_AT"))
            .updatedAt(rs.getLong("UPDATED_AT"))
            .build();

    private static Map<String, Object> parseMap(String raw) {
        // 静态 mapper 无法访问实例字段，这里用轻量解析；失败返回空 map
        if (raw == null || raw.isBlank()) return new java.util.LinkedHashMap<>();
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        } catch (Exception e) {
            return new java.util.LinkedHashMap<>();
        }
    }

    public void insertResource(OpsResource r) {
        jdbc.update("INSERT INTO OPS_RESOURCE(RES_ID,USER_ID,RES_NAME,RES_TYPE,TARGET,PARAMS,SECRET_REF,"
                        + "ENABLED,TAGS,CREATED_AT,UPDATED_AT) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                r.getResId(), r.getUserId(), r.getResName(), r.getResType(), r.getTarget(),
                json.write(r.getParams()), r.getSecretRef(), r.isEnabled() ? 1 : 0, r.getTags(),
                r.getCreatedAt(), r.getUpdatedAt());
    }

    public void updateResource(OpsResource r) {
        jdbc.update("UPDATE OPS_RESOURCE SET RES_NAME=?,RES_TYPE=?,TARGET=?,PARAMS=?,SECRET_REF=?,ENABLED=?,"
                        + "TAGS=?,UPDATED_AT=? WHERE RES_ID=?",
                r.getResName(), r.getResType(), r.getTarget(), json.write(r.getParams()), r.getSecretRef(),
                r.isEnabled() ? 1 : 0, r.getTags(), r.getUpdatedAt(), r.getResId());
    }

    public OpsResource findResource(String resId) {
        List<OpsResource> list = jdbc.query("SELECT * FROM OPS_RESOURCE WHERE RES_ID=?", RESOURCE_MAPPER, resId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<OpsResource> listResources(String userId) {
        return jdbc.query("SELECT * FROM OPS_RESOURCE WHERE USER_ID=? ORDER BY UPDATED_AT DESC",
                RESOURCE_MAPPER, userId);
    }

    public void deleteResource(String resId) {
        jdbc.update("DELETE FROM OPS_RESOURCE WHERE RES_ID=?", resId);
    }

    // ==================================================================
    // 任务
    // ==================================================================

    private final RowMapper<OpsTask> taskMapper = (rs, i) -> OpsTask.builder()
            .taskId(rs.getString("TASK_ID"))
            .userId(rs.getString("USER_ID"))
            .conversationId(rs.getString("CONVERSATION_ID"))
            .title(rs.getString("TITLE"))
            .intent(rs.getString("INTENT"))
            .template(rs.getString("TEMPLATE"))
            .spec(json.read(rs.getString("SPEC"), TaskSpec.class))
            .scheduleKind(rs.getString("SCHEDULE_KIND"))
            .intervalSeconds(rs.getInt("INTERVAL_SECONDS"))
            .cron(rs.getString("CRON_EXPR"))
            .nextRunAt(nullableLong(rs, "NEXT_RUN_AT"))
            .status(OpsEnums.parse(OpsEnums.TaskStatus.class, rs.getString("TASK_STATUS"), OpsEnums.TaskStatus.ACTIVE))
            .resourceIds(rs.getString("RESOURCE_IDS"))
            .autoLevel(rs.getString("AUTO_LEVEL"))
            .expiresAt(nullableLong(rs, "EXPIRES_AT"))
            .lastRunId(rs.getString("LAST_RUN_ID"))
            .deleted(rs.getInt("DELETED") == 1)
            .createdAt(rs.getLong("CREATED_AT"))
            .updatedAt(rs.getLong("UPDATED_AT"))
            .build();

    private static Long nullableLong(java.sql.ResultSet rs, String col) {
        try {
            long v = rs.getLong(col);
            return rs.wasNull() ? null : v;
        } catch (Exception e) {
            return null;
        }
    }

    public void insertTask(OpsTask t) {
        jdbc.update("INSERT INTO OPS_TASK(TASK_ID,USER_ID,CONVERSATION_ID,TITLE,INTENT,TEMPLATE,SPEC,"
                        + "SCHEDULE_KIND,INTERVAL_SECONDS,CRON_EXPR,NEXT_RUN_AT,TASK_STATUS,RESOURCE_IDS,"
                        + "AUTO_LEVEL,EXPIRES_AT,LAST_RUN_ID,DELETED,CREATED_AT,UPDATED_AT) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                t.getTaskId(), t.getUserId(), t.getConversationId(), t.getTitle(), t.getIntent(), t.getTemplate(),
                json.write(t.getSpec()), t.getScheduleKind(), t.getIntervalSeconds(), t.getCron(), t.getNextRunAt(),
                t.getStatus().name(), t.getResourceIds(), t.getAutoLevel(), t.getExpiresAt(), t.getLastRunId(),
                t.isDeleted() ? 1 : 0, t.getCreatedAt(), t.getUpdatedAt());
    }

    public void updateTask(OpsTask t) {
        jdbc.update("UPDATE OPS_TASK SET TITLE=?,INTENT=?,TEMPLATE=?,SPEC=?,SCHEDULE_KIND=?,INTERVAL_SECONDS=?,"
                        + "CRON_EXPR=?,NEXT_RUN_AT=?,TASK_STATUS=?,RESOURCE_IDS=?,AUTO_LEVEL=?,EXPIRES_AT=?,"
                        + "LAST_RUN_ID=?,UPDATED_AT=? WHERE TASK_ID=?",
                t.getTitle(), t.getIntent(), t.getTemplate(), json.write(t.getSpec()), t.getScheduleKind(),
                t.getIntervalSeconds(), t.getCron(), t.getNextRunAt(), t.getStatus().name(), t.getResourceIds(),
                t.getAutoLevel(), t.getExpiresAt(), t.getLastRunId(), t.getUpdatedAt(), t.getTaskId());
    }

    public OpsTask findTask(String taskId) {
        List<OpsTask> list = jdbc.query("SELECT * FROM OPS_TASK WHERE TASK_ID=? AND DELETED=0", taskMapper, taskId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<OpsTask> listTasks(String userId, String status, String keyword, int offset, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM OPS_TASK WHERE USER_ID=? AND DELETED=0");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND TASK_STATUS=?");
            args.add(status);
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (TITLE LIKE ? OR INTENT LIKE ?)");
            args.add("%" + keyword + "%");
            args.add("%" + keyword + "%");
        }
        sql.append(" ORDER BY UPDATED_AT DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), taskMapper, args.toArray());
    }

    public int countTasks(String userId, String status, String keyword) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(1) FROM OPS_TASK WHERE USER_ID=? AND DELETED=0");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND TASK_STATUS=?");
            args.add(status);
        }
        if (keyword != null && !keyword.isBlank()) {
            sql.append(" AND (TITLE LIKE ? OR INTENT LIKE ?)");
            args.add("%" + keyword + "%");
            args.add("%" + keyword + "%");
        }
        Integer n = jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
        return n == null ? 0 : n;
    }

    /** 到达执行时间的任务（只取前 limit 条）。 */
    public List<OpsTask> dueTasks(long now, int limit) {
        return jdbc.query("SELECT * FROM OPS_TASK WHERE TASK_STATUS='ACTIVE' AND DELETED=0 "
                + "AND NEXT_RUN_AT IS NOT NULL AND NEXT_RUN_AT<=? ORDER BY NEXT_RUN_AT ASC LIMIT ?",
                taskMapper, now, limit);
    }

    /** 乐观认领：只有 NEXT_RUN_AT 仍等于读取值时才推进，避免多实例重复执行。 */
    public boolean claimTask(String taskId, Long expectedNextRunAt, Long nextRunAt) {
        int n = jdbc.update("UPDATE OPS_TASK SET NEXT_RUN_AT=?,UPDATED_AT=? WHERE TASK_ID=? AND NEXT_RUN_AT=?",
                nextRunAt, System.currentTimeMillis(), taskId, expectedNextRunAt);
        return n > 0;
    }

    public void updateTaskStatus(String taskId, OpsEnums.TaskStatus status) {
        jdbc.update("UPDATE OPS_TASK SET TASK_STATUS=?,UPDATED_AT=? WHERE TASK_ID=?",
                status.name(), System.currentTimeMillis(), taskId);
    }

    public void touchTaskRun(String taskId, String runId, Long nextRunAt) {
        jdbc.update("UPDATE OPS_TASK SET LAST_RUN_ID=?,NEXT_RUN_AT=?,UPDATED_AT=? WHERE TASK_ID=?",
                runId, nextRunAt, System.currentTimeMillis(), taskId);
    }

    public void softDeleteTask(String taskId) {
        jdbc.update("UPDATE OPS_TASK SET DELETED=1,TASK_STATUS='PAUSED',UPDATED_AT=? WHERE TASK_ID=?",
                System.currentTimeMillis(), taskId);
    }

    // ==================================================================
    // 运行
    // ==================================================================

    private final RowMapper<OpsRun> runMapper = (rs, i) -> OpsRun.builder()
            .runId(rs.getString("RUN_ID"))
            .taskId(rs.getString("TASK_ID"))
            .triggerType(OpsEnums.parse(OpsEnums.TriggerType.class, rs.getString("TRIGGER_TYPE"), OpsEnums.TriggerType.SCHEDULE))
            .status(OpsEnums.parse(OpsEnums.RunStatus.class, rs.getString("RUN_STATUS"), OpsEnums.RunStatus.QUEUED))
            .stage(OpsEnums.parse(OpsEnums.RunStage.class, rs.getString("RUN_STAGE"), null))
            .attempt(rs.getInt("ATTEMPT"))
            .startedAt(nullableLong(rs, "STARTED_AT"))
            .finishedAt(nullableLong(rs, "FINISHED_AT"))
            .heartbeatAt(nullableLong(rs, "HEARTBEAT_AT"))
            .checkpoint(json.readMap(rs.getString("CHECKPOINT")))
            .summary(rs.getString("RUN_SUMMARY"))
            .incidentId(rs.getString("INCIDENT_ID"))
            .tokensIn(rs.getInt("TOKENS_IN"))
            .tokensOut(rs.getInt("TOKENS_OUT"))
            .cost(rs.getDouble("COST_EST"))
            .error(rs.getString("ERROR_TEXT"))
            .degraded(rs.getInt("DEGRADED") == 1)
            .build();

    public void insertRun(OpsRun r) {
        jdbc.update("INSERT INTO OPS_RUN(RUN_ID,TASK_ID,TRIGGER_TYPE,RUN_STATUS,RUN_STAGE,ATTEMPT,STARTED_AT,"
                        + "FINISHED_AT,HEARTBEAT_AT,CHECKPOINT,RUN_SUMMARY,INCIDENT_ID,TOKENS_IN,TOKENS_OUT,"
                        + "COST_EST,ERROR_TEXT,DEGRADED) VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                r.getRunId(), r.getTaskId(), r.getTriggerType().name(), r.getStatus().name(),
                r.getStage() == null ? null : r.getStage().name(), r.getAttempt(), r.getStartedAt(),
                r.getFinishedAt(), r.getHeartbeatAt(), json.write(r.getCheckpoint()), r.getSummary(),
                r.getIncidentId(), r.getTokensIn(), r.getTokensOut(), r.getCost(), r.getError(),
                r.isDegraded() ? 1 : 0);
    }

    public void updateRun(OpsRun r) {
        jdbc.update("UPDATE OPS_RUN SET RUN_STATUS=?,RUN_STAGE=?,ATTEMPT=?,STARTED_AT=?,FINISHED_AT=?,HEARTBEAT_AT=?,"
                        + "CHECKPOINT=?,RUN_SUMMARY=?,INCIDENT_ID=?,TOKENS_IN=?,TOKENS_OUT=?,COST_EST=?,"
                        + "ERROR_TEXT=?,DEGRADED=? WHERE RUN_ID=?",
                r.getStatus().name(), r.getStage() == null ? null : r.getStage().name(), r.getAttempt(),
                r.getStartedAt(), r.getFinishedAt(), r.getHeartbeatAt(), json.write(r.getCheckpoint()), r.getSummary(),
                r.getIncidentId(), r.getTokensIn(), r.getTokensOut(), r.getCost(), r.getError(),
                r.isDegraded() ? 1 : 0, r.getRunId());
    }

    public OpsRun findRun(String runId) {
        List<OpsRun> list = jdbc.query("SELECT * FROM OPS_RUN WHERE RUN_ID=?", runMapper, runId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<OpsRun> listRuns(String taskId, String status, int offset, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM OPS_RUN WHERE TASK_ID=?");
        List<Object> args = new ArrayList<>();
        args.add(taskId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND RUN_STATUS=?");
            args.add(status);
        }
        sql.append(" ORDER BY STARTED_AT DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), runMapper, args.toArray());
    }

    public int countRuns(String taskId, String status) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(1) FROM OPS_RUN WHERE TASK_ID=?");
        List<Object> args = new ArrayList<>();
        args.add(taskId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND RUN_STATUS=?");
            args.add(status);
        }
        Integer n = jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
        return n == null ? 0 : n;
    }

    /** 心跳过期的运行：调度器/应用崩溃后需要重新入队或标记失败。 */
    public List<OpsRun> staleRuns(long heartbeatBefore) {
        return jdbc.query("SELECT * FROM OPS_RUN WHERE RUN_STATUS IN ('RUNNING','WAITING_APPROVAL') "
                + "AND (HEARTBEAT_AT IS NULL OR HEARTBEAT_AT<?) LIMIT 100", runMapper, heartbeatBefore);
    }

    public int activeRunCount() {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM OPS_RUN WHERE RUN_STATUS='RUNNING'", Integer.class);
        return n == null ? 0 : n;
    }

    // ==================================================================
    // 运行步骤
    // ==================================================================

    private final RowMapper<OpsRunStep> stepMapper = (rs, i) -> OpsRunStep.builder()
            .stepId(rs.getString("STEP_ID"))
            .runId(rs.getString("RUN_ID"))
            .seq(rs.getInt("SEQ_NO"))
            .name(rs.getString("STEP_NAME"))
            .status(rs.getString("STEP_STATUS"))
            .startedAt(nullableLong(rs, "STARTED_AT"))
            .finishedAt(nullableLong(rs, "FINISHED_AT"))
            .durationMs(nullableLong(rs, "DURATION_MS"))
            .input(rs.getString("INPUT_TEXT"))
            .output(rs.getString("OUTPUT_TEXT"))
            .error(rs.getString("ERROR_TEXT"))
            .build();

    public void insertStep(OpsRunStep s) {
        jdbc.update("INSERT INTO OPS_RUN_STEP(STEP_ID,RUN_ID,SEQ_NO,STEP_NAME,STEP_STATUS,STARTED_AT,"
                        + "FINISHED_AT,DURATION_MS,INPUT_TEXT,OUTPUT_TEXT,ERROR_TEXT) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                s.getStepId(), s.getRunId(), s.getSeq(), s.getName(), s.getStatus(), s.getStartedAt(),
                s.getFinishedAt(), s.getDurationMs(), s.getInput(), s.getOutput(), s.getError());
    }

    public void finishStep(String stepId, String status, String output, String error, long finishedAt) {
        jdbc.update("UPDATE OPS_RUN_STEP SET STEP_STATUS=?,OUTPUT_TEXT=?,ERROR_TEXT=?,FINISHED_AT=?,"
                        + "DURATION_MS=FINISHED_AT-STARTED_AT WHERE STEP_ID=?",
                status, output, error, finishedAt, stepId);
    }

    public List<OpsRunStep> listSteps(String runId) {
        return jdbc.query("SELECT * FROM OPS_RUN_STEP WHERE RUN_ID=? ORDER BY SEQ_NO", stepMapper, runId);
    }

    // ==================================================================
    // 事件
    // ==================================================================

    private final RowMapper<OpsIncident> incidentMapper = (rs, i) -> OpsIncident.builder()
            .incId(rs.getString("INC_ID"))
            .taskId(rs.getString("TASK_ID"))
            .resourceId(rs.getString("RESOURCE_ID"))
            .userId(rs.getString("USER_ID"))
            .severity(rs.getString("SEVERITY"))
            .title(rs.getString("TITLE"))
            .symptom(rs.getString("SYMPTOM"))
            .diagnosis(json.readMap(rs.getString("DIAGNOSIS")))
            .evidence(json.readListMap(rs.getString("EVIDENCE")))
            .fingerprint(rs.getString("FINGERPRINT"))
            .status(OpsEnums.parse(OpsEnums.IncidentStatus.class, rs.getString("INC_STATUS"), OpsEnums.IncidentStatus.OPEN))
            .openedAt(rs.getLong("OPENED_AT"))
            .ackedAt(nullableLong(rs, "ACKED_AT"))
            .resolvedAt(nullableLong(rs, "RESOLVED_AT"))
            .runId(rs.getString("RUN_ID"))
            .escalated(rs.getInt("ESCALATED") == 1)
            .build();

    public void insertIncident(OpsIncident inc) {
        jdbc.update("INSERT INTO OPS_INCIDENT(INC_ID,TASK_ID,RESOURCE_ID,USER_ID,SEVERITY,TITLE,SYMPTOM,"
                        + "DIAGNOSIS,EVIDENCE,FINGERPRINT,INC_STATUS,OPENED_AT,ACKED_AT,RESOLVED_AT,RUN_ID,ESCALATED) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                inc.getIncId(), inc.getTaskId(), inc.getResourceId(), inc.getUserId(), inc.getSeverity(),
                inc.getTitle(), inc.getSymptom(), json.write(inc.getDiagnosis()), json.write(inc.getEvidence()),
                inc.getFingerprint(), inc.getStatus().name(), inc.getOpenedAt(), inc.getAckedAt(),
                inc.getResolvedAt(), inc.getRunId(), inc.isEscalated() ? 1 : 0);
    }

    public void updateIncident(OpsIncident inc) {
        jdbc.update("UPDATE OPS_INCIDENT SET SEVERITY=?,TITLE=?,SYMPTOM=?,DIAGNOSIS=?,EVIDENCE=?,"
                        + "INC_STATUS=?,ACKED_AT=?,RESOLVED_AT=?,RUN_ID=?,ESCALATED=? WHERE INC_ID=?",
                inc.getSeverity(), inc.getTitle(), inc.getSymptom(), json.write(inc.getDiagnosis()),
                json.write(inc.getEvidence()), inc.getStatus().name(), inc.getAckedAt(), inc.getResolvedAt(),
                inc.getRunId(), inc.isEscalated() ? 1 : 0, inc.getIncId());
    }

    public OpsIncident findIncident(String incId) {
        List<OpsIncident> list = jdbc.query("SELECT * FROM OPS_INCIDENT WHERE INC_ID=?", incidentMapper, incId);
        return list.isEmpty() ? null : list.get(0);
    }

    public OpsIncident findOpenIncident(String taskId, String fingerprint) {
        List<OpsIncident> list = jdbc.query("SELECT * FROM OPS_INCIDENT WHERE TASK_ID=? AND FINGERPRINT=? "
                + "AND INC_STATUS IN ('OPEN','ACK','MITIGATING') ORDER BY OPENED_AT DESC LIMIT 1",
                incidentMapper, taskId, fingerprint);
        return list.isEmpty() ? null : list.get(0);
    }

    public OpsIncident findActiveIncident(String taskId) {
        List<OpsIncident> list = jdbc.query("SELECT * FROM OPS_INCIDENT WHERE TASK_ID=? "
                + "AND INC_STATUS IN ('OPEN','ACK','MITIGATING') ORDER BY OPENED_AT DESC LIMIT 1",
                incidentMapper, taskId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<OpsIncident> listIncidents(String userId, String status, int offset, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM OPS_INCIDENT WHERE USER_ID=?");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND INC_STATUS=?");
            args.add(status);
        }
        sql.append(" ORDER BY OPENED_AT DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), incidentMapper, args.toArray());
    }

    public int countIncidents(String userId, String status) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(1) FROM OPS_INCIDENT WHERE USER_ID=?");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND INC_STATUS=?");
            args.add(status);
        }
        Integer n = jdbc.queryForObject(sql.toString(), Integer.class, args.toArray());
        return n == null ? 0 : n;
    }

    public int openIncidentCount(String userId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM OPS_INCIDENT WHERE USER_ID=? "
                + "AND INC_STATUS IN ('OPEN','ACK','MITIGATING')", Integer.class, userId);
        return n == null ? 0 : n;
    }

    // ==================================================================
    // 审批
    // ==================================================================

    private final RowMapper<OpsApproval> approvalMapper = (rs, i) -> OpsApproval.builder()
            .aprId(rs.getString("APR_ID"))
            .runId(rs.getString("RUN_ID"))
            .incidentId(rs.getString("INCIDENT_ID"))
            .actionLevel(rs.getString("ACTION_LEVEL"))
            .actions(json.readList(rs.getString("ACTION_PLAN"), ActionSpec.class))
            .status(OpsEnums.parse(OpsEnums.ApprovalStatus.class, rs.getString("APR_STATUS"), OpsEnums.ApprovalStatus.PENDING))
            .requestedAt(rs.getLong("REQUESTED_AT"))
            .decidedAt(nullableLong(rs, "DECIDED_AT"))
            .decidedBy(rs.getString("DECIDED_BY"))
            .comment(rs.getString("DECISION_NOTE"))
            .expiresAt(nullableLong(rs, "EXPIRES_AT"))
            .build();

    public void insertApproval(OpsApproval a) {
        jdbc.update("INSERT INTO OPS_APPROVAL(APR_ID,RUN_ID,INCIDENT_ID,ACTION_LEVEL,ACTION_PLAN,APR_STATUS,"
                        + "REQUESTED_AT,DECIDED_AT,DECIDED_BY,DECISION_NOTE,EXPIRES_AT) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                a.getAprId(), a.getRunId(), a.getIncidentId(), a.getActionLevel(), json.write(a.getActions()),
                a.getStatus().name(), a.getRequestedAt(), a.getDecidedAt(), a.getDecidedBy(), a.getComment(),
                a.getExpiresAt());
    }

    public OpsApproval findApproval(String aprId) {
        List<OpsApproval> list = jdbc.query("SELECT * FROM OPS_APPROVAL WHERE APR_ID=?", approvalMapper, aprId);
        return list.isEmpty() ? null : list.get(0);
    }

    public OpsApproval findPendingApproval(String runId) {
        List<OpsApproval> list = jdbc.query("SELECT * FROM OPS_APPROVAL WHERE RUN_ID=? AND APR_STATUS='PENDING' "
                + "ORDER BY REQUESTED_AT DESC LIMIT 1", approvalMapper, runId);
        return list.isEmpty() ? null : list.get(0);
    }

    public List<OpsApproval> listApprovals(String userId, String status, int offset, int limit) {
        StringBuilder sql = new StringBuilder("SELECT a.* FROM OPS_APPROVAL a JOIN OPS_TASK t ON a.RUN_ID IS NOT NULL "
                + "AND EXISTS (SELECT 1 FROM OPS_RUN r WHERE r.RUN_ID=a.RUN_ID AND r.TASK_ID=t.TASK_ID) "
                + "WHERE t.USER_ID=?");
        List<Object> args = new ArrayList<>();
        args.add(userId);
        if (status != null && !status.isBlank()) {
            sql.append(" AND a.APR_STATUS=?");
            args.add(status);
        }
        sql.append(" ORDER BY a.REQUESTED_AT DESC LIMIT ? OFFSET ?");
        args.add(limit);
        args.add(offset);
        return jdbc.query(sql.toString(), approvalMapper, args.toArray());
    }

    public void decideApproval(String aprId, OpsEnums.ApprovalStatus status, String decidedBy, String comment) {
        jdbc.update("UPDATE OPS_APPROVAL SET APR_STATUS=?,DECIDED_AT=?,DECIDED_BY=?,DECISION_NOTE=? "
                        + "WHERE APR_ID=? AND APR_STATUS='PENDING'",
                status.name(), System.currentTimeMillis(), decidedBy, comment, aprId);
    }

    public int expireApprovals(long now) {
        return jdbc.update("UPDATE OPS_APPROVAL SET APR_STATUS='EXPIRED',DECIDED_AT=? "
                + "WHERE APR_STATUS='PENDING' AND EXPIRES_AT IS NOT NULL AND EXPIRES_AT<?", now, now);
    }

    // ==================================================================
    // 动作审计
    // ==================================================================

    public void insertActionLog(OpsActionLog log) {
        jdbc.update("INSERT INTO OPS_ACTION_LOG(LOG_ID,RUN_ID,STEP_ID,ACTION_TYPE,ACTION_LEVEL,TARGET,PARAMS,"
                        + "RESULT,OUTPUT_TEXT,STARTED_AT,FINISHED_AT,IDEMPOTENCY_KEY,APPROVED_BY) "
                        + "VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                log.getLogId(), log.getRunId(), log.getStepId(), log.getActionType(), log.getActionLevel(),
                log.getTarget(), json.write(log.getParams()), log.getResult(), log.getOutput(),
                log.getStartedAt(), log.getFinishedAt(), log.getIdempotencyKey(), log.getApprovedBy());
    }

    public boolean actionLogExists(String idempotencyKey) {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM OPS_ACTION_LOG WHERE IDEMPOTENCY_KEY=?",
                Integer.class, idempotencyKey);
        return n != null && n > 0;
    }

    public void updateActionLog(String logId, String result, String output, String error, long finishedAt) {
        jdbc.update("UPDATE OPS_ACTION_LOG SET RESULT=?,OUTPUT_TEXT=?,FINISHED_AT=? WHERE LOG_ID=?",
                result, output != null && !output.isBlank() ? output : error, finishedAt, logId);
    }

    public List<OpsActionLog> listActionLogs(String runId) {
        return jdbc.query("SELECT * FROM OPS_ACTION_LOG WHERE RUN_ID=? ORDER BY STARTED_AT", (rs, i) -> OpsActionLog.builder()
                .logId(rs.getString("LOG_ID"))
                .runId(rs.getString("RUN_ID"))
                .stepId(rs.getString("STEP_ID"))
                .actionType(rs.getString("ACTION_TYPE"))
                .actionLevel(rs.getString("ACTION_LEVEL"))
                .target(rs.getString("TARGET"))
                .params(json.readMap(rs.getString("PARAMS")))
                .result(rs.getString("RESULT"))
                .output(rs.getString("OUTPUT_TEXT"))
                .startedAt(nullableLong(rs, "STARTED_AT"))
                .finishedAt(nullableLong(rs, "FINISHED_AT"))
                .idempotencyKey(rs.getString("IDEMPOTENCY_KEY"))
                .approvedBy(rs.getString("APPROVED_BY"))
                .build(), runId);
    }

    // ==================================================================
    // 通知
    // ==================================================================

    private final RowMapper<OpsNotification> notificationMapper = (rs, i) -> OpsNotification.builder()
            .ntfId(rs.getString("NTF_ID"))
            .userId(rs.getString("USER_ID"))
            .type(rs.getString("NTF_TYPE"))
            .title(rs.getString("TITLE"))
            .body(rs.getString("BODY"))
            .severity(rs.getString("SEVERITY"))
            .taskId(rs.getString("TASK_ID"))
            .runId(rs.getString("RUN_ID"))
            .incidentId(rs.getString("INCIDENT_ID"))
            .read(rs.getInt("IS_READ") == 1)
            .delivered(rs.getInt("DELIVERED") == 1)
            .createdAt(rs.getLong("CREATED_AT"))
            .build();

    public void insertNotification(OpsNotification n) {
        jdbc.update("INSERT INTO OPS_NOTIFICATION(NTF_ID,USER_ID,NTF_TYPE,TITLE,BODY,SEVERITY,TASK_ID,RUN_ID,"
                        + "INCIDENT_ID,IS_READ,DELIVERED,CREATED_AT) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                n.getNtfId(), n.getUserId(), n.getType(), n.getTitle(), n.getBody(), n.getSeverity(),
                n.getTaskId(), n.getRunId(), n.getIncidentId(), n.isRead() ? 1 : 0, n.isDelivered() ? 1 : 0,
                n.getCreatedAt());
    }

    public List<OpsNotification> listNotifications(String userId, boolean unreadOnly, int limit) {
        String sql = "SELECT * FROM OPS_NOTIFICATION WHERE USER_ID=?"
                + (unreadOnly ? " AND IS_READ=0" : "")
                + " ORDER BY CREATED_AT DESC LIMIT ?";
        return jdbc.query(sql, notificationMapper, userId, limit);
    }

    public int countNotificationsSince(String userId, long since) {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM OPS_NOTIFICATION WHERE USER_ID=? AND CREATED_AT>=?",
                Integer.class, userId, since);
        return n == null ? 0 : n;
    }

    public int unreadNotificationCount(String userId) {
        Integer n = jdbc.queryForObject("SELECT COUNT(1) FROM OPS_NOTIFICATION WHERE USER_ID=? AND IS_READ=0",
                Integer.class, userId);
        return n == null ? 0 : n;
    }

    public void markNotificationRead(String userId, String ntfId) {
        jdbc.update("UPDATE OPS_NOTIFICATION SET IS_READ=1 WHERE NTF_ID=? AND USER_ID=?", ntfId, userId);
    }

    public int markAllNotificationsRead(String userId) {
        return jdbc.update("UPDATE OPS_NOTIFICATION SET IS_READ=1 WHERE USER_ID=? AND IS_READ=0", userId);
    }

    public void markNotificationDelivered(String ntfId) {
        jdbc.update("UPDATE OPS_NOTIFICATION SET DELIVERED=1 WHERE NTF_ID=?", ntfId);
    }

    // ==================================================================
    // 运行事件流
    // ==================================================================

    private final RowMapper<OpsEventRecord> eventMapper = (rs, i) -> OpsEventRecord.builder()
            .evtId(rs.getString("EVT_ID"))
            .runId(rs.getString("RUN_ID"))
            .seq(rs.getLong("SEQ_NO"))
            .type(rs.getString("EVT_TYPE"))
            .payload(json.readMap(rs.getString("PAYLOAD")))
            .createdAt(rs.getLong("CREATED_AT"))
            .build();

    public synchronized OpsEventRecord appendEvent(String runId, String type, Map<String, Object> payload) {
        Long seq = jdbc.queryForObject("SELECT COALESCE(MAX(SEQ_NO),0)+1 FROM OPS_EVENT WHERE RUN_ID=?",
                Long.class, runId);
        OpsEventRecord rec = OpsEventRecord.builder()
                .evtId(IdentityIds.of("opse"))
                .runId(runId)
                .seq(seq == null ? 1 : seq)
                .type(type)
                .payload(payload == null ? new java.util.LinkedHashMap<>() : payload)
                .createdAt(System.currentTimeMillis())
                .build();
        jdbc.update("INSERT INTO OPS_EVENT(EVT_ID,RUN_ID,SEQ_NO,EVT_TYPE,PAYLOAD,CREATED_AT) VALUES(?,?,?,?,?,?)",
                rec.getEvtId(), rec.getRunId(), rec.getSeq(), rec.getType(), json.write(rec.getPayload()),
                rec.getCreatedAt());
        return rec;
    }

    public List<OpsEventRecord> eventsAfter(String runId, long afterSeq, int limit) {
        return jdbc.query("SELECT * FROM OPS_EVENT WHERE RUN_ID=? AND SEQ_NO>? ORDER BY SEQ_NO ASC LIMIT ?",
                eventMapper, runId, afterSeq, limit);
    }

    public List<OpsEventRecord> listEvents(String runId) {
        return jdbc.query("SELECT * FROM OPS_EVENT WHERE RUN_ID=? ORDER BY SEQ_NO", eventMapper, runId);
    }

    public long lastEventSeq(String runId) {
        Long seq = jdbc.queryForObject("SELECT COALESCE(MAX(SEQ_NO),0) FROM OPS_EVENT WHERE RUN_ID=?",
                Long.class, runId);
        return seq == null ? 0 : seq;
    }

    // ==================================================================
    // 保留策略
    // ==================================================================

    public int purgeRunsBefore(long before) {
        return jdbc.update("DELETE FROM OPS_RUN WHERE STARTED_AT<? AND RUN_STATUS IN ('DONE','FAILED','CANCELLED','SKIPPED')",
                before);
    }

    public int purgeEventsBefore(String runId, long keepSeq) {
        return jdbc.update("DELETE FROM OPS_EVENT WHERE RUN_ID=? AND SEQ_NO<?", runId, keepSeq);
    }
}
