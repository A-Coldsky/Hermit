package dev.hermit.reef.conch;

import com.fasterxml.jackson.databind.JsonNode;
import dev.hermit.common.validate.ValidationIssue;
import java.time.Instant;
import java.util.List;

record SubmissionRow(
        long id,
        String conch,
        String version,
        String sha256,
        String minCrabVersion,
        String driver,
        String title,
        String yamlPath,
        String validationJson,
        String diffJson,
        String submitNote,
        SubmissionStatus status,
        String submittedBy,
        Instant submittedAt,
        String reviewedBy,
        Instant reviewedAt,
        String reviewComment,
        String iconSha256,
        String iconContentType,
        Integer iconSizeBytes,
        Integer iconWidth,
        Integer iconHeight,
        String readmeSha256,
        Integer readmeSizeBytes) {
}

record SubmissionSummary(
        long id,
        String conch,
        String version,
        String sha256,
        String minCrabVersion,
        String driver,
        String title,
        SubmissionStatus status,
        String submitNote,
        String submittedBy,
        Instant submittedAt,
        String reviewedBy,
        Instant reviewedAt,
        String reviewComment,
        int warningCount,
        String iconSha256,
        String readmeSha256) {
}

record SubmissionDetail(
        long id,
        String conch,
        String version,
        String sha256,
        String minCrabVersion,
        String driver,
        String title,
        SubmissionStatus status,
        String submitNote,
        String submittedBy,
        Instant submittedAt,
        String reviewedBy,
        Instant reviewedAt,
        String reviewComment,
        List<ValidationIssue> warnings,
        JsonNode diff,
        String currentPublishedVersion,
        boolean conchDisabled,
        boolean versionConflict,
        String authUse,
        String authMinVersion,
        List<String> authExports,
        List<String> authAllowHosts,
        String iconSha256,
        String currentIconSha256,
        String readmeSha256,
        String currentReadmeSha256,
        String currentOwner,
        boolean ownerConflict) {
}

record SubmissionReadmeView(long id, String sha256, String markdown) {
}

record PendingCountResponse(long count) {
}
