package dev.hermit.crab.sync;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.hermit.crab.tls.TransportFailure;

final class ReefClient {

    private static final java.security.SecureRandom LEASE_NONCES = new java.security.SecureRandom();

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final AtomicReference<SyncSettings> settings;
    private final HttpClient client;

    ReefClient(AtomicReference<SyncSettings> settings, HttpClient client) {
        this.settings = settings;
        this.client = client;
    }

    private SyncSettings settings() {
        return settings.get();
    }

    ManifestFetch manifest(String ifNoneMatch) {
        HttpRequest.Builder builder = get(endpoint("agent/conches/manifest"));
        if (ifNoneMatch != null && !ifNoneMatch.isBlank()) {
            builder.header("If-None-Match", ifNoneMatch);
        }
        HttpResponse<InputStream> response = send(builder);
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            String etag = response.headers().firstValue("ETag").orElse(null);
            if (status == 304) {
                return new ManifestFetch(true, etag, List.of());
            }
            if (status != 200) {
                throw new SyncException(SyncReasons.http(status));
            }
            byte[] bytes = readLimited(body, ConchFiles.MAX_ZIP_BYTES);
            if (bytes == null) {
                throw new SyncException(SyncReasons.ZIP_TOO_LARGE);
            }
            return new ManifestFetch(false, etag, parseManifest(bytes));
        } catch (IOException ex) {
            throw new SyncException("manifest unreadable");
        }
    }

    Optional<CrabRelease> version() {
        HttpResponse<InputStream> response = send(get(endpoint("agent/version")));
        try (InputStream body = response.body()) {
            if (response.statusCode() != 200) {
                return Optional.empty();
            }
            byte[] bytes = readLimited(body, ConchFiles.MAX_ZIP_BYTES);
            if (bytes == null) {
                return Optional.empty();
            }
            JsonNode root = JSON.readTree(bytes);
            if (root == null || !root.path("success").asBoolean(false) || !root.path("data").isObject()) {
                return Optional.empty();
            }
            JsonNode data = root.get("data");
            return Optional.of(new CrabRelease(textOrNull(data, "latestVersion"), textOrNull(data, "downloadUrl")));
        } catch (IOException ex) {
            return Optional.empty();
        } catch (RuntimeException ex) {
            return Optional.empty();
        }
    }

    VersionLeaseResult fetchVersionLease() {
        byte[] random = new byte[24];
        LEASE_NONCES.nextBytes(random);
        String nonce = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(random);
        HttpResponse<InputStream> response;
        try {
            response = send(get(endpoint("agent/version"))
                    .header(dev.hermit.common.pkg.CrabLease.NONCE_HEADER, nonce));
        } catch (SyncException ex) {
            return new VersionLeaseResult.TransportError(ex.getMessage());
        }
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status == 401 || status == 403) {
                return new VersionLeaseResult.Unauthorized(status);
            }
            if (status != 200) {
                return new VersionLeaseResult.HttpFailure(status);
            }
            byte[] bytes = readLimited(body, ConchFiles.MAX_ZIP_BYTES);
            if (bytes == null) {
                return new VersionLeaseResult.TransportError("version response too large");
            }
            JsonNode root = JSON.readTree(bytes);
            if (root == null || !root.path("success").asBoolean(false) || !root.path("data").isObject()) {
                return new VersionLeaseResult.TransportError("invalid version envelope");
            }
            JsonNode data = root.get("data");
            String downloadUrl = textOrNull(data, "downloadUrl");
            java.time.Instant serverTime = parseInstantOrNull(textOrNull(data, "serverTime"));
            JsonNode leaseNode = data.get("lease");
            String leaseSignature = textOrNull(data, "leaseSignature");
            if (leaseNode != null && leaseNode.isObject() && leaseSignature != null && !leaseSignature.isBlank()) {
                try {
                    dev.hermit.common.pkg.CrabLease lease = dev.hermit.common.pkg.CrabLease.fromJson(leaseNode);
                    return new VersionLeaseResult.Signed(lease, nonce, leaseSignature.trim(), downloadUrl, serverTime);
                } catch (IllegalArgumentException ex) {
                    return new VersionLeaseResult.TransportError("invalid lease payload");
                }
            }
            Integer grace = null;
            JsonNode graceNode = data.get("offlineGraceHours");
            if (graceNode != null && graceNode.isIntegralNumber() && graceNode.canConvertToInt()) {
                grace = graceNode.intValue();
            }
            return new VersionLeaseResult.LegacyUnsigned(
                    textOrNull(data, "latestVersion"),
                    downloadUrl,
                    textOrNull(data, "minRequiredVersion"),
                    grace,
                    serverTime);
        } catch (IOException ex) {
            return new VersionLeaseResult.TransportError("version response unreadable");
        } catch (RuntimeException ex) {
            return new VersionLeaseResult.TransportError(ex.getClass().getSimpleName());
        }
    }

    private static java.time.Instant parseInstantOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return java.time.Instant.parse(raw.trim());
        } catch (java.time.format.DateTimeParseException ex) {
            return null;
        }
    }

    Download download(String conch, String version) {
        HttpResponse<InputStream> response = send(get(endpoint("agent/conches/" + conch + "/" + version)));
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status != 200) {
                return Download.failed(status);
            }
            byte[] bytes = readLimited(body, ConchFiles.MAX_ZIP_BYTES);
            if (bytes == null) {
                return Download.oversize();
            }
            return Download.ok(bytes);
        } catch (IOException ex) {
            throw new SyncException("package unreadable");
        }
    }

    Optional<byte[]> fetchIcon(String conch) {
        if (conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        HttpResponse<InputStream> response = send(get(endpoint("agent/conches/" + conch + "/icon")));
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status != 200) {
                return Optional.empty();
            }
            byte[] bytes = readLimited(body, dev.hermit.common.pkg.ConchIcon.MAX_BYTES);
            if (bytes == null || bytes.length == 0) {
                return Optional.empty();
            }
            return Optional.of(bytes);
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    Optional<byte[]> fetchReadme(String conch) {
        if (conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        HttpResponse<InputStream> response = send(get(endpoint("agent/conches/" + conch + "/readme")));
        try (InputStream body = response.body()) {
            int status = response.statusCode();
            if (status != 200) {
                return Optional.empty();
            }
            byte[] bytes = readLimited(body, dev.hermit.common.pkg.ConchReadme.MAX_BYTES);
            if (bytes == null || bytes.length == 0) {
                return Optional.empty();
            }
            return Optional.of(bytes);
        } catch (IOException ex) {
            return Optional.empty();
        }
    }

    SubmittedConch submitSubmission(byte[] yaml, String note) {
        return submitSubmission(yaml, note, null, null);
    }

    SubmittedConch submitSubmission(byte[] yaml, String note, byte[] iconBytes) {
        return submitSubmission(yaml, note, iconBytes, null);
    }

    SubmittedConch submitSubmission(byte[] yaml, String note, byte[] iconBytes, String readme) {
        byte[] payload;
        try {
            java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("yaml", new String(yaml, java.nio.charset.StandardCharsets.UTF_8));
            if (note != null && !note.isBlank()) {
                body.put("note", note.trim());
            }
            if (iconBytes != null && iconBytes.length > 0) {
                body.put("icon", java.util.Base64.getEncoder().encodeToString(iconBytes));
            }
            if (readme != null && !readme.isBlank()) {
                body.put("readme", readme);
            }
            payload = JSON.writeValueAsBytes(body);
        } catch (IOException ex) {
            throw new SyncException("submission payload encoding failed");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint("agent/submissions"))
                .timeout(REQUEST_TIMEOUT)
                .header("X-Hermit-Instance", settings().instanceId().toString())
                .header("X-Hermit-Crab-Version", dev.hermit.crab.engine.CrabVersion.CURRENT.toString())
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        settings().token().ifPresent(token -> builder.header("X-Hermit-Token", token));
        HttpResponse<InputStream> response = send(builder);
        try (InputStream in = response.body()) {
            int status = response.statusCode();
            byte[] bytes = readLimited(in, ConchFiles.MAX_ZIP_BYTES);
            if (bytes == null) {
                throw new SyncException("Reef 响应过大");
            }
            JsonNode root = null;
            try {
                root = JSON.readTree(bytes);
            } catch (IOException ignored) {
                // 非 JSON 响应退回 HTTP 状态码提示
            }
            if (status == 200 && root != null && root.path("success").asBoolean(false) && root.path("data").isObject()) {
                JsonNode data = root.get("data");
                java.util.ArrayList<String> warningTexts = new java.util.ArrayList<>();
                if (data.path("warnings").isArray()) {
                    for (JsonNode w : data.get("warnings")) {
                        String msg = w != null && w.isTextual() ? w.asText() : textOrNull(w, "message");
                        if (msg != null && !msg.isBlank()) {
                            warningTexts.add(msg);
                        }
                    }
                }
                return new SubmittedConch(
                        data.path("id").asLong(0),
                        textOrNull(data, "conch"),
                        textOrNull(data, "version"),
                        textOrNull(data, "status"),
                        textOrNull(data, "submittedBy"),
                        List.copyOf(warningTexts));
            }
            if (root != null && root.path("error").isObject()) {
                JsonNode err = root.get("error");
                String code = textOrNull(err, "code");
                String message = textOrNull(err, "message");
                throw new ConchSync.SubmissionRejectedException(
                        status,
                        code == null ? "UPSTREAM_ERROR" : code,
                        message == null || message.isBlank() ? SyncReasons.http(status) : message);
            }
            throw new ConchSync.SubmissionRejectedException(status, "UPSTREAM_ERROR", "Reef 返回 HTTP " + status);
        } catch (IOException ex) {
            throw new SyncException("submission response unreadable");
        }
    }

    SubmittedIssueReport submitIssueReport(ConchSync.IssueReportPayload report) {
        byte[] payload;
        try {
            java.util.LinkedHashMap<String, Object> body = new java.util.LinkedHashMap<>();
            body.put("traceId", report.traceId());
            body.put("conch", report.conch());
            body.put("conchVersion", report.conchVersion());
            body.put("action", report.action());
            body.put("crabVersion", report.crabVersion());
            body.put("errorCode", report.errorCode());
            if (report.errorMessage() != null) {
                body.put("errorMessage", report.errorMessage());
            }
            if (report.stepIndex() != null) {
                body.put("stepIndex", report.stepIndex());
            }
            if (report.stepType() != null) {
                body.put("stepType", report.stepType());
            }
            List<java.util.Map<String, Object>> steps = new ArrayList<>();
            if (report.steps() != null) {
                for (ConchSync.IssueReportStep step : report.steps()) {
                    java.util.LinkedHashMap<String, Object> row = new java.util.LinkedHashMap<>();
                    row.put("index", step.index());
                    row.put("type", step.type());
                    row.put("durationMillis", step.durationMillis());
                    if (step.method() != null) {
                        row.put("method", step.method());
                    }
                    if (step.path() != null) {
                        row.put("path", step.path());
                    }
                    if (step.status() != null) {
                        row.put("status", step.status());
                    }
                    if (step.extractCount() != null) {
                        row.put("extractCount", step.extractCount());
                    }
                    steps.add(row);
                }
            }
            body.put("steps", steps);
            if (report.userNote() != null && !report.userNote().isBlank()) {
                body.put("userNote", report.userNote().trim());
            }
            body.put("occurredAt", report.occurredAt().toString());
            payload = JSON.writeValueAsBytes(body);
        } catch (IOException ex) {
            throw new SyncException("issue report payload encoding failed");
        }
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint("agent/issue-reports"))
                .timeout(REQUEST_TIMEOUT)
                .header("X-Hermit-Instance", settings().instanceId().toString())
                .header("X-Hermit-Crab-Version", dev.hermit.crab.engine.CrabVersion.CURRENT.toString())
                .header("Content-Type", "application/json; charset=utf-8")
                .POST(HttpRequest.BodyPublishers.ofByteArray(payload));
        settings().token().ifPresent(token -> builder.header("X-Hermit-Token", token));
        HttpResponse<InputStream> response = send(builder);
        try (InputStream in = response.body()) {
            int status = response.statusCode();
            byte[] bytes = readLimited(in, 256 * 1024);
            if (bytes == null) {
                throw new SyncException("Reef 响应过大");
            }
            JsonNode root = null;
            try {
                root = JSON.readTree(bytes);
            } catch (IOException ignored) {
                // 非 JSON 响应退回 HTTP 状态码提示
            }
            if (status == 200 && root != null && root.path("success").asBoolean(false) && root.path("data").isObject()) {
                JsonNode data = root.get("data");
                return new SubmittedIssueReport(
                        data.path("id").asLong(0),
                        textOrNull(data, "conch"),
                        textOrNull(data, "conchVersion"),
                        textOrNull(data, "action"),
                        textOrNull(data, "traceId"),
                        textOrNull(data, "status"),
                        textOrNull(data, "createdAt"));
            }
            if (root != null && root.path("error").isObject()) {
                JsonNode err = root.get("error");
                String code = textOrNull(err, "code");
                String message = textOrNull(err, "message");
                throw new ConchSync.SubmissionRejectedException(
                        status,
                        code == null ? "UPSTREAM_ERROR" : code,
                        message == null || message.isBlank() ? SyncReasons.http(status) : message);
            }
            throw new ConchSync.SubmissionRejectedException(status, "UPSTREAM_ERROR", "Reef 返回 HTTP " + status);
        } catch (IOException ex) {
            throw new SyncException("issue report response unreadable");
        }
    }

    private HttpRequest.Builder get(URI uri) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("X-Hermit-Instance", settings().instanceId().toString())
                .header("X-Hermit-Crab-Version", dev.hermit.crab.engine.CrabVersion.CURRENT.toString())
                .GET();
        settings().token().ifPresent(token -> builder.header("X-Hermit-Token", token));
        return builder;
    }

    private HttpResponse<InputStream> send(HttpRequest.Builder builder) {
        HttpRequest request = builder.build();
        try {
            return client.send(request, HttpResponse.BodyHandlers.ofInputStream());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new SyncException("reef request interrupted");
        } catch (IOException ex) {
            URI uri = request.uri();
            TransportFailure.observe(ex, uri.getHost(), TransportFailure.portOf(uri));
            throw new SyncException("reef request failed", ex, uri.getHost(), TransportFailure.portOf(uri));
        }
    }

    private URI endpoint(String path) {
        String text = settings().reefUrl().toString();
        if (!text.endsWith("/")) {
            text = text + "/";
        }
        return URI.create(text).resolve(path);
    }

    static List<CatalogEntry> parseManifest(byte[] bytes) {
        JsonNode root;
        try {
            root = JSON.readTree(bytes);
        } catch (IOException ex) {
            throw new SyncException("manifest rejected");
        }
        if (root == null || !root.path("success").asBoolean(false) || !root.path("data").isArray()) {
            throw new SyncException("manifest rejected");
        }
        List<CatalogEntry> entries = new ArrayList<>();
        for (JsonNode node : root.get("data")) {
            JsonNode credentials = node.get("requiredCredentials");
            boolean known = credentials != null && credentials.isArray();
            entries.add(new CatalogEntry(
                    textOrNull(node, "conch"),
                    textOrNull(node, "version"),
                    textOrNull(node, "sha256"),
                    textOrNull(node, "minCrabVersion"),
                    textOrNull(node, "title"),
                    textOrNull(node, "description"),
                    countOrZero(node),
                    known ? credentialNames(credentials) : List.of(),
                    known,
                    textOrNull(node, "driver"),
                    textOrNull(node, "authUse"),
                    textOrNull(node, "iconSha256"),
                    textOrNull(node, "owner"),
                    textOrNull(node, "readmeSha256")));
        }
        return entries;
    }

    private static List<String> credentialNames(JsonNode array) {
        List<String> names = new ArrayList<>();
        for (JsonNode item : array) {
            if (item != null && item.isTextual()) {
                String name = item.asText();
                if (name != null && !name.isBlank()) {
                    names.add(name);
                }
            }
        }
        names.sort(String::compareTo);
        return List.copyOf(names);
    }

    private static int countOrZero(JsonNode node) {
        if (node == null) {
            return 0;
        }
        JsonNode value = node.get("capabilityCount");
        if (value == null || value.isNull() || !value.isIntegralNumber()) {
            return 0;
        }
        return value.intValue();
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null) {
            return null;
        }
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        return value.asText();
    }

    private static byte[] readLimited(InputStream in, int max) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = in.read(buffer)) >= 0) {
            total += read;
            if (total > max) {
                return null;
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    record CatalogEntry(
            String conch,
            String version,
            String sha256,
            String minCrabVersion,
            String title,
            String description,
            int capabilityCount,
            List<String> requiredCredentials,
            boolean requiredCredentialsKnown,
            String driver,
            String authUse,
            String iconSha256,
            String owner,
            String readmeSha256
    ) {
        CatalogEntry(
                String conch,
                String version,
                String sha256,
                String minCrabVersion,
                String title,
                String description,
                int capabilityCount,
                List<String> requiredCredentials,
                boolean requiredCredentialsKnown,
                String driver,
                String authUse
        ) {
            this(conch, version, sha256, minCrabVersion, title, description, capabilityCount,
                    requiredCredentials, requiredCredentialsKnown, driver, authUse, null, null, null);
        }

        CatalogEntry(
                String conch,
                String version,
                String sha256,
                String minCrabVersion,
                String title,
                String description,
                int capabilityCount,
                List<String> requiredCredentials,
                boolean requiredCredentialsKnown,
                String driver,
                String authUse,
                String iconSha256
        ) {
            this(conch, version, sha256, minCrabVersion, title, description, capabilityCount,
                    requiredCredentials, requiredCredentialsKnown, driver, authUse, iconSha256, null, null);
        }

        CatalogEntry {
            if (driver == null || driver.isBlank()) {
                driver = "http";
            }
            if (authUse != null && authUse.isBlank()) {
                authUse = null;
            }
            if (iconSha256 != null && !dev.hermit.common.pkg.ConchIcon.isValidSha256(iconSha256)) {
                iconSha256 = null;
            }
            if (owner != null) {
                owner = owner.trim();
                if (owner.isEmpty()) {
                    owner = null;
                }
            }
            if (readmeSha256 != null && !dev.hermit.common.pkg.ConchReadme.isValidSha256(readmeSha256)) {
                readmeSha256 = null;
            }
            if (title == null || title.isBlank()) {
                title = conch == null ? "" : conch;
            }
            if (capabilityCount < 0) {
                capabilityCount = 0;
            }
            if (requiredCredentials == null) {
                requiredCredentials = List.of();
            } else {
                List<String> names = new ArrayList<>();
                for (String name : requiredCredentials) {
                    if (name != null && !name.isBlank()) {
                        names.add(name);
                    }
                }
                names.sort(String::compareTo);
                requiredCredentials = List.copyOf(names);
            }
        }
    }

    record ManifestFetch(boolean notModified, String etag, List<CatalogEntry> entries) {
    }

    record Download(int status, byte[] body, boolean tooLarge) {
        static Download ok(byte[] body) {
            return new Download(200, body, false);
        }

        static Download oversize() {
            return new Download(200, null, true);
        }

        static Download failed(int status) {
            return new Download(status, null, false);
        }
    }

    record SubmittedConch(
            long id,
            String conch,
            String version,
            String status,
            String submittedBy,
            List<String> warnings
    ) {
    }

    record SubmittedIssueReport(
            long id,
            String conch,
            String conchVersion,
            String action,
            String traceId,
            String status,
            String createdAt
    ) {
    }
}
