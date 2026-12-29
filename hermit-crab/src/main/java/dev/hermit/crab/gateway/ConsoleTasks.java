package dev.hermit.crab.gateway;

import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.validate.AuthenticatorChecks;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.engine.PendingLogins;
import dev.hermit.crab.engine.SessionKey;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.runtime.DeclaredSettings;
import dev.hermit.crab.store.Account;
import dev.hermit.crab.store.ConsoleAccounts;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.sync.ConchCatalog;
import dev.hermit.crab.sync.ConchOutcome;
import dev.hermit.crab.sync.ConchSync;
import dev.hermit.crab.sync.LocalConches;
import dev.hermit.crab.sync.OutcomeKind;
import dev.hermit.crab.sync.RuleDisabled;
import dev.hermit.crab.sync.SyncReport;
import dev.hermit.crab.upstream.McpOAuth;

/**
 * 控制台「待办事项」聚合视图（{@code GET /console/api/tasks}）。
 * 零数据库迁移，全部从内存与现有本机状态实时只读汇总：
 * <ol>
 *   <li>实时等待（{@code realtime}）：高风险调用强确认、待输入验证码（含业务包与授权器）、开发模式待确认本地包覆盖；</li>
 *   <li>异常与待配置（{@code attention}）：账号/授权器待配置或暂停、需修复/校验停用/损坏包、同站登录互踢、待信任 HTTPS 证书；</li>
 *   <li>可选更新（{@code updates}）：有新版本的已订阅规则包与授权器（不计入侧栏红点 {@code badge}）。</li>
 * </ol>
 */
final class ConsoleTasks {

    private ConsoleTasks() {
    }

    static Map<String, Object> build(CrabRuntime runtime) {
        Map<String, ConchCatalog.Entry> catalog = catalogByName(runtime);

        List<Map<String, Object>> consoleApprovals = collectConsoleApprovals(runtime);
        List<Map<String, Object>> loginInputs = collectLoginInputs(runtime);
        List<Map<String, Object>> localOverwrites = collectLocalOverwrites(runtime);
        List<Map<String, Object>> accountIssues = collectAccountIssues(runtime);
        List<Map<String, Object>> conchIssues = collectConchIssues(runtime, catalog);
        List<Map<String, Object>> contentions = ConsoleApi.contention(runtime);
        List<Map<String, Object>> tlsIssues = collectTlsIssues(runtime);
        List<Map<String, Object>> updates = collectUpdates(runtime, catalog);

        int realtime = consoleApprovals.size() + loginInputs.size() + localOverwrites.size();
        int attention = accountIssues.size() + conchIssues.size() + contentions.size() + tlsIssues.size();
        int updateCount = updates.size();

        LinkedHashMap<String, Object> counts = new LinkedHashMap<>();
        counts.put("realtime", realtime);
        counts.put("attention", attention);
        counts.put("updates", updateCount);
        counts.put("badge", realtime + attention);

        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("consoleApprovals", consoleApprovals);
        body.put("loginInputs", loginInputs);
        body.put("localOverwrites", localOverwrites);
        body.put("accountIssues", accountIssues);
        body.put("conchIssues", conchIssues);
        body.put("contentions", contentions);
        body.put("tlsIssues", tlsIssues);
        body.put("updates", updates);
        body.put("counts", counts);
        return body;
    }

    private static List<Map<String, Object>> collectTlsIssues(CrabRuntime runtime) {
        if (runtime.tlsTrust() == null) {
            return List.of();
        }
        return runtime.tlsTrust().pendingTrustIssues();
    }

    static List<Map<String, Object>> collectConsoleApprovals(CrabRuntime runtime) {
        if (runtime.consoleApprovals() == null) {
            return List.of();
        }
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (dev.hermit.crab.runtime.ConsoleApprovals.PendingApproval entry : runtime.consoleApprovals().listPending()) {
            dev.hermit.crab.runtime.ConsoleApprovals.Key key = entry.key();
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("id", entry.id());
            item.put("conch", key.conch());
            item.put("title", text(entry.conchTitle()));
            item.put("version", key.version());
            item.put("source", sourceLabel(key.origin()));
            item.put("driver", text(entry.driver()));
            item.put("action", key.action());
            item.put("actionTitle", text(entry.actionTitle()));
            item.put("actionManual", entry.actionManualExcerpt());
            item.put("account", key.account());
            item.put("apiKeyName", text(entry.apiKeyName()));
            item.put("channel", entry.channel().name());
            item.put("reason", entry.reason());
            item.put("input", entry.displayInput());
            item.put("createdAt", DateTimeFormatter.ISO_INSTANT.format(entry.createdAt()));
            item.put("expiresAt", DateTimeFormatter.ISO_INSTANT.format(entry.expiresAt()));
            rows.add(item);
        }
        return rows;
    }

