package dev.hermit.crab.store;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Optional;

import javax.sql.DataSource;

/**
 * Schema-25 单行运行参数覆盖表（{@code engine_settings}）。
 * 没有记录或对应列为 {@code NULL} 时，继续沿用 {@code config.yml} 中的配置值。
 */
public final class EngineSettingsStore {
    public static final int MIN_CAPABILITY_TIMEOUT_SECONDS = 1;
    public static final int MAX_CAPABILITY_TIMEOUT_SECONDS = 3600;
    public static final String TIMEOUT_RANGE_MESSAGE =
            "单个能力超时上限需在 " + MIN_CAPABILITY_TIMEOUT_SECONDS + " 到 " + MAX_CAPABILITY_TIMEOUT_SECONDS + " 秒之间。";

    private static final int ROW_ID = 1;

    public record Saved(Integer capabilityTimeoutSeconds, Instant updatedAt) {
    }

    private final DataSource dataSource;

    public EngineSettingsStore(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public static int requireCapabilityTimeoutSeconds(int seconds) {
        if (seconds < MIN_CAPABILITY_TIMEOUT_SECONDS || seconds > MAX_CAPABILITY_TIMEOUT_SECONDS) {
            throw new IllegalArgumentException(TIMEOUT_RANGE_MESSAGE);
        }
        return seconds;
    }

    public Optional<Saved> read() {
        return Db.transaction(dataSource, this::read);
    }

    public void writeCapabilityTimeout(int seconds, Instant updatedAt) {
        requireCapabilityTimeoutSeconds(seconds);
        if (updatedAt == null) {
            throw new IllegalArgumentException("updatedAt is required");
        }
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE engine_settings SET capability_timeout_seconds = ?, updated_at = ? WHERE id = ?
                    """)) {
                update.setInt(1, seconds);
                Db.setInstant(update, 2, updatedAt);
                update.setInt(3, ROW_ID);
                if (update.executeUpdate() == 1) {
                    return null;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO engine_settings (id, capability_timeout_seconds, updated_at) VALUES (?, ?, ?)
                    """)) {
                insert.setInt(1, ROW_ID);
                insert.setInt(2, seconds);
                Db.setInstant(insert, 3, updatedAt);
                insert.executeUpdate();
            }
            return null;
        });
    }

    /** 恢复为 config.yml 默认值：删除覆盖行（若后续扩展多列可改为置空后按全空清理）。 */
    public void clearCapabilityTimeout() {
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM engine_settings WHERE id = ?")) {
                statement.setInt(1, ROW_ID);
                statement.executeUpdate();
            }
            return null;
        });
    }

    private Optional<Saved> read(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT capability_timeout_seconds, updated_at FROM engine_settings WHERE id = ?
                """)) {
            statement.setInt(1, ROW_ID);
            try (ResultSet resultSet = statement.executeQuery()) {
                if (!resultSet.next()) {
                    return Optional.empty();
                }
                int raw = resultSet.getInt("capability_timeout_seconds");
                Integer timeout = resultSet.wasNull() ? null : raw;
                if (timeout != null && (timeout < MIN_CAPABILITY_TIMEOUT_SECONDS || timeout > MAX_CAPABILITY_TIMEOUT_SECONDS)) {
                    // 库里的值超出允许范围时退回 config.yml，避免影响 Crab 启动。
                    return Optional.empty();
                }
                if (timeout == null) {
                    return Optional.empty();
                }
                return Optional.of(new Saved(timeout, Db.instant(resultSet, "updated_at")));
            }
        }
    }
}
