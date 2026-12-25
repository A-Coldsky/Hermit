package dev.hermit.reef.retention;

public record PurgeCounts(
        int failureReports,
        int rollbackEvents,
        int loginFailures,
        int hourlyCounts,
        int auditLogs,
        int alerts,
        int issueReports) {

    public int total() {
        return failureReports + rollbackEvents + loginFailures + hourlyCounts + auditLogs + alerts + issueReports;
    }
}
