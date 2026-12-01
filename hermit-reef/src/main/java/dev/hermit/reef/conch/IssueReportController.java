package dev.hermit.reef.conch;

import dev.hermit.reef.conch.IssueReportModels.IssueOpenCountResponse;
import dev.hermit.reef.conch.IssueReportModels.IssueReportList;
import dev.hermit.reef.conch.IssueReportModels.IssueReportView;
import dev.hermit.reef.conch.IssueReportModels.UpdateIssueStatusRequest;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ApiResponse;
import dev.hermit.reef.web.ReefErrorCode;
import dev.hermit.reef.web.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin/issue-reports")
public class IssueReportController {

    private final IssueReportService service;

    public IssueReportController(IssueReportService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<IssueReportList> list(
            @RequestParam(name = "conch", required = false) String conch,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "limit", defaultValue = "20") int limit,
            HttpServletRequest request) {
        return ApiResponse.ok(
                service.list(conch, status, page, limit, actor(), isAdmin()),
                TraceIds.current(request));
    }

    @GetMapping("/open-count")
    public ApiResponse<IssueOpenCountResponse> openCount(
            @RequestParam(name = "conch", required = false) String conch,
            HttpServletRequest request) {
        return ApiResponse.ok(new IssueOpenCountResponse(service.openCount(conch)), TraceIds.current(request));
    }

    @GetMapping("/{id}")
    public ApiResponse<IssueReportView> get(@PathVariable("id") long id, HttpServletRequest request) {
        return ApiResponse.ok(service.get(id, actor(), isAdmin()), TraceIds.current(request));
    }

    @PostMapping("/{id}/status")
    public ApiResponse<IssueReportView> updateStatus(
            @PathVariable("id") long id,
            @RequestBody(required = false) UpdateIssueStatusRequest body,
            HttpServletRequest request) {
        return ApiResponse.ok(
                service.updateStatus(id, body, actor(), isAdmin()),
                TraceIds.current(request));
    }

    private static String actor() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null || authentication.getName() == null || authentication.getName().isBlank()) {
            throw new ApiException(401, ReefErrorCode.UNAUTHORIZED, ReefErrorCode.UNAUTHORIZED.message());
        }
        return authentication.getName();
    }

    private static boolean isAdmin() {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null) {
            return false;
        }
        for (GrantedAuthority authority : authentication.getAuthorities()) {
            if ("ROLE_ADMIN".equals(authority.getAuthority())) {
                return true;
            }
        }
        return false;
    }
}
