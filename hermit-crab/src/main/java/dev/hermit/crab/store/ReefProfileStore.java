package dev.hermit.crab.store;

import java.net.URI;
import java.security.PublicKey;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import javax.sql.DataSource;

import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.crab.secure.CredentialCipher;
import dev.hermit.crab.secure.CredentialDecryptException;

/**
 * 持久化本机已信任的 Reef 公钥、加密保存的多套 Reef 连接档案、显式连接状态与正式包来源指纹。
 * 令牌明文仅在内存中短暂解密并登记进 {@code KnownSecrets}，绝不返回给控制台或写入日志。
 */
public final class ReefProfileStore {
    public static final int MAX_PROFILES = 20;
    public static final int MAX_NAME_LENGTH = 64;
    private static final String AAD_CONCH = "_reef_profile";
    private static final String AAD_FIELD = "token";

    public enum Mode {
        PROFILE,
        CONFIG,
        DISCONNECTED
    }

    public record KeyEntry(
            String fingerprint,
            String publicKeyPem,
            PublicKey publicKey,
            String lastUrl,
            String lastLabel,
            Instant updatedAt
    ) {
        public String displayLabel() {
            if (lastLabel != null && !lastLabel.isBlank()) {
                return lastLabel;
            }
            if (lastUrl != null && !lastUrl.isBlank()) {
                return lastUrl;
            }
            return fingerprint.length() > 12 ? fingerprint.substring(0, 12) + "…" : fingerprint;
        }
    }

    public record Profile(
            String id,
            String name,
            String url,
            String tokenPrefix,
            String owner,
            String tokenName,
            String publicKeyFingerprint,
            boolean unreadable,
            Instant createdAt,
            Instant updatedAt,
            Instant lastConnectedAt
    ) {
    }

    public record ConnectionState(Mode mode, String activeProfileId, Instant updatedAt) {
    }

    private final DataSource dataSource;
    private final CredentialCipher cipher;

