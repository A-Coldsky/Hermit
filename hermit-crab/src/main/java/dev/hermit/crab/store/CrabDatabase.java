package dev.hermit.crab.store;

import org.h2.jdbcx.JdbcConnectionPool;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;
import java.util.stream.Stream;

import dev.hermit.common.validate.ConchValidator;

/**
 * H2 file database at {@code data/crab}. Startup applies migrations recorded in
 * {@code schema_version}. Version 1 is the account store. Version 2 adds call logs, idempotency,
 * encrypted sessions, capability switches, and the debug flag. Version 3 is sync and report state.
 * Version 4 widens {@code sync_state.value} so a manifest snapshot can be stored beside the ETag.
 * Version 5 adds {@code rollback_queue.event_id} and fills a unique id for rows already queued.
 * Version 5 is applied when {@code MAX(version)} is below 5, the same way as version 4.
 * Version 6 indexes {@code config_audit (at, id)} for newest-first reads and does not copy
 * {@code detail}. Version 7 adds {@code disabled_conches}, the marker that Reef dropped a
 * subscribed official conch from the manifest. The installed package stays loaded.
 * Version 6 is left as applied; do not fold the tombstones back into it.
 * Version 8 adds {@code subscriptions}. On that upgrade, conches under {@code conches/} that
 * already have a current pointer are inserted with actor {@code migration} so they stay installed.
 * Version 8 runs when its own row is missing, not when {@code MAX(version)} is below 8, so a
 * database that already recorded version 9 still receives the table. Version 7 is left as applied.
 * Version 9 adds {@code call_logs.source} and only alters the version-2 call log table. It runs
 * when its own row is missing and does not read or create version-8 tables.
 * Version 10 adds nullable {@code idempotency.body_sha256} (lowercase hex SHA-256 of the raw
 * request body). It runs when its own row is missing. Rows from before this version stay null;
 * a later retry cannot prove the body matches, so the caller treats null as a conflict.
 * Version 11 adds {@code call_logs.channel} with default {@code HTTP}. It runs when its own row
 * is missing and does not rewrite earlier call-log columns. Versions 10 and 11 are not folded
 * together: they alter different tables.
 * Version 12 drops {@code pinned_rollbacks}. Automatic rollback no longer switches versions.
 * It runs when its own row is missing, including a database that already recorded version 11,
 * and does not rewrite the version-3 {@code CREATE TABLE}. The mismatch streak table stays
 * and is no longer written.
 * Version 13 adds {@code report_settings}, a single row that overrides {@code report.enabled}
 * and {@code report.interval_seconds} from config.yml. It runs when its own row is missing
 * and does not rewrite earlier tables. An empty table means the YAML values still apply.
 * Version 14 adds {@code console_password} (one row: salt, hash, iterations, updated_at)
 * and {@code console_login_failures} (failed_at only). It runs when its own row is missing
 * and does not rewrite versions 1–13. The console password is not stored in config.yml.
 * Later versions must not edit {@link #applyV14}.
 * Version 15 adds {@code dev_traces} (redacted JSON for local-package debugging). It runs
 * when its own row is missing and does not rewrite {@link #applyV14} or versions 1–13.
 * Later versions must not edit {@link #applyV15}.
 * Version 16 adds {@code session_login} (one ciphertext per origin, conch and account).
 * It runs when its own row is missing and does not rewrite {@link #applyV15} or versions 1–14.
 * Existing rows are not copied into it. Later versions must not edit {@link #applyV16}.
 * Version 17 adds {@code tls_trusted_hosts} (one leaf fingerprint per host and port).
 * It runs when its own row is missing and does not rewrite {@link #applyV16} or versions 1–15.
 * Existing rows are not copied into it. Later versions must not edit {@link #applyV17}.
 * Version 18 adds {@code conch_switches} (one row per package name that is switched off on this
 * machine). It runs when its own row is missing and does not rewrite earlier versions. The table
 * starts empty, so every package installed before the upgrade stays enabled.
 * Later versions must not edit {@link #applyV18}.
 * Version 19 adds {@code conch_active_origin} (which copy is active when a local package and an
 * official package share one name). It starts empty: before this version the two could not both
 * be loaded, and with no row the official copy stays active.
 * Later versions must not edit {@link #applyV19}.
 * Version 20 adds {@code file_stage_settings} (one row: how long staged files live, the per-file
 * limit and the total limit). It starts empty, and an empty table means the defaults apply
 * (1 hour, 50 MiB, 1 GiB). Staged files themselves are not in the database.
 * Later versions must not edit {@link #applyV20}.
 * Version 21 adds {@code identities}, {@code identity_members} and {@code identity_sessions}
 * (accounts of different packages that the user bound to one identity share its cookies). All
 * three start empty and nothing is backfilled: an account without a row in
 * {@code identity_members} keeps its own session in {@code sessions}, as before.
 * Later versions must not edit {@link #applyV21}.
 * Version 22 adds {@code idempotency.api_key_id} (NOT NULL DEFAULT '') and rebuilds the primary
 * key as {@code (origin, conch, account, action, api_key_id, "key")} so idempotency cache entries
 * are isolated per API key. Existing rows receive {@code ''} without conflict and expire naturally
 * under the 24-hour TTL. Later versions must not edit {@link #applyV22}.
 * Version 23 adds {@code auth_bindings}: an account of a package that declares {@code auth.use}
 * points at one account of a {@code driver: auth} package. The table starts empty and nothing is
 * backfilled; packages without {@code auth.use} are unaffected.
 * Later versions must not edit {@link #applyV23}.
 * Version 24 adds {@code reef_keys}, {@code reef_profiles}, {@code reef_connection_state} and
 * {@code official_conch_sources} so Crab can disconnect from Reef or switch across multiple Reef
 * identities/environments while continuing to verify installed official packages offline with their
 * originating Reef public key and restricting sync/reporting to the active Reef key. All four
 * tables start empty and nothing is backfilled by DDL; runtime startup seeds them from any existing
 * bootstrap/config connection. Later versions must not edit {@link #applyV24}.
 * Version 25 adds {@code engine_settings} (single row overriding runtime engine settings such as
 * {@code capability_timeout_seconds}). It runs when its own row is missing and starts empty with no
 * backfill; an empty table means {@code config.yml} values continue to apply. Later versions must
 * not edit {@link #applyV25}.
 * Version 26 adds nullable {@code idempotency.mcp_payload} (ciphertext of the full upstream
 * {@code tools/call} result of a {@code driver: mcp} capability, written only when the HTTP envelope
 * cannot rebuild it). Existing rows keep NULL and are replayed from the envelope as before until
 * they expire; nothing is backfilled. Later versions must not edit {@link #applyV26}.
 * Version 27 adds {@code client_lease} (single row storing Reef-signed client lease metadata and
 * monotonic local clock high-water mark for managed-mode version and offline-grace enforcement;
 * stores no tokens or secrets). It runs when its own row is missing and starts empty with no
 * backfill. Later versions must not edit {@link #applyV27}.
 * Version 2 is applied when its own row is missing, not when {@code MAX(version)} is below 2:
 * a database that already recorded version 3 still receives version 2. Version 2 does not read
 * or create later tables. Crab has been released with versions 1–15. Version 16 is
 * {@code session_login} and is not folded into those steps. Do not edit any released
 * step; add a new version instead. {@code CrabSchemaHistoryTest} upgrades the frozen released
 * schema ({@code schema/crab-v15.sql}) and compares it with a fresh install.
 */
