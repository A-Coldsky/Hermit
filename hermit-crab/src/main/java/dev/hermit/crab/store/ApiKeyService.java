package dev.hermit.crab.store;

import dev.hermit.crab.secure.ApiKeyTokens;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

public final class ApiKeyService {
    private static final Duration LAST_USED_REFRESH = Duration.ofSeconds(60);

    private final DataSource dataSource;
    private final Clock clock;

    public ApiKeyService(DataSource dataSource) {
        this(dataSource, Clock.systemUTC());
    }

    public ApiKeyService(DataSource dataSource, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public record UpdatedApiKey(ApiKeySummary summary, ApiKeyScope previousScope) {
    }

    public CreatedApiKey create(String name, ApiKeyScope scope, String actor) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("api key name is required");
        }
        Objects.requireNonNull(scope, "scope");
        String checkedActor = Checks.actor(actor);
        ApiKeyTokens.Issued issued = ApiKeyTokens.issue();
        String id = UUID.randomUUID().toString();
        Instant createdAt = clock.instant();
        String scopeJson = Json.write(scope);
        Db.transaction(dataSource, connection -> {
            // Persist the hash and prefix only. The plaintext stays in the return value.
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO api_keys (id, name, prefix, hash, scope_json, created_at)
                    VALUES (?, ?, ?, ?, ?, ?)
                    """)) {
                statement.setString(1, id);
                statement.setString(2, name);
                statement.setString(3, issued.prefix());
                statement.setString(4, issued.hashHex());
                statement.setString(5, scopeJson);
                Db.setInstant(statement, 6, createdAt);
                statement.executeUpdate();
            }
            ConfigAudit.append(
                    connection,
                    createdAt,
                    checkedActor,
                    AuditKind.API_KEY_CREATED,
                    "apikey/" + id,
                    Json.write(Map.of("id", id, "name", name)));
            return null;
        });
        return new CreatedApiKey(id, name, issued.prefix(), issued.plaintext(), scope, createdAt);
    }

    /**
     * 在线修改未吊销 API Key 的名称与权限范围。不改写密钥哈希与前缀，也不回显明文；
     * 并在 {@code config_audit} 记下变更字段与前后范围摘要。
     */
    public UpdatedApiKey update(String id, String name, ApiKeyScope scope, String actor) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("api key id is required");
        }
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("api key name is required");
        }
        String trimmedName = name.trim();
        Objects.requireNonNull(scope, "scope");
        String checkedActor = Checks.actor(actor);
        String nextScopeJson = Json.write(scope);
        return Db.transaction(dataSource, connection -> {
            String previousName;
            String prefix;
            ApiKeyScope previousScope;
            Instant createdAt;
            Instant lastUsedAt;
            boolean revoked;
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT name, prefix, scope_json, created_at, revoked_at, last_used_at
                    FROM api_keys
                    WHERE id = ?
                    """)) {
                statement.setString(1, id);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        throw new IllegalArgumentException("api key not found");
                    }
                    previousName = resultSet.getString("name");
                    prefix = resultSet.getString("prefix");
                    previousScope = Json.read(resultSet.getString("scope_json"), ApiKeyScope.class);
                    createdAt = Db.instant(resultSet, "created_at");
                    revoked = resultSet.getObject("revoked_at") != null;
                    lastUsedAt = Db.instant(resultSet, "last_used_at");
                }
            }
            if (revoked) {
                throw new IllegalStateException("api key is already revoked");
            }
            Instant updatedAt = clock.instant();
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE api_keys SET name = ?, scope_json = ? WHERE id = ? AND revoked_at IS NULL
                    """)) {
                statement.setString(1, trimmedName);
                statement.setString(2, nextScopeJson);
                statement.setString(3, id);
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("api key is already revoked");
                }
            }
            List<String> changedFields = diffFields(previousName, trimmedName, previousScope, scope);
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("id", id);
            detail.put("name", trimmedName);
            detail.put("fields", changedFields);
            detail.put("before", scopeAuditView(previousScope));
            detail.put("after", scopeAuditView(scope));
            ConfigAudit.append(
                    connection,
                    updatedAt,
                    checkedActor,
                    AuditKind.API_KEY_UPDATED,
                    "apikey/" + id,
                    Json.write(detail));
            ApiKeySummary summary = new ApiKeySummary(id, trimmedName, prefix, scope, createdAt, null, lastUsedAt);
            return new UpdatedApiKey(summary, previousScope);
        });
    }

    private static List<String> diffFields(
            String previousName,
            String nextName,
            ApiKeyScope before,
            ApiKeyScope after
    ) {
        ArrayList<String> fields = new ArrayList<>();
        if (!Objects.equals(previousName, nextName)) {
            fields.add("name");
        }
        if (before.readOnlyOnly() != after.readOnlyOnly()) {
            fields.add("readOnly");
        }
        if (before.grantsAllOfficial() != after.grantsAllOfficial()) {
            fields.add("all");
        }
        if (!Objects.equals(before.conches(), after.conches())) {
            fields.add("conches");
        }
        if (!Objects.equals(before.groups(), after.groups())) {
            fields.add("groups");
        }
        if (!Objects.equals(before.actions(), after.actions())) {
            fields.add("actions");
        }
        if (before.devTools() != after.devTools()) {
            fields.add("devTools");
        }
        return List.copyOf(fields);
    }

    private static Map<String, Object> scopeAuditView(ApiKeyScope scope) {
        LinkedHashMap<String, Object> view = new LinkedHashMap<>();
        view.put("all", scope.grantsAllOfficial());
        view.put("readOnly", scope.readOnlyOnly());
        view.put("devTools", scope.devTools());
        view.put("conches", sortedList(scope.conches()));
        view.put("groups", sortedList(scope.groups()));
        view.put("actions", sortedList(scope.actions()));
        return view;
    }

    private static List<String> sortedList(Set<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        return List.copyOf(new TreeSet<>(values));
    }

    public List<ApiKeySummary> list() {
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT id, name, prefix, scope_json, created_at, revoked_at, last_used_at
                    FROM api_keys
                    ORDER BY created_at, id
                    """);
                 ResultSet resultSet = statement.executeQuery()) {
                List<ApiKeySummary> keys = new ArrayList<>();
                while (resultSet.next()) {
                    keys.add(new ApiKeySummary(
                            resultSet.getString("id"),
                            resultSet.getString("name"),
                            resultSet.getString("prefix"),
                            Json.read(resultSet.getString("scope_json"), ApiKeyScope.class),
                            Db.instant(resultSet, "created_at"),
                            Db.instant(resultSet, "revoked_at"),
                            Db.instant(resultSet, "last_used_at")));
                }
                return List.copyOf(keys);
            }
        });
    }

    public void revoke(String id, String actor) {
        if (id == null || id.isBlank()) {
            throw new IllegalArgumentException("api key id is required");
        }
        String checkedActor = Checks.actor(actor);
        Db.transaction(dataSource, connection -> {
            boolean revoked;
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT revoked_at FROM api_keys WHERE id = ?")) {
                statement.setString(1, id);
                try (ResultSet resultSet = statement.executeQuery()) {
                    if (!resultSet.next()) {
                        throw new IllegalArgumentException("api key not found");
                    }
                    revoked = resultSet.getObject("revoked_at") != null;
                }
            }
            if (revoked) {
                throw new IllegalStateException("api key is already revoked");
            }
            Instant revokedAt = clock.instant();
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE api_keys SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL
                    """)) {
                Db.setInstant(statement, 1, revokedAt);
                statement.setString(2, id);
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("api key is already revoked");
                }
            }
            ConfigAudit.append(
                    connection,
                    revokedAt,
                    checkedActor,
                    AuditKind.API_KEY_REVOKED,
                    "apikey/" + id,
                    Json.write(Map.of("id", id)));
            return null;
        });
    }

    public Optional<ApiKeyPrincipal> authenticate(String presented) {
        if (presented == null || presented.length() < ApiKeyTokens.PREFIX_LENGTH) {
            return Optional.empty();
        }
        String prefix = presented.substring(0, ApiKeyTokens.PREFIX_LENGTH);
        byte[] presentedHash = ApiKeyTokens.sha256(presented);
        return Db.transaction(dataSource, connection -> {
            List<StoredKey> rows = loadByPrefix(connection, prefix);
            StoredKey match = null;
            for (StoredKey row : rows) {
                if (ApiKeyTokens.constantTimeEquals(presentedHash, row.hashHex())) {
                    match = row;
                }
            }
            if (rows.isEmpty()) {
                // Compare once on a miss so a missing prefix does not skip the hash compare.
                ApiKeyTokens.constantTimeEquals(presentedHash, null);
            }
            if (match == null || match.revoked()) {
                return Optional.empty();
            }
            Instant now = clock.instant();
            if (refreshLastUsed(match.lastUsedAt(), now)) {
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE api_keys SET last_used_at = ? WHERE id = ? AND revoked_at IS NULL")) {
                    Db.setInstant(statement, 1, now);
                    statement.setString(2, match.id());
                    if (statement.executeUpdate() != 1) {
                        return Optional.empty();
                    }
                }
            }
            return Optional.of(new ApiKeyPrincipal(match.id(), match.name(), Json.read(match.scopeJson(), ApiKeyScope.class)));
        });
    }

    public boolean isActive(String id) {
        if (id == null || id.isBlank()) {
            return false;
        }
        return Db.transaction(dataSource, connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM api_keys WHERE id = ? AND revoked_at IS NULL")) {
                statement.setString(1, id);
                try (ResultSet resultSet = statement.executeQuery()) {
                    return resultSet.next();
                }
            }
        });
    }

    private static List<StoredKey> loadByPrefix(Connection connection, String prefix) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT id, name, hash, scope_json, revoked_at, last_used_at
                FROM api_keys
                WHERE prefix = ?
                """)) {
            statement.setString(1, prefix);
            try (ResultSet resultSet = statement.executeQuery()) {
                List<StoredKey> rows = new ArrayList<>();
                while (resultSet.next()) {
                    rows.add(new StoredKey(
                            resultSet.getString("id"),
                            resultSet.getString("name"),
                            resultSet.getString("hash"),
                            resultSet.getString("scope_json"),
                            resultSet.getObject("revoked_at") != null,
                            Db.instant(resultSet, "last_used_at")));
                }
                return rows;
            }
        }
    }

    private static boolean refreshLastUsed(Instant previous, Instant now) {
        return previous == null || !now.isBefore(previous.plus(LAST_USED_REFRESH));
    }

    private record StoredKey(
            String id,
            String name,
            String hashHex,
            String scopeJson,
            boolean revoked,
            Instant lastUsedAt
    ) {
        @Override
        public String toString() {
            return "StoredKey[id=" + id + "]";
        }
    }
}
