package dev.hermit.reef.tide;

import dev.hermit.common.report.CountReport;
import dev.hermit.common.report.FailureReport;
import dev.hermit.common.report.ReportBatch;
import dev.hermit.common.report.RollbackEvent;
import dev.hermit.common.version.SemVer;
import java.time.Duration;
import java.time.Instant;
import java.util.regex.Pattern;

/**
 * conch / 能力名与 hermit-common 的 {@code ^[a-z][a-z0-9_]{1,63}$} 一致。
 * 超长 summary 在 {@link FailureReport} 构造时已按码点截到 200，这里不再拒绝。
 */
final class ReportRules {

    static final int MAX_BODY_BYTES = 1024 * 1024;
    static final int MAX_FAILURES = 500;
    static final int MAX_COUNTS = 500;
    static final int MAX_EVENTS = 50;

    private static final Pattern NAME = Pattern.compile("^[a-z][a-z0-9_]{1,63}$");
    private static final int MAX_CRAB_VERSION = 64;
    private static final int MAX_TRACE_ID = 128;
    private static final int MAX_VERSION = 64;
    private static final int MAX_STEP_TYPE = 64;
    private static final int MAX_REASON = 1024;
    /** 单个实例、单个能力一小时内的成功或失败次数上限，远高于真实流量，防止汇总时 BIGINT 溢出。 */
    static final long MAX_HOURLY_CALLS = 1_000_000_000L;
    /** 平均与 P95 耗时上限（毫秒），一天。 */
    static final long MAX_MILLIS = 86_400_000L;
    /** 允许 Crab 时钟比 Reef 快的幅度；上报时间戳晚于 Reef 当前时间加这个值时拒绝。 */
    static final Duration MAX_HOUR_AHEAD = Duration.ofDays(1);
    /** MySQL 8.4 TIMESTAMP 支持的 UTC 下界与上界，防止在 H2 通过但在 MySQL 入库 500。 */
    static final Instant MIN_TIMESTAMP = Instant.parse("1970-01-01T00:00:01Z");
    static final Instant MAX_TIMESTAMP = Instant.parse("2038-01-19T03:14:07Z");

    private ReportRules() {
    }

    static void check(ReportBatch batch, String instanceHeader, Instant now) {
        if (batch.failures().size() > MAX_FAILURES
                || batch.counts().size() > MAX_COUNTS
                || batch.events().size() > MAX_EVENTS) {
            throw TideErrors.unprocessable();
        }
        if (instanceHeader == null || !instanceHeader.equals(batch.instanceId())) {
            throw TideErrors.unprocessable();
        }
        if (batch.crabVersion().length() > MAX_CRAB_VERSION) {
            throw TideErrors.unprocessable();
        }
        Instant maxAllowed = now.plus(MAX_HOUR_AHEAD);
        for (FailureReport failure : batch.failures()) {
            requireName(failure.conch());
            requireName(failure.action());
            requireVersion(failure.conchVersion());
            requireTimestamp(failure.occurredAt(), maxAllowed);
            if (failure.traceId().length() > MAX_TRACE_ID || length(failure.stepType()) > MAX_STEP_TYPE) {
                throw TideErrors.unprocessable();
            }
        }
        for (CountReport count : batch.counts()) {
            requireName(count.conch());
            requireName(count.action());
            requireVersion(count.conchVersion());
            if (!within(count.success(), MAX_HOURLY_CALLS) || !within(count.failure(), MAX_HOURLY_CALLS)
                    || !within(count.avgMillis(), MAX_MILLIS) || !within(count.p95Millis(), MAX_MILLIS)) {
                throw TideErrors.unprocessable();
            }
            requireTimestamp(count.hourStart(), maxAllowed);
        }
        for (RollbackEvent event : batch.events()) {
            requireName(event.conch());
            requireVersion(event.fromVersion());
            requireVersion(event.toVersion());
            requireTimestamp(event.occurredAt(), maxAllowed);
            if (event.reason().length() > MAX_REASON) {
                throw TideErrors.unprocessable();
            }
        }
    }

    private static void requireTimestamp(Instant value, Instant maxAllowed) {
        if (value == null
                || value.isBefore(MIN_TIMESTAMP)
                || value.isAfter(MAX_TIMESTAMP)
                || value.isAfter(maxAllowed)) {
            throw TideErrors.unprocessable();
        }
    }

    private static void requireName(String name) {
        if (name == null || !NAME.matcher(name).matches()) {
            throw TideErrors.unprocessable();
        }
    }

    private static void requireVersion(String version) {
        if (version == null || version.length() > MAX_VERSION) {
            throw TideErrors.unprocessable();
        }
        SemVer parsed;
        try {
            parsed = SemVer.parse(version);
        } catch (IllegalArgumentException ex) {
            throw TideErrors.unprocessable();
        }
        if (!parsed.toString().equals(version)) {
            throw TideErrors.unprocessable();
        }
    }

    private static boolean within(long value, long max) {
        return value >= 0 && value <= max;
    }

    private static int length(String value) {
        return value == null ? 0 : value.length();
    }
}
