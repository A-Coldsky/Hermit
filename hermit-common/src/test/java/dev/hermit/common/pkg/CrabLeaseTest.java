package dev.hermit.common.pkg;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.security.KeyPair;
import java.time.Instant;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

class CrabLeaseTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void issueSignAndVerifyRoundTrip() throws Exception {
        KeyPair reefKeys = Ed25519Keys.generate();
        KeyPair otherKeys = Ed25519Keys.generate();
        Instant now = Instant.parse("2026-12-09T01:02:03.456Z");

        CrabLease lease = CrabLease.issue(
                "11111111-2222-4333-8444-ABCDEFABCDEF",
                now,
                CrabLease.DEFAULT_OFFLINE_GRACE_HOURS,
                "1.17.0",
                "1.18.0",
                "abcdefghijklmnop_-012345");

        assertThat(lease.schemaVersion()).isEqualTo(1);
        assertThat(lease.instanceId()).isEqualTo("11111111-2222-4333-8444-abcdefabcdef");
        assertThat(lease.issuedAt()).isEqualTo(Instant.parse("2026-12-09T01:02:03Z"));
        assertThat(lease.expiresAt()).isEqualTo(Instant.parse("2026-12-09T09:02:03Z"));
        assertThat(lease.offlineGraceHours()).isEqualTo(8);

        String sig = lease.signBase64(reefKeys.getPrivate());
        assertThat(lease.verifyBase64(sig, reefKeys.getPublic())).isTrue();
        assertThat(lease.verifyBase64(sig, otherKeys.getPublic())).isFalse();
        assertThat(lease.verifyBase64("not-valid-base64!!!", reefKeys.getPublic())).isFalse();
        assertThat(lease.verifyBase64("", reefKeys.getPublic())).isFalse();

        // JSON round-trip preserves canonical signature
        CrabLease parsed = CrabLease.fromJson(JSON.valueToTree(lease.toCanonicalMap()));
        assertThat(parsed).isEqualTo(lease);
        assertThat(parsed.verifyBase64(sig, reefKeys.getPublic())).isTrue();

        // Any tampered field invalidates signature
        CrabLease extended = new CrabLease(
                lease.schemaVersion(),
                lease.instanceId(),
                lease.issuedAt(),
                lease.expiresAt().plusSeconds(3600),
                lease.offlineGraceHours(),
                lease.minCrabVersion(),
                lease.latestCrabVersion(),
                lease.nonce());
        assertThat(extended.verifyBase64(sig, reefKeys.getPublic())).isFalse();

        CrabLease loweredMin = new CrabLease(
                lease.schemaVersion(),
                lease.instanceId(),
                lease.issuedAt(),
                lease.expiresAt(),
                lease.offlineGraceHours(),
                "1.0.0",
                lease.latestCrabVersion(),
                lease.nonce());
        assertThat(loweredMin.verifyBase64(sig, reefKeys.getPublic())).isFalse();

        CrabLease otherNonce = new CrabLease(
                lease.schemaVersion(),
                lease.instanceId(),
                lease.issuedAt(),
                lease.expiresAt(),
                lease.offlineGraceHours(),
                lease.minCrabVersion(),
                lease.latestCrabVersion(),
                "ponmlkjihgfedcba_-543210");
        assertThat(otherNonce.verifyBase64(sig, reefKeys.getPublic())).isFalse();
        assertThat(JSON.valueToTree(lease.toCanonicalMap()).get("nonce").asText()).isEqualTo("abcdefghijklmnop_-012345");
    }

    @Test
    void rejectsInvalidBoundsAndVersions() {
        Instant now = Instant.parse("2026-12-09T01:00:00Z");
        assertThatThrownBy(() -> CrabLease.issue("id-1", now, 0, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CrabLease.issue("id-1", now, 721, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CrabLease.issue("id-1", now, 8, "not-semver", null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CrabLease.issue("id-1", now, 8, null, null, "too-short"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CrabLease.issue("id-1", now, 8, null, null, "bad chars!!bad chars!!"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(CrabLease.issue("id-1", now, 8, null, null, null).nonce()).isNull();
        assertThatThrownBy(() -> new CrabLease(1, "id-1", now, now, 8, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
