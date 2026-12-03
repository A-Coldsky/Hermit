package dev.hermit.reef.conch;

import dev.hermit.reef.conch.IssueReportModels.SubmitIssueReportRequest;
import dev.hermit.reef.conch.IssueReportModels.SubmittedIssueReportResponse;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.security.AgentPrincipal;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ApiResponse;
import dev.hermit.reef.web.ReefErrorCode;
import dev.hermit.reef.web.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 供已连接 Reef 的 Crab 控制台主动上报一条脱敏后的官方规则包调用故障。
 * 归属个人连接令牌会记录提交人；无主静态连接令牌也允许上报（仅按实例去重，不填提交人）。
 */
@RestController
@RequestMapping("/agent/issue-reports")
public class AgentIssueReportController {

    private final IssueReportService service;

    public AgentIssueReportController(IssueReportService service) {
        this.service = service;
    }

    @PostMapping
    public ApiResponse<SubmittedIssueReportResponse> submit(
            @RequestBody(required = false) SubmitIssueReportRequest body,
            HttpServletRequest request) {
        AgentPrincipal principal = AgentAccessFilter.principal(request);
        if (principal == null) {
            throw new ApiException(401, ReefErrorCode.UNAUTHORIZED, ReefErrorCode.UNAUTHORIZED.message());
        }
        if (request.getContentLengthLong() > IssueReportService.MAX_BODY_BYTES) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "请求体超出上限");
        }
        String instanceId = request.getHeader(AgentAccessFilter.INSTANCE_HEADER);
        // 配置令牌是共用的，没有提交人：不记到初始管理员名下，也不占他的额度。
        boolean owned = principal.tokenId() != null;
        SubmittedIssueReportResponse response = service.submit(
                instanceId, owned ? principal.userId() : null, owned ? principal.username() : null, body);
        return ApiResponse.ok(response, TraceIds.current(request));
    }
}
