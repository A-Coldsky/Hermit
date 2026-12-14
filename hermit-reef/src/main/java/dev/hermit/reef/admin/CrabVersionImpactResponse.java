package dev.hermit.reef.admin;

import java.time.Instant;
import java.util.List;

/**
 * 管理员调高「最低要求 Crab 版本」门禁前的受影响客户端预览结果。
 * 统计口径同时区分近 {@code activeDays} 天活跃实例与历史累计实例，避免僵尸实例误导决策。
 */
public record CrabVersionImpactResponse(
        String candidateMinVersion,
        int activeDays,
        int totalInstances,
        int activeInstances,
        int affectedActiveCount,
        int affectedTotalCount,
        int unknownVersionActiveCount,
        int unknownVersionTotalCount,
        List<VersionBucket> versionDistribution,
        List<AffectedInstance> affectedSamples) {

    public record VersionBucket(
            String version,
            int activeCount,
            int totalCount,
            boolean belowMin,
            boolean unknown) {
    }

    public record AffectedInstance(
            String owner,
            String instanceId,
            String tokenName,
            String crabVersion,
            Instant lastSeenAt,
            boolean active,
            String reason) {
    }
}
