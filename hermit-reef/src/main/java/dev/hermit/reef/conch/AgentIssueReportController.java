package dev.hermit.reef.conch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.reef.conch.IssueReportModels.SubmitIssueReportRequest;
import dev.hermit.reef.conch.IssueReportModels.SubmittedIssueReportResponse;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.security.AgentPrincipal;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ApiResponse;
import dev.hermit.reef.web.ReefErrorCode;
import dev.hermit.reef.web.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import org.springframework.web.bind.annotation.PostMapping;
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
    private final ObjectMapper objectMapper;

    public AgentIssueReportController(IssueReportService service, ObjectMapper objectMapper) {
        this.service = service;
        this.objectMapper = objectMapper;
    }

    @PostMapping
    public ApiResponse<SubmittedIssueReportResponse> submit(HttpServletRequest request) throws IOException {
        AgentPrincipal principal = AgentAccessFilter.principal(request);
        if (principal == null) {
            throw new ApiException(401, ReefErrorCode.UNAUTHORIZED, ReefErrorCode.UNAUTHORIZED.message());
        }
        byte[] raw = readBounded(request, IssueReportService.MAX_BODY_BYTES);
        SubmitIssueReportRequest body = null;
        if (raw.length > 0) {
            try {
                body = objectMapper.readValue(raw, SubmitIssueReportRequest.class);
            } catch (JsonProcessingException ex) {
                throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "请求体不是合法的 JSON");
            }
        }
        String instanceId = request.getHeader(AgentAccessFilter.INSTANCE_HEADER);
        // 配置令牌是共用的，没有提交人：不记到初始管理员名下，也不占他的额度。
        boolean owned = principal.tokenId() != null;
        SubmittedIssueReportResponse response = service.submit(
                instanceId, owned ? principal.userId() : null, owned ? principal.username() : null, body);
        return ApiResponse.ok(response, TraceIds.current(request));
    }

    static byte[] readBounded(HttpServletRequest request, int maxBytes) throws IOException {
        long declared = request.getContentLengthLong();
        if (declared > maxBytes) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "请求体超出上限");
        }
        InputStream input = request.getInputStream();
        ByteArrayOutputStream output = new ByteArrayOutputStream(declared > 0 ? (int) declared : 256);
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "请求体超出上限");
            }
            output.write(buffer, 0, read);
        }
        return output.toByteArray();
    }
}
