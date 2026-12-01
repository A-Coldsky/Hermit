package dev.hermit.reef.conch;

import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.stereotype.Repository;

@Repository
class IssueReportRepository {

    record IssueReportRow(
            long id,
            String conch,
            String conchVersion,
            String action,
            String traceId,
            String instanceId,
            String crabVersion,
            Long reporterUserId,
            String reporterUsername,
            String errorCode,
            String errorMessage,
            Integer stepIndex,
            String stepType,
            String stepsJson,
            String userNote,
            String status,
            String resolutionNote,
            String fixedVersion,
            String resolvedBy,
            Instant resolvedAt,
            Instant occurredAt,
            Instant createdAt) {
    }

    private static final String COLUMNS =
            "SELECT id, conch, conch_version, action, trace_id, instance_id, crab_version, "
                    + "reporter_user_id, reporter_username, error_code, error_message, step_index, step_type, "
                    + "steps_json, user_note, status, resolution_note, fixed_version, resolved_by, resolved_at, "
                    + "occurred_at, created_at "
                    + "FROM hermit_issue_reports ";

    private static final RowMapper<IssueReportRow> ROWS = (rs, rowNum) -> new IssueReportRow(
            rs.getLong("id"),
            rs.getString("conch"),
            rs.getString("conch_version"),
            rs.getString("action"),
            rs.getString("trace_id"),
            rs.getString("instance_id"),
            rs.getString("crab_version"),
            asLong(rs.getObject("reporter_user_id")),
            rs.getString("reporter_username"),
            rs.getString("error_code"),
            rs.getString("error_message"),
            asInteger(rs.getObject("step_index")),
            rs.getString("step_type"),
            rs.getString("steps_json"),
            rs.getString("user_note"),
            rs.getString("status"),
            rs.getString("resolution_note"),
            rs.getString("fixed_version"),
            rs.getString("resolved_by"),
            instant(rs.getTimestamp("resolved_at")),
            instant(rs.getTimestamp("occurred_at")),
            instant(rs.getTimestamp("created_at")));

    private final JdbcTemplate jdbc;

    IssueReportRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    long insert(IssueReportRow row) {
        KeyHolder keyHolder = new GeneratedKeyHolder();
        jdbc.update(con -> {
            PreparedStatement ps = con.prepareStatement(
                    "INSERT INTO hermit_issue_reports "
                            + "(conch, conch_version, action, trace_id, instance_id, crab_version, "
                            + "reporter_user_id, reporter_username, error_code, error_message, step_index, step_type, "
                            + "steps_json, user_note, status, occurred_at, created_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'OPEN', ?, ?)",
                    Statement.RETURN_GENERATED_KEYS);
            ps.setString(1, row.conch());
            ps.setString(2, row.conchVersion());
            ps.setString(3, row.action());
            ps.setString(4, row.traceId());
            ps.setString(5, row.instanceId());
            ps.setString(6, row.crabVersion());
            if (row.reporterUserId() == null) {
                ps.setNull(7, Types.BIGINT);
            } else {
                ps.setLong(7, row.reporterUserId());
            }
            ps.setString(8, row.reporterUsername());
            ps.setString(9, row.errorCode());
            ps.setString(10, row.errorMessage());
            if (row.stepIndex() == null) {
                ps.setNull(11, Types.INTEGER);
            } else {
                ps.setInt(11, row.stepIndex());
            }
            ps.setString(12, row.stepType());
            ps.setString(13, row.stepsJson());
            ps.setString(14, row.userNote());
            ps.setTimestamp(15, Timestamp.from(row.occurredAt()));
            ps.setTimestamp(16, Timestamp.from(row.createdAt()));
            return ps;
        }, keyHolder);
        Number key = keyHolder.getKey();
        if (key == null) {
            throw new IllegalStateException("issue report id missing");
        }
        return key.longValue();
    }

    Optional<IssueReportRow> findById(long id) {
        List<IssueReportRow> rows = jdbc.query(COLUMNS + "WHERE id = ?", ROWS, id);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    List<IssueReportRow> list(String conchOrNull, String statusOrNull, int limit, int offset) {
        StringBuilder sql = new StringBuilder(COLUMNS);
        List<Object> params = new ArrayList<>();
        appendWhere(sql, params, conchOrNull, statusOrNull);
        sql.append("ORDER BY CASE WHEN status = 'OPEN' THEN 0 ELSE 1 END, created_at DESC, id DESC LIMIT ? OFFSET ?");
        params.add(limit);
        params.add(offset);
        return jdbc.query(sql.toString(), ROWS, params.toArray());
    }

    long count(String conchOrNull, String statusOrNull) {
        StringBuilder sql = new StringBuilder("SELECT COUNT(*) FROM hermit_issue_reports ");
        List<Object> params = new ArrayList<>();
        appendWhere(sql, params, conchOrNull, statusOrNull);
        Long total = jdbc.queryForObject(sql.toString(), Long.class, params.toArray());
        return total == null ? 0L : total;
    }

    long countOpen() {
        Long count = jdbc.queryForObject("SELECT COUNT(*) FROM hermit_issue_reports WHERE status = 'OPEN'", Long.class);
        return count == null ? 0L : count;
    }

    long countOpen(String conch) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_issue_reports WHERE conch = ? AND status = 'OPEN'",
                Long.class,
                conch);
        return count == null ? 0L : count;
    }

    Map<String, Long> openCountsByConch() {
        Map<String, Long> counts = new HashMap<>();
        jdbc.query(
                "SELECT conch, COUNT(*) AS cnt FROM hermit_issue_reports WHERE status = 'OPEN' GROUP BY conch",
                rs -> {
                    counts.put(rs.getString("conch"), rs.getLong("cnt"));
                });
        return counts;
    }

    int updateStatus(
            long id,
            String status,
            String resolutionNote,
            String fixedVersion,
            String resolvedBy,
            Instant resolvedAt) {
        return jdbc.update(
                "UPDATE hermit_issue_reports SET status = ?, resolution_note = ?, fixed_version = ?, "
                        + "resolved_by = ?, resolved_at = ? WHERE id = ?",
                status,
                resolutionNote,
                fixedVersion,
                resolvedBy,
                resolvedAt == null ? null : Timestamp.from(resolvedAt),
                id);
    }

    private static void appendWhere(StringBuilder sql, List<Object> params, String conchOrNull, String statusOrNull) {
        if (conchOrNull == null && statusOrNull == null) {
            return;
        }
        sql.append("WHERE ");
        boolean first = true;
        if (conchOrNull != null) {
            sql.append("conch = ?");
            params.add(conchOrNull);
            first = false;
        }
        if (statusOrNull != null) {
            if (!first) {
                sql.append(" AND ");
            }
            sql.append("status = ?");
            params.add(statusOrNull);
        }
        sql.append(' ');
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    private static Long asLong(Object value) {
        return value instanceof Number number ? number.longValue() : null;
    }

    private static Integer asInteger(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }
}
