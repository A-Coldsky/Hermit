package dev.hermit.reef.conch;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * 故障报告的进程内限速：每个 Crab 实例、每个提交人、以及全部不记名令牌各有一个每小时额度。
 * 实例编号是客户端自己报的，换编号绕不过提交人和不记名这两个额度。只记成功入库的报告，重启后清零。
 */
final class IssueReportRateLimiter {
    static final Duration WINDOW = Duration.ofHours(1);
    static final int PER_INSTANCE = 20;
    static final int PER_REPORTER = 60;
    static final int UNOWNED_TOTAL = 200;
    static final String LIMITED = "故障报告提交太频繁，请一小时后再试。";

    private final Map<String, ArrayDeque<Instant>> windows = new HashMap<>();

    /** 三个额度都还有余量时返回 true；不占用额度，入库成功后再调 {@link #record}。 */
    synchronized boolean allowed(String instanceId, Long reporterUserId, Instant now) {
        return count(instanceKey(instanceId), now) < PER_INSTANCE
                && (reporterUserId == null
                        ? count(UNOWNED_KEY, now) < UNOWNED_TOTAL
                        : count(reporterKey(reporterUserId), now) < PER_REPORTER);
    }

    synchronized void record(String instanceId, Long reporterUserId, Instant now) {
        windows.computeIfAbsent(instanceKey(instanceId), key -> new ArrayDeque<>()).addLast(now);
        windows.computeIfAbsent(reporterUserId == null ? UNOWNED_KEY : reporterKey(reporterUserId),
                key -> new ArrayDeque<>()).addLast(now);
        Iterator<Map.Entry<String, ArrayDeque<Instant>>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            ArrayDeque<Instant> window = it.next().getValue();
            trim(window, now);
            if (window.isEmpty()) {
                it.remove();
            }
        }
    }

    synchronized void reset() {
        windows.clear();
    }

    private static final String UNOWNED_KEY = "unowned";

    private int count(String key, Instant now) {
        ArrayDeque<Instant> window = windows.get(key);
        if (window == null) {
            return 0;
        }
        trim(window, now);
        return window.size();
    }

    private static void trim(ArrayDeque<Instant> window, Instant now) {
        Instant cutoff = now.minus(WINDOW);
        while (!window.isEmpty() && !window.peekFirst().isAfter(cutoff)) {
            window.pollFirst();
        }
    }

    private static String instanceKey(String instanceId) {
        return "instance:" + instanceId;
    }

    private static String reporterKey(Long userId) {
        return "user:" + userId;
    }
}
