package dev.hermit.crab.runtime;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.MapperFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;

import dev.hermit.common.model.Action;
import dev.hermit.common.model.ParamSpec;
import dev.hermit.crab.files.FileScope;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageException;
import dev.hermit.crab.files.StagedFile;
import dev.hermit.crab.secure.Redactor;
import dev.hermit.crab.store.CallChannel;
import dev.hermit.crab.store.Origin;

/**
 * 高风险能力（{@code mcp.console_confirm: true}）的带外控制台强确认内存队列（零数据库迁移）。
 *
 * <p>流程（模式 A：异步挂单 + 一次性放行票据）：
 * <ol>
 *   <li>外部调用（MCP / HTTP）触发声明了 {@code mcp.console_confirm: true} 的能力时，先按
 *       {@link Key}（来源、规则包、版本、规则摘要、能力、账号、API Key 与规范化入参哈希）检查是否有已批准的一次性票据；</li>
 *   <li>无票据时创建或复用（去重）一条 5 分钟有效的待审批记录，展示在 Crab 控制台「待办事项」实时队列；</li>
 *   <li>真人在 Crab 控制台核对完整入参并点击「批准」后，生成一条绑定同一 {@link Key} 的 5 分钟一次性放行票据；</li>
 *   <li>调用方以完全相同的参数重试调用时，票据被原子消费并放行执行；改动任一参数、切换账号、更换 Key 或规则包变化均失效。</li>
 * </ol>
 */
public final class ConsoleApprovals {

    public static final Duration DEFAULT_PENDING_TTL = Duration.ofMinutes(5);
    public static final Duration DEFAULT_APPROVED_TTL = Duration.ofMinutes(5);
    public static final int MAX_PENDING = 50;
    public static final int MAX_PENDING_PER_KEY = 10;
    public static final int MAX_APPROVED = 100;
    /** 调用方（AI / HTTP）填写的审批理由最大字符数（纯文本，仅内存保存，不落库）。 */
    public static final int MAX_REASON_LENGTH = 300;
    private static final int DISPLAY_STRING_LIMIT = 1_500;
    private static final int DISPLAY_COLLECTION_LIMIT = 50;
    private static final int DISPLAY_MAX_DEPTH = 6;
    private static final int MANUAL_EXCERPT_LIMIT = 400;

