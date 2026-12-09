package dev.hermit.reef.admin;

public record SiteSettingsResponse(
        String author,
        String latestCrabVersion,
        String minCrabVersion,
        int offlineGraceHours) {
}
