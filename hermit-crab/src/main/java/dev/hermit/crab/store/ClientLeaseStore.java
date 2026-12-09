package dev.hermit.crab.store;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

import javax.sql.DataSource;

/**
 * 单行持久化客户端租约与本机单调时钟高水位（表 {@code client_lease}，{@code id = 1}）。
 * 绝不保存 Reef 令牌明文或其它秘密，满足 {@code TextColumnScanner} 审计约束。
 */
public final class ClientLeaseStore {

    public record StoredLease(
            String reefKeyFp,
            String reefUrl,
            String minCrabVersion,
            String latestCrabVersion,
            String downloadUrl,
            int offlineGraceHours,
            Instant issuedAt,
            Instant expiresAt,
            Instant maxSeenLocalAt,
            Instant revokedAt,
            Instant verifiedAt,
            Instant updatedAt
    ) {
        public StoredLease {
            Objects.requireNonNull(maxSeenLocalAt, "maxSeenLocalAt");
            Objects.requireNonNull(updatedAt, "updatedAt");
        }
    }

    private final DataSource dataSource;

    public ClientLeaseStore(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
    }

    public Optional<StoredLease> read() {
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT reef_key_fp, reef_url, min_crab_version, latest_crab_version, download_url,
                           offline_grace_hours, issued_at, expires_at, max_seen_local_at,
                           revoked_at, verified_at, updated_at
                    FROM client_lease
                    WHERE id = 1
                    """);
                 ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                return Optional.of(new StoredLease(
                        rs.getString("reef_key_fp"),
                        rs.getString("reef_url"),
                        rs.getString("min_crab_version"),
                        rs.getString("latest_crab_version"),
                        rs.getString("download_url"),
                        rs.getInt("offline_grace_hours"),
                        Db.instant(rs, "issued_at"),
                        Db.instant(rs, "expires_at"),
                        Db.instant(rs, "max_seen_local_at"),
                        Db.instant(rs, "revoked_at"),
                        Db.instant(rs, "verified_at"),
                        Db.instant(rs, "updated_at")));
            }
        });
    }

    public void save(StoredLease lease) {
        Objects.requireNonNull(lease, "lease");
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE client_lease
                    SET reef_key_fp = ?,
                        reef_url = ?,
                        min_crab_version = ?,
                        latest_crab_version = ?,
                        download_url = ?,
                        offline_grace_hours = ?,
                        issued_at = ?,
                        expires_at = ?,
                        max_seen_local_at = ?,
                        revoked_at = ?,
                        verified_at = ?,
                        updated_at = ?
                    WHERE id = 1
                    """)) {
                bind(update, lease, 1);
                if (update.executeUpdate() == 1) {
                    return null;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO client_lease (
                        id, reef_key_fp, reef_url, min_crab_version, latest_crab_version, download_url,
                        offline_grace_hours, issued_at, expires_at, max_seen_local_at,
                        revoked_at, verified_at, updated_at
                    ) VALUES (1, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                bind(insert, lease, 1);
                insert.executeUpdate();
            }
            return null;
        });
    }

    /** 仅单调向前推进 {@code max_seen_local_at}，若无租约行或时间未前进则不写库。 */
    public void advanceMaxSeenLocalAt(Instant observedAt, Instant now) {
        Objects.requireNonNull(observedAt, "observedAt");
        Objects.requireNonNull(now, "now");
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE client_lease
                    SET max_seen_local_at = ?, updated_at = ?
                    WHERE id = 1 AND max_seen_local_at < ?
                    """)) {
                Db.setInstant(update, 1, observedAt);
                Db.setInstant(update, 2, now);
                Db.setInstant(update, 3, observedAt);
                update.executeUpdate();
            }
            return null;
        });
    }

    private static void bind(PreparedStatement ps, StoredLease lease, int start) throws SQLException {
        int i = start;
        setNullableString(ps, i++, truncate(lease.reefKeyFp(), 128));
        setNullableString(ps, i++, truncate(lease.reefUrl(), 512));
        setNullableString(ps, i++, truncate(lease.minCrabVersion(), 64));
        setNullableString(ps, i++, truncate(lease.latestCrabVersion(), 64));
        setNullableString(ps, i++, truncate(lease.downloadUrl(), 512));
        ps.setInt(i++, lease.offlineGraceHours());
        setNullableInstant(ps, i++, lease.issuedAt());
        setNullableInstant(ps, i++, lease.expiresAt());
        Db.setInstant(ps, i++, lease.maxSeenLocalAt());
        setNullableInstant(ps, i++, lease.revokedAt());
        setNullableInstant(ps, i++, lease.verifiedAt());
        Db.setInstant(ps, i, lease.updatedAt());
    }

    private static void setNullableString(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static void setNullableInstant(PreparedStatement ps, int index, Instant value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.TIMESTAMP_WITH_TIMEZONE);
        } else {
            Db.setInstant(ps, index, value);
        }
    }

    private static String truncate(String value, int max) {
        if (value == null) {
            return null;
        }
        return value.length() <= max ? value : value.substring(0, max);
    }
}
