package dev.hermit.reef.admin;

public record SiteSettingsRequest(
        String author,
        String latestCrabVersion,
        String minCrabVersion,
        Integer offlineGraceHours) {

    public SiteSettingsRequest(String author, String latestCrabVersion) {
        this(author, latestCrabVersion, null, null);
    }
}
