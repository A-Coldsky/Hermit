package dev.hermit.reef.retention;

public record RetentionPolicy(
        String cron,
        String zone,
        int reportRetentionDays,
        int hourlyCountRetentionDays,
        int auditRetentionDays,
        int alertRetentionDays,
        int issueReportRetentionDays,
        int loginFailureLockMinutes) {
}
