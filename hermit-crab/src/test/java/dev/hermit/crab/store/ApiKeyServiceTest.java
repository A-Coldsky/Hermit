package dev.hermit.crab.store;

import dev.hermit.crab.testing.SecretChecks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ApiKeyServiceTest {
    @TempDir
    Path temp;

    private StoreFixture fixture;

    @BeforeEach
    void setUp() {
        fixture = StoreFixture.open(temp);
    }

    @AfterEach
    void tearDown() {
        fixture.close();
    }

    @Test
    void plaintextExistsOnlyOnTheCreateResult() throws Exception {
        for (var component : ApiKeySummary.class.getRecordComponents()) {
            assertThat(component.getName()).isNotIn("hash", "plaintext", "secret");
        }
        ApiKeyScope scope = new ApiKeyScope(Set.of(), Set.of(), false);
        CreatedApiKey created = fixture.apiKeys.create("ci", scope, "cli");
        String plaintext = created.plaintext();

        SecretChecks.absent(created.toString(), plaintext);
        assertThat(created.prefix()).isEqualTo(plaintext.substring(0, 8));
        assertThat(fixture.apiKeys.list()).singleElement().satisfies(summary -> {
            SecretChecks.absent(summary.toString(), plaintext);
            assertThat(summary.prefix()).isEqualTo(created.prefix());
            assertThat(summary.id()).isEqualTo(created.id());
            assertThat(summary.revokedAt()).isNull();
            assertThat(summary.lastUsedAt()).isNull();
            assertThat(summary.scope()).isEqualTo(scope);
        });
        assertThat(storedHash(created.id())).isEqualTo(HexFormat.of().formatHex(
                MessageDigest.getInstance("SHA-256").digest(plaintext.getBytes(java.nio.charset.StandardCharsets.UTF_8))));
        TextColumnScanner.assertAbsent(fixture.dataSource, plaintext);
        SecretChecks.absent(auditText(), plaintext);
        assertThat(auditText()).contains("API_KEY_CREATED").contains("ci");
    }

    @Test
    void revokedAndUnknownKeysFailAndALiveKeyRecordsLastUse() {
        CreatedApiKey live = fixture.apiKeys.create("live", new ApiKeyScope(Set.of(), Set.of(), false), "cli");
        CreatedApiKey revoked = fixture.apiKeys.create("old", new ApiKeyScope(Set.of(), Set.of(), false), "cli");
        fixture.apiKeys.revoke(revoked.id(), "cli");

        assertThat(fixture.apiKeys.authenticate(revoked.plaintext())).isEmpty();
        assertThat(fixture.apiKeys.authenticate("hk_not-a-real-key")).isEmpty();
        assertThat(fixture.apiKeys.authenticate(null)).isEmpty();
        Optional<ApiKeyPrincipal> principal = fixture.apiKeys.authenticate(live.plaintext());
        assertThat(principal).isPresent();
        SecretChecks.absent(principal.orElseThrow().toString(), live.plaintext());
        assertThat(fixture.apiKeys.list())
                .filteredOn(summary -> summary.id().equals(live.id()))
                .singleElement()
                .extracting(ApiKeySummary::lastUsedAt)
                .isNotNull();
        assertThat(fixture.apiKeys.list())
                .filteredOn(summary -> summary.id().equals(revoked.id()))
                .singleElement()
                .extracting(ApiKeySummary::lastUsedAt)
                .isNull();
        SecretChecks.absent(auditText(), live.plaintext());
        SecretChecks.absent(auditText(), revoked.plaintext());
        assertThatThrownBy(() -> fixture.apiKeys.revoke(revoked.id(), "cli"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> fixture.apiKeys.revoke("missing", "cli"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("api key not found");
    }

    @Test
    void lastUsedAtIsNotRewrittenUntilSixtySecondsHavePassed() {
        MutableClock clock = new MutableClock(Instant.parse("2026-10-12T00:00:00Z"));
        ApiKeyService apiKeys = new ApiKeyService(fixture.dataSource, clock);
        CreatedApiKey created = apiKeys.create("metered", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CLI);

        assertThat(apiKeys.authenticate(created.plaintext())).isPresent();
        Instant first = lastUsedAt(apiKeys, created.id());

        clock.advance(Duration.ofSeconds(59));
        assertThat(apiKeys.authenticate(created.plaintext())).isPresent();
        assertThat(lastUsedAt(apiKeys, created.id())).isEqualTo(first);

        clock.advance(Duration.ofSeconds(1));
        assertThat(apiKeys.authenticate(created.plaintext())).isPresent();
        assertThat(lastUsedAt(apiKeys, created.id())).isAfter(first);
    }

    @Test
    void createAndRevokeUseTheInjectedClock() {
        Instant createdAt = Instant.parse("2026-10-12T03:04:05Z");
        MutableClock clock = new MutableClock(createdAt);
        ApiKeyService apiKeys = new ApiKeyService(fixture.dataSource, clock);
        CreatedApiKey created = apiKeys.create("timed", new ApiKeyScope(Set.of(), Set.of(), false), Actors.CLI);

        assertThat(created.createdAt()).isEqualTo(createdAt);
        assertThat(apiKeys.list()).singleElement().extracting(ApiKeySummary::createdAt).isEqualTo(createdAt);

        Instant revokedAt = createdAt.plus(Duration.ofHours(2));
        clock.advance(Duration.ofHours(2));
        apiKeys.revoke(created.id(), Actors.CONSOLE);
        assertThat(apiKeys.list()).singleElement().extracting(ApiKeySummary::revokedAt).isEqualTo(revokedAt);
    }

    @Test
    void conchActionAndReadOnlyScopesAllApply() {
        ApiKeyPrincipal conch = principal(new ApiKeyScope(Set.of("oa"), Set.of(), false));
        assertThat(conch.permits("oa", "delete", false)).isTrue();
        assertThat(conch.permits("erp", "list", true)).isFalse();

        ApiKeyPrincipal action = principal(new ApiKeyScope(Set.of(), Set.of("oa.list"), false));
        assertThat(action.permits("oa", "list", false)).isTrue();
        assertThat(action.permits("oa", "delete", false)).isFalse();
        assertThat(action.permits("erp", "list", false)).isFalse();

        ApiKeyPrincipal readOnly = principal(new ApiKeyScope(Set.of(), Set.of(), true));
        assertThat(readOnly.permits("oa", "list", true)).isTrue();
        assertThat(readOnly.permits("oa", "delete", false)).isFalse();

        ApiKeyPrincipal combined = principal(new ApiKeyScope(Set.of("oa"), Set.of("oa.list"), true));
        assertThat(combined.permits("oa", "list", true)).isTrue();
        assertThat(combined.permits("oa", "list", false)).isFalse();
        assertThat(combined.permits("oa", "delete", true)).isFalse();
        assertThat(combined.permits("erp", "list", true)).isFalse();
        assertThat(combined.permits(null, "list", true)).isFalse();
    }

    @Test
    void explicitAllMatchesEmptySetsAndRejectsABlankCreate() {
        assertThat(ApiKeyScope.MISSING_SCOPE.length()).isLessThanOrEqualTo(200);
        assertThat(ApiKeyScope.MISSING_SCOPE).contains("包括本地规则包").contains("全部权限").doesNotContain("不含本地包");
        assertThat(ApiKeyScope.ALL_EXCLUDES_NAMES.length()).isLessThanOrEqualTo(200);
        ApiKeyScope wide = ApiKeyScope.explicit(true, Set.of(), Set.of(), true);
        assertThat(wide.all()).isTrue();
        assertThat(wide.grantsAllOfficial()).isTrue();
        assertThat(wide.conches()).isEmpty();
        assertThat(wide.actions()).isEmpty();
        ApiKeyPrincipal principal = principal(wide);
        assertThat(principal.scope()).isEqualTo(wide);
        assertThat(principal.permits("oa", "list", true)).isTrue();
        assertThat(principal.permits("oa", "delete", false)).isFalse();

        assertThatThrownBy(() -> ApiKeyScope.explicit(false, Set.of(), Set.of(), false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(ApiKeyScope.MISSING_SCOPE);
        assertThatThrownBy(() -> ApiKeyScope.explicit(true, Set.of("oa"), Set.of(), false))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(ApiKeyScope.ALL_EXCLUDES_NAMES);
        assertThatThrownBy(() -> new ApiKeyScope(Set.of("oa"), Set.of(), false, true))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage(ApiKeyScope.ALL_EXCLUDES_NAMES);
    }

    @Test
    void legacyScopeJsonWithoutAllStillPermitsEveryOfficialConch() throws Exception {
        CreatedApiKey created = fixture.apiKeys.create("legacy", new ApiKeyScope(Set.of("oa"), Set.of(), false), "cli");
        try (Connection connection = fixture.dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE api_keys SET scope_json = ? WHERE id = ?")) {
            statement.setString(1, "{\"conches\":[],\"actions\":[],\"readOnlyOnly\":false}");
            statement.setString(2, created.id());
            assertThat(statement.executeUpdate()).isEqualTo(1);
        }
        ApiKeyPrincipal principal = fixture.apiKeys.authenticate(created.plaintext()).orElseThrow();
        assertThat(principal.scope().all()).isFalse();
        assertThat(principal.scope().grantsAllOfficial()).isTrue();
        assertThat(principal.permits("legacy_oa", "list_todo", false)).isTrue();
        assertThat(principal.permits("other", "submit", true)).isTrue();
        assertThat(fixture.apiKeys.list())
                .filteredOn(summary -> summary.id().equals(created.id()))
                .singleElement()
                .extracting(ApiKeySummary::scope)
                .isEqualTo(principal.scope());
    }

    @Test
    void updateChangesNameAndScopeInPlaceWithoutAlteringHashOrLeakingPlaintext() throws Exception {
        Instant createdAt = Instant.parse("2026-10-12T00:00:00Z");
        MutableClock clock = new MutableClock(createdAt);
        ApiKeyService apiKeys = new ApiKeyService(fixture.dataSource, clock);
        ApiKeyScope initialScope = ApiKeyScope.explicit(false, Set.of("oa"), Set.of(), Set.of("oa.list"), true, false);
        CreatedApiKey created = apiKeys.create("reader", initialScope, Actors.CONSOLE);
        String hashBefore = storedHash(created.id());

        // 先使用一次，验证 lastUsedAt 也会被完整保留
        assertThat(apiKeys.authenticate(created.plaintext())).isPresent();
        Instant usedAt = lastUsedAt(apiKeys, created.id());

        clock.advance(Duration.ofMinutes(5));
        ApiKeyScope updatedScope = ApiKeyScope.explicit(true, Set.of(), Set.of(), Set.of(), false, true);
        ApiKeyService.UpdatedApiKey result = apiKeys.update(created.id(), "  power-dev  ", updatedScope, Actors.CONSOLE);

        assertThat(result.previousScope()).isEqualTo(initialScope);
        assertThat(result.summary().id()).isEqualTo(created.id());
        assertThat(result.summary().name()).isEqualTo("power-dev");
        assertThat(result.summary().prefix()).isEqualTo(created.prefix());
        assertThat(result.summary().createdAt()).isEqualTo(createdAt);
        assertThat(result.summary().lastUsedAt()).isEqualTo(usedAt);
        assertThat(result.summary().revokedAt()).isNull();
        assertThat(result.summary().scope()).isEqualTo(updatedScope);
        assertThat(storedHash(created.id())).isEqualTo(hashBefore);

        // 原明文继续有效，但权限和名称立即变为新值
        ApiKeyPrincipal principal = apiKeys.authenticate(created.plaintext()).orElseThrow();
        assertThat(principal.name()).isEqualTo("power-dev");
        assertThat(principal.scope()).isEqualTo(updatedScope);

        // 审计日志记下 API_KEY_UPDATED 与变更字段，且不含明文
        SecretChecks.absent(auditText(), created.plaintext());
        TextColumnScanner.assertAbsent(fixture.dataSource, created.plaintext());
        assertThat(auditText()).contains("API_KEY_UPDATED").contains("power-dev");
        AuditLog.Page auditPage = AuditLog.page(fixture.dataSource, null, null, 1, 10);
        assertThat(auditPage.entries()).first().satisfies(entry -> {
            assertThat(entry.action()).isEqualTo("API_KEY_UPDATED");
            assertThat(entry.conch()).isNull();
            assertThat(entry.fields()).containsExactlyInAnyOrder(
                    "name", "readOnly", "all", "conches", "actions", "devTools");
        });

        // 吊销后禁止修改；不存在的 ID 报 not found
        apiKeys.revoke(created.id(), Actors.CONSOLE);
        assertThatThrownBy(() -> apiKeys.update(created.id(), "after-revoke", updatedScope, Actors.CONSOLE))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("api key is already revoked");
        assertThatThrownBy(() -> apiKeys.update("missing-id", "other", updatedScope, Actors.CONSOLE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("api key not found");
    }

    private static Instant lastUsedAt(ApiKeyService apiKeys, String id) {
        return apiKeys.list().stream()
                .filter(summary -> summary.id().equals(id))
                .findFirst()
                .orElseThrow()
                .lastUsedAt();
    }

    private ApiKeyPrincipal principal(ApiKeyScope scope) {
        CreatedApiKey created = fixture.apiKeys.create("scoped", scope, "cli");
        return fixture.apiKeys.authenticate(created.plaintext()).orElseThrow();
    }

    private String storedHash(String id) throws Exception {
        try (Connection connection = fixture.dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT hash FROM api_keys WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet resultSet = statement.executeQuery()) {
                assertThat(resultSet.next()).isTrue();
                return resultSet.getString(1);
            }
        }
    }

    private String auditText() {
        try (Connection connection = fixture.dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("SELECT kind, target, detail FROM config_audit");
             ResultSet resultSet = statement.executeQuery()) {
            StringBuilder text = new StringBuilder();
            while (resultSet.next()) {
                text.append(resultSet.getString(1)).append('\n');
                text.append(resultSet.getString(2)).append('\n');
                text.append(resultSet.getString(3)).append('\n');
            }
            return text.toString();
        } catch (Exception ex) {
            throw new IllegalStateException("cannot read audit", ex);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant instant;

        private MutableClock(Instant instant) {
            this.instant = instant;
        }

        private void advance(Duration duration) {
            instant = instant.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
