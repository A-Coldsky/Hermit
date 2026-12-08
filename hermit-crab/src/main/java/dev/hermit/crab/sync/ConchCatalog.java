package dev.hermit.crab.sync;

import java.time.Instant;
import java.util.List;

/**
 * Last successful Reef manifest plus this Crab's subscription and install flags.
 * {@code configured} is false when {@code reef.url} is unset; {@code conches} is then empty.
 */
public record ConchCatalog(boolean configured, Instant syncedAt, List<Entry> conches) {
    public ConchCatalog {
        conches = conches == null ? List.of() : List.copyOf(conches);
    }

    public record Entry(
            String conch,
            String version,
            String title,
            String description,
            int capabilityCount,
            boolean subscribed,
            boolean installed,
            String installedVersion,
            boolean disabled,
            boolean localConflict,
            boolean updateAvailable,
            String latestVersion,
            List<String> newRequiredCredentials,
            boolean repairRequired,
            String repairReason,
            String message,
            boolean ruleDisabled,
            String driver,
            String authUse,
            boolean otherReefConflict,
            String iconSha256,
            String owner,
            String readmeSha256
    ) {
        public Entry(
                String conch,
                String version,
                String title,
                String description,
                int capabilityCount,
                boolean subscribed,
                boolean installed,
                String installedVersion,
                boolean disabled,
                boolean localConflict,
                boolean updateAvailable,
                String latestVersion,
                List<String> newRequiredCredentials,
                boolean repairRequired,
                String repairReason,
                String message,
                boolean ruleDisabled,
                String driver,
                String authUse
        ) {
            this(conch, version, title, description, capabilityCount, subscribed, installed, installedVersion,
                    disabled, localConflict, updateAvailable, latestVersion, newRequiredCredentials,
                    repairRequired, repairReason, message, ruleDisabled, driver, authUse, false, null, null, null);
        }

        public Entry(
                String conch,
                String version,
                String title,
                String description,
                int capabilityCount,
                boolean subscribed,
                boolean installed,
                String installedVersion,
                boolean disabled,
                boolean localConflict,
                boolean updateAvailable,
                String latestVersion,
                List<String> newRequiredCredentials,
                boolean repairRequired,
                String repairReason,
                String message,
                boolean ruleDisabled,
                String driver,
                String authUse,
                boolean otherReefConflict
        ) {
            this(conch, version, title, description, capabilityCount, subscribed, installed, installedVersion,
                    disabled, localConflict, updateAvailable, latestVersion, newRequiredCredentials,
                    repairRequired, repairReason, message, ruleDisabled, driver, authUse, otherReefConflict,
                    null, null, null);
        }

        public Entry(
                String conch,
                String version,
                String title,
                String description,
                int capabilityCount,
                boolean subscribed,
                boolean installed,
                String installedVersion,
                boolean disabled,
                boolean localConflict,
                boolean updateAvailable,
                String latestVersion,
                List<String> newRequiredCredentials,
                boolean repairRequired,
                String repairReason,
                String message,
                boolean ruleDisabled,
                String driver,
                String authUse,
                boolean otherReefConflict,
                String iconSha256
        ) {
            this(conch, version, title, description, capabilityCount, subscribed, installed, installedVersion,
                    disabled, localConflict, updateAvailable, latestVersion, newRequiredCredentials,
                    repairRequired, repairReason, message, ruleDisabled, driver, authUse, otherReefConflict,
                    iconSha256, null, null);
        }

        public Entry {
            newRequiredCredentials = newRequiredCredentials == null ? List.of() : List.copyOf(newRequiredCredentials);
        }
    }
}
