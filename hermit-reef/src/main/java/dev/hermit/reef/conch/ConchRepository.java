package dev.hermit.reef.conch;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionSynchronizationManager;

@Repository
class ConchRepository {

    record CallStats7d(long calls, long failures) {
        static final CallStats7d ZERO = new CallStats7d(0, 0);
    }

    private static final RowMapper<VersionRow> ROWS = (rs, rowNum) -> new VersionRow(
            rs.getLong("id"),
            rs.getString("conch"),
            rs.getString("version"),
            rs.getString("sha256"),
            rs.getString("min_crab_version"),
            rs.getString("status"),
            rs.getString("uploaded_by"),
            instant(rs.getTimestamp("uploaded_at")),
            rs.getString("published_by"),
            instant(rs.getTimestamp("published_at")),
            rs.getBoolean("is_current"),
            rs.getString("validation_json"),
            rs.getString("diff_json"),
            rs.getLong("pull_count"),
            rs.getString("auth_use"));

    private final JdbcTemplate jdbc;

    ConchRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 列表只做版本选择与统计，避免加载所有历史版本的校验报告和差异正文。 */
    List<VersionRow> listForCatalog() {
        return jdbc.query(
                "SELECT id, conch, version, sha256, min_crab_version, package_path, status, uploaded_by, uploaded_at, "
                        + "published_by, published_at, is_current, NULL AS validation_json, NULL AS diff_json, pull_count, auth_use "
                        + "FROM hermit_conch_versions ORDER BY conch, id",
                ROWS);
    }

    private static final String COLUMNS =
            "SELECT id, conch, version, sha256, min_crab_version, package_path, status, uploaded_by, uploaded_at, "
                    + "published_by, published_at, is_current, validation_json, diff_json, pull_count, auth_use "
                    + "FROM hermit_conch_versions ";

    /** 各规则包当前发布的那一行。Crab 每次轮询清单都会走到这里，不读其它版本。 */
    List<VersionRow> listCurrent() {
        return jdbc.query(COLUMNS + "WHERE is_current = TRUE ORDER BY conch, id", ROWS);
    }

    /** 当前发布、引用授权器 {@code authenticator} 的业务包。加锁读，调用方必须在事务里。 */
    List<VersionRow> listCurrentUsing(String authenticator) {
        // 加锁读：读到的是已提交的最新结果，不受本事务早先快照的影响（MySQL 默认是可重复读）。
        return jdbc.query(
                        COLUMNS + "WHERE is_current = TRUE AND auth_use = ? ORDER BY conch, id FOR UPDATE",
                        ROWS,
                        authenticator)
                .stream()
                .filter(row -> authenticator.equals(row.authUse()))
                .toList();
    }

    List<VersionRow> listByConch(String conch) {
        // MySQL 的排序规则不分大小写，这里再按原文比一次，和 H2 上一致。
        return jdbc.query(COLUMNS + "WHERE conch = ? ORDER BY id", ROWS, conch).stream()
                .filter(row -> row.conch().equals(conch))
                .toList();
    }

    Optional<VersionRow> find(String conch, String version) {
        return jdbc.query(COLUMNS + "WHERE conch = ? AND version = ?", ROWS, conch, version).stream()
                .filter(row -> row.conch().equals(conch) && row.version().equals(version))
                .findFirst();
    }

