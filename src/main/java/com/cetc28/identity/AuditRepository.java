package com.cetc28.identity;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;

import java.util.List;

/** AUTH_AUDIT 的 JDBC 访问。 */
@Repository
public class AuditRepository {

    private static final RowMapper<AuditEntry> MAPPER = (rs, rowNum) -> new AuditEntry(
            rs.getString("LOG_ID"), rs.getString("USER_ID"), rs.getString("ACTION_NAME"),
            rs.getString("TARGET_ID"), rs.getString("DETAIL"), rs.getString("CLIENT_IP"),
            rs.getLong("CREATED_AT"));

    private final JdbcTemplate jdbc;

    public AuditRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void insert(String userId, String action, String targetId, String detail, String clientIp) {
        jdbc.update("INSERT INTO AUTH_AUDIT (LOG_ID, USER_ID, ACTION_NAME, TARGET_ID, DETAIL, "
                        + "CLIENT_IP, CREATED_AT) VALUES (?, ?, ?, ?, ?, ?, ?)",
                IdentityIds.audit(), userId, action, targetId, truncate(detail, 1900), clientIp,
                System.currentTimeMillis());
    }

    public List<AuditEntry> list(int limit) {
        return list(limit, 0);
    }

    /** 按时间倒序分页；DM 用嵌套 ROWNUM 实现 offset/limit。 */
    public List<AuditEntry> list(int limit, int offset) {
        int size = Math.max(1, limit);
        int start = Math.max(0, offset);
        return jdbc.query("SELECT * FROM (SELECT T.*, ROWNUM RN FROM (SELECT * FROM AUTH_AUDIT "
                        + "ORDER BY CREATED_AT DESC) T WHERE ROWNUM <= ?) WHERE RN > ?",
                MAPPER, start + size, start);
    }

    public long count() {
        Long total = jdbc.queryForObject("SELECT COUNT(*) FROM AUTH_AUDIT", Long.class);
        return total == null ? 0L : total;
    }

    /** 删除早于 cutoff（毫秒时间戳）的审计记录，返回删除行数。 */
    public int deleteOlderThan(long cutoff) {
        return jdbc.update("DELETE FROM AUTH_AUDIT WHERE CREATED_AT < ?", cutoff);
    }

    private static String truncate(String value, int max) {
        if (value == null) return null;
        return value.length() <= max ? value : value.substring(0, max);
    }
}
