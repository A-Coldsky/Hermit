package dev.hermit.common.pkg;

import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import dev.hermit.common.version.SemVer;

/**
 * Reef 使用 Ed25519 私钥签发的 Crab 客户端离线租约与版本策略。
 *
 * <p>绑定客户端实例编号、服务端签发/到期时间、离线宽限小时数以及最低/推荐 Crab 版本，
 * 避免内网中间人或本机篡改响应延后到期或压低版本门槛。{@code nonce} 是 Crab 这次请求带来的一次性随机数，
 * Reef 原样签进租约，Crab 只接受和自己这次请求相同的值，旧响应不能重放。
 */
public record CrabLease(
        int schemaVersion,
        String instanceId,
        Instant issuedAt,
        Instant expiresAt,
        int offlineGraceHours,
        String minCrabVersion,
        String latestCrabVersion,
        String nonce
) {
    public static final int SCHEMA_VERSION = 1;
    public static final int DEFAULT_OFFLINE_GRACE_HOURS = 8;
    public static final int MIN_OFFLINE_GRACE_HOURS = 1;
    public static final int MAX_OFFLINE_GRACE_HOURS = 720;

    public static final String NONCE_HEADER = "X-Hermit-Lease-Nonce";
    private static final java.util.regex.Pattern NONCE = java.util.regex.Pattern.compile("^[A-Za-z0-9_-]{16,64}$");

    private static final ObjectMapper JSON = new ObjectMapper();

    public CrabLease {
        if (schemaVersion != SCHEMA_VERSION) {
            throw new IllegalArgumentException("unsupported lease schemaVersion: " + schemaVersion);
        }
        if (instanceId == null || instanceId.isBlank()) {
            throw new IllegalArgumentException("instanceId is required");
        }
        instanceId = instanceId.trim().toLowerCase(Locale.ROOT);
        Objects.requireNonNull(issuedAt, "issuedAt");
        Objects.requireNonNull(expiresAt, "expiresAt");
        if (!expiresAt.isAfter(issuedAt)) {
            throw new IllegalArgumentException("expiresAt must be after issuedAt");
        }
        if (offlineGraceHours < MIN_OFFLINE_GRACE_HOURS || offlineGraceHours > MAX_OFFLINE_GRACE_HOURS) {
            throw new IllegalArgumentException("offlineGraceHours must be between "
                    + MIN_OFFLINE_GRACE_HOURS + " and " + MAX_OFFLINE_GRACE_HOURS);
        }
        minCrabVersion = normalizeSemVer(minCrabVersion, "minCrabVersion");
        latestCrabVersion = normalizeSemVer(latestCrabVersion, "latestCrabVersion");
        if (nonce != null && !isValidNonce(nonce)) {
            throw new IllegalArgumentException("nonce must be 16-64 base64url characters");
        }
    }

    public static boolean isValidNonce(String value) {
        return value != null && NONCE.matcher(value).matches();
    }

    public static CrabLease issue(
            String instanceId,
            Instant now,
            int offlineGraceHours,
            String minCrabVersion,
            String latestCrabVersion,
            String nonce
    ) {
        Objects.requireNonNull(now, "now");
        Instant issued = now.truncatedTo(ChronoUnit.SECONDS);
        Instant expires = issued.plus(offlineGraceHours, ChronoUnit.HOURS);
        return new CrabLease(
                SCHEMA_VERSION,
                instanceId,
                issued,
                expires,
                offlineGraceHours,
                minCrabVersion,
                latestCrabVersion,
                nonce);
    }

    /** 确定性规范 JSON 字节，供 Reef 签名与 Crab 验签共用。 */
    public byte[] canonicalBytes() {
        try {
            return JSON.writeValueAsBytes(toCanonicalMap());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法生成租约规范 JSON", ex);
        }
    }

    public Map<String, Object> toCanonicalMap() {
        LinkedHashMap<String, Object> map = new LinkedHashMap<>();
        map.put("schemaVersion", schemaVersion);
        map.put("instanceId", instanceId);
        map.put("issuedAt", issuedAt.toString());
        map.put("expiresAt", expiresAt.toString());
        map.put("offlineGraceHours", offlineGraceHours);
        map.put("minCrabVersion", minCrabVersion);
        map.put("latestCrabVersion", latestCrabVersion);
        map.put("nonce", nonce);
        return map;
    }

    public String signBase64(PrivateKey privateKey) {
        return Base64.getEncoder().encodeToString(Ed25519Keys.sign(canonicalBytes(), privateKey));
    }

    public boolean verifyBase64(String base64Signature, PublicKey publicKey) {
        if (base64Signature == null || base64Signature.isBlank() || publicKey == null) {
            return false;
        }
        byte[] sig;
        try {
            sig = Base64.getDecoder().decode(base64Signature.trim());
        } catch (IllegalArgumentException ex) {
            return false;
        }
        return Ed25519Keys.verify(canonicalBytes(), sig, publicKey);
    }

    public static CrabLease fromJson(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("lease must be a JSON object");
        }
        JsonNode schemaNode = node.get("schemaVersion");
        if (schemaNode == null || !schemaNode.isIntegralNumber()) {
            throw new IllegalArgumentException("schemaVersion must be an integer");
        }
        JsonNode graceNode = node.get("offlineGraceHours");
        if (graceNode == null || !graceNode.isIntegralNumber()) {
            throw new IllegalArgumentException("offlineGraceHours must be an integer");
        }
        String instanceId = requiredText(node, "instanceId");
        Instant issuedAt = parseInstant(requiredText(node, "issuedAt"), "issuedAt");
        Instant expiresAt = parseInstant(requiredText(node, "expiresAt"), "expiresAt");
        String minVersion = optionalText(node, "minCrabVersion");
        String latestVersion = optionalText(node, "latestCrabVersion");
        return new CrabLease(
                schemaNode.intValue(),
                instanceId,
                issuedAt,
                expiresAt,
                graceNode.intValue(),
                minVersion,
                latestVersion,
                optionalText(node, "nonce"));
    }

    private static String normalizeSemVer(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return SemVer.parse(raw).toString();
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(field + " must be a valid semver", ex);
        }
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.asText().isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.asText();
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isTextual()) {
            throw new IllegalArgumentException(field + " must be a string or null");
        }
        String text = value.asText().trim();
        return text.isEmpty() ? null : text;
    }

    private static Instant parseInstant(String text, String field) {
        try {
            return Instant.parse(text.trim());
        } catch (DateTimeParseException ex) {
            throw new IllegalArgumentException(field + " must be ISO-8601 instant", ex);
        }
    }
}