    public ReefProfileStore(DataSource dataSource, CredentialCipher cipher) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.cipher = Objects.requireNonNull(cipher, "cipher");
    }

    /** True when any saved Reef profile holds a token ciphertext. Used before generating a missing master key. */
    public static boolean hasCiphertext(DataSource dataSource) {
        Objects.requireNonNull(dataSource, "dataSource");
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT COUNT(*) FROM reef_profiles WHERE token_ciphertext IS NOT NULL");
                 ResultSet resultSet = statement.executeQuery()) {
                return resultSet.next() && resultSet.getInt(1) > 0;
            }
        });
    }

    public static String normalizeName(String raw) {
        if (raw == null) {
            throw new IllegalArgumentException("连接名称不能为空");
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("连接名称不能为空");
        }
        if (trimmed.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("连接名称不能超过 " + MAX_NAME_LENGTH + " 个字符");
        }
        for (int i = 0; i < trimmed.length(); i++) {
            if (Character.isISOControl(trimmed.charAt(i))) {
                throw new IllegalArgumentException("连接名称不能包含控制字符");
            }
        }
        return trimmed;
    }

    public static String defaultName(String url, String owner, String tokenName) {
        String host = hostOf(url);
        if (tokenName != null && !tokenName.isBlank()) {
            return truncate(tokenName.trim(), MAX_NAME_LENGTH);
        }
        if (owner != null && !owner.isBlank()) {
            String base = host.isEmpty() ? owner.trim() : host + " · " + owner.trim();
            return truncate(base, MAX_NAME_LENGTH);
        }
        return truncate(host.isEmpty() ? (url == null ? "Reef" : url.trim()) : host, MAX_NAME_LENGTH);
    }

    public void upsertKey(String fingerprint, String publicKeyPem, String lastUrl, String lastLabel, Instant at) {
        Objects.requireNonNull(fingerprint, "fingerprint");
        Objects.requireNonNull(publicKeyPem, "publicKeyPem");
        Objects.requireNonNull(at, "at");
        Db.transaction(dataSource, connection -> {
            String label = lastLabel == null || lastLabel.isBlank() ? null : truncate(lastLabel.trim(), 128);
            String url = lastUrl == null || lastUrl.isBlank() ? null : lastUrl.trim();
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE reef_keys
                    SET public_key_pem = ?,
                        last_url = COALESCE(?, last_url),
                        last_label = COALESCE(?, last_label),
                        updated_at = ?
                    WHERE fingerprint = ?
                    """)) {
                update.setString(1, publicKeyPem);
                setNullableString(update, 2, url);
                setNullableString(update, 3, label);
                Db.setInstant(update, 4, at);
                update.setString(5, fingerprint);
                if (update.executeUpdate() == 1) {
                    return null;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO reef_keys (fingerprint, public_key_pem, last_url, last_label, updated_at)
                    VALUES (?, ?, ?, ?, ?)
                    """)) {
                insert.setString(1, fingerprint);
                insert.setString(2, publicKeyPem);
                setNullableString(insert, 3, url);
                setNullableString(insert, 4, label);
                Db.setInstant(insert, 5, at);
                insert.executeUpdate();
            }
            return null;
        });
    }

    public Optional<KeyEntry> findKey(String fingerprint) {
        if (fingerprint == null || fingerprint.isBlank()) {
            return Optional.empty();
        }
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT fingerprint, public_key_pem, last_url, last_label, updated_at
                    FROM reef_keys
                    WHERE fingerprint = ?
                    """)) {
                statement.setString(1, fingerprint);
                try (ResultSet rs = statement.executeQuery()) {
                    if (!rs.next()) {
                        return Optional.empty();
                    }
                    String pem = rs.getString("public_key_pem");
                    PublicKey key = Ed25519Keys.readPublicPem(pem);
                    return Optional.of(new KeyEntry(
                            rs.getString("fingerprint"),
                            pem,
                            key,
                            rs.getString("last_url"),
                            rs.getString("last_label"),
                            Db.instant(rs, "updated_at")));
                }
            }
        });
    }

    public void pruneOrphanKeys(Set<String> keepFingerprints) {
        Db.transaction(dataSource, connection -> {
            List<String> all = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("SELECT fingerprint FROM reef_keys");
                 ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    all.add(rs.getString(1));
                }
            }
            for (String fp : all) {
                if (keepFingerprints != null && keepFingerprints.contains(fp)) {
                    continue;
                }
                if (existsReference(connection, "SELECT 1 FROM reef_profiles WHERE public_key_fp = ?", fp)) {
                    continue;
                }
                if (existsReference(connection, "SELECT 1 FROM official_conch_sources WHERE public_key_fp = ?", fp)) {
                    continue;
                }
                if (existsReference(connection, "SELECT 1 FROM client_lease WHERE reef_key_fp = ?", fp)) {
                    continue;
                }
                try (PreparedStatement delete = connection.prepareStatement(
                        "DELETE FROM reef_keys WHERE fingerprint = ?")) {
                    delete.setString(1, fp);
                    delete.executeUpdate();
                }
            }
            return null;
        });
    }

    public void recordOfficialSource(String conch, String fingerprint, Instant at) {
        if (conch == null || conch.isBlank() || fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        Objects.requireNonNull(at, "at");
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE official_conch_sources SET public_key_fp = ?, updated_at = ? WHERE conch = ?
                    """)) {
                update.setString(1, fingerprint);
                Db.setInstant(update, 2, at);
                update.setString(3, conch);
                if (update.executeUpdate() == 1) {
                    return null;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO official_conch_sources (conch, public_key_fp, updated_at) VALUES (?, ?, ?)
                    """)) {
                insert.setString(1, conch);
                insert.setString(2, fingerprint);
                Db.setInstant(insert, 3, at);
                insert.executeUpdate();
            }
            return null;
        });
    }

    public void recordOfficialSourceIfAbsent(String conch, String fingerprint, Instant at) {
        if (conch == null || conch.isBlank() || fingerprint == null || fingerprint.isBlank()) {
            return;
        }
        Objects.requireNonNull(at, "at");
        Db.transaction(dataSource, connection -> {
            if (existsReference(connection, "SELECT 1 FROM official_conch_sources WHERE conch = ?", conch)) {
                return null;
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO official_conch_sources (conch, public_key_fp, updated_at) VALUES (?, ?, ?)
                    """)) {
                insert.setString(1, conch);
                insert.setString(2, fingerprint);
                Db.setInstant(insert, 3, at);
                insert.executeUpdate();
            }
            return null;
        });
    }

    public Optional<String> sourceFingerprint(String conch) {
        if (conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT public_key_fp FROM official_conch_sources WHERE conch = ?")) {
                statement.setString(1, conch);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
                }
            }
        });
    }

    public Map<String, String> allOfficialSources() {
        return Db.transaction(dataSource, connection -> {
            Map<String, String> result = new LinkedHashMap<>();
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT conch, public_key_fp FROM official_conch_sources ORDER BY conch");
                 ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    result.put(rs.getString(1), rs.getString(2));
                }
            }
            return result;
        });
    }

    public void deleteOfficialSource(String conch) {
        if (conch == null || conch.isBlank()) {
            return;
        }
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "DELETE FROM official_conch_sources WHERE conch = ?")) {
                statement.setString(1, conch);
                statement.executeUpdate();
            }
            return null;
        });
    }

    public Optional<ConnectionState> readState() {
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT mode, active_profile_id, updated_at FROM reef_connection_state WHERE id = 1
                    """);
                 ResultSet rs = statement.executeQuery()) {
                if (!rs.next()) {
                    return Optional.empty();
                }
                Mode mode = Mode.valueOf(rs.getString("mode"));
                return Optional.of(new ConnectionState(
                        mode,
                        rs.getString("active_profile_id"),
                        Db.instant(rs, "updated_at")));
            }
        });
    }

    public void writeState(Mode mode, String activeProfileId, Instant at) {
        Objects.requireNonNull(mode, "mode");
        Objects.requireNonNull(at, "at");
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE reef_connection_state SET mode = ?, active_profile_id = ?, updated_at = ? WHERE id = 1
                    """)) {
                update.setString(1, mode.name());
                setNullableString(update, 2, activeProfileId);
                Db.setInstant(update, 3, at);
                if (update.executeUpdate() == 1) {
                    return null;
                }
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO reef_connection_state (id, mode, active_profile_id, updated_at) VALUES (1, ?, ?, ?)
                    """)) {
                insert.setString(1, mode.name());
                setNullableString(insert, 2, activeProfileId);
                Db.setInstant(insert, 3, at);
                insert.executeUpdate();
            }
            return null;
        });
    }

    public List<Profile> listProfiles() {
        return Db.transaction(dataSource, connection -> {
            List<Profile> list = new ArrayList<>();
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, name, url, token_ciphertext, token_prefix, owner, token_name,
                           public_key_fp, created_at, updated_at, last_connected_at
                    FROM reef_profiles
                    ORDER BY created_at ASC, id ASC
                    """);
                 ResultSet rs = statement.executeQuery()) {
                while (rs.next()) {
                    list.add(readProfile(rs));
                }
            }
            return list;
        });
    }

    public Optional<Profile> findProfile(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, name, url, token_ciphertext, token_prefix, owner, token_name,
                           public_key_fp, created_at, updated_at, last_connected_at
                    FROM reef_profiles
                    WHERE id = ?
                    """)) {
                statement.setString(1, id);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? Optional.of(readProfile(rs)) : Optional.empty();
                }
            }
        });
    }

    public Optional<String> decryptToken(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        byte[] ciphertext = Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT token_ciphertext FROM reef_profiles WHERE id = ?")) {
                statement.setString(1, id);
                try (ResultSet rs = statement.executeQuery()) {
                    return rs.next() ? rs.getBytes(1) : null;
                }
            }
        });
        if (ciphertext == null) {
            return Optional.empty();
        }
        return Optional.of(cipher.decrypt(Origin.OFFICIAL, AAD_CONCH, id, AAD_FIELD, ciphertext));
    }

    public Profile createProfile(
            String name,
            String url,
            String plaintextToken,
            String tokenPrefix,
            String owner,
            String tokenName,
            String publicKeyFp,
            Instant at,
            Instant lastConnectedAt
    ) {
        String checkedName = normalizeName(name);
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(plaintextToken, "plaintextToken");
        Objects.requireNonNull(publicKeyFp, "publicKeyFp");
        Objects.requireNonNull(at, "at");
        String id = UUID.randomUUID().toString();
        byte[] ciphertext = cipher.encrypt(Origin.OFFICIAL, AAD_CONCH, id, AAD_FIELD, plaintextToken);
        return Db.transaction(dataSource, connection -> {
            int count = countProfiles(connection);
            if (count >= MAX_PROFILES) {
                throw new IllegalStateException("最多只能保存 " + MAX_PROFILES + " 个 Reef 连接，请先删除不再使用的连接");
            }
            try (PreparedStatement insert = connection.prepareStatement("""
                    INSERT INTO reef_profiles (
                        id, name, url, token_ciphertext, token_prefix, owner, token_name,
                        public_key_fp, created_at, updated_at, last_connected_at
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                insert.setString(1, id);
                insert.setString(2, checkedName);
                insert.setString(3, url);
                insert.setBytes(4, ciphertext);
                setNullableString(insert, 5, tokenPrefix);
                setNullableString(insert, 6, owner);
                setNullableString(insert, 7, tokenName);
                insert.setString(8, publicKeyFp);
                Db.setInstant(insert, 9, at);
                Db.setInstant(insert, 10, at);
                if (lastConnectedAt == null) {
                    insert.setNull(11, Types.TIMESTAMP_WITH_TIMEZONE);
                } else {
                    Db.setInstant(insert, 11, lastConnectedAt);
                }
                insert.executeUpdate();
            }
            return new Profile(
                    id, checkedName, url, tokenPrefix, owner, tokenName, publicKeyFp, false, at, at, lastConnectedAt);
        });
    }

    public Profile updateProfileCredentials(
            String id,
            String name,
            String url,
            String plaintextToken,
            String tokenPrefix,
            String owner,
            String tokenName,
            String publicKeyFp,
            Instant at,
            Instant lastConnectedAt
    ) {
        String checkedName = normalizeName(name);
        Objects.requireNonNull(id, "id");
        Objects.requireNonNull(url, "url");
        Objects.requireNonNull(plaintextToken, "plaintextToken");
        Objects.requireNonNull(publicKeyFp, "publicKeyFp");
        Objects.requireNonNull(at, "at");
        byte[] ciphertext = cipher.encrypt(Origin.OFFICIAL, AAD_CONCH, id, AAD_FIELD, plaintextToken);
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE reef_profiles
                    SET name = ?, url = ?, token_ciphertext = ?, token_prefix = ?,
                        owner = ?, token_name = ?, public_key_fp = ?, updated_at = ?,
                        last_connected_at = COALESCE(?, last_connected_at)
                    WHERE id = ?
                    """)) {
                update.setString(1, checkedName);
                update.setString(2, url);
                update.setBytes(3, ciphertext);
                setNullableString(update, 4, tokenPrefix);
                setNullableString(update, 5, owner);
                setNullableString(update, 6, tokenName);
                update.setString(7, publicKeyFp);
                Db.setInstant(update, 8, at);
                if (lastConnectedAt == null) {
                    update.setNull(9, Types.TIMESTAMP_WITH_TIMEZONE);
                } else {
                    Db.setInstant(update, 9, lastConnectedAt);
                }
                update.setString(10, id);
                if (update.executeUpdate() != 1) {
                    throw new IllegalArgumentException("没有这个 Reef 连接");
                }
            }
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT id, name, url, token_ciphertext, token_prefix, owner, token_name,
                           public_key_fp, created_at, updated_at, last_connected_at
                    FROM reef_profiles WHERE id = ?
                    """)) {
                select.setString(1, id);
                try (ResultSet rs = select.executeQuery()) {
                    rs.next();
                    return readProfile(rs);
                }
            }
        });
    }

    public Profile renameProfile(String id, String name, Instant at) {
        String checkedName = normalizeName(name);
        Objects.requireNonNull(at, "at");
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE reef_profiles SET name = ?, updated_at = ? WHERE id = ?")) {
                update.setString(1, checkedName);
                Db.setInstant(update, 2, at);
                update.setString(3, id);
                if (update.executeUpdate() != 1) {
                    throw new IllegalArgumentException("没有这个 Reef 连接");
                }
            }
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT id, name, url, token_ciphertext, token_prefix, owner, token_name,
                           public_key_fp, created_at, updated_at, last_connected_at
                    FROM reef_profiles WHERE id = ?
                    """)) {
                select.setString(1, id);
                try (ResultSet rs = select.executeQuery()) {
                    rs.next();
                    return readProfile(rs);
                }
            }
        });
    }

    public void touchConnected(String id, Instant at) {
        if (id == null || id.isBlank() || at == null) {
            return;
        }
        Db.transaction(dataSource, connection -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE reef_profiles SET last_connected_at = ? WHERE id = ?")) {
                Db.setInstant(update, 1, at);
                update.setString(2, id);
                update.executeUpdate();
            }
            return null;
        });
    }

    public boolean deleteProfile(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM reef_profiles WHERE id = ?")) {
                delete.setString(1, id);
                return delete.executeUpdate() == 1;
            }
        });
    }

    private Profile readProfile(ResultSet rs) throws SQLException {
        String id = rs.getString("id");
        byte[] ciphertext = rs.getBytes("token_ciphertext");
        boolean unreadable = false;
        if (ciphertext == null || ciphertext.length == 0) {
            unreadable = true;
        } else {
            try {
                cipher.decrypt(Origin.OFFICIAL, AAD_CONCH, id, AAD_FIELD, ciphertext);
            } catch (CredentialDecryptException ex) {
                unreadable = true;
            }
        }
        return new Profile(
                id,
                rs.getString("name"),
                rs.getString("url"),
                rs.getString("token_prefix"),
                rs.getString("owner"),
                rs.getString("token_name"),
                rs.getString("public_key_fp"),
                unreadable,
                Db.instant(rs, "created_at"),
                Db.instant(rs, "updated_at"),
                Db.instant(rs, "last_connected_at"));
    }

    private static int countProfiles(Connection connection) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("SELECT COUNT(*) FROM reef_profiles");
             ResultSet rs = statement.executeQuery()) {
            rs.next();
            return rs.getInt(1);
        }
    }

    private static boolean existsReference(Connection connection, String sql, String key) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, key);
            try (ResultSet rs = statement.executeQuery()) {
                return rs.next();
            }
        }
    }

    private static void setNullableString(PreparedStatement statement, int index, String value) throws SQLException {
        if (value == null) {
            statement.setNull(index, Types.VARCHAR);
        } else {
            statement.setString(index, value);
        }
    }

    private static String hostOf(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            URI uri = URI.create(url.trim());
            if (uri.getHost() == null) {
                return "";
            }
            return uri.getPort() > 0 ? uri.getHost() + ":" + uri.getPort() : uri.getHost();
        } catch (IllegalArgumentException ex) {
            return "";
        }
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
