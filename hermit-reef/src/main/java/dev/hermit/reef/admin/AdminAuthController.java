package dev.hermit.reef.admin;

import com.fasterxml.jackson.databind.JsonNode;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ApiResponse;
import dev.hermit.reef.web.ReefErrorCode;
import dev.hermit.reef.web.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/admin")
public class AdminAuthController {

    private final LoginService loginService;
    private final AdminUsers users;
    private final SiteSettingsService siteSettings;

    public AdminAuthController(LoginService loginService, AdminUsers users, SiteSettingsService siteSettings) {
        this.loginService = loginService;
        this.users = users;
        this.siteSettings = siteSettings;
    }

    @GetMapping("/meta")
    public ApiResponse<SiteMetaResponse> meta(HttpServletRequest request) {
        return ApiResponse.ok(new SiteMetaResponse(siteSettings.currentAuthor()), TraceIds.current(request));
    }

    @GetMapping("/settings")
    public ApiResponse<SiteSettingsResponse> settings(HttpServletRequest request) {
        return ApiResponse.ok(siteSettings.currentSettings(), TraceIds.current(request));
    }

    @GetMapping("/settings/crab-version-impact")
    public ApiResponse<CrabVersionImpactResponse> crabVersionImpact(
            @RequestParam(name = "minVersion", required = false) String minVersion,
            @RequestParam(name = "activeDays", required = false) Integer activeDays,
            HttpServletRequest request) {
        return ApiResponse.ok(siteSettings.previewMinVersionImpact(minVersion, activeDays), TraceIds.current(request));
    }

    @PutMapping("/settings")
    public ApiResponse<SiteSettingsResponse> updateSettings(
            @RequestBody JsonNode body, Authentication authentication, HttpServletRequest request) {
        if (body == null || !body.isObject()) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "输入无效");
        }
        String author = optionalText(body, "author");
        String latestCrabVersion = optionalText(body, "latestCrabVersion");
        boolean minPresent = body.has("minCrabVersion");
        String minCrabVersion = minPresent ? optionalText(body, "minCrabVersion") : null;
        boolean gracePresent = body.has("offlineGraceHours");
        Integer offlineGraceHours = gracePresent ? optionalInt(body, "offlineGraceHours") : null;
        SiteSettingsRequest parsed = new SiteSettingsRequest(
                author, latestCrabVersion, minCrabVersion, offlineGraceHours);
        SiteSettingsResponse saved = siteSettings.updateSettings(
                parsed, minPresent, gracePresent, authentication.getName());
        return ApiResponse.ok(saved, TraceIds.current(request));
    }

    private static String optionalText(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual()) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "输入无效");
        }
        return node.asText();
    }

    private static Integer optionalInt(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isIntegralNumber() || !node.canConvertToInt()) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, "离线宽限时间必须是整数（小时）");
        }
        return node.intValue();
    }

    @PostMapping("/login")
    public ResponseEntity<ApiResponse<?>> login(@Valid @RequestBody LoginRequest request,
            HttpServletRequest httpRequest, HttpServletResponse httpResponse) {
        httpResponse.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        String traceId = TraceIds.current(httpRequest);
        LoginAttempt attempt = loginService.authenticate(request.username(), request.password());
        if (attempt instanceof LoginAttempt.Success success) {
            return ResponseEntity.ok(ApiResponse.ok(success.login(), traceId));
        }
        LoginAttempt.Failure failure = (LoginAttempt.Failure) attempt;
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(ApiResponse.fail(ReefErrorCode.UNAUTHORIZED, failure.message(), failure.data(), traceId));
    }

    @GetMapping("/me")
    public ApiResponse<MeResponse> me(HttpServletRequest request) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        AdminAccount account = users.find(authentication.getName());
        if (account == null || account.disabled()) {
            throw new ApiException(401, ReefErrorCode.UNAUTHORIZED, ReefErrorCode.UNAUTHORIZED.message());
        }
        return ApiResponse.ok(new MeResponse(account.username(), account.role()), TraceIds.current(request));
    }
}
