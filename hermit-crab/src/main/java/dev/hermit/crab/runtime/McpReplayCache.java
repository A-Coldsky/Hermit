package dev.hermit.crab.runtime;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.upstream.McpCallPayload;

/**
 * driver: mcp 幂等回放的内存副本：保留上游原始的 content / structuredContent / upstreamToolError。
 * 只是为了保真，丢了也能从持久化的信封还原，所以按条数和总字节数封顶，超了淘汰最久没用的，过期的不回放。
 */
final class McpReplayCache {
    static final int MAX_ENTRIES = 2048;
    static final long MAX_BYTES = 64L * 1024 * 1024;

    private final Clock clock;
    private final int maxEntries;
    private final long maxBytes;
    private final LinkedHashMap<String, Entry> entries = new LinkedHashMap<>(64, 0.75f, true);
    private long totalBytes;

    McpReplayCache(Clock clock) {
        this(clock, MAX_ENTRIES, MAX_BYTES);
    }

    McpReplayCache(Clock clock, int maxEntries, long maxBytes) {
        this.clock = clock;
        this.maxEntries = maxEntries;
        this.maxBytes = maxBytes;
    }

    synchronized void put(String key, McpCallPayload payload, Duration ttl) {
        removeLocked(key);
        long size = sizeOf(payload);
        if (size > maxBytes) {
            return;
        }
        Instant now = clock.instant();
        if (entries.size() >= maxEntries || totalBytes + size > maxBytes) {
            Iterator<Map.Entry<String, Entry>> expired = entries.entrySet().iterator();
            while (expired.hasNext()) {
                Entry entry = expired.next().getValue();
                if (!entry.expiresAt.isAfter(now)) {
                    totalBytes -= entry.bytes;
                    expired.remove();
                }
            }
        }
        Iterator<Map.Entry<String, Entry>> eldest = entries.entrySet().iterator();
        while (eldest.hasNext() && (entries.size() >= maxEntries || totalBytes + size > maxBytes)) {
            totalBytes -= eldest.next().getValue().bytes;
            eldest.remove();
        }
        entries.put(key, new Entry(payload, now.plus(ttl), size));
        totalBytes += size;
    }

    synchronized McpCallPayload get(String key) {
        Entry entry = entries.get(key);
        if (entry == null) {
            return null;
        }
        if (!entry.expiresAt.isAfter(clock.instant())) {
            removeLocked(key);
            return null;
        }
        return entry.payload;
    }

    synchronized void remove(String key) {
        removeLocked(key);
    }

    synchronized int size() {
        return entries.size();
    }

    synchronized long bytes() {
        return totalBytes;
    }

    private void removeLocked(String key) {
        Entry removed = entries.remove(key);
        if (removed != null) {
            totalBytes -= removed.bytes;
        }
    }

    /** 按 JSON 字符数估算，够用来封顶。 */
    private static long sizeOf(McpCallPayload payload) {
        long size = 64;
        if (payload.content() != null) {
            size += ApiJson.write(payload.content()).length();
        }
        if (payload.structuredContent() != null) {
            size += ApiJson.write(payload.structuredContent()).length();
        }
        return size;
    }

    private record Entry(McpCallPayload payload, Instant expiresAt, long bytes) {
    }
}
