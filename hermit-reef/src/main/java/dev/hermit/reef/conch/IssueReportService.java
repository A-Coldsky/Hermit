package dev.hermit.reef.conch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.version.SemVer;
import dev.hermit.reef.audit.AuditAction;
import dev.hermit.reef.audit.AuditService;
import dev.hermit.reef.conch.IssueReportModels.IssueReportList;
import dev.hermit.reef.conch.IssueReportModels.IssueReportStep;
import dev.hermit.reef.conch.IssueReportModels.IssueReportView;
import dev.hermit.reef.conch.IssueReportModels.SubmitIssueReportRequest;
import dev.hermit.reef.conch.IssueReportModels.SubmittedIssueReportResponse;
import dev.hermit.reef.conch.IssueReportModels.UpdateIssueStatusRequest;
import dev.hermit.reef.conch.IssueReportRepository.IssueReportRow;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ReefErrorCode;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

@Service
public class IssueReportService {

    static final int MAX_BODY_BYTES = 64 * 1024;
    static final int MAX_STEPS_JSON_BYTES = 32 * 1024;
    static final int MAX_STEPS = 64;
    static final int MAX_TRACE_ID_LENGTH = 128;
    static final int MAX_CRAB_VERSION_LENGTH = 64;
    static final int MAX_ERROR_MESSAGE_LENGTH = 500;
    static final int MAX_USER_NOTE_LENGTH = 500;
    static final int MAX_RESOLUTION_NOTE_LENGTH = 500;
    static final int MAX_STEP_TYPE_LENGTH = 64;
    static final int MAX_STEP_PATH_LENGTH = 256;
    static final int MAX_STEP_METHOD_LENGTH = 16;
    static final int DEFAULT_LIMIT = 20;
    static final int MAX_LIMIT = 100;
    static final String DUPLICATE_REPORT = "这条调用记录已经上报过故障报告，无需重复提交。";
    static final String MANAGE_FORBIDDEN = "只有管理员、规则包维护者或该报告的提交者可以更新处理状态";

    private static final Pattern IDENTIFIER = Pattern.compile("^[a-z][a-z0-9_]{1,63}$");
    private static final Pattern HTTP_METHOD = Pattern.compile("^[A-Z]{2,16}$");
    private static final Set<String> STATUSES = Set.of("OPEN", "RESOLVED", "WONT_FIX");
    private static final Duration MAX_FUTURE_SKEW = Duration.ofDays(1);

    private final IssueReportRepository repository;
    private final ConchRepository conchRepository;
    private final AuditService audit;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final IssueReportRateLimiter rateLimiter = new IssueReportRateLimiter();

    /** 仅供测试清空限速计数。 */
    void resetRateLimits() {
        rateLimiter.reset();
    }

    public IssueReportService(
            IssueReportRepository repository,
            ConchRepository conchRepository,
            AuditService audit,
            ObjectMapper objectMapper,
            Clock clock) {
        this.repository = repository;
        this.conchRepository = conchRepository;
        this.audit = audit;
        this.objectMapper = objectMapper;
        this.clock = clock;
    }