    private static final SecureRandom RANDOM = new SecureRandom();
    private static final HexFormat HEX = HexFormat.of();
    private static final ObjectMapper CANONICAL_JSON = JsonMapper.builder()
            .enable(MapperFeature.SORT_PROPERTIES_ALPHABETICALLY)
            .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS)
            .build();

    private final Clock clock;
    private final Duration pendingTtl;
    private final Duration approvedTtl;
    private final LinkedHashMap<String, PendingApproval> pendingById = new LinkedHashMap<>();
    private final LinkedHashMap<Key, String> pendingIdByKey = new LinkedHashMap<>();
    private final LinkedHashMap<Key, ApprovedTicket> approvedByKey = new LinkedHashMap<>();

    public ConsoleApprovals(Clock clock) {
        this(clock, DEFAULT_PENDING_TTL, DEFAULT_APPROVED_TTL);
    }

    public ConsoleApprovals(Clock clock, Duration pendingTtl, Duration approvedTtl) {
        this.clock = Objects.requireNonNull(clock, "clock");
        this.pendingTtl = pendingTtl == null || pendingTtl.isNegative() || pendingTtl.isZero()
                ? DEFAULT_PENDING_TTL
                : pendingTtl;
        this.approvedTtl = approvedTtl == null || approvedTtl.isNegative() || approvedTtl.isZero()
                ? DEFAULT_APPROVED_TTL
                : approvedTtl;
    }

    /** 严格防 TOCTOU 的绑定键：来源、规则包、版本、规则文档摘要、能力名、账号、API Key 与规范化入参哈希。 */
    public record Key(
            Origin origin,
            String conch,
            String version,
            String docSha256,
            String action,
            String account,
            String apiKeyId,
            String inputSha256
    ) {
        public Key {
            Objects.requireNonNull(origin, "origin");
            Objects.requireNonNull(conch, "conch");
            Objects.requireNonNull(version, "version");
            Objects.requireNonNull(docSha256, "docSha256");
            Objects.requireNonNull(action, "action");
            Objects.requireNonNull(account, "account");
            Objects.requireNonNull(apiKeyId, "apiKeyId");
            Objects.requireNonNull(inputSha256, "inputSha256");
        }
    }

    public record Metadata(
            String conchTitle,
            String driver,
            String actionTitle,
            String actionManualExcerpt,
            String apiKeyName,
            CallChannel channel,
            Map<String, Object> displayInput,
            String reason
    ) {
        public Metadata(
                String conchTitle,
                String driver,
                String actionTitle,
                String actionManualExcerpt,
                String apiKeyName,
                CallChannel channel,
                Map<String, Object> displayInput
        ) {
            this(conchTitle, driver, actionTitle, actionManualExcerpt, apiKeyName, channel, displayInput, null);
        }
    }

    public record PendingApproval(
            String id,
            Key key,
            String conchTitle,
            String driver,
            String actionTitle,
            String actionManualExcerpt,
            String apiKeyName,
            CallChannel channel,
            Map<String, Object> displayInput,
            String reason,
            Instant createdAt,
            Instant expiresAt
    ) {
    }

    public record ApprovedTicket(
            String id,
            Key key,
            Instant approvedAt,
            Instant expiresAt
    ) {
    }

    public record ApprovedDecision(
            PendingApproval approval,
            Instant ticketExpiresAt
    ) {
    }

    public static final class LimitExceededException extends RuntimeException {
        public LimitExceededException(String message) {
            super(message);
        }
    }

    /** 原子检查并消费匹配的一次性批准票据；未批准或已过期返回空。 */
    public synchronized Optional<ApprovedTicket> consumeApproved(Key key) {
        dropExpired();
        ApprovedTicket ticket = approvedByKey.remove(key);
        return Optional.ofNullable(ticket);
    }

    /**
     * 创建新的待审批记录，若同一 {@link Key} 已存在未过期记录则直接复用（防止重复调用刷爆待办）。
     * 若已有待审批记录未填写 {@code reason} 且新请求补交了说明，则原地补写一次；已存在说明时保持不可变，
     * 避免审核中途被覆盖篡改。超出全局或单 Key 上限时抛出 {@link LimitExceededException}。
     */
    public synchronized PendingApproval requestOrReuse(Key key, Metadata meta) {
        dropExpired();
        String incomingReason = meta == null || meta.reason() == null || meta.reason().isBlank()
                ? null
                : meta.reason();
        String existingId = pendingIdByKey.get(key);
        if (existingId != null) {
            PendingApproval existing = pendingById.get(existingId);
            if (existing != null) {
                if (existing.reason() == null && incomingReason != null) {
                    PendingApproval enriched = new PendingApproval(
                            existing.id(),
                            existing.key(),
                            existing.conchTitle(),
                            existing.driver(),
                            existing.actionTitle(),
                            existing.actionManualExcerpt(),
                            existing.apiKeyName(),
                            existing.channel(),
                            existing.displayInput(),
                            incomingReason,
                            existing.createdAt(),
                            existing.expiresAt());
                    pendingById.put(existingId, enriched);
                    return enriched;
                }
                return existing;
            }
            pendingIdByKey.remove(key);
        }
        if (pendingById.size() >= MAX_PENDING) {
            throw new LimitExceededException(
                    "当前待审批的高风险调用已达上限（" + MAX_PENDING + " 条），请先到 Crab 控制台「待办事项」处理现有请求。");
        }
        long keyCount = pendingById.values().stream()
                .filter(p -> p.key().apiKeyId().equals(key.apiKeyId()))
                .count();
        if (keyCount >= MAX_PENDING_PER_KEY) {
            throw new LimitExceededException(
                    "当前 API Key 待审批的高风险调用已达上限（" + MAX_PENDING_PER_KEY + " 条），请先到 Crab 控制台「待办事项」处理后再试。");
        }
        Instant now = clock.instant();
        String id = nextId();
        PendingApproval entry = new PendingApproval(
                id,
                key,
                meta == null ? "" : nullToEmpty(meta.conchTitle()),
                meta == null ? "http" : nullToEmpty(meta.driver()),
                meta == null ? "" : nullToEmpty(meta.actionTitle()),
                meta == null ? null : meta.actionManualExcerpt(),
                meta == null ? "" : nullToEmpty(meta.apiKeyName()),
                meta == null || meta.channel() == null ? CallChannel.HTTP : meta.channel(),
                meta == null || meta.displayInput() == null ? Map.of() : meta.displayInput(),
                incomingReason,
                now,
                now.plus(pendingTtl));
        pendingById.put(id, entry);
        pendingIdByKey.put(key, id);
        return entry;
    }

    /** 按创建时间倒序返回所有未过期的待审批记录。 */
    public synchronized List<PendingApproval> listPending() {
        dropExpired();
        ArrayList<PendingApproval> rows = new ArrayList<>(pendingById.values());
        rows.sort(Comparator.comparing(PendingApproval::createdAt).reversed());
        return List.copyOf(rows);
    }

    /** 控制台人工批准：移除待办并签发一次性放行票据。 */
    public synchronized Optional<ApprovedDecision> approve(String id) {
        dropExpired();
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        PendingApproval entry = pendingById.remove(id);
        if (entry == null) {
            return Optional.empty();
        }
        pendingIdByKey.remove(entry.key());
        Instant now = clock.instant();
        Instant ticketExpires = now.plus(approvedTtl);
        while (approvedByKey.size() >= MAX_APPROVED) {
            Iterator<Key> it = approvedByKey.keySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            it.next();
            it.remove();
        }
        approvedByKey.put(entry.key(), new ApprovedTicket(entry.id(), entry.key(), now, ticketExpires));
        return Optional.of(new ApprovedDecision(entry, ticketExpires));
    }

    /** 控制台人工拒绝：立即移除待办（不签发票据）。 */
    public synchronized Optional<PendingApproval> reject(String id) {
        dropExpired();
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        PendingApproval entry = pendingById.remove(id);
        if (entry == null) {
            return Optional.empty();
        }
        pendingIdByKey.remove(entry.key());
        return Optional.of(entry);
    }

    /** 规则包任意来源变化、停用或删除时作废该包的所有待审批与已批准票据。 */
    public synchronized void invalidateConch(String conch) {
        if (conch == null || conch.isBlank()) {
            return;
        }
        removeMatching(k -> k.conch().equals(conch));
    }

    public synchronized void invalidateConch(Origin origin, String conch) {
        if (origin == null || conch == null || conch.isBlank()) {
            return;
        }
        removeMatching(k -> k.origin() == origin && k.conch().equals(conch));
    }

    public synchronized void invalidateCapability(Origin origin, String conch, String action) {
        if (origin == null || conch == null || action == null) {
            return;
        }
        removeMatching(k -> k.origin() == origin && k.conch().equals(conch) && k.action().equals(action));
    }

    public synchronized void invalidateAccount(Origin origin, String conch, String account) {
        if (origin == null || conch == null || account == null) {
            return;
        }
        removeMatching(k -> k.origin() == origin && k.conch().equals(conch) && k.account().equals(account));
    }

    public synchronized void invalidateApiKey(String apiKeyId) {
        if (apiKeyId == null || apiKeyId.isBlank()) {
            return;
        }
        removeMatching(k -> k.apiKeyId().equals(apiKeyId));
    }

    public synchronized void clear() {
        pendingById.clear();
        pendingIdByKey.clear();
        approvedByKey.clear();
    }

    private void removeMatching(java.util.function.Predicate<Key> predicate) {
        Iterator<Map.Entry<String, PendingApproval>> pendingIt = pendingById.entrySet().iterator();
        while (pendingIt.hasNext()) {
            PendingApproval entry = pendingIt.next().getValue();
            if (predicate.test(entry.key())) {
                pendingIt.remove();
                pendingIdByKey.remove(entry.key());
            }
        }
        approvedByKey.keySet().removeIf(predicate);
    }

    private void dropExpired() {
        Instant now = clock.instant();
        Iterator<Map.Entry<String, PendingApproval>> pendingIt = pendingById.entrySet().iterator();
        while (pendingIt.hasNext()) {
            PendingApproval entry = pendingIt.next().getValue();
            if (!entry.expiresAt().isAfter(now)) {
                pendingIt.remove();
                pendingIdByKey.remove(entry.key());
            }
        }
        approvedByKey.entrySet().removeIf(e -> !e.getValue().expiresAt().isAfter(now));
    }

    private static String nextId() {
        byte[] bytes = new byte[16];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 计算调用入参的规范化 SHA-256 摘要（按字段名递归排序，保留所有键）。
     * 对 {@code type: file} 字段同时校验归属并纳入文件内容 SHA-256，防止批准后借同一文件名/暂存替换内容。
     */
    public static String canonicalInputSha256(Action capability, Map<String, Object> rawInput, FileScope scope) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        if (rawInput != null) {
            for (Map.Entry<String, Object> entry : rawInput.entrySet()) {
                String name = entry.getKey();
                Object value = entry.getValue();
                ParamSpec spec = capability == null ? null : capability.input().get(name);
                if (spec != null && spec.file() && value instanceof String fileVal) {
                    normalized.put(name, canonicalFileValue(fileVal, scope));
                } else {
                    normalized.put(name, value);
                }
            }
        }
        try {
            byte[] bytes = CANONICAL_JSON.writeValueAsBytes(normalized);
            return sha256Hex(bytes);
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("failed to serialize canonical approval input", ex);
        }
    }

    private static Map<String, Object> canonicalFileValue(String value, FileScope scope) {
        Optional<FileStage.Inline> inline = FileStage.inline(value);
        if (inline.isPresent()) {
            FileStage.Inline in = inline.get();
            LinkedHashMap<String, Object> m = new LinkedHashMap<>();
            m.put("__hermit_file_kind__", "inline");
            m.put("name", nullToEmpty(in.name()));
            m.put("mime", nullToEmpty(in.mime()));
            m.put("size", in.bytes().length);
            m.put("sha256", sha256Hex(in.bytes()));
            return m;
        }
        if (scope == null) {
            throw new FileStageException("这台 Crab 没有启用文件暂存区");
        }
        StagedFile staged = scope.require(value);
        LinkedHashMap<String, Object> m = new LinkedHashMap<>();
        m.put("__hermit_file_kind__", "staged");
        m.put("fileId", staged.fileId());
        m.put("name", nullToEmpty(staged.name()));
        m.put("mime", nullToEmpty(staged.mime()));
        m.put("size", staged.size());
        m.put("sha256", nullToEmpty(staged.sha256()));
        return m;
    }

    /** 构建面向控制台人工审核的安全脱敏入参视图（文件以元数据摘要展示，长字符串与深层结构安全截断）。 */
    public static Map<String, Object> displayInput(
            Action capability,
            Map<String, Object> rawInput,
            FileScope scope,
            Set<String> secrets
    ) {
        if (rawInput == null || rawInput.isEmpty()) {
            return Map.of();
        }
        Redactor redactor = secrets == null || secrets.isEmpty() ? null : Redactor.of(secrets);
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        int count = 0;
        for (Map.Entry<String, Object> entry : rawInput.entrySet()) {
            if (++count > DISPLAY_COLLECTION_LIMIT) {
                out.put("…", "其余 " + (rawInput.size() - DISPLAY_COLLECTION_LIMIT) + " 项已省略");
                break;
            }
            String key = entry.getKey();
            Object value = entry.getValue();
            ParamSpec spec = capability == null ? null : capability.input().get(key);
            if (spec != null && spec.file() && value instanceof String fileVal) {
                out.put(key, displayFileSummary(fileVal, scope));
            } else {
                out.put(key, sanitizeDisplayValue(value, redactor, 0));
            }
        }
        return Map.copyOf(out);
    }

    private static Map<String, Object> displayFileSummary(String value, FileScope scope) {
        Optional<FileStage.Inline> inline = FileStage.inline(value);
        LinkedHashMap<String, Object> summary = new LinkedHashMap<>();
        if (inline.isPresent()) {
            FileStage.Inline in = inline.get();
            summary.put("kind", "inline");
            summary.put("name", nullToEmpty(in.name()));
            summary.put("mime", nullToEmpty(in.mime()));
            summary.put("size", in.bytes().length);
            summary.put("sha256", sha256Hex(in.bytes()));
            return summary;
        }
        if (scope != null) {
            StagedFile staged = scope.require(value);
            summary.put("kind", "staged");
            summary.put("fileId", staged.fileId());
            summary.put("name", nullToEmpty(staged.name()));
            summary.put("mime", nullToEmpty(staged.mime()));
            summary.put("size", staged.size());
            summary.put("sha256", nullToEmpty(staged.sha256()));
            return summary;
        }
        summary.put("kind", "staged");
        summary.put("fileId", value);
        return summary;
    }

    private static Object sanitizeDisplayValue(Object value, Redactor redactor, int depth) {
        if (value == null || value instanceof Boolean || value instanceof Number) {
            return value;
        }
        if (value instanceof String str) {
            String redacted = redactor == null ? str : redactor.redact(str);
            if (redacted.length() > DISPLAY_STRING_LIMIT) {
                return redacted.substring(0, DISPLAY_STRING_LIMIT)
                        + "…（已截断，共 " + redacted.length() + " 字符）";
            }
            return redacted;
        }
        if (depth >= DISPLAY_MAX_DEPTH) {
            return "…";
        }
        if (value instanceof Map<?, ?> map) {
            LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
            int count = 0;
            for (Map.Entry<?, ?> e : map.entrySet()) {
                if (++count > DISPLAY_COLLECTION_LIMIT) {
                    copy.put("…", "其余 " + (map.size() - DISPLAY_COLLECTION_LIMIT) + " 项已省略");
                    break;
                }
                String k = String.valueOf(e.getKey());
                copy.put(k, sanitizeDisplayValue(e.getValue(), redactor, depth + 1));
            }
            return copy;
        }
        if (value instanceof List<?> list) {
            ArrayList<Object> copy = new ArrayList<>(Math.min(list.size(), DISPLAY_COLLECTION_LIMIT + 1));
            int count = 0;
            for (Object item : list) {
                if (++count > DISPLAY_COLLECTION_LIMIT) {
                    copy.add("…（其余 " + (list.size() - DISPLAY_COLLECTION_LIMIT) + " 项已省略）");
                    break;
                }
                copy.add(sanitizeDisplayValue(item, redactor, depth + 1));
            }
            return copy;
        }
        return sanitizeDisplayValue(String.valueOf(value), redactor, depth + 1);
    }

    public static String manualExcerpt(String manual) {
        if (manual == null || manual.isBlank()) {
            return null;
        }
        String compact = manual.trim();
        if (compact.length() <= MANUAL_EXCERPT_LIMIT) {
            return compact;
        }
        return compact.substring(0, MANUAL_EXCERPT_LIMIT).trim() + "…";
    }

    /**
     * 规范化调用方（AI / HTTP）填写的高风险调用说明：
     * <ul>
     *   <li>允许普通文本与单换行，统一 CRLF/CR 为 LF、制表符为空格，折叠连续空行；</li>
     *   <li>拒绝其它 C0/C1 控制字符与 Unicode BiDi 方向覆盖字符（防止审核界面的视觉欺骗）；</li>
     *   <li>最长 {@link #MAX_REASON_LENGTH} 个字符，空白返回 {@code null}。</li>
     * </ul>
     */
    public static String normalizeReason(String raw) {
        if (raw == null) {
            return null;
        }
        StringBuilder out = new StringBuilder(Math.min(raw.length(), MAX_REASON_LENGTH + 16));
        boolean prevNewline = false;
        for (int i = 0; i < raw.length(); i++) {
            char ch = raw.charAt(i);
            if (ch == '\r') {
                if (i + 1 < raw.length() && raw.charAt(i + 1) == '\n') {
                    i++;
                }
                if (!prevNewline) {
                    out.append('\n');
                    prevNewline = true;
                }
                continue;
            }
            if (ch == '\n') {
                if (!prevNewline) {
                    out.append('\n');
                    prevNewline = true;
                }
                continue;
            }
            if (ch == '\t') {
                out.append(' ');
                prevNewline = false;
                continue;
            }
            if (ch < 0x20 || ch == 0x7F || (ch >= 0x80 && ch <= 0x9F) || isBidiControl(ch)) {
                throw new IllegalArgumentException("调用说明不能包含控制字符或方向控制符。");
            }
            out.append(ch);
            prevNewline = false;
        }
        String trimmed = out.toString().trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.length() > MAX_REASON_LENGTH) {
            throw new IllegalArgumentException("调用说明最长 " + MAX_REASON_LENGTH + " 个字符，请精简后重试。");
        }
        return trimmed;
    }

    /** 用当前已知秘密对调用说明脱敏，防止调用方误把口令或凭证拼进审批说明里。 */
    public static String redactReason(String normalized, Set<String> secrets) {
        if (normalized == null || normalized.isEmpty()) {
            return null;
        }
        if (secrets == null || secrets.isEmpty()) {
            return normalized;
        }
        return Redactor.of(secrets).redact(normalized);
    }

    private static boolean isBidiControl(char ch) {
        return (ch >= '\u202A' && ch <= '\u202E') || (ch >= '\u2066' && ch <= '\u2069');
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HEX.formatHex(md.digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 unavailable", ex);
        }
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }
}
