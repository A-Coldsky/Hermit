package dev.hermit.reef.conch;

import java.time.Instant;
import java.util.List;

/**
 * 规则故障报告相关视图与请求 DTO。
 * 所有字段仅包含调用元信息、已脱敏错误摘要、脱敏步骤轨迹与用户手填说明，不包含凭证、Cookie、账号或业务正文。
 */
public final class IssueReportModels {

    private IssueReportModels() {
    }

    public record IssueReportStep(
            int index,
            String type,
            long durationMillis,
            String method,
            String path,
            Integer status,
            Integer extractCount) {
    }

    public record IssueReportView(
            long id,
            String conch,
            String conchVersion,
            String action,
            String traceId,
            String instanceId,
            String crabVersion,
            Long reporterUserId,
            String reporterUsername,
            String errorCode,
            String errorMessage,
            Integer stepIndex,
            String stepType,
            List<IssueReportStep> steps,
            String userNote,
            String status,
            String resolutionNote,
            String fixedVersion,
            String resolvedBy,
            Instant resolvedAt,
            Instant occurredAt,
            Instant createdAt,
            boolean canManage) {
    }

    public record IssueReportList(List<IssueReportView> items, long total, long openCount) {
    }

    public record IssueOpenCountResponse(long openCount) {
    }

    public record SubmitIssueReportRequest(
            String traceId,
            String conch,
            String conchVersion,
            String action,
            String crabVersion,
            String errorCode,
            String errorMessage,
            Integer stepIndex,
            String stepType,
            List<IssueReportStep> steps,
            String userNote,
            Instant occurredAt) {
    }

    public record SubmittedIssueReportResponse(
            long id,
            String conch,
            String conchVersion,
            String action,
            String traceId,
            String status,
            Instant createdAt) {
    }

    public record UpdateIssueStatusRequest(
            String status,
            String resolutionNote,
            String fixedVersion) {
    }
}