public final class CrabDatabase implements AutoCloseable {
    /**
     * H2's default file trace records statement parameters when a statement fails.
     * Keep it off so a later SQL error cannot persist credential or config values.
     */
    private static final String H2_OPTIONS =
            ";LOCK_TIMEOUT=10000;DB_CLOSE_ON_EXIT=FALSE;TRACE_LEVEL_FILE=0;TRACE_LEVEL_SYSTEM_OUT=0;FILE_LOCK=FILE";

    private static final Logger LOG = Logger.getLogger(CrabDatabase.class.getName());

    private final CrabPaths paths;
    private final JdbcConnectionPool pool;
    private final AtomicBoolean closed = new AtomicBoolean();

    public CrabDatabase(CrabPaths paths) {
        this.paths = paths;
        this.pool = openPool(paths);
        try {
            migrate();
        } catch (RuntimeException ex) {
            pool.dispose();
            if (fileLocked(ex)) {
                throw new DatabaseInUseException();
            }
            throw new DatabaseOpenException(ex);
        }
    }

    private static JdbcConnectionPool openPool(CrabPaths paths) {
        try {
            return JdbcConnectionPool.create(jdbcUrl(paths.databaseFile()), "sa", "");
        } catch (IllegalArgumentException ex) {
            // Semicolon rejection is already a short Chinese message. Do not wrap it.
            throw ex;
        } catch (RuntimeException ex) {
            throw new DatabaseOpenException(ex);
        }
    }

    public DataSource dataSource() {
        return pool;
    }

    @Override
    public void close() {
        if (closed.compareAndSet(false, true)) {
            pool.dispose();
        }
    }

