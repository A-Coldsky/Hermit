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

    /**
     * 三个额度都还有余量时占一个名额并返回 true。检查和占用在同一把锁里，并发的请求不会一起越过上限；
     * 没有入库（重复提交等）时用 {@link #release} 退回。
     */
    synchronized boolean tryAcquire(String instanceId, Long reporterUserId, Instant now) {
        String ownerKey = ownerKey(reporterUserId);
        if (count(instanceKey(instanceId), now) >= PER_INSTANCE
                || count(ownerKey, now) >= (reporterUserId == null ? UNOWNED_TOTAL : PER_REPORTER)) {
            return false;
        }
        windows.computeIfAbsent(instanceKey(instanceId), key -> new ArrayDeque<>()).addLast(now);
        windows.computeIfAbsent(ownerKey, key -> new ArrayDeque<>()).addLast(now);
        Iterator<Map.Entry<String, ArrayDeque<Instant>>> it = windows.entrySet().iterator();
        while (it.hasNext()) {
            ArrayDeque<Instant> window = it.next().getValue();
            trim(window, now);
            if (window.isEmpty()) {
                it.remove();
            }
        }
        return true;
    }

    synchronized void release(String instanceId, Long reporterUserId, Instant now) {
        for (String key : new String[] {instanceKey(instanceId), ownerKey(reporterUserId)}) {
            ArrayDeque<Instant> window = windows.get(key);
            if (window != null && window.removeLastOccurrence(now) && window.isEmpty()) {
                windows.remove(key);
            }
        }
    }

    private static String ownerKey(Long reporterUserId) {
        return reporterUserId == null ? UNOWNED_KEY : reporterKey(reporterUserId);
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