    private static List<Map<String, Object>> collectLoginInputs(CrabRuntime runtime) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (PendingLogins.Entry entry : runtime.pendingLoginInputs()) {
            SessionKey key = entry.key();
            ConchRegistry.Active active = runtime.registry().installed(key.conch()).orElse(null);
            if (active == null || active.origin() != key.origin()) {
                continue;
            }
            ConchDoc doc = active.doc();
            PendingLogins.View view = entry.view();
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", doc.conch());
            row.put("title", text(doc.title()));
            row.put("source", sourceLabel(active.origin()));
            row.put("driver", driver(doc));
            row.put("isAuthenticator", AuthenticatorChecks.isAuthenticator(doc));
            row.put("account", key.account());
            row.put("kind", view.kind());
            row.put("label", view.label());
            row.put("hint", view.hint());
            row.put("expiresAt", DateTimeFormatter.ISO_INSTANT.format(view.expiresAt()));
            row.put("hasImage", view.hasImage());
            row.put("canResend", view.canResend());
            row.put("resendAfter", view.resendAfterSeconds());
            rows.add(row);
        }
        return rows;
    }

    private static List<Map<String, Object>> collectLocalOverwrites(CrabRuntime runtime) {
        if (runtime.localConches() == null) {
            return List.of();
        }
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (LocalConches.PendingOverwrite row : runtime.localConches().pending()) {
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("conch", row.conch());
            item.put("sha256", row.sha256());
            item.put("baseSha", row.baseSha());
            item.put("addedDestinations", row.addedDestinations());
            item.put("fromVersion", row.previousVersion());
            item.put("toVersion", row.version());
            item.put("keyName", row.submittedBy());
            item.put("submittedAt", row.submittedAt().toString());
            item.put("expiresAt", row.submittedAt().plus(LocalConches.PENDING_TTL).toString());
            item.put("undetermined", row.undetermined());
            item.put("authChanged", row.authChanged());
            item.put("boundIdentity", row.boundIdentity());
            item.put("boundOfficialAuth", row.boundOfficialAuth());
            item.put("willUnbindAuth", row.willUnbindAuth());
            rows.add(item);
        }
        return rows;
    }

    private static List<Map<String, Object>> collectAccountIssues(CrabRuntime runtime) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        var packages = runtime.registry().installed().keySet().stream()
                .filter(name -> !runtime.conchSwitchedOff(name))
                .map(runtime.registry()::installed)
                .flatMap(java.util.Optional::stream)
                .toList();
        ConsoleAccounts snapshot = runtime.admin().consoleAccounts(packages);
        for (var active : packages) {
            maybeAddAccountIssue(runtime, active, snapshot, rows);
        }
        rows.sort(Comparator
                .comparing((Map<String, Object> r) -> Boolean.TRUE.equals(r.get("loginPaused")) ? 0 : 1)
                .thenComparing(r -> String.valueOf(r.get("conch"))));
        return rows;
    }

    private static void maybeAddAccountIssue(
            CrabRuntime runtime,
            ConchRegistry.Active active,
            ConsoleAccounts snapshot,
            List<Map<String, Object>> out
    ) {
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        List<Account> accounts = snapshot.accounts(source, doc.conch());
        boolean paused = ConsoleApi.loginPaused(runtime, source, doc, accounts);
        LinkedHashSet<String> reasons = new LinkedHashSet<>();

        if (accounts.isEmpty()) {
            reasons.add("NO_ACCOUNT");
        }
        if (!DeclaredSettings.missingConfig(doc, snapshot.config(source, doc.conch())).isEmpty()) {
            reasons.add("MISSING_CONFIG");
        }
        boolean usesAuth = AuthenticatorChecks.uses(doc);
        for (Account account : accounts) {
            if (!DeclaredSettings.missingCredentials(doc, snapshot.fields(account)).isEmpty()) {
                reasons.add("MISSING_CREDENTIALS");
            }
            if (snapshot.unreadable(account)) {
                reasons.add("CREDENTIALS_UNREADABLE");
            }
            if (usesAuth && runtime.authenticators().bindingProblem(
                    new SessionKey(source, doc.conch(), account.account()), doc) != null) {
                reasons.add("AUTH_BINDING_ISSUE");
            }
            McpOAuth.Status oauth = runtime.oauth().status(source, doc, account.account());
            if (oauth.applicable() && !oauth.connected()) {
                reasons.add("OAUTH_DISCONNECTED");
            }
        }
        if (paused) {
            reasons.add("LOGIN_PAUSED");
        }
        if (reasons.isEmpty()) {
            return;
        }
        String targetTab = (reasons.size() == 1 && reasons.contains("MISSING_CONFIG")) ? "config" : "accounts";
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("conch", doc.conch());
        row.put("title", text(doc.title()));
        row.put("source", sourceLabel(source));
        row.put("driver", driver(doc));
        row.put("isAuthenticator", AuthenticatorChecks.isAuthenticator(doc));
        row.put("accountCount", accounts.size());
        row.put("loginPaused", paused);
        row.put("reasons", List.copyOf(reasons));
        row.put("targetTab", targetTab);
        out.add(row);
    }

    private static List<Map<String, Object>> collectConchIssues(
            CrabRuntime runtime,
            Map<String, ConchCatalog.Entry> catalog
    ) {
        LinkedHashMap<String, Map<String, Object>> keyed = new LinkedHashMap<>();

        // 1) 目录中标记为签名损坏/需修复的已订阅包（含授权器）
        for (ConchCatalog.Entry entry : catalog.values()) {
            if (entry.repairRequired()) {
                LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                row.put("conch", entry.conch());
                row.put("title", text(entry.title()));
                row.put("source", "REEF");
                row.put("driver", entry.driver() == null || entry.driver().isBlank() ? "http" : entry.driver());
                row.put("isAuthenticator", "auth".equals(entry.driver()));
                row.put("kind", "REPAIR_REQUIRED");
                row.put("version", entry.installedVersion());
                row.put("reason", entry.repairReason());
                row.put("message", entry.message());
                row.put("fixHint", "可原地点击「修复」重新载入本机验过签的版本，或从 Reef 重新安装。");
                keyed.put("REPAIR_REQUIRED:" + entry.conch(), row);
            }
        }

        // 2) 最近一次同步结果中标记为 REPAIR_REQUIRED 的包（如 POINTER_MISSING）
        ConchSync sync = runtime.conchSync();
        if (sync != null) {
            SyncReport last = runtime.lastSync().orElse(null);
            if (last != null) {
                SyncReport visible = sync.visibleStatus(last);
                for (ConchOutcome outcome : visible.conches()) {
                    if (outcome.kind() != OutcomeKind.REPAIR_REQUIRED || outcome.conch() == null) {
                        continue;
                    }
                    String dedupeKey = "REPAIR_REQUIRED:" + outcome.conch();
                    if (keyed.containsKey(dedupeKey)) {
                        continue;
                    }
                    ConchCatalog.Entry cat = catalog.get(outcome.conch());
                    LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                    row.put("conch", outcome.conch());
                    row.put("title", cat == null ? "" : text(cat.title()));
                    row.put("source", "REEF");
                    String drv = cat == null || cat.driver() == null || cat.driver().isBlank() ? "http" : cat.driver();
                    row.put("driver", drv);
                    row.put("isAuthenticator", "auth".equals(drv));
                    row.put("kind", "REPAIR_REQUIRED");
                    row.put("version", outcome.version());
                    row.put("reason", outcome.reason());
                    row.put("message", null);
                    row.put("fixHint", "本机文件或版本指针异常，可原地点击「修复」恢复。");
                    keyed.put(dedupeKey, row);
                }
            }

            // 3) 正式包校验停用（含授权器）
            for (ConchSync.DisabledRule disabled : sync.disabledRules()) {
                ConchCatalog.Entry cat = catalog.get(disabled.conch());
                ConchDoc readable = sync.readableInstalled(disabled.conch()).orElse(null);
                boolean isAuth = readable != null
                        ? AuthenticatorChecks.isAuthenticator(readable)
                        : (cat != null && "auth".equals(cat.driver()));
                String drv = readable != null
                        ? driver(readable)
                        : (cat != null && cat.driver() != null && !cat.driver().isBlank() ? cat.driver() : "http");
                LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                row.put("conch", disabled.conch());
                row.put("title", text(disabled.title()));
                row.put("source", "REEF");
                row.put("driver", drv);
                row.put("isAuthenticator", isAuth);
                row.put("kind", "RULE_DISABLED");
                row.put("version", disabled.version());
                row.put("reason", null);
                row.put("message", disabled.message());
                row.put("fixHint", disabled.fixHint());
                keyed.put("RULE_DISABLED:REEF:" + disabled.conch(), row);
            }
        }

        // 4) 本地包校验停用或文件损坏
        if (runtime.localConches() != null) {
            for (LocalConches.LocalPackage pkg : runtime.localConches().packages()) {
                if (!pkg.ruleDisabled() && !pkg.broken()) {
                    continue;
                }
                String name = pkg.conch() != null && !pkg.conch().isBlank() ? pkg.conch() : pkg.file();
                ConchDoc readable = pkg.conch() == null
                        ? null
                        : runtime.localConches().readableDoc(pkg.conch()).orElse(null);
                String drv = readable == null ? null : driver(readable);
                boolean isAuth = readable != null && AuthenticatorChecks.isAuthenticator(readable);
                String kind = pkg.ruleDisabled() ? "RULE_DISABLED" : "LOCAL_BROKEN";
                LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                row.put("conch", name);
                row.put("title", readable == null ? "" : text(readable.title()));
                row.put("source", "LOCAL");
                row.put("driver", drv);
                row.put("isAuthenticator", isAuth);
                row.put("kind", kind);
                row.put("version", pkg.version());
                row.put("reason", null);
                row.put("message", pkg.reason());
                row.put("fixHint", pkg.ruleDisabled()
                        ? RuleDisabled.fixHint(true, false)
                        : "请修正本地 YAML 规则文件后重新加载，或在「规则包与账号」删除损坏文件。");
                keyed.put(kind + ":LOCAL:" + name, row);
            }
        }

        return new ArrayList<>(keyed.values());
    }

    private static List<Map<String, Object>> collectUpdates(
            CrabRuntime runtime,
            Map<String, ConchCatalog.Entry> catalog
    ) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (ConchCatalog.Entry entry : catalog.values()) {
            if (!entry.updateAvailable() || entry.conch() == null) {
                continue;
            }
            if (runtime.registry().origin(entry.conch()) == Origin.LOCAL) {
                continue;
            }
            String drv = entry.driver() == null || entry.driver().isBlank() ? "http" : entry.driver();
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", entry.conch());
            row.put("title", text(entry.title()));
            row.put("driver", drv);
            row.put("isAuthenticator", "auth".equals(drv));
            row.put("installedVersion", entry.installedVersion());
            row.put("latestVersion", entry.latestVersion());
            row.put("newRequiredCredentials", entry.newRequiredCredentials());
            rows.add(row);
        }
        rows.sort(Comparator.comparing(r -> String.valueOf(r.get("conch"))));
        return rows;
    }

    private static Map<String, ConchCatalog.Entry> catalogByName(CrabRuntime runtime) {
        LinkedHashMap<String, ConchCatalog.Entry> rows = new LinkedHashMap<>();
        for (ConchCatalog.Entry entry : runtime.catalog().conches()) {
            if (entry.conch() != null) {
                rows.put(entry.conch(), entry);
            }
        }
        return rows;
    }

    private static String sourceLabel(Origin origin) {
        return origin == Origin.LOCAL ? "LOCAL" : "REEF";
    }

    private static String driver(ConchDoc doc) {
        String value = doc.driver();
        return value == null || value.isBlank() ? "http" : value;
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