    /**
     * 锁住该 Conch 的全部版本行。调用方必须已经处在事务里，否则锁会立刻放开。
     */
    List<VersionRow> lockConch(String conch) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("conch version lock requires a transaction");
        }
        return jdbc.query(
                "SELECT id, conch, version, sha256, min_crab_version, package_path, status, uploaded_by, uploaded_at, "
                        + "published_by, published_at, is_current, validation_json, diff_json, pull_count, auth_use "
                        + "FROM hermit_conch_versions WHERE conch = ? ORDER BY id FOR UPDATE",
                ROWS,
                conch);
    }

    void insertUploaded(VersionRow row, String packagePath, String validationJson, String diffJson) {
        jdbc.update(
                "INSERT INTO hermit_conch_versions (conch, version, sha256, min_crab_version, package_path, status, "
                        + "uploaded_by, uploaded_at, published_by, published_at, is_current, validation_json, diff_json, auth_use) "
                        + "VALUES (?, ?, ?, ?, ?, 'UPLOADED', ?, ?, NULL, NULL, FALSE, ?, ?, ?)",
                row.conch(),
                row.version(),
                row.sha256(),
                row.minCrabVersion(),
                packagePath,
                row.uploadedBy(),
                Timestamp.from(row.uploadedAt()),
                validationJson,
                diffJson,
                row.authUse());
    }

    /**
     * 只删除尚未发布的行。已发布时返回 0，调用方不得再删文件。
     */
    int deleteUploaded(String conch, String version) {
        return jdbc.update(
                "DELETE FROM hermit_conch_versions WHERE conch = ? AND version = ? AND status = 'UPLOADED'",
                conch,
                version);
    }

    int markPublished(String conch, String version, String actor, Instant publishedAt) {
        jdbc.update("UPDATE hermit_conch_versions SET is_current = FALSE WHERE conch = ?", conch);
        return jdbc.update(
                "UPDATE hermit_conch_versions SET status = 'PUBLISHED', is_current = TRUE, published_by = ?, published_at = ? "
                        + "WHERE conch = ? AND version = ? AND status = 'UPLOADED'",
                actor,
                Timestamp.from(publishedAt),
                conch,
                version);
    }

    /**
     * 单条 {@code pull_count = pull_count + 1}。调用方只在验签通过、且该 Conch 未停用时调用。
     */
    int incrementPullCount(String conch, String version) {
        return jdbc.update(
                "UPDATE hermit_conch_versions SET pull_count = pull_count + 1 "
                        + "WHERE conch = ? AND version = ? AND status = 'PUBLISHED'",
                conch,
                version);
    }

    /**
     * 记录单个 Crab 客户端最近一次拉取该规则包的版本与时间（按 {@code (conch, instance_id)} 去重，不扣减退订）。
     * H2 与 MySQL 8.4 通用：先 UPDATE，未命中则 INSERT，并发插入冲突后回退 UPDATE。
     */
    void recordPullInstance(String conch, String version, String instanceId, Long ownerUserId, Instant at) {
        if (conch == null || version == null || instanceId == null || instanceId.isBlank()) {
            return;
        }
        Timestamp ts = Timestamp.from(at);
        int updated = jdbc.update(
                "UPDATE hermit_conch_pull_instances SET last_version = ?, last_pulled_at = ?, "
                        + "owner_user_id = COALESCE(?, owner_user_id) "
                        + "WHERE conch = ? AND instance_id = ?",
                version,
                ts,
                ownerUserId,
                conch,
                instanceId);
        if (updated > 0) {
            return;
        }
        try {
            jdbc.update(
                    "INSERT INTO hermit_conch_pull_instances "
                            + "(conch, instance_id, owner_user_id, last_version, first_pulled_at, last_pulled_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?)",
                    conch,
                    instanceId,
                    ownerUserId,
                    version,
                    ts,
                    ts);
        } catch (DuplicateKeyException ex) {
            jdbc.update(
                    "UPDATE hermit_conch_pull_instances SET last_version = ?, last_pulled_at = ?, "
                            + "owner_user_id = COALESCE(?, owner_user_id) "
                            + "WHERE conch = ? AND instance_id = ?",
                    version,
                    ts,
                    ownerUserId,
                    conch,
                    instanceId);
        }
    }

    Map<String, Long> pullInstanceCounts() {
        Map<String, Long> counts = new HashMap<>();
        jdbc.query(
                "SELECT conch, COUNT(*) AS cnt FROM hermit_conch_pull_instances GROUP BY conch",
                rs -> {
                    counts.put(rs.getString("conch"), rs.getLong("cnt"));
                });
        return counts;
    }

    long pullInstanceCount(String conch) {
        Long count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM hermit_conch_pull_instances WHERE conch = ?",
                Long.class,
                conch);
        return count == null ? 0L : count;
    }

    Map<String, Long> pullInstanceCountsByVersion(String conch) {
        Map<String, Long> counts = new HashMap<>();
        jdbc.query(
                "SELECT last_version, COUNT(*) AS cnt FROM hermit_conch_pull_instances WHERE conch = ? GROUP BY last_version",
                rs -> {
                    counts.put(rs.getString("last_version"), rs.getLong("cnt"));
                },
                conch);
        return counts;
    }

    Map<String, CallStats7d> callStatsSince(Instant since) {
        Map<String, CallStats7d> stats = new HashMap<>();
        jdbc.query(
                "SELECT conch, " + CALL_STATS_COLUMNS
                        + " FROM hermit_hourly_counts WHERE hour_start >= ? GROUP BY conch",
                rs -> {
                    stats.put(rs.getString("conch"), callStats(rs));
                },
                Timestamp.from(since));
        return stats;
    }

    CallStats7d callStatsSince(String conch, Instant since) {
        List<CallStats7d> rows = jdbc.query(
                "SELECT " + CALL_STATS_COLUMNS + " FROM hermit_hourly_counts WHERE conch = ? AND hour_start >= ?",
                (rs, rowNum) -> callStats(rs),
                conch,
                Timestamp.from(since));
        return rows.isEmpty() ? CallStats7d.ZERO : rows.get(0);
    }

    /** 分别求和再在 Java 侧相加，并按 long 上限截断，避免单行 success + failure 在 SQL 里溢出 BIGINT。 */
    private static final String CALL_STATS_COLUMNS =
            "COALESCE(SUM(success), 0) AS successes, COALESCE(SUM(failure), 0) AS failures";

    private static CallStats7d callStats(ResultSet rs) throws SQLException {
        BigDecimal successes = rs.getBigDecimal("successes");
        BigDecimal failures = rs.getBigDecimal("failures");
        return new CallStats7d(saturated(successes.add(failures)), saturated(failures));
    }

    private static long saturated(BigDecimal value) {
        return value.min(BigDecimal.valueOf(Long.MAX_VALUE)).longValue();
    }

    /**
     * 判断该用户是否是规则包维护者：
     * 已登记权威负责人（{@code hermit_conch_owners}）时严格以该负责人为准（转让后旧作者立即失去维护权限）；
     * 历史尚未认领的包回退为曾上传/发布过任一版本或有已批准审批单者。
     * 按 Java 原文比较，避免 MySQL 大小写不敏感排序规则差异。
     */
    boolean isConchMaintainer(String conch, String username) {
        if (conch == null || conch.isBlank() || username == null || username.isBlank()) {
            return false;
        }
        List<String> registeredOwners = jdbc.query(
                "SELECT owner_username FROM hermit_conch_owners WHERE conch = ?",
                (rs, rowNum) -> rs.getString("owner_username"),
                conch);
        if (!registeredOwners.isEmpty()) {
            return username.equals(registeredOwners.get(0));
        }
        for (VersionRow row : listByConch(conch)) {
            if (username.equals(row.uploadedBy()) || username.equals(row.publishedBy())) {
                return true;
            }
        }
        List<Boolean> approved = jdbc.query(
                "SELECT conch, submitted_by FROM hermit_conch_submissions "
                        + "WHERE conch = ? AND submitted_by = ? AND status = 'APPROVED'",
                (rs, rowNum) -> conch.equals(rs.getString("conch")) && username.equals(rs.getString("submitted_by")),
                conch,
                username);
        return approved.stream().anyMatch(Boolean::booleanValue);
    }

    private static Instant instant(Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }
}
