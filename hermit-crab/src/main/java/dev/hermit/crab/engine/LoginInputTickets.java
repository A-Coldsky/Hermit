package dev.hermit.crab.engine;

import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/**
 * 进程内的一次性登录验证码直达票据（{@code /api/-/login-inputs/{token}}）。
 * <ul>
 *   <li>纯内存保存，重启清空；不落库，也不写进调用日志或开发追踪；</li>
 *   <li>每张票据绑定 {@link PendingLogins.Pending#id()} 与签发该调用的 API Key；</li>
 *   <li>当待输入记录完成、失败、放弃、过期、被新版本替换，或所属 API Key 被吊销时立即失效；</li>
 *   <li>业务包走 {@code auth.use} 授权器时，{@code targetKey} 指向授权器账号，但对外展示字段仅保留业务包名与标题。</li>
 * </ul>
 */
public final class LoginInputTickets {

    public static final String ROUTE_PREFIX = "/api/-/login-inputs/";
    public static final int MAX_TICKETS = 256;

    private static final SecureRandom RANDOM = new SecureRandom();

    private final PendingLogins pending;
    private final Predicate<String> ownerActive;
    private final LinkedHashMap<String, Ticket> tickets = new LinkedHashMap<>();

    public LoginInputTickets(PendingLogins pending, Predicate<String> ownerActive) {
        this.pending = Objects.requireNonNull(pending, "pending");
        this.ownerActive = ownerActive == null ? ignored -> true : ownerActive;
    }

    public record Ticket(
            String token,
            SessionKey targetKey,
            long pendingId,
            String apiKeyId,
            String displayConch,
            String displayTitle,
            boolean viaAuthenticator,
            Instant expiresAt
    ) {
        Ticket withExpiresAt(Instant nextExpiresAt) {
            return new Ticket(token, targetKey, pendingId, apiKeyId, displayConch, displayTitle, viaAuthenticator,
                    nextExpiresAt);
        }
    }

    public record Live(Ticket ticket, PendingLogins.View view) {

        public String url(String baseUrl) {
            String prefix = baseUrl == null ? "" : baseUrl.trim();
            while (prefix.endsWith("/")) {
                prefix = prefix.substring(0, prefix.length() - 1);
            }
            return prefix + ROUTE_PREFIX + ticket.token();
        }

        public Map<String, Object> summary(String baseUrl) {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("loginInputUrl", url(baseUrl));
            out.put("kind", view.kind());
            out.put("label", view.label());
            out.put("expiresAt", DateTimeFormatter.ISO_INSTANT.format(view.expiresAt()));
            return out;
        }
    }

    /**
     * 为当前活跃的待输入登录签发（或复用）一次性直达票据。
     * 同一 {@code (targetKey, pendingId, apiKeyId, displayConch)} 重复触发时复用同一链接，避免刷出多张票据。
     */
    public synchronized Optional<Live> issue(
            SessionKey targetKey,
            String apiKeyId,
            String displayConch,
            String displayTitle,
            boolean viaAuthenticator
    ) {
        if (targetKey == null || !ownerActive.test(apiKeyId)) {
            return Optional.empty();
        }
        PendingLogins.Pending current = pending.current(targetKey);
        PendingLogins.View view = pending.view(targetKey);
        if (current == null || view == null) {
            return Optional.empty();
        }
        pruneDeadLocked();
        String conchName = displayConch == null || displayConch.isBlank() ? targetKey.conch() : displayConch;
        String title = displayTitle == null || displayTitle.isBlank() ? conchName : displayTitle;
        for (Map.Entry<String, Ticket> entry : tickets.entrySet()) {
            Ticket existing = entry.getValue();
            if (existing.pendingId() == current.id()
                    && existing.targetKey().equals(targetKey)
                    && Objects.equals(existing.apiKeyId(), apiKeyId)
                    && Objects.equals(existing.displayConch(), conchName)
                    && existing.viaAuthenticator() == viaAuthenticator) {
                Ticket refreshed = existing.withExpiresAt(current.expiresAt());
                entry.setValue(refreshed);
                return Optional.of(new Live(refreshed, view));
            }
        }
        while (tickets.size() >= MAX_TICKETS) {
            Iterator<String> it = tickets.keySet().iterator();
            if (!it.hasNext()) {
                break;
            }
            it.next();
            it.remove();
        }
        String token = nextToken();
        Ticket created = new Ticket(
                token,
                targetKey,
                current.id(),
                apiKeyId,
                conchName,
                title,
                viaAuthenticator,
                current.expiresAt());
        tickets.put(token, created);
        return Optional.of(new Live(created, view));
    }