    private void migrate() {
        Db.transaction(pool, connection -> {
            execute(connection, """
                    CREATE TABLE IF NOT EXISTS schema_version (
                        version INT PRIMARY KEY,
                        applied_at TIMESTAMP WITH TIME ZONE NOT NULL
                    )
                    """);
            int current = currentVersion(connection);
            if (current < 1) {
                applyV1(connection);
                insertVersion(connection, 1);
                current = 1;
            }
            // Do not assign current from version 2. A database that already recorded version 3
            // has MAX(version) = 3, and lowering current would make the version-3 branch insert
            // a duplicate schema_version row.
            if (!applied(connection, 2)) {
                applyV2(connection);
                insertVersion(connection, 2);
            }
            if (current < 3) {
                applyV3(connection);
                insertVersion(connection, 3);
            }
            if (current < 4) {
                applyV4(connection);
                insertVersion(connection, 4);
            }
            if (current < 5) {
                if (!hasColumn(connection, "ROLLBACK_QUEUE", "EVENT_ID")) {
                    applyV5(connection);
                } else {
                    completeV5EventIdBackfill(connection);
                }
                insertVersion(connection, 5);
            }
            if (current < 6) {
                applyV6(connection);
                insertVersion(connection, 6);
            }
            if (current < 7) {
                applyV7(connection);
                insertVersion(connection, 7);
            }
            // Version 9 may already be recorded. Do not gate version 8 on MAX(version).
            if (!applied(connection, 8)) {
                applyV8(connection);
                insertVersion(connection, 8);
            }
            if (!applied(connection, 9)) {
                if (!hasColumn(connection, "CALL_LOGS", "SOURCE")) {
                    applyV9(connection);
                }
                insertVersion(connection, 9);
            }
            if (!applied(connection, 10)) {
                if (!hasColumn(connection, "IDEMPOTENCY", "BODY_SHA256")) {
                    applyV10(connection);
                }
                insertVersion(connection, 10);
            }
            if (!applied(connection, 11)) {
                if (!hasColumn(connection, "CALL_LOGS", "CHANNEL")) {
                    applyV11(connection);
                }
                insertVersion(connection, 11);
            }
            // A database that already recorded version 11 still needs this drop. Do not gate it
            // on MAX(version), and do not rewrite the version-3 CREATE TABLE.
            if (!applied(connection, 12)) {
                applyV12(connection);
                insertVersion(connection, 12);
            }
            if (!applied(connection, 13)) {
                applyV13(connection);
                insertVersion(connection, 13);
            }
            // Version 15 may already be recorded. Do not gate version 14 on MAX(version),
            // and do not rewrite this CREATE TABLE from a later migration.
            if (!applied(connection, 14)) {
                applyV14(connection);
                insertVersion(connection, 14);
            }
            // A database that already recorded version 16 still needs this table.
            // Do not gate version 15 on MAX(version), and do not rewrite applyV14.
            if (!applied(connection, 15)) {
                applyV15(connection);
                insertVersion(connection, 15);
            }
            // Version 17 may already be recorded. Do not gate version 16 on MAX(version),
            // and do not rewrite applyV15 or schema/crab-v15.sql. No backfill.
            if (!applied(connection, 16)) {
                applyV16(connection);
                insertVersion(connection, 16);
            }
            // A database that already recorded a later version still needs this table.
            // Do not gate version 17 on MAX(version), and do not rewrite applyV16. No backfill.
            if (!applied(connection, 17)) {
                applyV17(connection);
                insertVersion(connection, 17);
            }
            // Do not gate version 18 on MAX(version), and do not rewrite applyV17. No backfill.
            if (!applied(connection, 18)) {
                applyV18(connection);
                insertVersion(connection, 18);
            }
            // Do not gate version 19 on MAX(version), and do not rewrite applyV18. No backfill.
            if (!applied(connection, 19)) {
                applyV19(connection);
                insertVersion(connection, 19);
            }
            // Do not gate version 20 on MAX(version), and do not rewrite applyV19. No backfill.
            if (!applied(connection, 20)) {
                applyV20(connection);
                insertVersion(connection, 20);
            }
            // Do not gate version 21 on MAX(version), and do not rewrite applyV20. No backfill:
            // the three tables start empty and every account keeps its own session.
            if (!applied(connection, 21)) {
                applyV21(connection);
                insertVersion(connection, 21);
            }
            // Do not gate version 22 on MAX(version), and do not rewrite applyV2/applyV10.
            // Existing rows receive api_key_id = '' without conflict and expire after TTL.
            if (!applied(connection, 22)) {
                applyV22(connection);
                insertVersion(connection, 22);
            }
            // Do not gate version 23 on MAX(version), and do not rewrite applyV21/applyV22. No backfill.
            if (!applied(connection, 23)) {
                applyV23(connection);
                insertVersion(connection, 23);
            }
            // Do not gate version 24 on MAX(version), and do not rewrite applyV23. No backfill.
            if (!applied(connection, 24)) {
                applyV24(connection);
                insertVersion(connection, 24);
            }
            // Do not gate version 25 on MAX(version), and do not rewrite applyV24. No backfill.
            if (!applied(connection, 25)) {
                applyV25(connection);
                insertVersion(connection, 25);
            }
            // Do not gate version 26 on MAX(version), and do not rewrite applyV25. No backfill.
            if (!applied(connection, 26)) {
                applyV26(connection);
                insertVersion(connection, 26);
            }
            // Do not gate version 27 on MAX(version), and do not rewrite applyV26. No backfill.
            if (!applied(connection, 27)) {
                applyV27(connection);
                insertVersion(connection, 27);
            }
            return null;
        });
    }

