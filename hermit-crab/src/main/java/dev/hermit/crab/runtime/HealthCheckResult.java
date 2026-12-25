package dev.hermit.crab.runtime;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/** Crab 控制台按需执行规则包 {@code health_check} 后的结构化结果。 */
public record HealthCheckResult(
        String conch,
        String version,
        String source,
        String account,
        boolean passed,
        boolean loginInputRequired,
        int passedCount,
        int failedCount,
        int skippedCount,
        long totalDurationMillis,
        Instant checkedAt,
        List<Item> items
) {
    public static final String STATUS_PASSED = "PASSED";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_SKIPPED = "SKIPPED";

    public record Item(
            String action,
            String title,
            Map<String, Object> input,
            String status,
            long durationMillis,
            String traceId,
            String errorCode,
            String message
    ) {
        public Item {
            input = input == null ? Map.of() : Map.copyOf(input);
        }
    }

    public HealthCheckResult {
        items = items == null ? List.of() : List.copyOf(items);
    }
}
