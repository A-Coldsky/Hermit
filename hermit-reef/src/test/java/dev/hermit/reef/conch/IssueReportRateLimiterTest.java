package dev.hermit.reef.conch;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.Test;

class IssueReportRateLimiterTest {
    private static final Instant NOW = Instant.parse("2026-12-03T00:00:00Z");

    /** 检查和占用是一步：并发的请求不会一起越过上限。 */
    @Test
    void concurrentCallersCannotExceedTheQuota() throws Exception {
        IssueReportRateLimiter limiter = new IssueReportRateLimiter();
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Callable<Boolean>> calls = new ArrayList<>();
            for (int i = 0; i < 200; i++) {
                calls.add(() -> limiter.tryAcquire("instance-a", 7L, NOW));
            }
            int granted = 0;
            for (Future<Boolean> result : pool.invokeAll(calls)) {
                if (result.get()) {
                    granted++;
                }
            }
            assertThat(granted).isEqualTo(IssueReportRateLimiter.PER_INSTANCE);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void releasedSlotsCanBeUsedAgainAndTheWindowSlides() {
        IssueReportRateLimiter limiter = new IssueReportRateLimiter();
        for (int i = 0; i < IssueReportRateLimiter.PER_INSTANCE; i++) {
            assertThat(limiter.tryAcquire("instance-a", null, NOW)).isTrue();
        }
        assertThat(limiter.tryAcquire("instance-a", null, NOW)).isFalse();
        limiter.release("instance-a", null, NOW);
        assertThat(limiter.tryAcquire("instance-a", null, NOW)).isTrue();
        assertThat(limiter.tryAcquire("instance-a", null, NOW.plus(IssueReportRateLimiter.WINDOW))).isTrue();
    }
}