    /**
     * H2 file lock error 90020. The message is only a fallback so a wrapped exception still
     * becomes {@link DatabaseInUseException} instead of a stack trace that quotes SQL.
     */
    static boolean fileLocked(Throwable failure) {
        Throwable current = failure;
        while (current != null) {
            if (current instanceof SQLException sql) {
                if (sql.getErrorCode() == 90020) {
                    return true;
                }
                String message = sql.getMessage();
                if (message != null && message.toLowerCase(Locale.ROOT).contains("already in use")) {
                    return true;
                }
            }
            current = current.getCause();
        }
        return false;
    }

    private static void applyV1(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS accounts (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    is_default BOOLEAN NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, account)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS credentials (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    field VARCHAR(256) NOT NULL,
                    ciphertext BLOB NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, account, field)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS conch_config (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    "key" VARCHAR(256) NOT NULL,
                    "value" CLOB NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, "key")
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS api_keys (
                    id VARCHAR(64) NOT NULL PRIMARY KEY,
                    name VARCHAR(256) NOT NULL,
                    prefix VARCHAR(16) NOT NULL,
                    hash VARCHAR(64) NOT NULL,
                    scope_json CLOB NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    revoked_at TIMESTAMP WITH TIME ZONE,
                    last_used_at TIMESTAMP WITH TIME ZONE,
                    CONSTRAINT api_keys_hash_unique UNIQUE (hash)
                )
                """);
        execute(connection, "CREATE INDEX IF NOT EXISTS api_keys_prefix_idx ON api_keys (prefix)");
        execute(connection, """
                CREATE TABLE IF NOT EXISTS config_audit (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    at TIMESTAMP WITH TIME ZONE NOT NULL,
                    actor VARCHAR(256) NOT NULL,
                    kind VARCHAR(64) NOT NULL,
                    target VARCHAR(512) NOT NULL,
                    detail CLOB NOT NULL
                )
                """);
    }

    private static void applyV2(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS call_logs (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    trace_id VARCHAR(64) NOT NULL,
                    at TIMESTAMP WITH TIME ZONE NOT NULL,
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    action VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    conch_version VARCHAR(64),
                    success BOOLEAN NOT NULL,
                    error_code VARCHAR(64),
                    error_message VARCHAR(500),
                    duration_ms BIGINT NOT NULL,
                    api_key_id VARCHAR(64)
                )
                """);
        execute(connection, "CREATE INDEX IF NOT EXISTS call_logs_at_idx ON call_logs (at)");
        execute(connection, "CREATE INDEX IF NOT EXISTS call_logs_trace_idx ON call_logs (trace_id)");
        execute(connection, """
                CREATE TABLE IF NOT EXISTS step_logs (
                    call_id BIGINT NOT NULL,
                    idx INT NOT NULL,
                    type VARCHAR(32),
                    duration_ms BIGINT NOT NULL,
                    method VARCHAR(16),
                    path VARCHAR(2048),
                    status INT,
                    extract_count INT,
                    PRIMARY KEY (call_id, idx),
                    CONSTRAINT step_logs_call_fk FOREIGN KEY (call_id) REFERENCES call_logs (id) ON DELETE CASCADE
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS idempotency (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    action VARCHAR(256) NOT NULL,
                    "key" VARCHAR(128) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    response_json BLOB NOT NULL,
                    PRIMARY KEY (origin, conch, account, action, "key")
                )
                """);
        execute(connection, "CREATE INDEX IF NOT EXISTS idempotency_created_idx ON idempotency (created_at)");
        execute(connection, """
                CREATE TABLE IF NOT EXISTS sessions (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    ciphertext BLOB NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, account)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS capability_switches (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    action VARCHAR(256) NOT NULL,
                    disabled BOOLEAN NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, action)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS debug_state (
                    id INT PRIMARY KEY,
                    enabled BOOLEAN NOT NULL,
                    expires_at TIMESTAMP WITH TIME ZONE
                )
                """);
    }

    private static void applyV3(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS version_success (
                    conch VARCHAR(256) NOT NULL,
                    version VARCHAR(64) NOT NULL,
                    last_success_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (conch, version)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS pinned_rollbacks (
                    conch VARCHAR(256) NOT NULL PRIMARY KEY,
                    bad_version VARCHAR(64) NOT NULL,
                    rolled_back_to VARCHAR(64) NOT NULL,
                    at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS mismatch_streak (
                    conch VARCHAR(256) NOT NULL PRIMARY KEY,
                    version VARCHAR(64) NOT NULL,
                    streak INT NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS conch_previous (
                    conch VARCHAR(256) NOT NULL PRIMARY KEY,
                    version VARCHAR(64) NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS installed_versions (
                    conch VARCHAR(256) NOT NULL,
                    version VARCHAR(64) NOT NULL,
                    installed_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (conch, version)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS sync_state (
                    name VARCHAR(64) NOT NULL PRIMARY KEY,
                    "value" VARCHAR(512) NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS report_queue (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    trace_id VARCHAR(128) NOT NULL,
                    at TIMESTAMP WITH TIME ZONE NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    version VARCHAR(64) NOT NULL,
                    action VARCHAR(256) NOT NULL,
                    error_code VARCHAR(64) NOT NULL,
                    step_index INT,
                    step_type VARCHAR(64),
                    duration_millis BIGINT NOT NULL
                )
                """);
        execute(connection, "CREATE INDEX IF NOT EXISTS report_queue_at_idx ON report_queue (at, id)");
        execute(connection, """
                CREATE TABLE IF NOT EXISTS rollback_queue (
                    id BIGINT GENERATED BY DEFAULT AS IDENTITY PRIMARY KEY,
                    at TIMESTAMP WITH TIME ZONE NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    from_version VARCHAR(64) NOT NULL,
                    to_version VARCHAR(64) NOT NULL,
                    reason VARCHAR(1024) NOT NULL
                )
                """);
        execute(connection, "CREATE INDEX IF NOT EXISTS rollback_queue_at_idx ON rollback_queue (at, id)");
        execute(connection, """
                CREATE TABLE IF NOT EXISTS hourly_counts (
                    "hour" TIMESTAMP WITH TIME ZONE NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    version VARCHAR(64) NOT NULL,
                    action VARCHAR(256) NOT NULL,
                    success_count BIGINT NOT NULL,
                    failure_count_by_code CLOB NOT NULL,
                    sum_ms BIGINT NOT NULL,
                    latency_buckets CLOB NOT NULL,
                    sent_total BIGINT,
                    sent_codes CLOB,
                    sent_sum_ms BIGINT,
                    sent_buckets CLOB,
                    PRIMARY KEY ("hour", conch, version, action)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS report_meta (
                    name VARCHAR(64) NOT NULL PRIMARY KEY,
                    amount BIGINT NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS pending_credential_deletes (
                    conch VARCHAR(256) NOT NULL,
                    field VARCHAR(256) NOT NULL,
                    PRIMARY KEY (conch, field)
                )
                """);
    }

    private static void applyV4(Connection connection) throws SQLException {
        execute(connection, """
                ALTER TABLE sync_state ALTER COLUMN "value" SET DATA TYPE CLOB
                """);
    }

    private static void applyV5(Connection connection) throws SQLException {
        execute(connection, "ALTER TABLE rollback_queue ADD COLUMN event_id VARCHAR(64)");
        List<Long> missing = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT id FROM rollback_queue WHERE event_id IS NULL");
             ResultSet resultSet = select.executeQuery()) {
            while (resultSet.next()) {
                missing.add(resultSet.getLong(1));
            }
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE rollback_queue SET event_id = ? WHERE id = ?")) {
            for (Long id : missing) {
                update.setString(1, UUID.randomUUID().toString());
                update.setLong(2, id);
                update.executeUpdate();
            }
        }
        execute(connection, "ALTER TABLE rollback_queue ALTER COLUMN event_id SET NOT NULL");
    }

    private static void applyV6(Connection connection) throws SQLException {
        execute(connection, "CREATE INDEX IF NOT EXISTS config_audit_at_idx ON config_audit (at, id)");
    }

    private static void applyV7(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS disabled_conches (
                    conch VARCHAR(256) NOT NULL PRIMARY KEY,
                    version VARCHAR(64),
                    disabled_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
    }

    /**
     * {@code subscribed_at} is {@code TIMESTAMP WITH TIME ZONE} so {@link Db#setInstant} matches
     * every other Crab instant column. The upgrade inserts a row only for a legal conch name whose
     * {@code current} file is a readable regular file. A later startup does not scan again.
     */
    private void applyV8(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS subscriptions (
                    conch VARCHAR(128) PRIMARY KEY,
                    subscribed_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    actor VARCHAR(128) NOT NULL
                )
                """);
        seedSubscriptions(connection);
    }

    private void seedSubscriptions(Connection connection) throws SQLException {
        Path root = paths.root().resolve("conches");
        if (!Files.isDirectory(root)) {
            return;
        }
        List<Path> children;
        try (Stream<Path> listed = Files.list(root)) {
            children = listed.toList();
        } catch (IOException ex) {
            SQLException failure = new SQLException("cannot list installed conches");
            failure.initCause(ex);
            throw failure;
        }
        for (Path child : children) {
            if (Files.isSymbolicLink(child) || !Files.isDirectory(child)) {
                continue;
            }
            String name = child.getFileName().toString();
            if (!ConchValidator.isConchName(name)) {
                continue;
            }
            Path current = child.resolve("current");
            if (Files.isSymbolicLink(current) || !Files.isRegularFile(current)) {
                continue;
            }
            String version;
            try {
                version = Files.readString(current, StandardCharsets.UTF_8).trim();
            } catch (IOException ex) {
                LOG.warning("subscription seed skipped unreadable current conch=" + name);
                continue;
            }
            if (!pointerSegment(version) || subscribed(connection, name)) {
                continue;
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO subscriptions (conch, subscribed_at, actor) VALUES (?, ?, ?)
                    """)) {
                insert.setString(1, name);
                Db.setInstant(insert, 2, Instant.now());
                insert.setString(3, "migration");
                insert.executeUpdate();
            }
        }
    }

    private static boolean subscribed(Connection connection, String conch) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM subscriptions WHERE conch = ?")) {
            statement.setString(1, conch);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    /** Same segment rules as {@code ConchFiles.safeSegment}. Kept here so store does not import sync. */
    private static boolean pointerSegment(String value) {
        if (value == null || value.isEmpty() || value.length() > 128) {
            return false;
        }
        if (".".equals(value) || "..".equals(value)) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    private static void applyV9(Connection connection) throws SQLException {
        execute(connection, """
                ALTER TABLE call_logs ADD COLUMN source VARCHAR(16) NOT NULL DEFAULT 'REEF'
                """);
    }

    private static void applyV10(Connection connection) throws SQLException {
        execute(connection, "ALTER TABLE idempotency ADD COLUMN body_sha256 VARCHAR(64)");
    }

    private static void applyV11(Connection connection) throws SQLException {
        execute(connection, """
                ALTER TABLE call_logs ADD COLUMN channel VARCHAR(16) NOT NULL DEFAULT 'HTTP'
                """);
    }

    private static void applyV12(Connection connection) throws SQLException {
        execute(connection, "DROP TABLE IF EXISTS pinned_rollbacks");
    }

    private static void applyV13(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS report_settings (
                    id INT PRIMARY KEY,
                    enabled BOOLEAN NOT NULL,
                    interval_seconds INT NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
    }

    private static void applyV14(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS console_password (
                    id INT PRIMARY KEY,
                    salt BLOB NOT NULL,
                    hash BLOB NOT NULL,
                    iterations INT NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS console_login_failures (
                    failed_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
    }

    private static void applyV15(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS dev_traces (
                    trace_id VARCHAR(64) NOT NULL PRIMARY KEY,
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    action VARCHAR(256) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    expires_at TIMESTAMP WITH TIME ZONE,
                    body CLOB NOT NULL
                )
                """);
        execute(connection, "CREATE INDEX IF NOT EXISTS dev_traces_expires_idx ON dev_traces (expires_at)");
    }

    private static void applyV16(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS session_login (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    ciphertext BLOB NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, account)
                )
                """);
    }

    private static void applyV20(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS file_stage_settings (
                    id INT NOT NULL,
                    ttl_seconds INT NOT NULL,
                    max_file_bytes BIGINT NOT NULL,
                    max_total_bytes BIGINT NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (id)
                )
                """);
    }

    /**
     * 身份：使用者把不同规则包的账号绑到一起，共用一份 Cookie 和一把锁。
     * {@code identity_members} 一个账号最多一行；同一个身份下一个包最多一个账号。
     * {@code identity_sessions} 是这个身份的 Cookie，加密方式和 {@code sessions} 相同。
     */
    private static void applyV21(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS identities (
                    id VARCHAR(64) NOT NULL,
                    name VARCHAR(128) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (id)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS identity_members (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    identity_id VARCHAR(64) NOT NULL,
                    bound_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, account),
                    CONSTRAINT identity_members_one_per_conch UNIQUE (identity_id, origin, conch)
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS identity_sessions (
                    identity_id VARCHAR(64) NOT NULL,
                    ciphertext BLOB NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (identity_id)
                )
                """);
    }

    /**
     * 授权器绑定：业务包（{@code auth.use}）的一个账号指向授权器的一个账号。
     * {@code bound_base_url} 是绑定时使用者确认过的地址，生效地址变了绑定就不再有效。
     * 授权器的 Cookie 和登录变量仍存在 {@code sessions}、{@code session_login} 里授权器账号那一行。
     */
    private static void applyV23(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS auth_bindings (
                    origin VARCHAR(16) NOT NULL,
                    conch VARCHAR(256) NOT NULL,
                    account VARCHAR(64) NOT NULL,
                    auth_origin VARCHAR(16) NOT NULL,
                    auth_conch VARCHAR(256) NOT NULL,
                    auth_account VARCHAR(64) NOT NULL,
                    bound_base_url VARCHAR(2048) NOT NULL,
                    bound_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (origin, conch, account)
                )
                """);
        execute(connection, """
                CREATE INDEX IF NOT EXISTS auth_bindings_target
                ON auth_bindings (auth_origin, auth_conch, auth_account)
                """);
    }

    /**
     * 多 Reef 连接档案、已信任公钥与正式包来源指纹：支持断开连接、在多个身份/Reef 之间切换，
     * 同时让已安装的正式包在离线或切去其他 Reef 后仍按各自来源公钥验签运行，并严格按签名匹配同步与上报。
     * 四张表在迁移时都从空开始，运行时启动阶段再按已有引导文件或配置自动登记。
     */
    private static void applyV24(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS reef_keys (
                    fingerprint VARCHAR(64) PRIMARY KEY,
                    public_key_pem CLOB NOT NULL,
                    last_url VARCHAR(2048),
                    last_label VARCHAR(128),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS reef_profiles (
                    id VARCHAR(64) PRIMARY KEY,
                    name VARCHAR(128) NOT NULL,
                    url VARCHAR(2048) NOT NULL,
                    token_ciphertext VARBINARY(4096) NOT NULL,
                    token_prefix VARCHAR(32),
                    owner VARCHAR(128),
                    token_name VARCHAR(128),
                    public_key_fp VARCHAR(64) NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    last_connected_at TIMESTAMP WITH TIME ZONE
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS reef_connection_state (
                    id INT PRIMARY KEY,
                    mode VARCHAR(16) NOT NULL,
                    active_profile_id VARCHAR(64),
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
        execute(connection, """
                CREATE TABLE IF NOT EXISTS official_conch_sources (
                    conch VARCHAR(256) PRIMARY KEY,
                    public_key_fp VARCHAR(64) NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
    }

    /**
     * 运行时引擎参数覆盖（单行，目前保存 {@code capability_timeout_seconds}）。
     * 迁移时不回填任何记录；表为空或列为 NULL 时继续沿用 {@code config.yml} 中的默认值。
     */
    private static void applyV25(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS engine_settings (
                    id INT PRIMARY KEY,
                    capability_timeout_seconds INT,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
    }

    /**
     * {@code driver: mcp} 的幂等回放：给 {@code idempotency} 增加可空的 {@code mcp_payload}，
     * 存上游 {@code tools/call} 的完整结果（密文）。存量行是 NULL、不回填，回放时仍按 HTTP 信封还原，
     * 按原 TTL 过期。
     */
    private static void applyV26(Connection connection) throws SQLException {
        execute(connection, "ALTER TABLE idempotency ADD COLUMN IF NOT EXISTS mcp_payload BLOB");
    }

    /**
     * 受控模式客户端租约与单调时钟高水位（单行 {@code id = 1}）。
     * 不存令牌或任何秘密；迁移从空开始，不回填存量行。
     */
    private static void applyV27(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS client_lease (
                    id                   INT PRIMARY KEY,
                    reef_key_fp          VARCHAR(128),
                    reef_url             VARCHAR(512),
                    min_crab_version     VARCHAR(64),
                    latest_crab_version  VARCHAR(64),
                    download_url         VARCHAR(512),
                    offline_grace_hours  INT NOT NULL,
                    issued_at            TIMESTAMP WITH TIME ZONE,
                    expires_at           TIMESTAMP WITH TIME ZONE,
                    max_seen_local_at    TIMESTAMP WITH TIME ZONE NOT NULL,
                    revoked_at           TIMESTAMP WITH TIME ZONE,
                    verified_at          TIMESTAMP WITH TIME ZONE,
                    updated_at           TIMESTAMP WITH TIME ZONE NOT NULL
                )
                """);
    }

    /**
     * 幂等缓存按 API Key 隔离：给 {@code idempotency} 增加 {@code api_key_id} 并纳入联合主键。
     * 已有行得到空字符串 {@code ''}，互不冲突，按原 24 小时 TTL 自然过期。
     * 每一步都按当前表结构幂等执行，避免 H2 DDL 自动提交后进程中途中断导致重启升级失败。
     */
    private static void applyV22(Connection connection) throws SQLException {
        execute(connection, "ALTER TABLE idempotency ADD COLUMN IF NOT EXISTS api_key_id VARCHAR(64) NOT NULL DEFAULT ''");
        List<String> pkColumns = primaryKeyColumns(connection, "IDEMPOTENCY");
        if (pkColumns.equals(List.of("ORIGIN", "CONCH", "ACCOUNT", "ACTION", "API_KEY_ID", "key"))) {
            return;
        }
        if (!pkColumns.isEmpty()) {
            execute(connection, "ALTER TABLE idempotency DROP PRIMARY KEY");
        }
        execute(connection, """
                ALTER TABLE idempotency ADD PRIMARY KEY (origin, conch, account, action, api_key_id, "key")
                """);
    }

    private static boolean hasColumn(Connection connection, String tableName, String columnName) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT 1
                FROM INFORMATION_SCHEMA.COLUMNS
                WHERE TABLE_SCHEMA = 'PUBLIC'
                  AND TABLE_NAME = ?
                  AND COLUMN_NAME = ?
                """)) {
            statement.setString(1, tableName.toUpperCase(Locale.ROOT));
            statement.setString(2, columnName.toUpperCase(Locale.ROOT));
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static void completeV5EventIdBackfill(Connection connection) throws SQLException {
        List<Long> missing = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT id FROM rollback_queue WHERE event_id IS NULL");
             ResultSet resultSet = select.executeQuery()) {
            while (resultSet.next()) {
                missing.add(resultSet.getLong(1));
            }
        }
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE rollback_queue SET event_id = ? WHERE id = ?")) {
            for (Long id : missing) {
                update.setString(1, UUID.randomUUID().toString());
                update.setLong(2, id);
                update.executeUpdate();
            }
        }
        execute(connection, "ALTER TABLE rollback_queue ALTER COLUMN event_id SET NOT NULL");
    }

    private static List<String> primaryKeyColumns(Connection connection, String tableName) throws SQLException {
        List<String> columns = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT k.COLUMN_NAME
                FROM INFORMATION_SCHEMA.TABLE_CONSTRAINTS c
                JOIN INFORMATION_SCHEMA.KEY_COLUMN_USAGE k
                  ON k.CONSTRAINT_SCHEMA = c.CONSTRAINT_SCHEMA
                 AND k.CONSTRAINT_NAME = c.CONSTRAINT_NAME
                WHERE c.TABLE_SCHEMA = 'PUBLIC'
                  AND c.TABLE_NAME = ?
                  AND c.CONSTRAINT_TYPE = 'PRIMARY KEY'
                ORDER BY k.ORDINAL_POSITION
                """)) {
            statement.setString(1, tableName);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    columns.add(rows.getString(1));
                }
            }
        }
        return columns;
    }

    private static void applyV19(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS conch_active_origin (
                    conch VARCHAR(256) NOT NULL,
                    origin VARCHAR(16) NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (conch)
                )
                """);
    }

    private static void applyV18(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS conch_switches (
                    conch VARCHAR(256) NOT NULL,
                    disabled BOOLEAN NOT NULL,
                    updated_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    PRIMARY KEY (conch)
                )
                """);
    }

    private static void applyV17(Connection connection) throws SQLException {
        execute(connection, """
                CREATE TABLE IF NOT EXISTS tls_trusted_hosts (
                    host VARCHAR(253) NOT NULL,
                    port INT NOT NULL,
                    sha256 VARCHAR(64) NOT NULL,
                    subject CLOB NOT NULL,
                    issuer CLOB NOT NULL,
                    not_after TIMESTAMP WITH TIME ZONE NOT NULL,
                    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
                    created_by VARCHAR(32) NOT NULL,
                    PRIMARY KEY (host, port)
                )
                """);
    }

    private static boolean applied(Connection connection, int version) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT 1 FROM schema_version WHERE version = ?")) {
            statement.setInt(1, version);
            try (ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next();
            }
        }
    }

    private static int currentVersion(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery("SELECT COALESCE(MAX(version), 0) FROM schema_version")) {
            resultSet.next();
            return resultSet.getInt(1);
        }
    }

    private static void insertVersion(Connection connection, int version) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(
                "INSERT INTO schema_version (version, applied_at) VALUES (?, ?)")) {
            statement.setInt(1, version);
            Db.setInstant(statement, 2, Instant.now());
            statement.executeUpdate();
        }
    }

    private static void execute(Connection connection, String sql) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String jdbcUrl(Path databaseFile) {
        return jdbcUrl(databaseFile.toAbsolutePath().normalize().toString());
    }

    /**
     * H2 file URL for an absolute path string. Separators are {@code /}.
     * A Windows drive ({@code C:/...}) must not gain a leading slash:
     * {@code jdbc:h2:file:/C:/...} is not a drive path. Unix absolute paths and
     * UNC paths already start with {@code /} and stay that way.
     * H2 treats the first {@code ;} as the end of the database name, so a path
     * that contains one is rejected before the driver is called.
     */
    static String jdbcUrl(String absolutePath) {
        String path = absolutePath.replace('\\', '/');
        if (path.indexOf(';') >= 0) {
            throw new IllegalArgumentException("数据目录路径含有分号，无法打开本地数据库。");
        }
        return "jdbc:h2:file:" + path + H2_OPTIONS;
    }
}
