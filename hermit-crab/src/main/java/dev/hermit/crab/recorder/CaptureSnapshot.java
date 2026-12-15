package dev.hermit.crab.recorder;

import java.time.Instant;
import java.util.List;

/**
 * Confirmed, memory-only, fully redacted capture snapshot created by the user in Crab console.
 * Can be exported as redacted HAR 1.2 or read by local developer-mode MCP authoring tools.
 */
public record CaptureSnapshot(
        String id,
        String title,
        Instant createdAt,
        String source,
        List<String> origins,
        List<String> cookieNames,
        boolean hasRedirects,
        boolean hasDownloads,
        boolean hasUploads,
        List<RecordedEntry> entries,
        List<String> unmaskedKeys
) {
    public CaptureSnapshot(
            String id,
            String title,
            Instant createdAt,
            String source,
            List<String> origins,
            List<String> cookieNames,
            boolean hasRedirects,
            boolean hasDownloads,
            boolean hasUploads,
            List<RecordedEntry> entries
    ) {
        this(id, title, createdAt, source, origins, cookieNames, hasRedirects, hasDownloads, hasUploads, entries, List.of());
    }

    public CaptureSnapshot(
            String id,
            String title,
            Instant createdAt,
            String source,
            List<String> origins,
            List<String> cookieNames,
            boolean hasRedirects,
            boolean hasDownloads,
            List<RecordedEntry> entries
    ) {
        this(id, title, createdAt, source, origins, cookieNames, hasRedirects, hasDownloads, false, entries, List.of());
    }

    public CaptureSnapshot {
        id = id == null ? "" : id;
        title = title == null ? "" : title;
        createdAt = createdAt == null ? Instant.EPOCH : createdAt;
        source = source == null ? "chrome_launch" : source;
        origins = origins == null ? List.of() : List.copyOf(origins);
        cookieNames = cookieNames == null ? List.of() : List.copyOf(cookieNames);
        entries = entries == null ? List.of() : List.copyOf(entries);
        unmaskedKeys = unmaskedKeys == null ? List.of() : List.copyOf(unmaskedKeys);
    }
}
