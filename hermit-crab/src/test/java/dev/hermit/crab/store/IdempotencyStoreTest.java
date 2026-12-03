package dev.hermit.crab.store;

import dev.hermit.crab.secure.CredentialCipher;
import dev.hermit.crab.secure.MasterKeyProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

class IdempotencyStoreTest {
    @TempDir
    Path temp;

    @Test
    void entriesAreIsolatedByApiKeyIdAndSupportSameKeyCoexistence() {
        try (StoreFixture fixture = StoreFixture.open(temp.resolve("isolated"))) {
            MutableClock clock = new MutableClock(Instant.parse("2026-11-23T08:00:00Z"));
            IdempotencyStore store = new IdempotencyStore(fixture.dataSource, cipher(fixture.paths), clock);

            store.save(Origin.OFFICIAL, "oa", "alice", "save_note", "key-a", "same-key", "{\"data\":\"from-a\"}", "sha-a");
            store.save(Origin.OFFICIAL, "oa", "alice", "save_note", "key-b", "same-key", "{\"data\":\"from-b\"}", "sha-b");
            store.save(Origin.OFFICIAL, "oa", "alice", "save_note", null, "same-key", "{\"data\":\"legacy\"}", "sha-legacy");

            assertThat(store.findFresh(Origin.OFFICIAL, "oa", "alice", "save_note", "key-a", "same-key"))
                    .get()
                    .satisfies(cached -> {
                        assertThat(cached.envelope()).isEqualTo("{\"data\":\"from-a\"}");
                        assertThat(cached.bodySha256()).isEqualTo("sha-a");
                    });
            assertThat(store.findFresh(Origin.OFFICIAL, "oa", "alice", "save_note", "key-b", "same-key"))
                    .get()
                    .satisfies(cached -> {
                        assertThat(cached.envelope()).isEqualTo("{\"data\":\"from-b\"}");
                        assertThat(cached.bodySha256()).isEqualTo("sha-b");
                    });
            assertThat(store.findFresh(Origin.OFFICIAL, "oa", "alice", "save_note", "key-c", "same-key")).isEmpty();
            // null 规范化为 ""，与旧签名重载一致。
            assertThat(store.findFresh(Origin.OFFICIAL, "oa", "alice", "save_note", "same-key"))
                    .get()
                    .extracting(IdempotencyStore.Cached::envelope)
                    .isEqualTo("{\"data\":\"legacy\"}");

            // 删除单把 Key 的记录不影响另一把 Key。
            store.delete(Origin.OFFICIAL, "oa", "alice", "save_note", "key-a", "same-key");
            assertThat(store.findFresh(Origin.OFFICIAL, "oa", "alice", "save_note", "key-a", "same-key")).isEmpty();
            assertThat(store.findFresh(Origin.OFFICIAL, "oa", "alice", "save_note", "key-b", "same-key")).isPresent();
        }
    }

    /** schema 26：driver: mcp 的完整结果随记录加密存下；没传时是 null。 */
    @Test
    void mcpPayloadIsStoredEncryptedAndReadsBackNullWhenAbsent() throws Exception {
        try (StoreFixture fixture = StoreFixture.open(temp.resolve("mcp-payload"))) {
            MutableClock clock = new MutableClock(Instant.parse("2026-12-03T08:00:00Z"));
            IdempotencyStore store = new IdempotencyStore(fixture.dataSource, cipher(fixture.paths), clock);
            String payload = "{\"content\":[{\"type\":\"text\",\"text\":\"订单 A-1 已创建\"}],"
                    + "\"structuredContent\":{\"orderId\":\"A-1\"},\"isError\":false}";

            store.save(Origin.LOCAL, "up", "main", "both", "key-a", "with", "{\"data\":{}}", "sha", payload);
            store.save(Origin.LOCAL, "up", "main", "both", "key-a", "without", "{\"data\":{}}", "sha");

            assertThat(store.findFresh(Origin.LOCAL, "up", "main", "both", "key-a", "with"))
                    .get().extracting(IdempotencyStore.Cached::mcpPayload).isEqualTo(payload);
            assertThat(store.findFresh(Origin.LOCAL, "up", "main", "both", "key-a", "without"))
                    .get().extracting(IdempotencyStore.Cached::mcpPayload).isNull();
            try (java.sql.Connection connection = fixture.dataSource.getConnection();
                 java.sql.Statement statement = connection.createStatement();
                 java.sql.ResultSet rows = statement.executeQuery(
                         "SELECT mcp_payload FROM idempotency WHERE \"key\" = 'with'")) {
                assertThat(rows.next()).isTrue();
                assertThat(new String(rows.getBytes(1), java.nio.charset.StandardCharsets.UTF_8))
                        .doesNotContain("A-1");
            }
            // 密文读不出来时当作没有，回放退回按信封还原，不丢整条记录。
            try (java.sql.Connection connection = fixture.dataSource.getConnection();
                 java.sql.Statement statement = connection.createStatement()) {
                statement.executeUpdate("UPDATE idempotency SET mcp_payload = X'0102' WHERE \"key\" = 'with'");
            }
            assertThat(store.findFresh(Origin.LOCAL, "up", "main", "both", "key-a", "with"))
                    .get().extracting(IdempotencyStore.Cached::mcpPayload).isNull();
        }
    }

    @Test
    void customMaxAgeExpiresEarlierWithoutExceedingDefaultTtl() {
        try (StoreFixture fixture = StoreFixture.open(temp.resolve("ttl"))) {
            MutableClock clock = new MutableClock(Instant.parse("2026-11-23T08:00:00Z"));
            IdempotencyStore store = new IdempotencyStore(fixture.dataSource, cipher(fixture.paths), clock);

            store.save(Origin.OFFICIAL, "oa", "alice", "export", "key-a", "dl-1", "{\"data\":\"file\"}", "sha-1");
            clock.advance(Duration.ofMinutes(59));
            assertThat(store.findFresh(
                    Origin.OFFICIAL, "oa", "alice", "export", "key-a", "dl-1", Duration.ofHours(1))).isPresent();

            clock.advance(Duration.ofMinutes(2));
            assertThat(store.findFresh(
                    Origin.OFFICIAL, "oa", "alice", "export", "key-a", "dl-1", Duration.ofHours(1))).isEmpty();
        }
    }

    private static CredentialCipher cipher(CrabPaths paths) {
        byte[] key = MasterKeyProvider.load(paths, Optional.empty(), name -> null);
        try {
            return new CredentialCipher(key);
        } finally {
            Arrays.fill(key, (byte) 0);
        }
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