    public SubmittedIssueReportResponse submit(
            String instanceId,
            Long reporterUserId,
            String reporterUsername,
            SubmitIssueReportRequest request) {
        if (request == null) {
            throw invalid("请求体不能为空");
        }
        String traceId = requireClean(request.traceId(), MAX_TRACE_ID_LENGTH, false, "traceId 无效");
        String conch = requireIdentifier(request.conch(), "规则包名称无效");
        String action = requireIdentifier(request.action(), "能力名称无效");
        String conchVersion = parseVersion(request.conchVersion(), "规则包版本无效");
        String crabVersion = requireClean(request.crabVersion(), MAX_CRAB_VERSION_LENGTH, false, "Crab 版本无效");
        String errorCode = parseErrorCode(request.errorCode());
        String errorMessage = optionalClean(request.errorMessage(), MAX_ERROR_MESSAGE_LENGTH, true, "错误摘要过长或包含非法字符");
        String userNote = optionalClean(request.userNote(), MAX_USER_NOTE_LENGTH, true, "补充说明不能超过 500 字");
        Integer stepIndex = validateStepIndex(request.stepIndex());
        String stepType = optionalClean(request.stepType(), MAX_STEP_TYPE_LENGTH, false, "步骤类型无效");
        Instant occurredAt = validateOccurredAt(request.occurredAt());
        List<IssueReportStep> sanitizedSteps = sanitizeSteps(request.steps());
        String stepsJson = writeStepsJson(sanitizedSteps);

        boolean hasPublished = conchRepository.listByConch(conch).stream()
                .anyMatch(row -> "PUBLISHED".equals(row.status()));
        if (!hasPublished) {
            throw new ApiException(404, ReefErrorCode.NOT_FOUND, "规则包不存在或尚未发布");
        }

        Instant now = clock.instant();
        if (!rateLimiter.tryAcquire(instanceId, reporterUserId, now)) {
            throw new ApiException(429, ReefErrorCode.CONFLICT, IssueReportRateLimiter.LIMITED);
        }
        String normalizedReporter = reporterUsername == null || reporterUsername.isBlank() ? null : reporterUsername;
        IssueReportRow row = new IssueReportRow(
                0L,
                conch,
                conchVersion,
                action,
                traceId,
                instanceId,
                crabVersion,
                reporterUserId,
                normalizedReporter,
                errorCode,
                errorMessage,
                stepIndex,
                stepType,
                stepsJson,
                userNote,
                "OPEN",
                null,
                null,
                null,
                null,
                occurredAt,
                now);
        long id;
        try {
            id = repository.insert(row);
        } catch (DuplicateKeyException ex) {
            rateLimiter.release(instanceId, reporterUserId, now);
            throw new ApiException(409, ReefErrorCode.CONFLICT, DUPLICATE_REPORT);
        } catch (RuntimeException ex) {
            rateLimiter.release(instanceId, reporterUserId, now);
            throw ex;
        }
        return new SubmittedIssueReportResponse(id, conch, conchVersion, action, traceId, "OPEN", now);
    }

    public IssueReportList list(String conch, String status, int page, int limit, String actor, boolean admin) {
        String conchFilter = normalizeConchFilter(conch);
        String statusFilter = normalizeStatusFilter(status);
        int safePage = Math.max(1, page);
        int safeLimit = limit <= 0 ? DEFAULT_LIMIT : Math.min(limit, MAX_LIMIT);
        long offset = (long) (safePage - 1) * safeLimit;
        if (offset > Integer.MAX_VALUE) {
            throw ApiException.invalidInput();
        }
        List<IssueReportRow> rows = repository.list(conchFilter, statusFilter, safeLimit, (int) offset);
        long total = repository.count(conchFilter, statusFilter);
        long openCount = conchFilter == null ? repository.countOpen() : repository.countOpen(conchFilter);
        Map<String, Boolean> maintainerCache = new HashMap<>();
        List<IssueReportView> views = new ArrayList<>(rows.size());
        for (IssueReportRow row : rows) {
            views.add(toView(row, canManage(row, actor, admin, maintainerCache)));
        }
        return new IssueReportList(List.copyOf(views), total, openCount);
    }

    public IssueReportView get(long id, String actor, boolean admin) {
        IssueReportRow row = repository.findById(id).orElseThrow(IssueReportService::notFound);
        return toView(row, canManage(row, actor, admin, new HashMap<>()));
    }

    public long openCount(String conch) {
        String conchFilter = normalizeConchFilter(conch);
        return conchFilter == null ? repository.countOpen() : repository.countOpen(conchFilter);
    }

