package dev.hermit.crab.runtime;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import dev.hermit.crab.upstream.McpCallPayload;

/** 回归：回放的内存副本以前只按条数封顶、过期不清、满了整批清空。 */
class McpReplayCacheTest {
    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-01T00:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };

    @Test
    void expiredEntriesAreNotReplayed() {
        McpReplayCache cache = new McpReplayCache(clock);
        McpCallPayload payload = payload("hello");
        cache.put("k", payload, Duration.ofMinutes(10));
        assertThat(cache.get("k")).isSameAs(payload);
        now.set(now.get().plus(Duration.ofMinutes(11)));
        assertThat(cache.get("k")).isNull();
        assertThat(cache.size()).isZero();
        assertThat(cache.bytes()).isZero();
    }

    @Test
    void totalBytesAreCappedAndTheLeastRecentlyUsedGoesFirst() {
        long one = sizeOfOne();
        McpReplayCache cache = new McpReplayCache(clock, 100, one * 3);
        cache.put("a", payload("x".repeat(1000)), Duration.ofHours(1));
        cache.put("b", payload("x".repeat(1000)), Duration.ofHours(1));
        cache.put("c", payload("x".repeat(1000)), Duration.ofHours(1));
        assertThat(cache.get("a")).isNotNull();
        cache.put("d", payload("x".repeat(1000)), Duration.ofHours(1));
        assertThat(cache.get("b")).isNull();
        assertThat(cache.get("a")).isNotNull();
        assertThat(cache.get("c")).isNotNull();
        assertThat(cache.get("d")).isNotNull();
        assertThat(cache.bytes()).isEqualTo(one * 3);

        cache.put("huge", payload("x".repeat(5000)), Duration.ofHours(1));
        assertThat(cache.get("huge")).isNull();
        assertThat(cache.size()).isEqualTo(3);
    }

    @Test
    void entryCountIsCappedWithoutDroppingEverything() {
        McpReplayCache cache = new McpReplayCache(clock, 3, Long.MAX_VALUE / 2);
        cache.put("old", payload("1"), Duration.ofMinutes(1));
        cache.put("b", payload("2"), Duration.ofHours(1));
        cache.put("c", payload("3"), Duration.ofHours(1));
        now.set(now.get().plus(Duration.ofMinutes(2)));
        cache.put("d", payload("4"), Duration.ofHours(1));
        assertThat(cache.size()).isEqualTo(3);
        assertThat(cache.get("b")).isNotNull();
        assertThat(cache.get("c")).isNotNull();
        cache.put("e", payload("5"), Duration.ofHours(1));
        assertThat(cache.size()).isEqualTo(3);
        assertThat(cache.get("d")).isNull();
        assertThat(cache.get("e")).isNotNull();
    }

    private long sizeOfOne() {
        McpReplayCache probe = new McpReplayCache(clock);
        probe.put("p", payload("x".repeat(1000)), Duration.ofHours(1));
        return probe.bytes();
    }

    private static McpCallPayload payload(String text) {
        return new McpCallPayload(List.of(Map.of("type", "text", "text", text)), Map.of("v", text), false);
    }
}
