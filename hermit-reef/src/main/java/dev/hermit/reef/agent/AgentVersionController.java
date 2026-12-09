package dev.hermit.reef.agent;

import dev.hermit.common.pkg.CrabLease;
import dev.hermit.reef.admin.SiteSettingsService;
import dev.hermit.reef.conch.SigningKeyStore;
import dev.hermit.reef.config.ReefProperties;
import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.web.ApiResponse;
import dev.hermit.reef.web.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class AgentVersionController {

    private final ReefProperties properties;
    private final SiteSettingsService siteSettings;
    private final SigningKeyStore signingKeys;
    private final Clock clock;

    public AgentVersionController(
            ReefProperties properties,
            SiteSettingsService siteSettings,
            SigningKeyStore signingKeys,
            Clock clock) {
        this.properties = properties;
        this.siteSettings = siteSettings;
        this.signingKeys = signingKeys;
        this.clock = clock;
    }

    // 不带或格式不对的随机数按没带处理：老 Crab 只读版本号，受控模式的 Crab 会因为随机数对不上而拒收。
    private static String leaseNonce(HttpServletRequest request) {
        String nonce = request.getHeader(CrabLease.NONCE_HEADER);
        return CrabLease.isValidNonce(nonce) ? nonce : null;
    }

    @GetMapping("/agent/version")
    public ApiResponse<VersionResponse> version(HttpServletRequest request) {
        String instanceId = request.getHeader(AgentAccessFilter.INSTANCE_HEADER);
        Instant now = clock.instant().truncatedTo(ChronoUnit.SECONDS);
        String latest = siteSettings.currentLatestCrabVersion();
        String minRequired = siteSettings.currentMinCrabVersion();
        int graceHours = siteSettings.currentOfflineGraceHours();
        CrabLease lease = CrabLease.issue(instanceId, now, graceHours, minRequired, latest, leaseNonce(request));
        String signature = Base64.getEncoder().encodeToString(signingKeys.sign(lease.canonicalBytes()));
        return ApiResponse.ok(
                new VersionResponse(
                        latest,
                        properties.crabDownloadUrlOrNull(),
                        minRequired,
                        graceHours,
                        now,
                        lease.toCanonicalMap(),
                        signature),
                TraceIds.current(request));
    }
}
