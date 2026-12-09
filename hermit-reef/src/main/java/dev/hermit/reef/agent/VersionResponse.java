package dev.hermit.reef.agent;

import java.time.Instant;
import java.util.Map;

public record VersionResponse(
        String latestVersion,
        String downloadUrl,
        String minRequiredVersion,
        int offlineGraceHours,
        Instant serverTime,
        Map<String, Object> lease,
        String leaseSignature) {
}
