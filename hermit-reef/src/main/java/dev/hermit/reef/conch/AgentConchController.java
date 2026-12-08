package dev.hermit.reef.conch;

import dev.hermit.reef.security.AgentAccessFilter;
import dev.hermit.reef.security.AgentPrincipal;
import dev.hermit.reef.web.ApiResponse;
import dev.hermit.reef.web.TraceIds;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/agent/conches")
public class AgentConchController {

    private final ConchDistributionService distribution;
    private final ConchIconService iconService;
    private final ConchReadmeService readmeService;

    public AgentConchController(
            ConchDistributionService distribution,
            ConchIconService iconService,
            ConchReadmeService readmeService) {
        this.distribution = distribution;
        this.iconService = iconService;
        this.readmeService = readmeService;
    }

    @GetMapping("/manifest")
    public ResponseEntity<ApiResponse<List<ManifestEntry>>> manifest(
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch,
            HttpServletRequest request) {
        ConchDistributionService.ManifestNegotiation negotiation = distribution.manifest(ifNoneMatch);
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ETAG, negotiation.etag());
        if (negotiation.notModified()) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).headers(headers).build();
        }
        return ResponseEntity.ok()
                .headers(headers)
                .body(ApiResponse.ok(negotiation.entries(), TraceIds.current(request)));
    }

    @GetMapping("/{conch}/icon")
    public ResponseEntity<byte[]> icon(
            @PathVariable("conch") String conch,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        ConchIconService.IconPayload payload = iconService.readForAgent(conch, ifNoneMatch);
        return ConchIconService.toResponseEntity(payload, false);
    }

    @GetMapping("/{conch}/readme")
    public ResponseEntity<byte[]> readme(
            @PathVariable("conch") String conch,
            @RequestHeader(name = HttpHeaders.IF_NONE_MATCH, required = false) String ifNoneMatch) {
        ConchReadmeService.AgentReadmePayload payload = readmeService.readForAgent(conch, ifNoneMatch);
        return ConchReadmeService.toAgentResponseEntity(payload);
    }

    @GetMapping("/{conch}/{version:.+}")
    public ResponseEntity<byte[]> download(
            @PathVariable("conch") String conch,
            @PathVariable("version") String version,
            HttpServletRequest request) {
        String instanceId = request.getHeader(AgentAccessFilter.INSTANCE_HEADER);
        AgentPrincipal principal = AgentAccessFilter.principal(request);
        Long ownerUserId = principal == null ? null : principal.userId();
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_TYPE, "application/zip")
                .body(distribution.publishedZip(conch, version, instanceId, ownerUserId));
    }
}