    public IssueReportView updateStatus(long id, UpdateIssueStatusRequest request, String actor, boolean admin) {
        if (request == null) {
            throw invalid("请求体不能为空");
        }
        IssueReportRow existing = repository.findById(id).orElseThrow(IssueReportService::notFound);
        if (!canManage(existing, actor, admin, new HashMap<>())) {
            throw new ApiException(403, ReefErrorCode.FORBIDDEN, MANAGE_FORBIDDEN);
        }
        String nextStatus = request.status() == null ? "" : request.status().trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(nextStatus)) {
            throw invalid("状态仅支持 OPEN、RESOLVED 或 WONT_FIX");
        }
        String resolutionNote = optionalClean(
                request.resolutionNote(), MAX_RESOLUTION_NOTE_LENGTH, true, "处理备注不能超过 500 字");
        String fixedVersion = null;
        if ("RESOLVED".equals(nextStatus) && request.fixedVersion() != null && !request.fixedVersion().isBlank()) {
            fixedVersion = parseVersion(request.fixedVersion(), "修复版本号无效");
        }
        String resolvedBy = "OPEN".equals(nextStatus) ? null : actor;
        Instant resolvedAt = "OPEN".equals(nextStatus) ? null : clock.instant();
        if (repository.updateStatus(id, nextStatus, resolutionNote, fixedVersion, resolvedBy, resolvedAt) != 1) {
            throw notFound();
        }
        audit.record(
                actor,
                AuditAction.ISSUE_REPORT_STATUS_UPDATED,
                existing.conch(),
                fixedVersion != null ? fixedVersion : existing.conchVersion(),
                "issue#" + id + " " + existing.status() + "->" + nextStatus);
        IssueReportRow updated = repository.findById(id).orElseThrow(IssueReportService::notFound);
        return toView(updated, true);
    }

    private boolean canManage(IssueReportRow row, String actor, boolean admin, Map<String, Boolean> maintainerCache) {
        if (admin) {
            return true;
        }
        if (actor == null || actor.isBlank()) {
            return false;
        }
        if (actor.equals(row.reporterUsername())) {
            return true;
        }
        return maintainerCache.computeIfAbsent(row.conch(), c -> conchRepository.isConchMaintainer(c, actor));
    }

    private IssueReportView toView(IssueReportRow row, boolean canManage) {
        return new IssueReportView(
                row.id(),
                row.conch(),
                row.conchVersion(),
                row.action(),
                row.traceId(),
                row.instanceId(),
                row.crabVersion(),
                row.reporterUserId(),
                row.reporterUsername(),
                row.errorCode(),
                row.errorMessage(),
                row.stepIndex(),
                row.stepType(),
                readStepsJson(row.stepsJson()),
                row.userNote(),
                row.status(),
                row.resolutionNote(),
                row.fixedVersion(),
                row.resolvedBy(),
                row.resolvedAt(),
                row.occurredAt(),
                row.createdAt(),
                canManage);
    }

    private List<IssueReportStep> sanitizeSteps(List<IssueReportStep> rawSteps) {
        if (rawSteps == null || rawSteps.isEmpty()) {
            return List.of();
        }
        if (rawSteps.size() > MAX_STEPS) {
            throw invalid("步骤数量超出上限");
        }
        List<IssueReportStep> sanitized = new ArrayList<>(rawSteps.size());
        for (IssueReportStep step : rawSteps) {
            if (step == null) {
                throw invalid("步骤条目不能为空");
            }
            if (step.index() < 0 || step.durationMillis() < 0) {
                throw invalid("步骤序号或耗时无效");
            }
            String type = requireClean(step.type(), MAX_STEP_TYPE_LENGTH, false, "步骤类型无效");
            String method = null;
            if (step.method() != null && !step.method().isBlank()) {
                String candidate = step.method().trim().toUpperCase(Locale.ROOT);
                if (candidate.length() > MAX_STEP_METHOD_LENGTH || !HTTP_METHOD.matcher(candidate).matches()) {
                    throw invalid("请求方法无效");
                }
                method = candidate;
            }
            String path = sanitizePath(step.path());
            Integer status = step.status();
            if (status != null && (status < 0 || status > 999)) {
                throw invalid("状态码无效");
            }
            Integer extractCount = step.extractCount();
            if (extractCount != null && extractCount < 0) {
                throw invalid("提取数量无效");
            }
            sanitized.add(new IssueReportStep(
                    step.index(), type, step.durationMillis(), method, path, status, extractCount));
        }
        return List.copyOf(sanitized);
    }

    private static final Pattern PATH_SESSION_PARAM = Pattern.compile(
            "(?i)(;(?:jsessionid|phpsessid|aspsessionid|sid|sessionid)=)([^;/?#]+)");

    /** 兜底剥离 query 和 fragment，并对 ;jsessionid 等路径会话参数打码，即使客户端发来带参数的路径也绝不原样入库。 */
    private static String sanitizePath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String value = rawPath.trim();
        int query = value.indexOf('?');
        if (query >= 0) {
            value = value.substring(0, query);
        }
        int fragment = value.indexOf('#');
        if (fragment >= 0) {
            value = value.substring(0, fragment);
        }
        if (value.isBlank()) {
            return null;
        }
        if (hasForbiddenControl(value, false)) {
            throw invalid("步骤路径包含非法字符");
        }
        value = PATH_SESSION_PARAM.matcher(value).replaceAll("$1***");
        if (value.length() > MAX_STEP_PATH_LENGTH) {
            value = value.substring(0, MAX_STEP_PATH_LENGTH);
        }
        return value;
    }

    private String writeStepsJson(List<IssueReportStep> steps) {
        try {
            String json = objectMapper.writeValueAsString(steps);
            if (json.getBytes(StandardCharsets.UTF_8).length > MAX_STEPS_JSON_BYTES) {
                throw invalid("步骤轨迹超出大小上限");
            }
            return json;
        } catch (JsonProcessingException ex) {
            throw new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
        }
    }

    private List<IssueReportStep> readStepsJson(String json) {
        if (json == null || json.isBlank()) {
            return List.of();
        }
        try {
            List<IssueReportStep> steps = objectMapper.readValue(json, new TypeReference<List<IssueReportStep>>() {
            });
            return steps == null ? List.of() : List.copyOf(steps);
        } catch (IOException ex) {
            return List.of();
        }
    }

    private static final Instant MIN_TIMESTAMP = Instant.parse("1970-01-01T00:00:01Z");
    private static final Instant MAX_TIMESTAMP = Instant.parse("2038-01-19T03:14:07Z");

    private Instant validateOccurredAt(Instant occurredAt) {
        if (occurredAt == null) {
            throw invalid("缺少故障发生时间");
        }
        if (occurredAt.isBefore(MIN_TIMESTAMP)
                || occurredAt.isAfter(MAX_TIMESTAMP)
                || occurredAt.isAfter(clock.instant().plus(MAX_FUTURE_SKEW))) {
            throw invalid("故障发生时间无效");
        }
        return occurredAt;
    }

    private static Integer validateStepIndex(Integer stepIndex) {
        if (stepIndex != null && stepIndex < 0) {
            throw invalid("步骤序号无效");
        }
        return stepIndex;
    }

    private static String requireIdentifier(String value, String message) {
        if (value == null || !IDENTIFIER.matcher(value).matches()) {
            throw invalid(message);
        }
        return value;
    }

    private static String parseVersion(String raw, String message) {
        if (raw == null || raw.isBlank()) {
            throw invalid(message);
        }
        try {
            return SemVer.parse(raw.trim()).toString();
        } catch (IllegalArgumentException ex) {
            throw invalid(message);
        }
    }

    private static String parseErrorCode(String raw) {
        if (raw == null || raw.isBlank()) {
            throw invalid("错误码不能为空");
        }
        try {
            return ErrorCode.valueOf(raw.trim()).name();
        } catch (IllegalArgumentException ex) {
            throw invalid("错误码无效");
        }
    }

    private static String requireClean(String raw, int maxLen, boolean allowMultiline, String message) {
        String cleaned = optionalClean(raw, maxLen, allowMultiline, message);
        if (cleaned == null) {
            throw invalid(message);
        }
        return cleaned;
    }

    private static String optionalClean(String raw, int maxLen, boolean allowMultiline, String message) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > maxLen || hasForbiddenControl(trimmed, allowMultiline)) {
            throw invalid(message);
        }
        return trimmed;
    }

    private static boolean hasForbiddenControl(String value, boolean allowMultiline) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == 0x7f) {
                return true;
            }
            if (c < 0x20) {
                if (allowMultiline && (c == '\n' || c == '\r' || c == '\t')) {
                    continue;
                }
                return true;
            }
        }
        return false;
    }

    private static String normalizeConchFilter(String conch) {
        if (conch == null || conch.isBlank()) {
            return null;
        }
        String trimmed = conch.trim();
        if (trimmed.length() > 128 || !ConchPaths.singleSegment(trimmed)) {
            throw invalid("规则包名称无效");
        }
        return trimmed;
    }

    private static String normalizeStatusFilter(String status) {
        if (status == null || status.isBlank()) {
            return null;
        }
        String upper = status.trim().toUpperCase(Locale.ROOT);
        if (!STATUSES.contains(upper)) {
            throw invalid("状态过滤参数无效");
        }
        return upper;
    }

    private static ApiException invalid(String message) {
        return new ApiException(400, ReefErrorCode.INVALID_INPUT, message);
    }

    private static ApiException notFound() {
        return new ApiException(404, ReefErrorCode.NOT_FOUND, ReefErrorCode.NOT_FOUND.message());
    }
}