    /** 校验并读取有效票据；已过期、被替换、被消费或签发 Key 已吊销时自动清理并返回空。 */
    public synchronized Optional<Live> inspect(String token) {
        if (!validTokenSyntax(token)) {
            return Optional.empty();
        }
        Ticket ticket = tickets.get(token);
        if (ticket == null) {
            return Optional.empty();
        }
        if (!ownerActive.test(ticket.apiKeyId())) {
            tickets.remove(token);
            return Optional.empty();
        }
        PendingLogins.Pending current = pending.current(ticket.targetKey());
        PendingLogins.View view = pending.view(ticket.targetKey());
        if (current == null || view == null || current.id() != ticket.pendingId()) {
            tickets.remove(token);
            return Optional.empty();
        }
        Ticket refreshed = ticket.withExpiresAt(current.expiresAt());
        tickets.put(token, refreshed);
        return Optional.of(new Live(refreshed, view));
    }

    /**
     * 当两步 {@code ask}（如先图形验证码再手机短信验证码）提交第一步后进入第二步时，
     * 销毁旧票据并为同一账号的新 {@link PendingLogins.Pending} 轮换签发一张新票据。
     */
    public synchronized Optional<Live> advanceIfStepped(Ticket previous) {
        if (previous == null) {
            return Optional.empty();
        }
        tickets.remove(previous.token());
        if (!ownerActive.test(previous.apiKeyId())) {
            return Optional.empty();
        }
        PendingLogins.Pending current = pending.current(previous.targetKey());
        PendingLogins.View view = pending.view(previous.targetKey());
        if (current == null || view == null || current.id() == previous.pendingId()) {
            return Optional.empty();
        }
        return issue(
                previous.targetKey(),
                previous.apiKeyId(),
                previous.displayConch(),
                previous.displayTitle(),
                previous.viaAuthenticator());
    }

    public synchronized void invalidate(String token) {
        if (token != null) {
            tickets.remove(token);
        }
    }

    public synchronized void invalidateTarget(SessionKey targetKey) {
        if (targetKey == null) {
            return;
        }
        tickets.values().removeIf(t -> targetKey.equals(t.targetKey()));
    }

    /** 作废指定 API Key 签发的全部一次性验证码直达票据（不影响控制台继续完成登录）。 */
    public synchronized int invalidateOwner(String apiKeyId) {
        if (apiKeyId == null || apiKeyId.isBlank()) {
            return 0;
        }
        int before = tickets.size();
        tickets.values().removeIf(t -> Objects.equals(apiKeyId, t.apiKeyId()));
        return before - tickets.size();
    }

    public synchronized int size() {
        pruneDeadLocked();
        return tickets.size();
    }

    private void pruneDeadLocked() {
        tickets.values().removeIf(ticket -> {
            if (!ownerActive.test(ticket.apiKeyId())) {
                return true;
            }
            PendingLogins.Pending current = pending.current(ticket.targetKey());
            return current == null || current.id() != ticket.pendingId();
        });
    }

    private static boolean validTokenSyntax(String token) {
        if (token == null || token.isBlank() || token.length() > 128) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            boolean ok = (c >= 'A' && c <= 'Z')
                    || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '-' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String nextToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}
