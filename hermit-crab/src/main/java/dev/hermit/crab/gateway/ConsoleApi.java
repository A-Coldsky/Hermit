package dev.hermit.crab.gateway;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

import com.fasterxml.jackson.databind.JsonNode;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.parse.ActionYamlExtractor;
import dev.hermit.common.pkg.ConchIcon;
import dev.hermit.common.pkg.PackageReason;
import dev.hermit.common.model.Action;
import dev.hermit.common.model.ConfigField;
import dev.hermit.common.model.CredentialField;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.validate.AuthenticatorChecks;
import dev.hermit.common.model.GroupDef;
import dev.hermit.common.validate.ValidationIssue;
import dev.hermit.crab.engine.SessionContention;
import dev.hermit.crab.engine.SessionKey;
import dev.hermit.crab.engine.SessionManager;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.engine.ExecutionResult;
import dev.hermit.crab.engine.LoginPause;
import dev.hermit.crab.runtime.ApiEnvelope;
import dev.hermit.crab.engine.LoginInputMessages;
import dev.hermit.crab.engine.PendingLogins;
import dev.hermit.crab.runtime.ApiJson;
import dev.hermit.crab.runtime.CapabilityHttp;
import dev.hermit.crab.runtime.ConsoleSessions;
import dev.hermit.crab.runtime.CredentialMessages;
import dev.hermit.crab.runtime.CrabRuntime;
import dev.hermit.crab.runtime.DeclaredSettings;
import dev.hermit.crab.runtime.Authenticators;
import dev.hermit.crab.runtime.Identities;
import dev.hermit.crab.runtime.ReefBootstrapException;
import dev.hermit.crab.runtime.RequestOnlyException;
import dev.hermit.crab.runtime.StatusCodes;
import dev.hermit.crab.runtime.TrialRejected;
import dev.hermit.crab.tls.TlsTrust;
import dev.hermit.crab.secure.CredentialDecryptException;
import dev.hermit.crab.report.FlushResult;
import dev.hermit.crab.sync.ConchIcons;
import dev.hermit.crab.sync.ConchSync;
import dev.hermit.crab.sync.SignatureDamage;
import dev.hermit.crab.store.Account;
import dev.hermit.crab.store.ConsoleAccounts;
import dev.hermit.crab.store.AccountNotFoundException;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.upstream.McpRefresh;
import dev.hermit.crab.store.AuditLog;
import dev.hermit.crab.store.ApiKeyScope;
import dev.hermit.crab.store.ApiKeySummary;
import dev.hermit.crab.store.CallLogStore;
import dev.hermit.crab.store.CreatedApiKey;
import dev.hermit.crab.store.ConsolePassword;
import dev.hermit.crab.store.DebugStateStore;
import dev.hermit.crab.store.DevTraceStore;
import dev.hermit.crab.store.AuthBinding;
import dev.hermit.crab.store.Identity;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.upstream.McpOAuth;
import dev.hermit.crab.upstream.McpOAuthToken;
import dev.hermit.crab.sync.ConchCatalog;
import dev.hermit.crab.sync.ConchReadmes;
import dev.hermit.crab.sync.CrabRelease;
import dev.hermit.crab.sync.InstalledConches;
import dev.hermit.crab.sync.LocalConchException;
import dev.hermit.crab.sync.LocalConches;
import dev.hermit.crab.sync.RuleDisabled;
import dev.hermit.crab.sync.CredentialDeclarationChange;
import dev.hermit.crab.sync.ConchOutcome;
import dev.hermit.crab.sync.OutcomeKind;
import dev.hermit.crab.sync.SubscriptionException;
import dev.hermit.crab.sync.UpdateException;
import dev.hermit.crab.sync.SyncError;
import dev.hermit.crab.sync.SyncException;
import dev.hermit.crab.sync.SyncReport;
import io.javalin.http.Context;
import io.javalin.http.HandlerType;
import io.javalin.http.UploadedFile;

/**
 * Loopback console. Callers are already checked for the socket address and
 * {@code X-Hermit-Console: 1}. No API key is accepted or required.
 */
final class ConsoleApi {
    /** Preview and manual send when reports are off or Reef is not connected. HTTP 409. */
    static final String REPORTS_NOT_CONFIGURED = "上报未开启，或尚未连接 Reef。";

    private ConsoleApi() {
    }

    static void register(io.javalin.Javalin app, CrabRuntime runtime) {
        get(app, "/console/api/session", ctx -> session(runtime, ctx));
        post(app, "/console/api/session", ctx -> login(runtime, ctx));
        delete(app, "/console/api/session", ctx -> logout(runtime, ctx));
        post(app, "/console/api/session/password", ctx -> changePassword(runtime, ctx));
        post(app, "/console/api/session/password/clear", ctx -> clearPassword(runtime, ctx));
        get(app, "/console/api/engine/settings", ctx -> engineSettings(runtime, ctx));
        put(app, "/console/api/engine/settings", ctx -> updateEngineSettings(runtime, ctx));
        get(app, "/console/api/tasks", ctx -> GatewayResponses.writeData(ctx, ConsoleTasks.build(runtime)));
        get(app, "/console/api/approvals", ctx -> GatewayResponses.writeData(
                ctx, Map.of("approvals", ConsoleTasks.collectConsoleApprovals(runtime))));
        post(app, "/console/api/approvals/{id}/approve", ctx -> approveConsoleCall(runtime, ctx));
        post(app, "/console/api/approvals/{id}/reject", ctx -> rejectConsoleCall(runtime, ctx));
        get(app, "/console/api/conches", ctx -> conches(runtime, ctx));
        get(app, "/console/api/conches/{conch}", ctx -> conch(runtime, ctx));
        get(app, "/console/api/conches/{conch}/icon", ctx -> conchIcon(runtime, ctx));
        get(app, "/console/api/conches/{conch}/readme", ctx -> conchReadme(runtime, ctx));
        get(app, "/console/api/conches/{conch}/actions/{action}/yaml", ctx -> conchActionYaml(runtime, ctx));
        get(app, "/console/api/conches/{conch}/accounts", ctx -> accounts(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts", ctx -> createAccount(runtime, ctx));
        delete(app, "/console/api/conches/{conch}/accounts/{account}", ctx -> deleteAccount(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts/{account}/default", ctx -> defaultAccount(runtime, ctx));
        get(app, "/console/api/conches/{conch}/accounts/{account}/credentials", ctx -> credentialNames(runtime, ctx));
        put(app, "/console/api/conches/{conch}/accounts/{account}/credentials", ctx -> writeCredentials(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts/{account}/test-login", ctx -> testLogin(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts/{account}/health-check", ctx -> healthCheck(runtime, ctx));
        get(app, "/console/api/conches/{conch}/accounts/{account}/login-input", ctx -> loginInput(runtime, ctx));
        get(app, "/console/api/conches/{conch}/accounts/{account}/login-input/image", ctx -> loginInputImage(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts/{account}/login-input", ctx -> submitLoginInput(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts/{account}/login-input/resend", ctx -> resendLoginInput(runtime, ctx));
        delete(app, "/console/api/conches/{conch}/accounts/{account}/login-input", ctx -> abandonLoginInput(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts/{account}/oauth/start", ctx -> oauthStart(runtime, ctx));
        delete(app, "/console/api/conches/{conch}/accounts/{account}/oauth", ctx -> oauthDisconnect(runtime, ctx));
        app.get("/console/oauth/callback", ctx -> oauthCallback(runtime, ctx));
        get(app, "/console/api/conches/{conch}/config", ctx -> config(runtime, ctx));
        put(app, "/console/api/conches/{conch}/config", ctx -> writeConfig(runtime, ctx));
        post(app, "/console/api/conches/{conch}/enable", ctx -> toggleConch(runtime, ctx, false));
        post(app, "/console/api/conches/{conch}/disable", ctx -> toggleConch(runtime, ctx, true));
        post(app, "/console/api/conches/{conch}/groups/enable", ctx -> toggleGroup(runtime, ctx, false));
        post(app, "/console/api/conches/{conch}/groups/disable", ctx -> toggleGroup(runtime, ctx, true));
        post(app, "/console/api/conches/{conch}/source", ctx -> switchSource(runtime, ctx));
        post(app, "/console/api/capabilities/{conch}/{action}/enable", ctx -> toggle(runtime, ctx, false));
        post(app, "/console/api/capabilities/{conch}/{action}/disable", ctx -> toggle(runtime, ctx, true));
        get(app, "/console/api/apikeys", ctx -> apiKeys(runtime, ctx));
        post(app, "/console/api/apikeys", ctx -> createApiKey(runtime, ctx));
        put(app, "/console/api/apikeys/{id}", ctx -> updateApiKey(runtime, ctx));
        delete(app, "/console/api/apikeys/{id}", ctx -> revokeApiKey(runtime, ctx));
        get(app, "/console/api/authenticators", ctx -> authenticators(runtime, ctx));
        post(app, "/console/api/conches/{conch}/accounts/{account}/authenticator/check",
                ctx -> checkAuthBinding(runtime, ctx));
        put(app, "/console/api/conches/{conch}/accounts/{account}/authenticator", ctx -> bindAuthBinding(runtime, ctx));
        delete(app, "/console/api/conches/{conch}/accounts/{account}/authenticator",
                ctx -> unbindAuthBinding(runtime, ctx));
        get(app, "/console/api/identities", ctx -> identities(runtime, ctx));
        post(app, "/console/api/identities", ctx -> createIdentity(runtime, ctx));
        put(app, "/console/api/identities/{id}", ctx -> renameIdentity(runtime, ctx));
        delete(app, "/console/api/identities/{id}", ctx -> deleteIdentity(runtime, ctx));
        post(app, "/console/api/identities/{id}/check", ctx -> checkIdentityMember(runtime, ctx));
        post(app, "/console/api/identities/{id}/members", ctx -> bindIdentityMember(runtime, ctx));
        delete(app, "/console/api/identities/{id}/members/{origin}/{conch}/{account}",
                ctx -> unbindIdentityMember(runtime, ctx));
        get(app, "/console/api/calls", ctx -> calls(runtime, ctx));
        get(app, "/console/api/calls/{traceId}", ctx -> call(runtime, ctx));
        get(app, "/console/api/calls/{traceId}/issue-preview", ctx -> callIssuePreview(runtime, ctx));
        post(app, "/console/api/calls/{traceId}/report-issue", ctx -> reportCallIssue(runtime, ctx));
        get(app, "/console/api/audit", ctx -> audit(runtime, ctx));
        get(app, "/console/api/debug", ctx -> debug(runtime, ctx));
        post(app, "/console/api/debug", ctx -> setDebug(runtime, ctx));
        post(app, "/console/api/sync", ctx -> sync(runtime, ctx));
        get(app, "/console/api/sync", ctx -> syncStatus(runtime, ctx));
        get(app, "/console/api/catalog", ctx -> catalog(runtime, ctx));
        get(app, "/console/api/catalog/{conch}/icon", ctx -> catalogIcon(runtime, ctx));
        get(app, "/console/api/catalog/{conch}/readme", ctx -> catalogReadme(runtime, ctx));
        post(app, "/console/api/conches/{conch}/subscription", ctx -> subscribe(runtime, ctx));
        post(app, "/console/api/conches/{conch}/update", ctx -> update(runtime, ctx));
        post(app, "/console/api/conches/{conch}/rollback", ctx -> rollback(runtime, ctx));
        delete(app, "/console/api/conches/{conch}/subscription", ctx -> unsubscribe(runtime, ctx));
        get(app, "/console/api/reef", ctx -> reef(runtime, ctx));
        post(app, "/console/api/reef/bootstrap", ctx -> importReef(runtime, ctx));
        post(app, "/console/api/reef/disconnect", ctx -> disconnectReef(runtime, ctx));
        post(app, "/console/api/reef/config/activate", ctx -> activateConfigReef(runtime, ctx));
        post(app, "/console/api/reef/profiles/{id}/activate", ctx -> activateReefProfile(runtime, ctx));
        put(app, "/console/api/reef/profiles/{id}", ctx -> renameReefProfile(runtime, ctx));
        delete(app, "/console/api/reef/profiles/{id}", ctx -> deleteReefProfile(runtime, ctx));
        get(app, "/console/api/lease", ctx -> lease(runtime, ctx));
        post(app, "/console/api/lease/check", ctx -> checkLease(runtime, ctx));
        get(app, "/console/api/files", ctx -> files(runtime, ctx));
        post(app, "/console/api/files", ctx -> uploadFile(runtime, ctx));
        put(app, "/console/api/files/settings", ctx -> updateFileSettings(runtime, ctx));
        get(app, "/console/api/files/{fileId}/download", ctx -> downloadFile(runtime, ctx));
        delete(app, "/console/api/files/{fileId}", ctx -> deleteFile(runtime, ctx));
        get(app, "/console/api/reports/settings", ctx -> reportSettings(runtime, ctx));
        put(app, "/console/api/reports/settings", ctx -> updateReportSettings(runtime, ctx));
        get(app, "/console/api/reports/preview", ctx -> reportPreview(runtime, ctx));
        post(app, "/console/api/reports/send", ctx -> reportSend(runtime, ctx));
        get(app, "/console/api/local-conches", ctx -> listLocal(runtime, ctx));
        post(app, "/console/api/local-conches", ctx -> importLocal(runtime, ctx));
        post(app, "/console/api/local-conches/reload", ctx -> reloadLocal(runtime, ctx));
        get(app, "/console/api/local-conches/pending", ctx -> listPending(runtime, ctx));
        get(app, "/console/api/local-conches/grants", ctx -> listGrants(runtime, ctx));
        delete(app, "/console/api/local-conches/grants/{conch}", ctx -> revokeGrant(runtime, ctx));
        get(app, "/console/api/local-conches/trash", ctx -> listLocalTrash(runtime, ctx));
        delete(app, "/console/api/local-conches/trash", ctx -> emptyLocalTrash(runtime, ctx));
        post(app, "/console/api/local-conches/trash/{id}/restore", ctx -> restoreLocalTrash(runtime, ctx));
        get(app, "/console/api/local-conches/trash/{id}/export", ctx -> exportLocalTrash(runtime, ctx));
        delete(app, "/console/api/local-conches/trash/{id}", ctx -> purgeLocalTrash(runtime, ctx));
        delete(app, "/console/api/local-conches/{conch}", ctx -> deleteLocal(runtime, ctx));
        get(app, "/console/api/local-conches/{conch}/export", ctx -> exportLocal(runtime, ctx));
        post(app, "/console/api/local-conches/{conch}/pending/confirm", ctx -> confirmPending(runtime, ctx));
        delete(app, "/console/api/local-conches/{conch}/pending", ctx -> rejectPending(runtime, ctx));
        get(app, "/console/api/local-conches/{conch}/history", ctx -> listHistory(runtime, ctx));
        post(app, "/console/api/local-conches/{conch}/history/{id}/restore", ctx -> restoreHistory(runtime, ctx));
        post(app, "/console/api/local-conches/{conch}/actions/{action}/run", ctx -> runLocal(runtime, ctx));
        post(app, "/console/api/local-conches/{conch}/mcp/refresh", ctx -> refreshLocalMcp(runtime, ctx));
        post(app, "/console/api/local-conches/{conch}/submit", ctx -> submitLocalConch(runtime, ctx));
        put(app, "/console/api/local-conches/{conch}/icon", ctx -> uploadLocalIcon(runtime, ctx));
        delete(app, "/console/api/local-conches/{conch}/icon", ctx -> deleteLocalIcon(runtime, ctx));
        get(app, "/console/api/tls/trust", ctx -> GatewayResponses.writeData(ctx, runtime.tlsTrust().view()));
        get(app, "/console/api/tls/failures", ctx -> GatewayResponses.writeData(ctx, runtime.tlsTrust().failures()));
        post(app, "/console/api/tls/ca", ctx -> importTlsCa(runtime, ctx));
        delete(app, "/console/api/tls/ca/{file}", ctx -> deleteTlsCa(runtime, ctx));
        post(app, "/console/api/tls/reload", ctx -> GatewayResponses.writeData(ctx, runtime.tlsTrust().reload()));
        post(app, "/console/api/tls/probe", ctx -> probeTls(runtime, ctx));
        post(app, "/console/api/tls/trusted-hosts", ctx -> trustTlsHost(runtime, ctx));
        delete(app, "/console/api/tls/trusted-hosts/{host}/{port}", ctx -> removeTlsHost(runtime, ctx));
        RecorderConsoleApi.register(app, runtime);
    }

    private static void conches(CrabRuntime runtime, Context ctx) {
        Map<String, ConchCatalog.Entry> catalog = catalogByName(runtime);
        var packages = runtime.registry().snapshot().keySet().stream()
                .map(runtime.registry()::active).flatMap(Optional::stream).toList();
        ConsoleAccounts snapshot = runtime.admin().consoleAccounts(packages);
        Map<String, String> sites = runtime.sites(snapshot::config);
        Map<String, List<String>> authOrigins = runtime.authOrigins(snapshot::config);
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (ConchRegistry.Active active : packages) {
            ConchDoc doc = active.doc();
            Origin source = active.origin();
            List<Account> accounts = snapshot.accounts(source, doc.conch());
            boolean loginPaused = loginPaused(runtime, source, doc, accounts);
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", doc.conch());
            row.put("version", doc.version().toString());
            row.put("title", text(doc.title()));
            row.put("driver", driver(doc));
            row.put("capabilityCount", doc.actions().size());
            row.put("subscribed", runtime.subscribed(doc.conch()));
            row.put("accountCount", accounts.size());
            row.put("needsConfiguration", needsConfiguration(runtime, source, doc, accounts, loginPaused, snapshot));
            row.put("loginPaused", loginPaused);
            row.put("source", sourceLabel(source));
            row.put("switchedOff", runtime.conchSwitchedOff(doc.conch()));
            row.put("usesAuthenticator", AuthenticatorChecks.uses(doc));
            row.put("sameSite", CrabRuntime.sameSite(doc.conch(), sites));
            row.put("sameAuth", CrabRuntime.sameAuth(doc.conch(), sites, authOrigins));
            putSources(runtime, doc.conch(), row);
            putReefDisabled(runtime, source, doc.conch(), row);
            putUpdateFields(catalog.get(doc.conch()), row);
            putPrevious(runtime, doc.conch(), row);
            row.put("updatedAt", conchUpdatedAt(runtime, source, doc.conch(), doc.version().toString()));
            row.put("iconSha256", runtime.iconSha256(source, doc.conch()));
            row.put("owner", runtime.conchOwner(source, doc, doc.conch()));
            row.put("readmeSha256", runtime.readmeSha256(source, doc.conch()));
            rows.add(row);
        }
        appendDisabled(runtime, rows);
        GatewayResponses.writeData(ctx, Map.of("conches", rows, "contention", contention(runtime)));
    }

    /** 可能在互相顶掉登录的规则包，最近的在前。只在内存里，Crab 重启后清空。 */
    static List<Map<String, Object>> contention(CrabRuntime runtime) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (SessionContention.Pair pair : runtime.contention()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("site", pair.site());
            row.put("conches", List.of(pair.first(), pair.second()));
            row.put("lastAt", pair.lastAt().toString());
            rows.add(row);
        }
        return rows;
    }

    /**
     * 这个包实际访问的站点、登录时还要访问的认证地址、同网站或经同一个认证地址登录的其它已启用规则包，
     * 以及其中可能在和它互相顶掉登录的。
     */
    private static void putSite(CrabRuntime runtime, String conch, Map<String, Object> body) {
        Map<String, String> sites = runtime.sites();
        Map<String, List<String>> authOrigins = runtime.authOrigins();
        body.put("site", sites.get(conch));
        body.put("authOrigins", authOrigins.getOrDefault(conch, List.of()));
        body.put("sameSite", CrabRuntime.sameSite(conch, sites));
        body.put("sameAuth", CrabRuntime.sameAuth(conch, sites, authOrigins));
        ArrayList<String> rivals = new ArrayList<>();
        for (SessionContention.Pair pair : runtime.contention()) {
            if (pair.first().equals(conch)) {
                rivals.add(pair.second());
            } else if (pair.second().equals(conch)) {
                rivals.add(pair.first());
            }
        }
        body.put("contendingWith", rivals);
    }

    private static void conch(CrabRuntime runtime, Context ctx) {
        String name = ctx.pathParam("conch");
        // 控制台是本机的管理视图：授权器也能看详情、管账号和凭证，只是不在规则包列表和调用入口里。
        ConchRegistry.Active active = runtime.registry().installed(name).orElse(null);
        if (active == null) {
            ConchSync sync = runtime.conchSync();
            ConchSync.UntrustedSignature damaged = sync == null ? null : sync.untrustedSignature(name).orElse(null);
            if (damaged != null) {
                GatewayResponses.writeData(ctx, untrustedConch(runtime, damaged));
                return;
            }
            ConchSync.DisabledRule disabled = sync == null ? null : sync.disabledRule(name).orElse(null);
            if (disabled != null) {
                GatewayResponses.writeData(ctx, disabledConch(runtime, disabled));
                return;
            }
            LocalConches.LocalPackage local = localPackage(runtime, name);
            if (local != null && local.ruleDisabled()) {
                GatewayResponses.writeData(ctx, localDisabledConch(runtime, local));
                return;
            }
            throw new IllegalArgumentException("conch not found");
        }
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", doc.conch());
        body.put("version", doc.version().toString());
        body.put("title", text(doc.title()));
        body.put("description", text(doc.description()));
        putPackageShape(runtime, doc, body);
        List<Account> accounts = runtime.admin().listAccounts(source, doc.conch());
        boolean paused = loginPaused(runtime, source, doc, accounts);
        body.put("subscribed", runtime.subscribed(doc.conch()));
        body.put("needsConfiguration", needsConfiguration(runtime, source, doc, accounts, paused, null));
        body.put("loginPaused", paused);
        body.put("source", sourceLabel(source));
        body.put("switchedOff", runtime.conchSwitchedOff(doc.conch()));
        putSite(runtime, doc.conch(), body);
        putSources(runtime, doc.conch(), body);
        putReefDisabled(runtime, source, doc.conch(), body);
        putUpdateFields(catalogByName(runtime).get(doc.conch()), body);
        putPrevious(runtime, doc.conch(), body);
        body.put("updatedAt", conchUpdatedAt(runtime, source, doc.conch(), doc.version().toString()));
        body.put("iconSha256", runtime.iconSha256(source, doc.conch()));
        body.put("owner", runtime.conchOwner(source, doc, doc.conch()));
        body.put("readmeSha256", runtime.readmeSha256(source, doc.conch()));
        body.put("isAuthenticator", AuthenticatorChecks.isAuthenticator(doc));
        if (AuthenticatorChecks.uses(doc)) {
            LinkedHashMap<String, Object> use = new LinkedHashMap<>();
            use.put("conch", doc.auth().use());
            use.put("minVersion", doc.auth().minVersion());
            ConchRegistry.Active target = runtime.registry().authenticator(doc.auth().use()).orElse(null);
            use.put("installed", target != null);
            use.put("version", target == null ? null : target.doc().version().toString());
            use.put("source", target == null ? null : sourceLabel(target.origin()));
            body.put("authUse", use);
        } else {
            body.put("authUse", null);
        }
        body.put("reefConnected", runtime.conchSync() != null);
        body.put("ruleDisabled", false);
        GatewayResponses.writeData(ctx, body);
    }

    /**
     * Subscribed, but the on-disk zip fails signature verification and is not loaded.
     * Capabilities stay empty: the untrusted package is not a callable install.
     */
    private static Map<String, Object> untrustedConch(CrabRuntime runtime, ConchSync.UntrustedSignature damaged) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", damaged.conch());
        body.put("version", null);
        body.put("title", damaged.title());
        body.put("description", damaged.description());
        body.put("driver", null);
        body.put("credentials", List.of());
        body.put("config", List.of());
        body.put("groups", List.of());
        body.put("capabilities", List.of());
        body.put("healthChecks", List.of());
        body.put("subscribed", true);
        body.put("needsConfiguration", false);
        body.put("loginPaused", false);
        body.put("source", "REEF");
        body.put("reefDisabled", false);
        body.put("reefDisabledAt", null);
        body.put("installed", false);
        body.put("repairRequired", true);
        body.put("repairReason", PackageReason.BAD_SIGNATURE.name());
        body.put("message", SignatureDamage.DETAIL_MESSAGE);
        body.put("updateAvailable", false);
        body.put("latestVersion", damaged.latestVersion());
        body.put("newRequiredCredentials", List.of());
        body.put("ruleDisabled", false);
        body.put("previousVersion", null);
        body.put("previousDisabled", false);
        body.put("previousPresent", false);
        body.put("previousUpdatedAt", null);
        body.put("updatedAt", null);
        body.put("iconSha256", runtime.iconSha256(Origin.OFFICIAL, damaged.conch()));
        body.put("owner", runtime.conchOwner(Origin.OFFICIAL, null, damaged.conch()));
        body.put("readmeSha256", runtime.readmeSha256(Origin.OFFICIAL, damaged.conch()));
        return body;
    }

    /** Signature verified, files kept, but this version cannot be called until it is replaced or fixed. */
    private static Map<String, Object> disabledConch(CrabRuntime runtime, ConchSync.DisabledRule disabled) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", disabled.conch());
        body.put("version", disabled.version());
        body.put("title", disabled.title());
        body.put("description", text(disabled.description()));
        body.put("driver", null);
        body.put("credentials", List.of());
        body.put("config", List.of());
        body.put("groups", List.of());
        body.put("capabilities", List.of());
        body.put("healthChecks", List.of());
        body.put("declarationsLoaded", false);
        ConchDoc readable = runtime.conchSync() == null
                ? null
                : runtime.conchSync().readableInstalled(disabled.conch()).orElse(null);
        if (readable != null) {
            putPackageShape(runtime, readable, body);
        }
        body.put("isAuthenticator", readable != null && AuthenticatorChecks.isAuthenticator(readable));
        body.put("subscribed", true);
        body.put("needsConfiguration", false);
        body.put("loginPaused", false);
        body.put("source", "REEF");
        body.put("reefDisabled", false);
        body.put("reefDisabledAt", null);
        body.put("installed", true);
        body.put("repairRequired", false);
        body.put("repairReason", null);
        body.put("message", disabled.message());
        body.put("ruleDisabled", true);
        body.put("previousVersion", disabled.previousVersion());
        body.put("previousDisabled", disabled.previousDisabled());
        body.put("previousPresent", disabled.previousPresent());
        body.put("previousUpdatedAt", disabled.previousPresent()
                ? officialVersionUpdatedAt(runtime, disabled.conch(), disabled.previousVersion())
                : null);
        body.put("updatedAt", conchUpdatedAt(runtime, Origin.OFFICIAL, disabled.conch(), disabled.version()));
        body.put("iconSha256", runtime.iconSha256(Origin.OFFICIAL, disabled.conch()));
        body.put("owner", runtime.conchOwner(Origin.OFFICIAL, readable, disabled.conch()));
        body.put("readmeSha256", runtime.readmeSha256(Origin.OFFICIAL, disabled.conch()));
        body.put("fixHint", disabled.fixHint());
        ConchCatalog.Entry row = catalogByName(runtime).get(disabled.conch());
        body.put("updateAvailable", row != null && row.updateAvailable());
        body.put("latestVersion", row != null && row.latestVersion() != null ? row.latestVersion() : disabled.latestVersion());
        body.put("newRequiredCredentials", row == null ? List.of() : row.newRequiredCredentials());
        return body;
    }

    private static void appendDisabled(CrabRuntime runtime, ArrayList<Map<String, Object>> rows) {
        ConchSync sync = runtime.conchSync();
        if (sync == null) {
            return;
        }
        Map<String, ConchCatalog.Entry> catalog = catalogByName(runtime);
        for (ConchSync.DisabledRule disabled : sync.disabledRules()) {
            if (isDisabledAuthenticator(runtime, disabled.conch(), catalog.get(disabled.conch()))) {
                continue;
            }
            boolean listed = false;
            for (Map<String, Object> row : rows) {
                if (disabled.conch().equals(row.get("conch"))) {
                    listed = true;
                    break;
                }
            }
            if (!listed) {
                rows.add(disabledSummary(runtime, disabled));
            }
        }
    }

    private static boolean isDisabledAuthenticator(
            CrabRuntime runtime, String conch, ConchCatalog.Entry catalogEntry) {
        ConchSync sync = runtime.conchSync();
        ConchDoc readable = sync == null ? null : sync.readableInstalled(conch).orElse(null);
        if (readable != null) {
            return AuthenticatorChecks.isAuthenticator(readable);
        }
        return catalogEntry != null && "auth".equals(catalogEntry.driver());
    }

    private static Map<String, Object> disabledSummary(CrabRuntime runtime, ConchSync.DisabledRule disabled) {
        List<Account> accounts = runtime.admin().listAccounts(Origin.OFFICIAL, disabled.conch());
        ConchCatalog.Entry catalog = catalogByName(runtime).get(disabled.conch());
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("conch", disabled.conch());
        row.put("version", disabled.version());
        row.put("title", text(disabled.title()));
        ConchDoc readable = runtime.conchSync() == null
                ? null
                : runtime.conchSync().readableInstalled(disabled.conch()).orElse(null);
        row.put("driver", readable == null ? "http" : driver(readable));
        row.put("capabilityCount", readable == null ? 0 : readable.actions().size());
        row.put("message", disabled.message());
        row.put("subscribed", true);
        row.put("accountCount", accounts.size());
        row.put("needsConfiguration", false);
        row.put("loginPaused", false);
        row.put("source", "REEF");
        row.put("reefDisabled", false);
        row.put("reefDisabledAt", null);
        row.put("updateAvailable", catalog != null && catalog.updateAvailable());
        row.put("latestVersion", catalog != null && catalog.latestVersion() != null
                ? catalog.latestVersion() : disabled.latestVersion());
        row.put("newRequiredCredentials", catalog == null ? List.of() : catalog.newRequiredCredentials());
        row.put("ruleDisabled", true);
        row.put("previousVersion", disabled.previousVersion());
        row.put("previousDisabled", disabled.previousDisabled());
        row.put("previousPresent", disabled.previousPresent());
        row.put("previousUpdatedAt", disabled.previousPresent()
                ? officialVersionUpdatedAt(runtime, disabled.conch(), disabled.previousVersion())
                : null);
        row.put("updatedAt", conchUpdatedAt(runtime, Origin.OFFICIAL, disabled.conch(), disabled.version()));
        row.put("iconSha256", runtime.iconSha256(Origin.OFFICIAL, disabled.conch()));
        row.put("owner", runtime.conchOwner(Origin.OFFICIAL, readable, disabled.conch()));
        row.put("readmeSha256", runtime.readmeSha256(Origin.OFFICIAL, disabled.conch()));
        row.put("fixHint", disabled.fixHint());
        return row;
    }

    private static LocalConches.LocalPackage localPackage(CrabRuntime runtime, String name) {
        if (runtime.localConches() == null || name == null) {
            return null;
        }
        for (LocalConches.LocalPackage pkg : runtime.localConches().packages()) {
            if (name.equals(pkg.conch())) {
                return pkg;
            }
        }
        return null;
    }

    private static Map<String, Object> localDisabledConch(CrabRuntime runtime, LocalConches.LocalPackage pkg) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", pkg.conch());
        body.put("version", pkg.version());
        body.put("title", pkg.conch());
        body.put("description", "");
        body.put("driver", null);
        body.put("credentials", List.of());
        body.put("config", List.of());
        body.put("groups", List.of());
        body.put("capabilities", List.of());
        body.put("healthChecks", List.of());
        body.put("declarationsLoaded", false);
        ConchDoc readable = runtime.localConches() == null
                ? null
                : runtime.localConches().readableDoc(pkg.conch()).orElse(null);
        if (readable != null) {
            putPackageShape(runtime, readable, body);
            body.put("version", readable.version().toString());
            body.put("title", text(readable.title()));
            body.put("description", text(readable.description()));
        }
        body.put("isAuthenticator", readable != null && AuthenticatorChecks.isAuthenticator(readable));
        body.put("subscribed", false);
        body.put("needsConfiguration", false);
        body.put("loginPaused", false);
        body.put("source", "LOCAL");
        body.put("reefDisabled", false);
        body.put("reefDisabledAt", null);
        body.put("installed", true);
        body.put("repairRequired", false);
        body.put("repairReason", null);
        body.put("message", pkg.reason());
        body.put("ruleDisabled", true);
        body.put("previousVersion", null);
        body.put("previousDisabled", false);
        body.put("previousPresent", false);
        body.put("previousUpdatedAt", null);
        body.put("updatedAt", localFileUpdatedAt(runtime, pkg.file()));
        body.put("iconSha256", runtime.iconSha256(Origin.LOCAL, pkg.conch()));
        body.put("owner", runtime.conchOwner(Origin.LOCAL, readable, pkg.conch()));
        body.put("readmeSha256", null);
        body.put("fixHint", RuleDisabled.fixHint(true, false));
        body.put("updateAvailable", false);
        body.put("latestVersion", null);
        body.put("newRequiredCredentials", List.of());
        return body;
    }

    private static void putPackageShape(CrabRuntime runtime, ConchDoc doc, Map<String, Object> body) {
        body.put("driver", driver(doc));
        body.put("declarationsLoaded", true);
        body.put("credentials", credentialDecls(doc));
        body.put("config", configDecls(doc));
        body.put("groups", groupDecls(doc));
        ArrayList<Map<String, Object>> capabilities = new ArrayList<>();
        for (Action action : doc.actions().values()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("action", action.name());
            row.put("title", text(action.title()));
            row.put("description", text(action.description()));
            String manual = action.manual() == null || action.manual().isBlank() ? null : action.manual().strip();
            row.put("manual", manual);
            row.put("method", CapabilityHttp.method(action).name());
            row.put("readOnly", CapabilityHttp.readOnly(action));
            row.put("kind", action.kind().wire());
            row.put("destructive", action.effectiveDestructive());
            row.put("consoleConfirm", action.mcp().consoleConfirm());
            row.put("disabled", runtime.capabilityDisabled(doc.conch(), action.name()));
            row.put("group", action.group());
            row.put("input", actionInputs(action));
            capabilities.add(row);
        }
        body.put("capabilities", capabilities);
        body.put("healthChecks", healthCheckDecls(doc));
    }

    private static List<Map<String, Object>> healthCheckDecls(ConchDoc doc) {
        List<dev.hermit.common.validate.HealthCheckChecks.Entry> entries =
                dev.hermit.common.validate.HealthCheckChecks.entries(doc);
        if (entries.isEmpty()) {
            return List.of();
        }
        ArrayList<Map<String, Object>> list = new ArrayList<>(entries.size());
        for (dev.hermit.common.validate.HealthCheckChecks.Entry entry : entries) {
            Action action = doc.actions().get(entry.action());
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("action", entry.action());
            item.put("title", action == null ? "" : text(action.title()));
            item.put("input", entry.input());
            list.add(item);
        }
        return list;
    }

    private static List<Map<String, Object>> actionInputs(Action action) {
        if (action == null) {
            return List.of();
        }
        if (action.tool() != null && action.tool().inputSchema() != null) {
            Object rawProps = action.tool().inputSchema().get("properties");
            if (!(rawProps instanceof Map<?, ?> props) || props.isEmpty()) {
                return List.of();
            }
            Set<String> req = new java.util.HashSet<>();
            if (action.tool().inputSchema().get("required") instanceof List<?> reqList) {
                reqList.forEach(item -> {
                    if (item != null) {
                        req.add(String.valueOf(item));
                    }
                });
            }
            ArrayList<Map<String, Object>> list = new ArrayList<>(props.size());
            props.forEach((k, v) -> {
                String name = String.valueOf(k);
                LinkedHashMap<String, Object> item = new LinkedHashMap<>();
                item.put("name", name);
                String type = "string";
                Object defVal = null;
                String desc = "";
                if (v instanceof Map<?, ?> pm) {
                    if (pm.get("type") instanceof String t && !t.isBlank()) {
                        type = t;
                    }
                    defVal = pm.get("default");
                    if (pm.get("description") instanceof String d) {
                        desc = d;
                    }
                }
                item.put("type", type);
                item.put("required", req.contains(name));
                item.put("defaultValue", defVal);
                item.put("description", desc);
                list.add(item);
            });
            return list;
        }
        if (action.input().isEmpty()) {
            return List.of();
        }
        ArrayList<Map<String, Object>> list = new ArrayList<>(action.input().size());
        action.input().forEach((name, spec) -> {
            if (spec != null) {
                LinkedHashMap<String, Object> item = new LinkedHashMap<>();
                item.put("name", name);
                item.put("type", text(spec.type()));
                item.put("required", spec.required());
                item.put("defaultValue", spec.defaultValue());
                item.put("description", text(spec.description()));
                list.add(item);
            }
        });
        return list;
    }

    private static List<Map<String, Object>> groupDecls(ConchDoc doc) {
        if (doc == null || doc.groups().isEmpty()) {
            return List.of();
        }
        ArrayList<Map<String, Object>> list = new ArrayList<>(doc.groups().size());
        for (GroupDef group : doc.groups().values()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("name", group.name());
            row.put("title", text(group.title()));
            row.put("description", text(group.description()));
            ArrayList<Map<String, Object>> children = new ArrayList<>(group.children().size());
            for (GroupDef child : group.children().values()) {
                LinkedHashMap<String, Object> childRow = new LinkedHashMap<>();
                childRow.put("name", child.name());
                childRow.put("title", text(child.title()));
                childRow.put("description", text(child.description()));
                children.add(childRow);
            }
            row.put("children", children);
            list.add(row);
        }
        return list;
    }

    private static void putPrevious(CrabRuntime runtime, String conch, Map<String, Object> row) {
        ConchSync.PreviousState previous = runtime.previousState(conch);
        row.put("previousVersion", previous.version());
        row.put("previousDisabled", previous.disabled());
        row.put("previousPresent", previous.present());
        row.put("previousUpdatedAt", previous.present()
                ? officialVersionUpdatedAt(runtime, conch, previous.version())
                : null);
    }

    /**
     * 读取规则包在本机的最近更新/安装时间（ISO-8601）：
     * 本地包取 {@code local-conches/{conch}.yaml} 的修改时间；
     * 正式包优先取 {@code conches/{conch}/current} 的修改时间（覆盖订阅、更新、修复与退回），
     * 缺失时回退到当前版本 {@code package.zip} 的修改时间。全程拒绝符号链接与路径穿越。
     */
    private static String conchUpdatedAt(CrabRuntime runtime, Origin source, String conch, String version) {
        if (runtime == null || runtime.paths() == null || !safePathSegment(conch)) {
            return null;
        }
        if (source == Origin.LOCAL) {
            return localFileUpdatedAt(runtime, conch + ".yaml");
        }
        Path root = runtime.paths().conches();
        String currentTime = fileModifiedIso(root, root.resolve(conch).resolve("current"));
        if (currentTime != null) {
            return currentTime;
        }
        return officialVersionUpdatedAt(runtime, conch, version);
    }

    private static String officialVersionUpdatedAt(CrabRuntime runtime, String conch, String version) {
        if (runtime == null || runtime.paths() == null || !safePathSegment(conch) || !safePathSegment(version)) {
            return null;
        }
        Path root = runtime.paths().conches();
        return fileModifiedIso(root, root.resolve(conch).resolve(version).resolve("package.zip"));
    }

    private static String localFileUpdatedAt(CrabRuntime runtime, String fileName) {
        if (runtime == null || runtime.paths() == null || !safePathSegment(fileName)) {
            return null;
        }
        Path root = runtime.paths().localConches();
        return fileModifiedIso(root, root.resolve(fileName));
    }

    private static String fileModifiedIso(Path root, Path target) {
        if (root == null || target == null) {
            return null;
        }
        Path normRoot = root.toAbsolutePath().normalize();
        Path normTarget = target.toAbsolutePath().normalize();
        if (!normTarget.startsWith(normRoot) || normTarget.equals(normRoot)) {
            return null;
        }
        Path cursor = normRoot;
        for (Path segment : normRoot.relativize(normTarget)) {
            cursor = cursor.resolve(segment);
            if (Files.isSymbolicLink(cursor)) {
                return null;
            }
        }
        if (!Files.isRegularFile(normTarget, LinkOption.NOFOLLOW_LINKS)) {
            return null;
        }
        try {
            return Files.getLastModifiedTime(normTarget, LinkOption.NOFOLLOW_LINKS).toInstant().toString();
        } catch (IOException ex) {
            return null;
        }
    }

    private static boolean safePathSegment(String value) {
        if (value == null || value.isEmpty() || value.length() > 128 || ".".equals(value) || "..".equals(value)) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '\\' || c == '\0' || Character.isISOControl(c)) {
                return false;
            }
        }
        return true;
    }

    private static void putRuleHint(CrabRuntime runtime, String conch, Map<String, Object> row) {
        putPrevious(runtime, conch, row);
        ConchSync.PreviousState previous = runtime.previousState(conch);
        Object update = row.get("updateAvailable");
        boolean updateAvailable = update instanceof Boolean flag && flag;
        row.put("fixHint", RuleDisabled.fixHint(false, previous.rollbackable(), updateAvailable));
    }

    private static void accounts(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        HashMap<String, Map<String, Object>> identityNames = new HashMap<>();
        for (Account account : runtime.admin().listAccounts(source, doc.conch())) {
            List<String> missing = runtime.admin().missingCredentials(source, doc, account.account());
            boolean unreadable = runtime.admin().credentialsUnreadable(source, doc.conch(), account.account());
            boolean paused = runtime.admin().loginPaused(source, doc.conch(), account.account());
            SessionKey key = new SessionKey(source, doc.conch(), account.account());
            AuthBinding binding = runtime.authenticators().find(key);
            String authProblem = AuthenticatorChecks.uses(doc)
                    ? runtime.authenticators().bindingProblem(key, doc)
                    : null;
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("name", account.account());
            row.put("default", account.defaultAccount());
            row.put("needsConfiguration", !missing.isEmpty() || unreadable || authProblem != null);
            row.put("missingFields", missing);
            ArrayList<String> labels = new ArrayList<>();
            for (String field : missing) {
                labels.add(CredentialMessages.display(field, doc.credentials()));
            }
            row.put("missingLabels", labels);
            row.put("credentialsUnreadable", unreadable);
            row.put("credentialMessage", unreadable ? CredentialDecryptException.MESSAGE : null);
            row.put("loginPaused", paused);
            row.put("loginPauseReason", paused ? LoginPause.REASON : null);
            row.put("loginPauseRecovery", paused ? LoginPause.RECOVERY : null);
            PendingLogins.View loginInput = runtime.admin().loginInput(source, doc.conch(), account.account());
            row.put("loginInputRequired", loginInput != null);
            row.put("loginInputExpiresAt",
                    loginInput == null ? null : DateTimeFormatter.ISO_INSTANT.format(loginInput.expiresAt()));
            row.put("oauth", oauthStatus(runtime, source, doc, account.account()));
            String identity = runtime.identities().identityOf(key);
            row.put("identity", identity == null ? null : identityNames.computeIfAbsent(identity, id -> {
                for (Identity known : runtime.identities().list()) {
                    if (known.id().equals(id)) {
                        return Map.of("id", id, "name", known.name());
                    }
                }
                return Map.of("id", id, "name", id);
            }));
            row.put("authBinding", binding == null ? null : bindingRow(runtime, key, doc, binding));
            if (AuthenticatorChecks.isAuthenticator(doc)) {
                ArrayList<Map<String, Object>> consumers = new ArrayList<>();
                for (AuthBinding consumer : runtime.authenticators().consumersOf(key)) {
                    consumers.add(memberKey(consumer.account()));
                }
                row.put("consumers", consumers);
            }
            rows.add(row);
        }
        GatewayResponses.writeData(ctx, Map.of("accounts", rows));
    }

    private static void identities(CrabRuntime runtime, Context ctx) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (Identity identity : runtime.identities().list()) {
            rows.add(identityRow(runtime, identity));
        }
        GatewayResponses.writeData(ctx, Map.of("identities", rows));
    }

    private static Map<String, Object> identityRow(CrabRuntime runtime, Identity identity) {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("id", identity.id());
        row.put("name", identity.name());
        row.put("createdAt", DateTimeFormatter.ISO_INSTANT.format(identity.createdAt()));
        ArrayList<Map<String, Object>> members = new ArrayList<>();
        for (SessionKey member : identity.members()) {
            members.add(memberRow(runtime, member));
        }
        row.put("members", members);
        SessionManager.Cleared cleared = runtime.identities().lastCleared(identity.id());
        row.put("lastCleared", cleared == null ? null : Map.of(
                "at", DateTimeFormatter.ISO_INSTANT.format(cleared.at()),
                "conch", cleared.by().conch(),
                "account", cleared.by().account()));
        return row;
    }

    private static Map<String, Object> memberRow(CrabRuntime runtime, SessionKey member) {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("origin", member.origin().name());
        row.put("conch", member.conch());
        row.put("account", member.account());
        ConchDoc doc = runtime.registry().find(member.conch(), member.origin()).orElse(null);
        row.put("title", doc == null ? null : text(doc.title()));
        // 包不在本机（退订、删除）或同名的另一份在生效：绑定留着，这个成员现在不会被调用。
        row.put("installed", doc != null);
        row.put("active", doc != null && runtime.registry().origin(member.conch()) == member.origin());
        row.put("addresses", List.copyOf(runtime.identities().addresses(member.origin(), member.conch())));
        return row;
    }

    private static void createIdentity(CrabRuntime runtime, Context ctx) throws Exception {
        Identity created = runtime.identities().create(requiredText(object(ctx), "name"), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, identityRow(runtime, created));
    }

    private static void renameIdentity(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.identities().rename(ctx.pathParam("id"), requiredText(object(ctx), "name"), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("renamed", true));
    }

    private static void deleteIdentity(CrabRuntime runtime, Context ctx) {
        runtime.identities().delete(ctx.pathParam("id"), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("deleted", true));
    }

    private static void checkIdentityMember(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        String conch = requiredText(body, "conch");
        Origin active = memberOrigin(runtime, conch);
        Identities.Check check = runtime.identities().check(
                ctx.pathParam("id"), active, conch, requiredText(body, "account"));
        GatewayResponses.writeData(ctx, checkBody(active, check));
    }

    /** 绑定要使用者点名确认：没带 {@code confirm: true} 的请求不执行。可选 {@code expectedOrigin} 防来源切换竞态。 */
    private static void bindIdentityMember(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        String conch = requiredText(body, "conch");
        String account = requiredText(body, "account");
        if (!bool(body, "confirm", false)) {
            throw new IllegalArgumentException("confirm is required");
        }
        Origin active = memberOrigin(runtime, conch);
        Origin expected = optionalOrigin(body, "expectedOrigin");
        if (expected != null && expected != active) {
            throw new RequestOnlyException(409, ErrorCode.CONFLICT, "规则包当前生效来源已变化，请重新检查后再绑定。");
        }
        Identities.Check check = runtime.identities().bind(
                ctx.pathParam("id"), active, conch, account, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, checkBody(active, check));
    }

    private static Map<String, Object> memberKey(SessionKey key) {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("origin", key.origin().name());
        row.put("conch", key.conch());
        row.put("account", key.account());
        return row;
    }

    private static Map<String, Object> bindingRow(
            CrabRuntime runtime, SessionKey consumerKey, ConchDoc consumerDoc, AuthBinding binding) {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>(memberKey(binding.authenticator()));
        row.put("baseUrl", binding.boundBaseUrl());
        row.put("boundAt", DateTimeFormatter.ISO_INSTANT.format(binding.boundAt()));
        SessionKey target = binding.authenticator();
        PendingLogins.View waiting = runtime.admin().loginInput(target.origin(), target.conch(), target.account());
        row.put("loginInputRequired", waiting != null);
        row.put("loginPaused", runtime.admin().loginPaused(target.origin(), target.conch(), target.account()));
        String problem = runtime.authenticators().bindingProblem(consumerKey, consumerDoc);
        row.put("ready", problem == null);
        row.put("problem", problem);
        return row;
    }

    /** 本机生效的授权器（以及已订阅但校验停用的正式授权器）。只在控制台；规则包列表、OpenAPI、MCP 和 API Key 范围里都没有它们。 */
    private static void authenticators(CrabRuntime runtime, Context ctx) {
        Map<String, ConchCatalog.Entry> catalog = catalogByName(runtime);
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (String name : runtime.registry().authenticators().keySet()) {
            ConchRegistry.Active active = runtime.registry().authenticator(name).orElse(null);
            if (active == null) {
                continue;
            }
            ConchDoc doc = active.doc();
            Origin source = active.origin();
            List<Account> accountList = runtime.admin().listAccounts(source, doc.conch());
            boolean paused = loginPaused(runtime, source, doc, accountList);
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", doc.conch());
            row.put("version", doc.version().toString());
            row.put("title", text(doc.title()));
            row.put("description", text(doc.description()));
            row.put("source", sourceLabel(source));
            row.put("origins", List.copyOf(runtime.identities().addresses(source, doc.conch())));
            row.put("allowHosts", doc.auth().allowHosts());
            row.put("exports", List.copyOf(doc.auth().exports().keySet()));
            row.put("subscribed", runtime.subscribed(doc.conch()));
            row.put("accountCount", accountList.size());
            row.put("needsConfiguration", needsConfiguration(runtime, source, doc, accountList, paused, null));
            row.put("loginPaused", paused);
            row.put("switchedOff", runtime.conchSwitchedOff(doc.conch()));
            row.put("ruleDisabled", false);
            putSources(runtime, doc.conch(), row);
            putReefDisabled(runtime, source, doc.conch(), row);
            putUpdateFields(source == Origin.OFFICIAL ? catalog.get(doc.conch()) : null, row);
            if (source == Origin.OFFICIAL) {
                putPrevious(runtime, doc.conch(), row);
            } else {
                row.put("previousVersion", null);
                row.put("previousDisabled", false);
                row.put("previousPresent", false);
                row.put("previousUpdatedAt", null);
            }
            row.put("updatedAt", conchUpdatedAt(runtime, source, doc.conch(), doc.version().toString()));
            row.put("iconSha256", runtime.iconSha256(source, doc.conch()));
            row.put("owner", runtime.conchOwner(source, doc, doc.conch()));
            row.put("readmeSha256", runtime.readmeSha256(source, doc.conch()));
            ArrayList<Map<String, Object>> accounts = new ArrayList<>();
            for (Account account : accountList) {
                LinkedHashMap<String, Object> entry = new LinkedHashMap<>();
                entry.put("name", account.account());
                boolean missingOrUnreadable = !runtime.admin().missingCredentials(source, doc, account.account()).isEmpty()
                        || runtime.admin().credentialsUnreadable(source, doc.conch(), account.account());
                entry.put("needsConfiguration", missingOrUnreadable);
                entry.put("loginPaused", runtime.admin().loginPaused(source, doc.conch(), account.account()));
                entry.put("loginInputRequired",
                        runtime.admin().loginInput(source, doc.conch(), account.account()) != null);
                ArrayList<Map<String, Object>> consumers = new ArrayList<>();
                for (AuthBinding consumer : runtime.authenticators()
                        .consumersOf(new SessionKey(source, doc.conch(), account.account()))) {
                    consumers.add(memberKey(consumer.account()));
                }
                entry.put("consumers", consumers);
                accounts.add(entry);
            }
            row.put("accounts", accounts);
            rows.add(row);
        }
        appendDisabledAuthenticators(runtime, catalog, rows);
        GatewayResponses.writeData(ctx, Map.of("authenticators", rows));
    }

    private static void appendDisabledAuthenticators(
            CrabRuntime runtime, Map<String, ConchCatalog.Entry> catalog, ArrayList<Map<String, Object>> rows) {
        ConchSync sync = runtime.conchSync();
        if (sync == null) {
            return;
        }
        for (ConchSync.DisabledRule disabled : sync.disabledRules()) {
            ConchCatalog.Entry cat = catalog.get(disabled.conch());
            if (!isDisabledAuthenticator(runtime, disabled.conch(), cat)) {
                continue;
            }
            boolean listed = false;
            for (Map<String, Object> row : rows) {
                if (disabled.conch().equals(row.get("conch"))) {
                    listed = true;
                    break;
                }
            }
            if (!listed) {
                rows.add(disabledAuthenticatorSummary(runtime, disabled, cat));
            }
        }
    }

    private static Map<String, Object> disabledAuthenticatorSummary(
            CrabRuntime runtime, ConchSync.DisabledRule disabled, ConchCatalog.Entry catalog) {
        List<Account> accountList = runtime.admin().listAccounts(Origin.OFFICIAL, disabled.conch());
        ConchDoc readable = runtime.conchSync() == null
                ? null
                : runtime.conchSync().readableInstalled(disabled.conch()).orElse(null);
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("conch", disabled.conch());
        row.put("version", disabled.version());
        row.put("title", text(disabled.title()));
        row.put("description", text(disabled.description()));
        row.put("source", "REEF");
        row.put("origins", List.of());
        row.put("allowHosts", readable != null && readable.auth() != null ? readable.auth().allowHosts() : List.of());
        row.put("exports", readable != null && readable.auth() != null
                ? List.copyOf(readable.auth().exports().keySet())
                : List.of());
        row.put("subscribed", true);
        row.put("accountCount", accountList.size());
        row.put("needsConfiguration", false);
        row.put("loginPaused", false);
        row.put("switchedOff", false);
        row.put("ruleDisabled", true);
        row.put("message", disabled.message());
        row.put("fixHint", disabled.fixHint());
        row.put("localVersion", runtime.registry().find(disabled.conch(), Origin.LOCAL)
                .map(doc -> doc.version().toString()).orElse(null));
        row.put("reefVersion", disabled.version());
        row.put("reefDisabled", false);
        row.put("reefDisabledAt", null);
        row.put("updateAvailable", catalog != null && catalog.updateAvailable());
        row.put("latestVersion", catalog != null && catalog.latestVersion() != null
                ? catalog.latestVersion() : disabled.latestVersion());
        row.put("newRequiredCredentials", catalog == null ? List.of() : catalog.newRequiredCredentials());
        row.put("previousVersion", disabled.previousVersion());
        row.put("previousDisabled", disabled.previousDisabled());
        row.put("previousPresent", disabled.previousPresent());
        row.put("previousUpdatedAt", disabled.previousPresent()
                ? officialVersionUpdatedAt(runtime, disabled.conch(), disabled.previousVersion())
                : null);
        row.put("updatedAt", conchUpdatedAt(runtime, Origin.OFFICIAL, disabled.conch(), disabled.version()));
        row.put("iconSha256", runtime.iconSha256(Origin.OFFICIAL, disabled.conch()));
        row.put("owner", runtime.conchOwner(Origin.OFFICIAL, readable, disabled.conch()));
        row.put("readmeSha256", runtime.readmeSha256(Origin.OFFICIAL, disabled.conch()));
        row.put("accounts", List.of());
        return row;
    }

    private static Map<String, Object> authCheckBody(Origin origin, Authenticators.Check check) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("origin", origin.name());
        body.put("allowed", check.allowed());
        body.put("problem", check.problem());
        body.put("authAccount", check.authenticator() == null ? null : memberKey(check.authenticator()));
        body.put("baseUrl", check.baseUrl());
        body.put("warnings", check.warnings());
        return body;
    }

    private static void checkAuthBinding(CrabRuntime runtime, Context ctx) throws Exception {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        Authenticators.Check check = runtime.authenticators().check(
                active.origin(), active.doc().conch(), ctx.pathParam("account"),
                requiredText(object(ctx), "authAccount"));
        GatewayResponses.writeData(ctx, authCheckBody(active.origin(), check));
    }

    /**
     * 绑定要使用者确认这个包的站点地址：请求要带 {@code confirm: true} 和检查时看到的 {@code baseUrl}，
     * 地址在这之间变了就拒绝；可选 {@code expectedOrigin} 与 {@code expectedAuthOrigin} 防来源切换竞态。
     */
    private static void bindAuthBinding(CrabRuntime runtime, Context ctx) throws Exception {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        JsonNode body = object(ctx);
        String authAccount = requiredText(body, "authAccount");
        String baseUrl = requiredText(body, "baseUrl");
        if (!bool(body, "confirm", false)) {
            throw new IllegalArgumentException("confirm is required");
        }
        Origin expectedOrigin = optionalOrigin(body, "expectedOrigin");
        Origin expectedAuthOrigin = optionalOrigin(body, "expectedAuthOrigin");
        if (expectedOrigin != null && expectedOrigin != active.origin()) {
            throw new RequestOnlyException(409, ErrorCode.CONFLICT, "规则包当前生效来源已变化，请重新检查后再绑定。");
        }
        Authenticators.Check check = runtime.authenticators().bind(
                active.origin(),
                active.doc().conch(),
                ctx.pathParam("account"),
                authAccount,
                baseUrl,
                expectedOrigin,
                expectedAuthOrigin,
                Actors.CONSOLE);
        GatewayResponses.writeData(ctx, authCheckBody(active.origin(), check));
    }

    private static void unbindAuthBinding(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        boolean removed = runtime.authenticators().unbind(
                active.origin(), active.doc().conch(), ctx.pathParam("account"), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("unbound", removed));
    }

    private static Origin optionalOrigin(JsonNode body, String field) {
        JsonNode node = body.get(field);
        if (node == null || node.isNull()) {
            return null;
        }
        if (!node.isTextual() || node.textValue().isBlank()) {
            throw new IllegalArgumentException(field + " must be LOCAL or OFFICIAL");
        }
        try {
            return Origin.valueOf(node.textValue().trim());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException(field + " must be LOCAL or OFFICIAL");
        }
    }

    private static void unbindIdentityMember(CrabRuntime runtime, Context ctx) {
        Origin origin;
        try {
            origin = Origin.valueOf(ctx.pathParam("origin"));
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("origin must be LOCAL or OFFICIAL");
        }
        SessionKey key = new SessionKey(origin, ctx.pathParam("conch"), ctx.pathParam("account"));
        if (!ctx.pathParam("id").equals(runtime.identities().identityOf(key))) {
            throw new IllegalArgumentException("这个账号不在这个身份里");
        }
        runtime.identities().unbind(origin, key.conch(), key.account(), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("unbound", true));
    }

    private static Origin memberOrigin(CrabRuntime runtime, String conch) {
        Origin origin = runtime.registry().origin(conch);
        if (origin == null) {
            throw new IllegalArgumentException("规则包不在本机");
        }
        return origin;
    }

    private static Map<String, Object> checkBody(Origin origin, Identities.Check check) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("origin", origin.name());
        body.put("allowed", check.allowed());
        body.put("problem", check.problem());
        ArrayList<Map<String, Object>> peers = new ArrayList<>();
        for (Identities.Peer peer : check.peers()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("origin", peer.member().origin().name());
            row.put("conch", peer.member().conch());
            row.put("account", peer.member().account());
            row.put("addresses", peer.addresses());
            row.put("credentials", peer.credentials().name());
            peers.add(row);
        }
        body.put("peers", peers);
        body.put("warnings", check.warnings());
        return body;
    }

    private static void createAccount(CrabRuntime runtime, Context ctx) throws Exception {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        String name = requiredText(object(ctx), "name");
        Account account = runtime.admin().createAccount(active.origin(), active.doc().conch(), name, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("name", account.account(), "default", account.defaultAccount()));
    }

    private static void deleteAccount(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        runtime.admin().deleteAccount(active.origin(), active.doc().conch(), ctx.pathParam("account"), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("deleted", true));
    }

    private static void defaultAccount(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        String name = ctx.pathParam("account");
        runtime.admin().setDefault(active.origin(), active.doc().conch(), name, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("name", name, "default", true));
    }

    private static void credentialNames(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        String account = ctx.pathParam("account");
        runtime.admin().requireAccount(source, doc.conch(), account);
        ArrayList<String> names = new ArrayList<>(runtime.admin().credentialNames(source, doc.conch(), account));
        names.remove(McpOAuthToken.FIELD);
        names.sort(String::compareTo);
        GatewayResponses.writeData(ctx, Map.of("fields", names));
    }

    private static void writeCredentials(CrabRuntime runtime, Context ctx) throws Exception {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        String account = ctx.pathParam("account");
        runtime.admin().requireAccount(source, doc.conch(), account);
        Map<String, String> fields = stringMap(object(ctx));
        if (fields.isEmpty()) {
            List<String> required = DeclaredSettings.missingCredentials(doc, Set.of());
            if (required.isEmpty()) {
                throw new RequestOnlyException(400, ErrorCode.INVALID_INPUT, "没有要保存的凭证字段。");
            }
            throw new RequestOnlyException(400, ErrorCode.INVALID_INPUT,
                    CredentialMessages.missing(account, required, doc.credentials()));
        }
        if (runtime.admin().credentialsUnreadable(source, doc.conch(), account)) {
            ArrayList<String> pending = new ArrayList<>();
            for (String name : new TreeSet<>(runtime.admin().credentialNames(source, doc.conch(), account))) {
                if (McpOAuthToken.FIELD.equals(name)) {
                    continue;
                }
                String value = fields.get(name);
                if (value == null || value.isEmpty()) {
                    pending.add(name);
                }
            }
            if (!pending.isEmpty()) {
                throw new IllegalArgumentException(CredentialDecryptException.MESSAGE + ": " + String.join(", ", pending));
            }
        }
        LinkedHashSet<String> present = new LinkedHashSet<>(runtime.admin().credentialNames(source, doc.conch(), account));
        for (Map.Entry<String, String> entry : fields.entrySet()) {
            if (entry.getValue().isEmpty()) {
                present.remove(entry.getKey());
            } else {
                present.add(entry.getKey());
            }
        }
        List<String> missing = DeclaredSettings.missingCredentials(doc, present);
        if (!missing.isEmpty()) {
            throw new RequestOnlyException(400, ErrorCode.INVALID_INPUT,
                    CredentialMessages.missing(account, missing, doc.credentials()));
        }
        runtime.admin().writeCredentials(source, doc, account, fields, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("updated", true));
    }

    /** 测试登录在停用包上不能跑：不是「不存在」，要说清楚停用和下一步。 */
    static final String TEST_LOGIN_DISABLED = "规则包已停用，暂时不能测试登录。更新到能通过校验的版本后再试。";
    static final String TEST_LOGIN_DISABLED_LOCAL = "规则包已停用，暂时不能测试登录。改好规则重新导入后再试。";

    private static void testLogin(CrabRuntime runtime, Context ctx) {
        String name = ctx.pathParam("conch");
        ConchRegistry.Active live = runtime.registry().installed(name).orElse(null);
        if (live == null && runtime.ruleDisabled(name)) {
            GatewayResponses.writeRequestError(ctx, 409, ErrorCode.CONCH_DISABLED,
                    runtime.localRuleDisabled(name) ? TEST_LOGIN_DISABLED_LOCAL : TEST_LOGIN_DISABLED);
            return;
        }
        ConchRegistry.Active active = live != null ? live : requireActiveConch(runtime, ctx);
        ExecutionResult result = runtime.admin().testLogin(
                active.origin(), active.doc(), ctx.pathParam("account"), GatewayResponses.trace(ctx), Actors.CONSOLE);
        writeLoginResult(runtime, ctx, result);
    }

    static final String HEALTH_CHECK_DISABLED = "规则包已停用，暂时不能运行健康检查。更新到能通过校验的版本后再试。";
    static final String HEALTH_CHECK_DISABLED_LOCAL = "规则包已停用，暂时不能运行健康检查。改好规则重新导入后再试。";

    private static void healthCheck(CrabRuntime runtime, Context ctx) {
        String name = ctx.pathParam("conch");
        ConchRegistry.Active live = runtime.registry().installed(name).orElse(null);
        if (live == null && runtime.ruleDisabled(name)) {
            GatewayResponses.writeRequestError(ctx, 409, ErrorCode.CONCH_DISABLED,
                    runtime.localRuleDisabled(name) ? HEALTH_CHECK_DISABLED_LOCAL : HEALTH_CHECK_DISABLED);
            return;
        }
        ConchRegistry.Active active = live != null ? live : requireActiveConch(runtime, ctx);
        dev.hermit.crab.runtime.HealthCheckResult result =
                runtime.runHealthCheck(active.origin(), active.doc(), ctx.pathParam("account"));
        GatewayResponses.writeData(ctx, result);
    }

    private static void loginInput(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        PendingLogins.View view = runtime.admin().loginInput(active.origin(), active.doc().conch(), ctx.pathParam("account"));
        if (view == null) {
            GatewayResponses.writeRequestError(ctx, 404, ErrorCode.NOT_FOUND, LoginInputMessages.NONE);
            return;
        }
        GatewayResponses.writeData(ctx, loginInputView(view));
    }

    private static void loginInputImage(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        String account = ctx.pathParam("account");
        PendingLogins.Image image = runtime.admin().loginInputImage(source, doc.conch(), account);
        if (image == null) {
            PendingLogins.View view = runtime.admin().loginInput(source, doc.conch(), account);
            GatewayResponses.writeRequestError(
                    ctx,
                    404,
                    ErrorCode.NOT_FOUND,
                    view == null ? LoginInputMessages.NONE : LoginInputMessages.NO_IMAGE);
            return;
        }
        ctx.header("X-Content-Type-Options", "nosniff");
        GatewayResponses.writeBytes(ctx, 200, image.mediaType(), "no-store", image.bytes());
    }

    private static void submitLoginInput(CrabRuntime runtime, Context ctx) throws Exception {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        JsonNode body = object(ctx);
        JsonNode node = body.get("value");
        if (node == null || !node.isTextual()) {
            GatewayResponses.writeRequestError(ctx, 400, ErrorCode.INVALID_INPUT, LoginInputMessages.NOT_STRING);
            return;
        }
        ExecutionResult result = runtime.admin().submitLoginInput(
                active.origin(), active.doc(), ctx.pathParam("account"), GatewayResponses.trace(ctx), node.textValue());
        writeLoginResult(runtime, ctx, result);
    }

    private static void resendLoginInput(CrabRuntime runtime, Context ctx) throws Exception {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        object(ctx);
        ExecutionResult result = runtime.admin().resendLoginInput(
                source, doc, ctx.pathParam("account"), GatewayResponses.trace(ctx));
        if (!result.success()) {
            writeLoginResult(runtime, ctx, result);
            return;
        }
        PendingLogins.View view = runtime.admin().loginInput(source, doc.conch(), ctx.pathParam("account"));
        if (view == null) {
            GatewayResponses.writeData(ctx, Map.of("ok", true));
            return;
        }
        GatewayResponses.writeData(ctx, loginInputView(view));
    }

    private static void abandonLoginInput(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        runtime.admin().abandonLoginInput(active.origin(), active.doc().conch(), ctx.pathParam("account"));
        GatewayResponses.writeData(ctx, Map.of("abandoned", true));
    }

    private static void writeLoginResult(CrabRuntime runtime, Context ctx, ExecutionResult result) {
        String traceId = result.traceId();
        boolean traced = traceId != null && !traceId.isBlank() && runtime.devTraces().find(traceId).isPresent();
        if (result.success()) {
            Object raw = result.data() == null ? Map.of("ok", true) : result.data();
            if (traced && raw instanceof Map<?, ?> map) {
                LinkedHashMap<Object, Object> enriched = new LinkedHashMap<>(map);
                enriched.put("traceId", traceId);
                GatewayResponses.writeData(ctx, enriched);
                return;
            }
            GatewayResponses.writeData(ctx, raw);
            return;
        }
        ErrorCode code = result.error() == null ? ErrorCode.INTERNAL : result.error().code();
        String message = result.error() == null ? "internal error" : result.error().message();
        if (traced) {
            GatewayResponses.writeTracedError(ctx, StatusCodes.of(code), code, message == null ? "" : message);
            return;
        }
        GatewayResponses.writeRequestError(ctx, StatusCodes.of(code), code, message == null ? "" : message);
    }

    private static Map<String, Object> loginInputView(PendingLogins.View view) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("kind", view.kind());
        body.put("label", view.label());
        body.put("hint", view.hint());
        body.put("expiresAt", DateTimeFormatter.ISO_INSTANT.format(view.expiresAt()));
        body.put("hasImage", view.hasImage());
        body.put("canResend", view.canResend());
        body.put("resendAfter", view.resendAfterSeconds());
        return body;
    }

    private static void oauthStart(CrabRuntime runtime, Context ctx) {
        runtime.requireUnlocked();
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        McpOAuth.Start start = runtime.oauth().start(
                active.origin(),
                active.doc(),
                ctx.pathParam("account"),
                redirectUri(ctx),
                System.nanoTime() + McpOAuth.START_BUDGET_NANOS);
        if (!start.ok()) {
            GatewayResponses.writeError(ctx, StatusCodes.of(start.code()), start.code(), start.message());
            return;
        }
        GatewayResponses.writeData(ctx, Map.of("authorizationUrl", start.authorizationUrl()));
    }

    private static void oauthDisconnect(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        McpOAuth.Outcome outcome = runtime.oauth().disconnect(
                active.origin(), active.doc(), ctx.pathParam("account"));
        if (!outcome.ok()) {
            GatewayResponses.writeError(ctx, StatusCodes.of(outcome.code()), outcome.code(), outcome.message());
            return;
        }
        LinkedHashMap<String, Object> oauth = new LinkedHashMap<>();
        oauth.put("connected", false);
        oauth.put("expiresAt", null);
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("oauth", oauth);
        GatewayResponses.writeData(ctx, body);
    }

    private static void oauthCallback(CrabRuntime runtime, Context ctx) {
        McpOAuth.Callback callback;
        int status = 400;
        try {
            runtime.requireUnlocked();
            callback = runtime.oauth().callback(ctx.queryParam("code"), ctx.queryParam("state"), ctx.queryParam("error"));
            status = callback.connected() ? 200 : 400;
        } catch (dev.hermit.crab.runtime.ClientLockedException ex) {
            callback = McpOAuth.Callback.fail(ex.getMessage());
            status = ex.status();
        } catch (RuntimeException ex) {
            callback = McpOAuth.Callback.fail(McpOAuth.CALLBACK_FAILED);
        }
        ctx.header("Referrer-Policy", "no-referrer");
        ctx.header("X-Content-Type-Options", "nosniff");
        GatewayResponses.writeBytes(
                ctx,
                status,
                "text/html; charset=utf-8",
                "no-store",
                McpOAuth.page(callback));
    }

    private static Object oauthStatus(CrabRuntime runtime, Origin source, ConchDoc doc, String account) {
        McpOAuth.Status status = runtime.oauth().status(source, doc, account);
        if (!status.applicable()) {
            return null;
        }
        LinkedHashMap<String, Object> oauth = new LinkedHashMap<>();
        oauth.put("connected", status.connected());
        oauth.put("expiresAt", status.expiresAt() == null
                ? null
                : DateTimeFormatter.ISO_INSTANT.format(status.expiresAt()));
        return oauth;
    }

    private static String redirectUri(Context ctx) {
        String host = ctx.req().getLocalAddr();
        int port = ctx.req().getLocalPort();
        if (host == null || !Loopback.address(host)) {
            host = "127.0.0.1";
        } else if ("::1".equals(host) || "0:0:0:0:0:0:0:1".equals(host)) {
            host = "[::1]";
        } else if ("::ffff:127.0.0.1".equalsIgnoreCase(host)) {
            host = "127.0.0.1";
        }
        return "http://" + host + ":" + port + "/console/oauth/callback";
    }

    private static void config(CrabRuntime runtime, Context ctx) {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        ConchDoc doc = active.doc();
        Origin source = active.origin();
        Map<String, String> stored = runtime.admin().storedConfig(source, doc.conch());
        List<String> missing = DeclaredSettings.missingConfig(doc, stored);
        LinkedHashMap<String, Object> fields = new LinkedHashMap<>();
        for (Map.Entry<String, ConfigField> entry : doc.config().entrySet()) {
            ConfigField field = entry.getValue();
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("type", text(field.type()));
            row.put("label", text(field.label()));
            row.put("required", field.required());
            row.put("description", text(field.description()));
            row.put("options", field.options());
            row.put("value", stored.get(entry.getKey()));
            row.put("defaultValue", field.defaultValue());
            row.put("missing", missing.contains(entry.getKey()));
            fields.put(entry.getKey(), row);
        }
        GatewayResponses.writeData(ctx, Map.of("fields", fields));
    }

    private static void writeConfig(CrabRuntime runtime, Context ctx) throws Exception {
        ConchRegistry.Active active = requireActiveConch(runtime, ctx);
        // 先全部校验再一次写入：后面某项不合法时，前面的项也不生效。
        runtime.admin().putConfigs(active.origin(), active.doc(), stringMap(object(ctx)), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of(
                "updated", true,
                "sameSite", runtime.sameSite(active.doc().conch()),
                "sameAuth", runtime.sameAuth(active.doc().conch())));
    }

    private static void toggleConch(CrabRuntime runtime, Context ctx, boolean disabled) {
        String conch = ctx.pathParam("conch");
        runtime.setConchDisabled(conch, disabled, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of(
                "conch", conch,
                "switchedOff", runtime.conchSwitchedOff(conch),
                "sameSite", runtime.sameSite(conch),
                "sameAuth", runtime.sameAuth(conch)));
    }

    private static final Set<String> SOURCE_FIELDS = Set.of("source", "copy");

    private static void switchSource(CrabRuntime runtime, Context ctx) throws Exception {
        String conch = ctx.pathParam("conch");
        JsonNode body = object(ctx);
        rejectUnknownFields(body, SOURCE_FIELDS);
        String source = requiredText(body, "source");
        Origin origin;
        if ("LOCAL".equals(source)) {
            origin = Origin.LOCAL;
        } else if ("REEF".equals(source)) {
            origin = Origin.OFFICIAL;
        } else {
            throw new IllegalArgumentException("source must be LOCAL or REEF");
        }
        boolean copy = bool(body, "copy", false);
        if (copy && origin == Origin.LOCAL && apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能将正式包的凭证复制到本地规则包，请在 Crab 控制台操作。");
        }
        CrabRuntime.SourceSwitch done = runtime.switchSource(conch, origin, copy, Actors.CONSOLE);
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("conch", conch);
        data.put("source", source(runtime, conch));
        data.put("copied", done.copied());
        data.put("copiedAccounts", done.accounts());
        data.put("copiedConfigKeys", done.configKeys());
        data.put("sameSite", runtime.sameSite(conch));
        data.put("sameAuth", runtime.sameAuth(conch));
        GatewayResponses.writeData(ctx, data);
    }

    /** 同名的两份各自的版本；本机没有那一份时为 null。两个都有值时详情页可以切换来源。 */
    private static void putSources(CrabRuntime runtime, String conch, Map<String, Object> row) {
        row.put("localVersion", runtime.registry().find(conch, Origin.LOCAL)
                .map(doc -> doc.version().toString()).orElse(null));
        row.put("reefVersion", runtime.registry().find(conch, Origin.OFFICIAL)
                .map(doc -> doc.version().toString()).orElse(null));
    }

    private static void toggle(CrabRuntime runtime, Context ctx, boolean disabled) {
        String conch = ctx.pathParam("conch");
        String action = ctx.pathParam("action");
        runtime.setCapabilityDisabled(conch, action, disabled, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of(
                "conch", conch,
                "action", action,
                "disabled", runtime.capabilityDisabled(conch, action)));
    }

    private static void toggleGroup(CrabRuntime runtime, Context ctx, boolean disabled) throws Exception {
        String conch = ctx.pathParam("conch");
        JsonNode body = object(ctx);
        rejectUnknownFields(body, Set.of("group"));
        String group = requiredText(body, "group");
        List<String> affected = runtime.setGroupDisabled(conch, group, disabled, Actors.CONSOLE);
        ArrayList<Map<String, Object>> states = new ArrayList<>(affected.size());
        for (String action : affected) {
            states.add(Map.of(
                    "action", action,
                    "disabled", runtime.capabilityDisabled(conch, action)));
        }
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("conch", conch);
        data.put("group", group);
        data.put("disabled", disabled);
        data.put("actions", states);
        GatewayResponses.writeData(ctx, data);
    }

    private static void apiKeys(CrabRuntime runtime, Context ctx) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (ApiKeySummary key : runtime.admin().listApiKeys()) {
            rows.add(summary(key));
        }
        GatewayResponses.writeData(ctx, Map.of("apiKeys", rows));
    }

    private static final Set<String> API_KEY_FIELDS = Set.of("name", "readOnly", "all", "conches", "groups", "actions", "devTools");

    private static void createApiKey(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        rejectUnknownFields(body, API_KEY_FIELDS);
        String name = requiredText(body, "name");
        boolean readOnly = bool(body, "readOnly", false);
        boolean all = bool(body, "all", false);
        Set<String> conches = stringSet(body.get("conches"));
        Set<String> groups = stringSet(body.get("groups"));
        Set<String> actions = stringSet(body.get("actions"));
        CreatedApiKey created = runtime.admin().createApiKey(
                name, ApiKeyScope.explicit(all, conches, groups, actions, readOnly, bool(body, "devTools", false)), Actors.CONSOLE);
        LinkedHashMap<String, Object> data = new LinkedHashMap<>();
        data.put("id", created.id());
        data.put("name", created.name());
        data.put("prefix", created.prefix());
        data.put("plaintext", created.plaintext());
        data.put("scope", scope(created.scope()));
        data.put("createdAt", created.createdAt());
        GatewayResponses.writeData(ctx, data);
    }

    private static void updateApiKey(CrabRuntime runtime, Context ctx) throws Exception {
        if (apiKeyPresented(ctx)) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "API Key 不能修改权限范围，请在 Crab 控制台操作。");
            return;
        }
        JsonNode body = object(ctx);
        rejectUnknownFields(body, API_KEY_FIELDS);
        String name = requiredText(body, "name");
        boolean readOnly = bool(body, "readOnly", false);
        boolean all = bool(body, "all", false);
        Set<String> conches = stringSet(body.get("conches"));
        Set<String> groups = stringSet(body.get("groups"));
        Set<String> actions = stringSet(body.get("actions"));
        ApiKeyScope scope = ApiKeyScope.explicit(all, conches, groups, actions, readOnly, bool(body, "devTools", false));
        ApiKeySummary updated;
        try {
            updated = runtime.admin().updateApiKey(ctx.pathParam("id"), name, scope, Actors.CONSOLE);
        } catch (IllegalStateException ex) {
            if ("api key is already revoked".equals(ex.getMessage())) {
                GatewayResponses.writeError(ctx, 409, ErrorCode.CONFLICT, "已吊销的 API Key 不能修改，请创建新的 API Key。");
                return;
            }
            throw ex;
        }
        GatewayResponses.writeData(ctx, summary(updated));
    }

    private static void revokeApiKey(CrabRuntime runtime, Context ctx) {
        runtime.admin().revokeApiKey(ctx.pathParam("id"), Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("revoked", true));
    }

    private static void calls(CrabRuntime runtime, Context ctx) {
        int limit = limit(ctx);
        List<CallLogStore.CallSummary> rows = runtime.callLogs().list(
                ctx.queryParam("conch"),
                ctx.queryParam("action"),
                ctx.queryParam("channel"),
                ctx.queryParam("traceId"),
                limit);
        ArrayList<Map<String, Object>> calls = new ArrayList<>();
        for (CallLogStore.CallSummary row : rows) {
            calls.add(summary(row));
        }
        GatewayResponses.writeData(ctx, Map.of("calls", calls));
    }

    private static void call(CrabRuntime runtime, Context ctx) {
        String traceId = ctx.pathParam("traceId");
        CallLogStore.CallDetail detail = runtime.callLogs().findByTraceId(traceId).orElse(null);
        if (detail == null) {
            DevTraceStore.Trace trace = runtime.devTraces().find(traceId).orElse(null);
            if (trace == null) {
                GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "没有这条调用记录：编号不存在，或执行前就被拒绝（请求编号查不到记录）。");
                return;
            }
            Map<String, Object> parsed = parseDevTrace(trace);
            if (parsed == null) {
                GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "没有这条调用记录：编号不存在，或执行前就被拒绝（请求编号查不到记录）。");
                return;
            }
            GatewayResponses.writeData(ctx, devTraceOnlyDetail(runtime, trace, parsed));
            return;
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>(summary(detail.call()));
        ArrayList<Map<String, Object>> steps = new ArrayList<>();
        for (CallLogStore.StepRow step : detail.steps()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("index", step.index());
            row.put("type", step.type());
            row.put("durationMs", step.durationMs());
            row.put("method", step.method());
            row.put("path", step.path());
            row.put("status", step.status());
            row.put("extractCount", step.extractCount());
            steps.add(row);
        }
        body.put("steps", steps);
        body.put("devTrace", devTrace(runtime, detail.call().traceId()));
        GatewayResponses.writeData(ctx, body);
    }

    private static void callIssuePreview(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "API Key 不能访问故障上报预览，请在 Crab 控制台操作。");
            return;
        }
        String traceId = ctx.pathParam("traceId");
        CrabRuntime.IssueReportPreview preview = runtime.previewIssueReport(traceId).orElse(null);
        if (preview == null) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "没有这条调用记录：编号不存在，或执行前就被拒绝（请求编号查不到记录）。");
            return;
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("canReport", preview.canReport());
        out.put("reason", preview.reason());
        out.put("alreadyReported", preview.alreadyReported());
        out.put("reportedIssueId", preview.reportedIssueId());
        if (preview.payload() != null) {
            ConchSync.IssueReportPayload p = preview.payload();
            LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
            payload.put("traceId", p.traceId());
            payload.put("conch", p.conch());
            payload.put("conchVersion", p.conchVersion());
            payload.put("action", p.action());
            payload.put("crabVersion", p.crabVersion());
            payload.put("errorCode", p.errorCode());
            payload.put("errorMessage", p.errorMessage());
            payload.put("stepIndex", p.stepIndex());
            payload.put("stepType", p.stepType());
            ArrayList<Map<String, Object>> steps = new ArrayList<>();
            for (ConchSync.IssueReportStep step : p.steps()) {
                LinkedHashMap<String, Object> row = new LinkedHashMap<>();
                row.put("index", step.index());
                row.put("type", step.type());
                row.put("durationMillis", step.durationMillis());
                row.put("method", step.method());
                row.put("path", step.path());
                row.put("status", step.status());
                row.put("extractCount", step.extractCount());
                steps.add(row);
            }
            payload.put("steps", steps);
            payload.put("occurredAt", p.occurredAt().toString());
            out.put("payload", payload);
        } else {
            out.put("payload", null);
        }
        GatewayResponses.writeData(ctx, out);
    }

    private static void reportCallIssue(CrabRuntime runtime, Context ctx) throws Exception {
        if (apiKeyPresented(ctx)) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "API Key 不能向 Reef 上报故障报告，请在 Crab 控制台操作。");
            return;
        }
        String traceId = ctx.pathParam("traceId");
        String userNote = null;
        byte[] rawBody = RequestBodies.read(ctx.req());
        if (rawBody != null && rawBody.length > 0) {
            JsonNode body = ApiJson.tree(rawBody);
            if (body != null && !body.isNull()) {
                if (!body.isObject()) {
                    throw new IllegalArgumentException("请求体必须是 JSON 对象");
                }
                rejectUnknownFields(body, Set.of("userNote"));
                JsonNode noteNode = body.get("userNote");
                if (noteNode != null && !noteNode.isNull()) {
                    if (!noteNode.isTextual()) {
                        throw new IllegalArgumentException("userNote 必须是字符串");
                    }
                    String trimmed = noteNode.asText().trim();
                    if (!trimmed.isEmpty()) {
                        userNote = trimmed;
                    }
                }
            }
        }
        try {
            ConchSync.SubmittedIssueReport submitted = runtime.submitIssueReportToReef(traceId, userNote, Actors.CONSOLE);
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("id", submitted.id());
            out.put("conch", submitted.conch());
            out.put("conchVersion", submitted.conchVersion());
            out.put("action", submitted.action());
            out.put("traceId", submitted.traceId());
            out.put("status", submitted.status());
            out.put("createdAt", submitted.createdAt());
            GatewayResponses.writeData(ctx, out);
        } catch (java.util.NoSuchElementException ex) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "没有这条调用记录：编号不存在，或执行前就被拒绝（请求编号查不到记录）。");
        } catch (ConchSync.SubmissionRejectedException ex) {
            ErrorCode mapped = switch (ex.httpStatus()) {
                case 401 -> ErrorCode.AUTH_FAILED;
                case 403 -> ErrorCode.FORBIDDEN;
                case 404 -> ErrorCode.NOT_FOUND;
                case 409, 429 -> ErrorCode.CONFLICT;
                case 400, 422 -> ErrorCode.INVALID_INPUT;
                default -> ErrorCode.UPSTREAM_ERROR;
            };
            int status = ex.httpStatus() >= 400 && ex.httpStatus() < 600 ? ex.httpStatus() : StatusCodes.of(mapped);
            GatewayResponses.writeError(ctx, status, mapped, ex.getMessage());
        } catch (dev.hermit.crab.sync.SyncException ex) {
            GatewayResponses.writeError(ctx, StatusCodes.of(ErrorCode.NOT_CONFIGURED), ErrorCode.NOT_CONFIGURED, ex.getMessage());
        }
    }

    private static Map<String, Object> parseDevTrace(DevTraceStore.Trace trace) {
        if (trace == null || trace.body() == null) {
            return null;
        }
        try {
            return ApiJson.objectMap(trace.body().getBytes(StandardCharsets.UTF_8));
        } catch (RuntimeException ex) {
            return null;
        }
    }

    private static Map<String, Object> devTraceOnlyDetail(
            CrabRuntime runtime,
            DevTraceStore.Trace trace,
            Map<String, Object> devTrace
    ) {
        String version = runtime.registry().find(trace.conch(), trace.origin())
                .map(doc -> doc.version().toString())
                .orElse("");
        long durationMs = 0L;
        Boolean inferredSuccess = null;
        String errorCode = null;
        String firstError = null;
        Object rawSession = devTrace.get("session");
        if (rawSession instanceof Map<?, ?> session && session.get("loginOk") instanceof Boolean loginOk) {
            inferredSuccess = loginOk;
        }
        Object rawSteps = devTrace.get("steps");
        if (rawSteps instanceof List<?> steps) {
            for (Object item : steps) {
                if (item instanceof Map<?, ?> step) {
                    if (step.get("durationMs") instanceof Number num) {
                        durationMs += Math.max(0L, num.longValue());
                    }
                    if (Boolean.FALSE.equals(step.get("passed")) || Boolean.TRUE.equals(step.get("timedOut"))
                            || step.get("transport") != null) {
                        inferredSuccess = false;
                    }
                    if (firstError == null && step.get("error") instanceof String err && !err.isBlank()) {
                        firstError = err;
                        inferredSuccess = false;
                    }
                }
            }
        }
        Object rawExchanges = devTrace.get("exchanges");
        if (rawExchanges instanceof List<?> exchanges) {
            for (Object item : exchanges) {
                if (item instanceof Map<?, ?> exchange) {
                    if (exchange.get("durationMs") instanceof Number num) {
                        durationMs += Math.max(0L, num.longValue());
                    }
                    if (exchange.get("error") != null) {
                        inferredSuccess = false;
                    }
                }
            }
        }
        if (devTrace.get("lockWaitMs") instanceof Number lockWait && lockWait.longValue() > 0L) {
            durationMs += lockWait.longValue();
        }
        Object rawOutcome = devTrace.get("outcome");
        if (rawOutcome instanceof Map<?, ?> outcome) {
            if (outcome.get("ok") instanceof Boolean ok) {
                inferredSuccess = ok;
            }
            if (outcome.get("errorCode") instanceof String code && !code.isBlank()) {
                errorCode = code;
                inferredSuccess = false;
            }
            if (outcome.get("durationMs") instanceof Number totalDur && totalDur.longValue() >= 0L) {
                durationMs = totalDur.longValue();
            }
            if (Boolean.TRUE.equals(outcome.get("timedOut"))) {
                inferredSuccess = false;
                if (errorCode == null) {
                    errorCode = ErrorCode.TIMEOUT.name();
                }
            }
        }
        Object rawTimeout = devTrace.get("timeout");
        if (rawTimeout instanceof Map<?, ?> timeout) {
            inferredSuccess = false;
            if (errorCode == null) {
                errorCode = ErrorCode.TIMEOUT.name();
            }
            if (firstError == null) {
                firstError = "account_lock".equals(timeout.get("reason")) ? "等待账号锁超时" : "执行超时";
            }
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", trace.traceId());
        body.put("at", trace.createdAt() == null ? null : trace.createdAt().toString());
        body.put("origin", trace.origin().name());
        body.put("conch", trace.conch());
        body.put("action", trace.action());
        body.put("account", trace.account() == null || trace.account().isBlank() ? null : trace.account());
        body.put("conchVersion", version);
        body.put("success", inferredSuccess == null || inferredSuccess);
        body.put("errorCode", errorCode);
        body.put("errorMessage", firstError);
        body.put("durationMs", durationMs);
        body.put("apiKeyId", null);
        body.put("source", CallLogStore.sourceOf(trace.origin()));
        body.put("channel", "CONSOLE");
        body.put("steps", List.of());
        body.put("devTrace", devTrace);
        return body;
    }

    private static void refreshLocalMcp(CrabRuntime runtime, Context ctx) {
        String account = ctx.queryParam("account");
        Optional<String> selected = account == null || account.isBlank() ? Optional.empty() : Optional.of(account);
        McpRefresh.Outcome outcome = runtime.refreshLocalMcp(
                ctx.pathParam("conch"), selected, Actors.CONSOLE, GatewayResponses.trace(ctx));
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("version", outcome.version());
        body.put("added", outcome.added());
        body.put("removed", outcome.removed());
        body.put("changed", outcome.changed());
        body.put("traceId", outcome.traceId());
        GatewayResponses.writeData(ctx, body);
    }

    private static void runLocal(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.requireUnlocked();
        JsonNode body = object(ctx);
        rejectUnknownFields(body, Set.of("account", "input"));
        Optional<String> account = optionalAccount(body.get("account"));
        Map<String, Object> input = inputObject(body.get("input"));
        try {
            ExecutionResult result = runtime.trialLocal(
                    ctx.pathParam("conch"),
                    ctx.pathParam("action"),
                    account,
                    input,
                    GatewayResponses.trace(ctx));
            if (result.success()) {
                GatewayResponses.writeData(ctx, result.data());
                return;
            }
            ErrorCode code = result.error() == null ? ErrorCode.INTERNAL : result.error().code();
            String message = result.error() == null ? "内部错误" : result.error().message();
            GatewayResponses.writeTracedError(ctx, StatusCodes.of(code), code, message);
        } catch (TrialRejected ex) {
            if (!ex.requestOnly()) {
                runtime.noteRejectedTrial(GatewayResponses.trace(ctx));
            }
            GatewayResponses.writeRequestError(ctx, ex.status(), ex.code(), ex.getMessage());
        }
    }

    private static Object devTrace(CrabRuntime runtime, String traceId) {
        return runtime.devTraces().find(traceId).map(trace -> {
            try {
                return ApiJson.objectMap(trace.body().getBytes(StandardCharsets.UTF_8));
            } catch (RuntimeException ex) {
                return null;
            }
        }).orElse(null);
    }

    private static Optional<String> optionalAccount(JsonNode node) {
        if (node == null || node.isNull()) {
            return Optional.empty();
        }
        if (!node.isTextual()) {
            throw new RequestOnlyException(400, ErrorCode.INVALID_INPUT, CrabRuntime.TRIAL_ACCOUNT_INVALID);
        }
        String name = node.textValue();
        if (name.isBlank()) {
            throw new RequestOnlyException(400, ErrorCode.INVALID_INPUT, CrabRuntime.TRIAL_ACCOUNT_INVALID);
        }
        return Optional.of(name);
    }

    private static Map<String, Object> inputObject(JsonNode node) {
        if (node == null || node.isNull()) {
            return Map.of();
        }
        if (!node.isObject()) {
            throw new IllegalArgumentException("input must be an object");
        }
        return ApiJson.objectMap(ApiJson.bytes(node.toString()));
    }

    private static void audit(CrabRuntime runtime, Context ctx) {
        AuditLog.Page page = runtime.configAudit(
                ctx.queryParam("conch"),
                ctx.queryParam("account"),
                pageNumber(ctx),
                auditLimit(ctx));
        ArrayList<Map<String, Object>> entries = new ArrayList<>();
        for (AuditLog.Entry entry : page.entries()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("id", entry.id());
            row.put("at", entry.at());
            row.put("actor", entry.actor());
            row.put("action", entry.action());
            row.put("origin", entry.origin());
            row.put("conch", entry.conch());
            row.put("account", entry.account());
            row.put("fields", entry.fields());
            entries.add(row);
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("entries", entries);
        body.put("page", page.page());
        body.put("limit", page.limit());
        body.put("total", page.total());
        GatewayResponses.writeData(ctx, body);
    }

    private static void session(CrabRuntime runtime, Context ctx) {
        boolean required = runtime.consolePassword().isSet();
        boolean authenticated = !required || runtime.consoleSessions().valid(ctx.cookie(ConsoleSessions.COOKIE));
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("required", required);
        body.put("authenticated", authenticated);
        if (authenticated) {
            body.put("passwordUpdatedAt", runtime.consolePassword().updatedAt().map(Instant::toString).orElse(null));
            body.put("envPasswordConfigured", runtime.consolePasswordEnvPresent());
        }
        GatewayResponses.writeData(ctx, body);
    }

    private static void login(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        rejectUnknownFields(body, Set.of("password"));
        String password = textual(body, "password");
        switch (runtime.consolePassword().verify(password)) {
            case UNSET -> GatewayResponses.writeError(ctx, 409, ErrorCode.NOT_CONFIGURED, ConsolePassword.UNSET_MESSAGE);
            case REJECTED -> {
                runtime.recordConsoleLogin(false);
                GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, ConsolePassword.FAILURE_MESSAGE);
            }
            case ACCEPTED -> {
                runtime.recordConsoleLogin(true);
                ctx.header("Set-Cookie", ConsoleSessions.setCookie(runtime.consoleSessions().issue()));
                GatewayResponses.writeData(ctx, Map.of("ok", true));
            }
        }
    }

    private static void logout(CrabRuntime runtime, Context ctx) {
        runtime.consoleSessions().clear();
        ctx.header("Set-Cookie", ConsoleSessions.COOKIE
                + "=; Max-Age=0; Path=/console; HttpOnly; SameSite=Strict");
        GatewayResponses.writeData(ctx, Map.of("ok", true));
    }

    private static void changePassword(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        rejectUnknownFields(body, Set.of("current", "next"));
        String next = textual(body, "next");
        if (next.length() < ConsolePassword.MIN_LENGTH || next.length() > ConsolePassword.MAX_LENGTH) {
            throw new IllegalArgumentException(ConsolePassword.LENGTH_MESSAGE);
        }
        JsonNode currentNode = body.get("current");
        String current;
        if (currentNode == null || currentNode.isNull()) {
            current = null;
        } else if (currentNode.isTextual()) {
            current = currentNode.textValue();
        } else {
            throw new IllegalArgumentException("current must be a string");
        }
        CrabRuntime.PasswordSaveOutcome outcome = runtime.saveConsolePassword(current, next, Actors.CONSOLE);
        switch (outcome.status()) {
            case WRONG_CURRENT ->
                    GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, ConsolePassword.FAILURE_MESSAGE);
            case SET -> {
                ctx.header("Set-Cookie", ConsoleSessions.setCookie(outcome.sessionToken()));
                LinkedHashMap<String, Object> data = new LinkedHashMap<>();
                data.put("ok", true);
                data.put("mode", "set");
                data.put("authenticated", true);
                data.put("passwordUpdatedAt", runtime.consolePassword().updatedAt().map(Instant::toString).orElse(null));
                data.put("envPasswordConfigured", runtime.consolePasswordEnvPresent());
                GatewayResponses.writeData(ctx, data);
            }
            case CHANGED -> {
                LinkedHashMap<String, Object> data = new LinkedHashMap<>();
                data.put("ok", true);
                data.put("mode", "changed");
                data.put("authenticated", false);
                GatewayResponses.writeData(ctx, data);
            }
        }
    }

    private static void clearPassword(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        rejectUnknownFields(body, Set.of("current"));
        String current = textual(body, "current");
        switch (runtime.clearConsolePassword(current, Actors.CONSOLE)) {
            case UNSET -> GatewayResponses.writeError(ctx, 409, ErrorCode.NOT_CONFIGURED, ConsolePassword.UNSET_MESSAGE);
            case WRONG_CURRENT ->
                    GatewayResponses.writeError(ctx, 401, ErrorCode.AUTH_FAILED, ConsolePassword.FAILURE_MESSAGE);
            case CLEARED -> {
                ctx.header("Set-Cookie", ConsoleSessions.COOKIE
                        + "=; Max-Age=0; Path=/console; HttpOnly; SameSite=Strict");
                LinkedHashMap<String, Object> data = new LinkedHashMap<>();
                data.put("ok", true);
                data.put("envPasswordConfigured", runtime.consolePasswordEnvPresent());
                GatewayResponses.writeData(ctx, data);
            }
        }
    }

    private static void engineSettings(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, engineSettingsView(runtime.engineSettings()));
    }

    private static void updateEngineSettings(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        rejectUnknownFields(body, Set.of("capabilityTimeoutSeconds"));
        if (!body.has("capabilityTimeoutSeconds")) {
            throw new IllegalArgumentException("capabilityTimeoutSeconds is required");
        }
        JsonNode node = body.get("capabilityTimeoutSeconds");
        Integer next;
        if (node == null || node.isNull()) {
            next = null;
        } else if (node.isIntegralNumber() && node.canConvertToInt()) {
            next = node.intValue();
        } else {
            throw new IllegalArgumentException("capabilityTimeoutSeconds 必须是整数或 null");
        }
        GatewayResponses.writeData(ctx, engineSettingsView(runtime.updateEngineSettings(next, Actors.CONSOLE)));
    }

    private static Map<String, Object> engineSettingsView(CrabRuntime.EngineSettingsView view) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("capabilityTimeoutSeconds", view.capabilityTimeoutSeconds());
        body.put("configDefaultSeconds", view.configDefaultSeconds());
        body.put("overridden", view.overridden());
        body.put("minSeconds", view.minSeconds());
        body.put("maxSeconds", view.maxSeconds());
        body.put("updatedAt", view.updatedAt() == null ? null : view.updatedAt().toString());
        return body;
    }

    private static void debug(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, debug(runtime.debug().get()));
    }

    private static void setDebug(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        if (!body.has("enabled") || !body.get("enabled").isBoolean()) {
            throw new IllegalArgumentException("enabled is required");
        }
        boolean enabled = body.get("enabled").booleanValue();
        if (enabled) {
            runtime.requireUnlocked();
        }
        GatewayResponses.writeData(ctx, debug(runtime.debug().setEnabled(enabled, Actors.CONSOLE)));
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

    private static void putUpdateFields(ConchCatalog.Entry entry, Map<String, Object> row) {
        if (entry == null) {
            row.put("updateAvailable", false);
            row.put("latestVersion", null);
            row.put("newRequiredCredentials", List.of());
            return;
        }
        row.put("updateAvailable", entry.updateAvailable());
        row.put("latestVersion", entry.latestVersion());
        row.put("newRequiredCredentials", entry.newRequiredCredentials());
    }

    private static void catalog(CrabRuntime runtime, Context ctx) {
        ConchCatalog catalog = runtime.catalog();
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (ConchCatalog.Entry entry : catalog.conches()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", entry.conch());
            row.put("version", entry.version());
            row.put("title", entry.title());
            row.put("description", entry.description());
            row.put("capabilityCount", entry.capabilityCount());
            row.put("subscribed", entry.subscribed());
            row.put("installed", entry.installed());
            row.put("installedVersion", entry.installedVersion());
            row.put("disabled", entry.disabled());
            row.put("localConflict", entry.localConflict());
            row.put("updateAvailable", entry.updateAvailable());
            row.put("latestVersion", entry.latestVersion());
            row.put("newRequiredCredentials", entry.newRequiredCredentials());
            row.put("repairRequired", entry.repairRequired());
            row.put("repairReason", entry.repairReason());
            row.put("message", entry.message());
            row.put("ruleDisabled", entry.ruleDisabled());
            row.put("driver", entry.driver());
            row.put("authUse", entry.authUse());
            row.put("otherReefConflict", entry.otherReefConflict());
            row.put("iconSha256", entry.iconSha256());
            row.put("owner", entry.owner());
            row.put("readmeSha256", entry.readmeSha256());
            if (entry.ruleDisabled()) {
                putRuleHint(runtime, entry.conch(), row);
            }
            rows.add(row);
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conches", rows);
        body.put("syncedAt", catalog.syncedAt());
        body.put("configured", catalog.configured());
        GatewayResponses.writeData(ctx, body);
    }

    private static void subscribe(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        try {
            ConchOutcome outcome = runtime.subscribe(conch, Actors.CONSOLE);
            LinkedHashMap<String, Object> body = new LinkedHashMap<>();
            body.put("conch", conch);
            body.put("subscribed", subscriptionHeld(runtime, conch, outcome));
            body.put("outcome", outcomeView(outcome));
            body.put("sameSite", runtime.sameSite(conch));
            body.put("sameAuth", runtime.sameAuth(conch));
            GatewayResponses.writeData(ctx, body);
        } catch (SyncException ex) {
            SyncError error = ex.clientError().orElse(null);
            if (error == null) {
                throw ex;
            }
            writeSyncClientError(ctx, error);
        }
    }

    private static void update(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        ConchOutcome outcome = runtime.update(conch, Actors.CONSOLE);
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", conch);
        body.put("outcome", outcomeView(outcome));
        GatewayResponses.writeData(ctx, body);
    }

    private static void rollback(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        ConchOutcome outcome = runtime.rollback(conch, Actors.CONSOLE);
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", conch);
        body.put("outcome", outcomeView(outcome));
        GatewayResponses.writeData(ctx, body);
    }

    private static void unsubscribe(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        runtime.unsubscribe(conch, Actors.CONSOLE);
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", conch);
        body.put("subscribed", false);
        GatewayResponses.writeData(ctx, body);
    }

    /**
     * {@code subscribed: true} only when the row is still there and this sync produced a result
     * for that package. A missing outcome, or {@code NOT_SUBSCRIBED}, is not a successful subscribe.
     */
    private static boolean subscriptionHeld(CrabRuntime runtime, String conch, ConchOutcome outcome) {
        if (outcome == null || outcome.kind() == OutcomeKind.NOT_SUBSCRIBED) {
            return false;
        }
        return runtime.subscribed(conch);
    }

    private static Map<String, Object> outcomeView(ConchOutcome outcome) {
        if (outcome == null) {
            return null;
        }
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("conch", outcome.conch());
        row.put("version", outcome.version());
        row.put("kind", outcome.kind() == null ? null : outcome.kind().name());
        row.put("reason", outcome.reason());
        return row;
    }

    private static void sync(CrabRuntime runtime, Context ctx) {
        try {
            Optional<SyncReport> report = runtime.syncOnce(Actors.CONSOLE);
            if (report.isEmpty()) {
                GatewayResponses.writeError(ctx, 409, ErrorCode.NOT_CONFIGURED, SubscriptionException.NOT_CONFIGURED);
                return;
            }
            GatewayResponses.writeData(ctx, syncView(runtime.conchSync().visibleStatus(report.get())));
        } catch (SyncException ex) {
            SyncError error = ex.clientError().orElse(null);
            if (error == null) {
                throw ex;
            }
            writeSyncClientError(ctx, error);
        }
    }

    /**
     * {@link StatusCodes} maps {@link ErrorCode#AUTH_FAILED} to 422 because that is an upstream
     * login failure. A rejected Reef token uses the same code and is HTTP 401.
     */
    private static void writeSyncClientError(Context ctx, SyncError error) {
        int status = error.code() == ErrorCode.AUTH_FAILED ? 401 : StatusCodes.of(error.code());
        GatewayResponses.writeError(ctx, status, error.code(), error.message());
    }

    private static void syncStatus(CrabRuntime runtime, Context ctx) {
        if (runtime.conchSync() == null) {
            GatewayResponses.writeError(ctx, 409, ErrorCode.NOT_CONFIGURED, SubscriptionException.NOT_CONFIGURED);
            return;
        }
        SyncReport report = runtime.lastSync().orElse(null);
        if (report != null) {
            report = runtime.conchSync().visibleStatus(report);
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("report", report == null ? null : syncView(report));
        body.put("latestCrab", report == null ? null : crabView(report.latestCrab().orElse(null)));
        body.put("intervalSeconds", runtime.config().syncIntervalSeconds());
        GatewayResponses.writeData(ctx, body);
    }

    private static void reef(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.reefStatus());
    }

    private static void importReef(CrabRuntime runtime, Context ctx) throws Exception {
        String mode = ctx.queryParam("mode");
        boolean keepExisting;
        if (mode == null || mode.isBlank() || "replace".equalsIgnoreCase(mode)) {
            keepExisting = false;
        } else if ("add".equalsIgnoreCase(mode)) {
            keepExisting = true;
        } else {
            throw new IllegalArgumentException("mode 只能是 replace 或 add");
        }
        String customName = ctx.queryParam("name");
        GatewayResponses.writeData(
                ctx, runtime.importBootstrap(RequestBodies.read(ctx.req()), Actors.CONSOLE, keepExisting, customName));
    }

    private static void disconnectReef(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.disconnectReef(Actors.CONSOLE));
    }

    private static void activateConfigReef(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.activateConfigReef(Actors.CONSOLE));
    }

    private static void activateReefProfile(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.activateReefProfile(ctx.pathParam("id"), Actors.CONSOLE));
    }

    private static void renameReefProfile(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        rejectUnknownFields(body, Set.of("name"));
        String name = requiredText(body, "name");
        GatewayResponses.writeData(ctx, runtime.renameReefProfile(ctx.pathParam("id"), name, Actors.CONSOLE));
    }

    private static void deleteReefProfile(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.deleteReefProfile(ctx.pathParam("id"), Actors.CONSOLE));
    }

    private static void lease(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.leaseStatusView());
    }

    private static void checkLease(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.checkLeaseNow());
    }

    private static Map<String, Object> fileSettingsView(dev.hermit.crab.files.FileStageSettings settings) {
        LinkedHashMap<String, Object> view = new LinkedHashMap<>();
        view.put("ttlSeconds", settings.ttlSeconds());
        view.put("maxFileBytes", settings.maxFileBytes());
        view.put("maxTotalBytes", settings.maxTotalBytes());
        return view;
    }

    /** 清单不带下载令牌；{@code shared} 表示控制台上传、所有 Key 可用。 */
    private static void files(CrabRuntime runtime, Context ctx) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (dev.hermit.crab.files.StagedFile file : runtime.fileStage().list()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>(file.view(null));
            row.put("createdAt", file.createdAt().toString());
            row.put("shared", file.owner() == null);
            row.put("apiKeyId", file.owner());
            rows.add(row);
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("settings", fileSettingsView(runtime.fileStage().settings()));
        body.put("usage", runtime.fileStage().usage());
        body.put("files", rows);
        GatewayResponses.writeData(ctx, body);
    }

    /** 请求体就是文件内容。控制台上传的文件所有 API Key 都能在调用里使用。 */
    private static void uploadFile(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.requireUnlocked();
        try {
            dev.hermit.crab.files.StagedFile file = runtime.fileStage().store(
                    ctx.req().getInputStream(), ctx.queryParam("name"), ctx.header("Content-Type"), null);
            GatewayResponses.writeData(ctx, file.view(null));
        } catch (dev.hermit.crab.files.FileStageException ex) {
            GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, ex.getMessage());
        }
    }

    /** 仅限控制台回环会话按 fileId 流式下载暂存区文件，拒绝 API Key 借道读取其他 Key 的文件。 */
    private static void downloadFile(CrabRuntime runtime, Context ctx) throws java.io.IOException {
        runtime.requireUnlocked();
        if (apiKeyPresented(ctx)) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "API Key 不能通过控制台下载暂存区文件，请使用下载链接或到 Crab 控制台操作。");
            return;
        }
        java.util.Optional<dev.hermit.crab.files.StagedFile> found = runtime.fileStage().byId(ctx.pathParam("fileId"));
        if (found.isEmpty()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "文件不存在或已过期");
            return;
        }
        CrabHttpServer.writeFile(ctx, runtime.fileStage(), found.get());
    }

    private static void deleteFile(CrabRuntime runtime, Context ctx) {
        if (!runtime.fileStage().delete(ctx.pathParam("fileId"))) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "文件不存在或已过期");
            return;
        }
        GatewayResponses.writeData(ctx, Map.of("deleted", true));
    }

    private static void updateFileSettings(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = ApiJson.tree(RequestBodies.read(ctx.req()));
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("invalid file settings");
        }
        rejectUnknownFields(body, Set.of("ttlSeconds", "maxFileBytes", "maxTotalBytes"));
        JsonNode ttl = body.get("ttlSeconds");
        JsonNode maxFile = body.get("maxFileBytes");
        JsonNode maxTotal = body.get("maxTotalBytes");
        if (ttl == null || !ttl.isIntegralNumber() || !ttl.canConvertToInt()
                || maxFile == null || !maxFile.isIntegralNumber() || !maxFile.canConvertToLong()
                || maxTotal == null || !maxTotal.isIntegralNumber() || !maxTotal.canConvertToLong()) {
            throw new IllegalArgumentException("ttlSeconds, maxFileBytes and maxTotalBytes are required");
        }
        dev.hermit.crab.files.FileStageSettings settings;
        try {
            settings = new dev.hermit.crab.files.FileStageSettings(ttl.asInt(), maxFile.asLong(), maxTotal.asLong());
        } catch (IllegalArgumentException ex) {
            GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, ex.getMessage());
            return;
        }
        GatewayResponses.writeData(ctx, fileSettingsView(runtime.updateFileSettings(settings, Actors.CONSOLE)));
    }

    private static void reportSettings(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.reportSettings());
    }

    private static void updateReportSettings(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = ApiJson.tree(RequestBodies.read(ctx.req()));
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("invalid report settings");
        }
        rejectUnknownFields(body, Set.of("enabled", "intervalSeconds"));
        JsonNode enabled = body.get("enabled");
        JsonNode interval = body.get("intervalSeconds");
        if (enabled == null || !enabled.isBoolean()) {
            throw new IllegalArgumentException("enabled is required");
        }
        if (interval == null || !interval.isIntegralNumber() || !interval.canConvertToInt()) {
            throw new IllegalArgumentException("intervalSeconds is required");
        }
        GatewayResponses.writeData(ctx, runtime.updateReportSettings(
                enabled.booleanValue(), interval.intValue(), Actors.CONSOLE));
    }

    private static void reportPreview(CrabRuntime runtime, Context ctx) {
        if (!runtime.reportsConfigured()) {
            GatewayResponses.writeError(ctx, 409, ErrorCode.NOT_CONFIGURED, REPORTS_NOT_CONFIGURED);
            return;
        }
        GatewayResponses.writeData(ctx, runtime.reportSender().preview());
    }

    private static void reportSend(CrabRuntime runtime, Context ctx) {
        runtime.requireUnlocked();
        if (!runtime.reportsConfigured()) {
            GatewayResponses.writeError(ctx, 409, ErrorCode.NOT_CONFIGURED, REPORTS_NOT_CONFIGURED);
            return;
        }
        FlushResult result = runtime.reportSender().confirmAndSend();
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("attempted", result.attempted());
        body.put("accepted", result.accepted());
        body.put("status", result.status());
        GatewayResponses.writeData(ctx, body);
    }

    private static Map<String, Object> syncView(SyncReport report) {
        ArrayList<Map<String, Object>> conches = new ArrayList<>();
        for (ConchOutcome outcome : report.conches()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", outcome.conch());
            row.put("version", outcome.version());
            row.put("kind", outcome.kind() == null ? null : outcome.kind().name());
            row.put("reason", outcome.reason());
            conches.add(row);
        }
        ArrayList<Map<String, Object>> changes = new ArrayList<>();
        for (CredentialDeclarationChange change : report.credentialChanges()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", change.conch());
            row.put("addedRequired", change.addedRequired());
            row.put("removed", change.removed());
            changes.add(row);
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("notModified", report.notModified());
        body.put("conches", conches);
        body.put("removed", report.removed());
        body.put("credentialChanges", changes);
        body.put("latestCrab", crabView(report.latestCrab().orElse(null)));
        body.put("error", errorView(report.error().orElse(null)));
        return body;
    }

    private static Map<String, Object> errorView(SyncError error) {
        if (error == null) {
            return null;
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("code", error.code().name());
        body.put("message", error.message());
        return body;
    }

    private static Map<String, Object> crabView(CrabRelease release) {
        if (release == null) {
            return null;
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("latestVersion", release.latestVersion());
        body.put("downloadUrl", release.downloadUrl());
        body.put("currentVersion", dev.hermit.crab.engine.CrabVersion.CURRENT.toString());
        body.put("updateAvailable", dev.hermit.crab.runtime.ClientLeaseGuard.isNewerVersion(release.latestVersion()));
        return body;
    }

    private static void importTlsCa(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        GatewayResponses.writeData(ctx, runtime.tlsTrust().importCa(requiredText(body, "name"), requiredText(body, "pem")));
    }

    private static void deleteTlsCa(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(ctx, runtime.tlsTrust().deleteCa(ctx.pathParam("file")));
    }

    private static void probeTls(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        GatewayResponses.writeData(ctx, runtime.tlsTrust().probe(requiredText(body, "host"), jsonPort(body)));
    }

    private static void trustTlsHost(CrabRuntime runtime, Context ctx) throws Exception {
        JsonNode body = object(ctx);
        GatewayResponses.writeData(
                ctx, runtime.tlsTrust().trustHost(requiredText(body, "host"), jsonPort(body), requiredText(body, "sha256")));
    }

    private static void removeTlsHost(CrabRuntime runtime, Context ctx) {
        GatewayResponses.writeData(
                ctx, runtime.tlsTrust().removeHost(ctx.pathParam("host"), pathPort(ctx.pathParam("port"))));
    }

    private static int jsonPort(JsonNode body) {
        JsonNode value = body.get("port");
        if (value == null || !value.canConvertToInt() || !value.isIntegralNumber()) {
            throw new IllegalArgumentException(TlsTrust.BAD_PORT);
        }
        return value.intValue();
    }

    private static int pathPort(String raw) {
        try {
            return Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(TlsTrust.BAD_PORT);
        }
    }

    private static void get(io.javalin.Javalin app, String path, io.javalin.http.Handler handler) {
        handle(app, HandlerType.GET, path, handler);
    }

    private static void post(io.javalin.Javalin app, String path, io.javalin.http.Handler handler) {
        handle(app, HandlerType.POST, path, handler);
    }

    private static void put(io.javalin.Javalin app, String path, io.javalin.http.Handler handler) {
        handle(app, HandlerType.PUT, path, handler);
    }

    private static void delete(io.javalin.Javalin app, String path, io.javalin.http.Handler handler) {
        handle(app, HandlerType.DELETE, path, handler);
    }

    private static void handle(io.javalin.Javalin app, HandlerType type, String path, io.javalin.http.Handler handler) {
        app.addHttpHandler(type, path, ctx -> {
            try {
                handler.handle(ctx);
            } catch (dev.hermit.crab.runtime.ClientLockedException ex) {
                GatewayResponses.writeError(ctx, ex.status(), ex.code(), ex.getMessage());
            } catch (RequestBodies.BodyTooLargeException ex) {
                GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, "request body too large");
            } catch (TrialRejected ex) {
                // 执行前被拒只给请求编号；连过上游、写了开发追踪的失败（例如刷新工具列表）给能查的追踪编号。
                if (ex.requestOnly()) {
                    GatewayResponses.writeRequestError(ctx, ex.status(), ex.code(), ex.getMessage());
                } else {
                    GatewayResponses.writeTracedError(ctx, ex.status(), ex.code(), ex.getMessage());
                }
            } catch (AccountNotFoundException ex) {
                GatewayResponses.writeError(ctx, 404, ErrorCode.ACCOUNT_NOT_FOUND, "account not found");
            } catch (LocalConchException ex) {
                if (ex.replaceConch() != null) {
                    LinkedHashMap<String, Object> data = new LinkedHashMap<>();
                    if (ex.conflictData() != null) {
                        data.putAll(ex.conflictData());
                    }
                    data.put("conch", ex.replaceConch());
                    data.put("confirm", true);
                    GatewayResponses.writeRequestError(ctx, ex.status(), ex.code(), ex.getMessage(), data);
                    return;
                }
                if (ex.hasIssues()) {
                    LinkedHashMap<String, Object> data = new LinkedHashMap<>();
                    data.put("errors", issues(ex.errors()));
                    data.put("warnings", issues(ex.warnings()));
                    GatewayResponses.writeRequestError(ctx, ex.status(), ex.code(), ex.getMessage(), data);
                    return;
                }
                GatewayResponses.writeError(ctx, ex.status(), ex.code(), ex.getMessage());
            } catch (ReefBootstrapException ex) {
                GatewayResponses.writeError(ctx, ex.status(), ex.code(), ex.getMessage());
            } catch (SubscriptionException ex) {
                GatewayResponses.writeError(ctx, ex.status(), ex.code(), clientMessage(ex));
            } catch (UpdateException ex) {
                GatewayResponses.writeError(ctx, ex.status(), ex.code(), clientMessage(ex));
            } catch (RequestOnlyException ex) {
                GatewayResponses.writeRequestError(ctx, ex.status(), ex.code(), ex.getMessage());
            } catch (CredentialDecryptException ex) {
                GatewayResponses.writeError(ctx, 409, ErrorCode.NOT_CONFIGURED, CredentialDecryptException.MESSAGE);
            } catch (IllegalArgumentException | IllegalStateException ex) {
                String message = ex.getMessage();
                if ("capability not found".equals(message)
                        || "group not found".equals(message)
                        || "api key not found".equals(message)
                        || "conch not found".equals(message)) {
                    GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, message);
                    return;
                }
                GatewayResponses.writeError(ctx, 400, ErrorCode.INVALID_INPUT, clientMessage(ex));
            }
        });
    }

    private static void importLocal(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.requireUnlocked();
        LocalConches.ImportResult result = runtime.localConches().importBytes(
                localBody(ctx), Actors.CONSOLE, confirm(ctx));
        writeImport(runtime, ctx, result);
    }

    private static void writeImport(CrabRuntime runtime, Context ctx, LocalConches.ImportResult result) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", result.conch());
        body.put("version", result.version());
        body.put("replaced", result.replaced());
        body.put("previousVersion", result.previousVersion());
        body.put("backupId", result.backupId());
        body.put("warnings", issues(result.warnings()));
        body.put("sameSite", runtime.sameSite(result.conch()));
        body.put("sameAuth", runtime.sameAuth(result.conch()));
        GatewayResponses.writeData(ctx, body);
    }

    private static void listPending(CrabRuntime runtime, Context ctx) {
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
            item.put("yaml", new String(row.yaml(), java.nio.charset.StandardCharsets.UTF_8));
            rows.add(item);
        }
        GatewayResponses.writeData(ctx, Map.of("pending", rows));
    }

    private static void confirmPending(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.requireUnlocked();
        JsonNode body = ApiJson.tree(RequestBodies.read(ctx.req()));
        if (body == null || !body.isObject()) {
            throw new IllegalArgumentException("需要 sha256。");
        }
        rejectUnknownFields(body, Set.of("sha256", "remember"));
        JsonNode sha = body.get("sha256");
        if (sha == null || !sha.isTextual() || !sha.asText().matches("[0-9a-f]{64}")) {
            throw new IllegalArgumentException("sha256 无效。");
        }
        boolean remember = remember(body);
        if (remember && apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden(LocalConches.GRANT_API_KEY);
        }
        writeImport(runtime, ctx, runtime.localConches().confirmPending(
                ctx.pathParam("conch"), sha.asText(), Actors.CONSOLE, remember));
    }

    private static boolean remember(JsonNode body) {
        JsonNode flag = body.get("remember");
        if (flag == null || flag.isNull()) {
            return false;
        }
        if (!flag.isBoolean()) {
            throw new IllegalArgumentException("remember 只能是 true 或 false。");
        }
        return flag.booleanValue();
    }

    private static void listGrants(CrabRuntime runtime, Context ctx) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (LocalConches.OverrideGrant grant : runtime.localConches().grants()) {
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("conch", grant.conch());
            item.put("since", grant.since().toString());
            rows.add(item);
        }
        GatewayResponses.writeData(ctx, Map.of("grants", rows));
    }

    private static void revokeGrant(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden(LocalConches.GRANT_API_KEY);
        }
        String conch = ctx.pathParam("conch");
        if (!runtime.localConches().revokeGrant(conch)) {
            throw LocalConchException.grantMissing();
        }
        GatewayResponses.writeData(ctx, Map.of("conch", conch, "revoked", true));
    }

    /** Bearer 或非空 {@code X-Hermit-Key}。控制台会话带着它们也不能执行任何控制台接口。 */
    static boolean apiKeyPresented(Context ctx) {
        java.util.Enumeration<String> authorizations = ctx.req().getHeaders("Authorization");
        while (authorizations != null && authorizations.hasMoreElements()) {
            String authorization = authorizations.nextElement();
            if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                    && !authorization.substring(7).trim().isEmpty()) {
                return true;
            }
        }
        java.util.Enumeration<String> keys = ctx.req().getHeaders("X-Hermit-Key");
        while (keys != null && keys.hasMoreElements()) {
            String header = keys.nextElement();
            if (header != null && !header.trim().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    private static void rejectPending(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        runtime.localConches().rejectPending(conch);
        GatewayResponses.writeData(ctx, Map.of("conch", conch, "rejected", true));
    }

    private static void listHistory(CrabRuntime runtime, Context ctx) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (LocalConches.HistoryEntry entry : runtime.localConches().history(ctx.pathParam("conch"))) {
            LinkedHashMap<String, Object> item = new LinkedHashMap<>();
            item.put("id", entry.id());
            item.put("version", entry.version());
            item.put("savedAt", entry.savedAt() == null ? null : entry.savedAt().toString());
            rows.add(item);
        }
        GatewayResponses.writeData(ctx, Map.of("history", rows));
    }

    private static void restoreHistory(CrabRuntime runtime, Context ctx) {
        writeImport(runtime, ctx, runtime.localConches().restore(
                ctx.pathParam("conch"), ctx.pathParam("id"), Actors.CONSOLE));
    }

    private static void listLocal(CrabRuntime runtime, Context ctx) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (LocalConches.LocalPackage pkg : runtime.localConches().packages()) {
            ConchDoc readable = pkg.conch() == null
                    ? null
                    : runtime.localConches().readableDoc(pkg.conch()).orElse(null);
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("conch", pkg.conch());
            row.put("file", pkg.file());
            row.put("version", pkg.version());
            row.put("updatedAt", localFileUpdatedAt(runtime, pkg.file()));
            row.put("driver", readable == null ? null : driver(readable));
            row.put("iconSha256", pkg.conch() == null ? null : runtime.iconSha256(Origin.LOCAL, pkg.conch()));
            row.put("loaded", pkg.loaded());
            row.put("active", pkg.loaded() && runtime.registry().origin(pkg.conch()) == Origin.LOCAL);
            row.put("broken", pkg.broken());
            row.put("reason", pkg.reason());
            row.put("ruleDisabled", pkg.ruleDisabled());
            if (pkg.ruleDisabled()) {
                row.put("fixHint", RuleDisabled.fixHint(true, false));
            }
            rows.add(row);
        }
        GatewayResponses.writeData(ctx, Map.of("conches", rows));
    }

    /** Absent or blank is not confirmed. Only {@code true} and {@code false} are accepted. */
    private static boolean confirm(Context ctx) {
        String raw = ctx.queryParam("confirm");
        if (raw == null || raw.isBlank() || "false".equalsIgnoreCase(raw)) {
            return false;
        }
        if ("true".equalsIgnoreCase(raw)) {
            return true;
        }
        throw new IllegalArgumentException("confirm 只能是 true 或 false。");
    }

    private static void reloadLocal(CrabRuntime runtime, Context ctx) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (LocalConches.FileResult result : runtime.localConches().reload(Actors.CONSOLE)) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("file", result.file());
            row.put("conch", result.conch());
            row.put("version", result.version());
            row.put("ok", result.ok());
            row.put("issues", issues(result.issues()));
            rows.add(row);
        }
        GatewayResponses.writeData(ctx, Map.of("results", rows));
    }

    private static void deleteLocal(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        LocalConches.DeleteResult deleted = runtime.localConches().deleteToTrash(conch, Actors.CONSOLE);
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", conch);
        body.put("deleted", true);
        body.put("trashId", deleted.trashId());
        body.put("expiresAt", deleted.expiresAt() == null ? null : deleted.expiresAt().toString());
        GatewayResponses.writeData(ctx, body);
    }

    private static void listLocalTrash(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能查看本地规则包回收站，请在 Crab 控制台操作。");
        }
        ArrayList<Map<String, Object>> items = new ArrayList<>();
        for (LocalConches.TrashEntry entry : runtime.localConches().trash()) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("id", entry.id());
            row.put("conch", entry.conch());
            row.put("version", entry.version());
            row.put("title", entry.title());
            row.put("driver", entry.driver());
            row.put("broken", entry.broken());
            row.put("hasIcon", entry.hasIcon());
            row.put("sha256", entry.sha256());
            row.put("deletedAt", entry.deletedAt().toString());
            row.put("expiresAt", entry.expiresAt().toString());
            row.put("deletedBy", entry.deletedBy());
            row.put("localConflict", entry.localConflict());
            row.put("localBroken", entry.localBroken());
            row.put("currentLocalVersion", entry.currentLocalVersion());
            row.put("sameAsCurrentLocal", entry.sameAsCurrentLocal());
            row.put("officialExists", entry.officialExists());
            row.put("officialVersion", entry.officialVersion());
            items.add(row);
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("retentionDays", LocalConches.TRASH_TTL.toDays());
        GatewayResponses.writeData(ctx, out);
    }

    private static void restoreLocalTrash(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.requireUnlocked();
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能从回收站恢复本地规则包，请在 Crab 控制台操作。");
        }
        boolean confirmed = confirm(ctx);
        String expectedBaseSha = null;
        byte[] rawBody = RequestBodies.read(ctx.req());
        if (rawBody != null && rawBody.length > 0) {
            JsonNode body = ApiJson.tree(rawBody);
            if (body != null && !body.isNull()) {
                if (!body.isObject()) {
                    throw new IllegalArgumentException("请求体必须是 JSON 对象");
                }
                rejectUnknownFields(body, Set.of("confirm", "expectedBaseSha"));
                JsonNode confirmNode = body.get("confirm");
                if (confirmNode != null && !confirmNode.isNull()) {
                    if (!confirmNode.isBoolean()) {
                        throw new IllegalArgumentException("confirm 只能是 true 或 false。");
                    }
                    confirmed = confirmed || confirmNode.booleanValue();
                }
                JsonNode shaNode = body.get("expectedBaseSha");
                if (shaNode != null && !shaNode.isNull()) {
                    if (!shaNode.isTextual()) {
                        throw new IllegalArgumentException("expectedBaseSha 必须是字符串。");
                    }
                    String trimmed = shaNode.asText().trim();
                    if (!trimmed.isEmpty()) {
                        if (!trimmed.matches("[0-9a-f]{64}")) {
                            throw new IllegalArgumentException("expectedBaseSha 无效。");
                        }
                        expectedBaseSha = trimmed;
                    }
                }
            }
        }
        LocalConches.TrashRestoreResult restored = runtime.localConches().restoreFromTrash(
                ctx.pathParam("id"), Actors.CONSOLE, confirmed, expectedBaseSha);
        LocalConches.ImportResult result = restored.imported();
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("conch", result.conch());
        body.put("version", result.version());
        body.put("replaced", result.replaced());
        body.put("previousVersion", result.previousVersion());
        body.put("backupId", result.backupId());
        body.put("warnings", issues(result.warnings()));
        body.put("sameSite", runtime.sameSite(result.conch()));
        body.put("sameAuth", runtime.sameAuth(result.conch()));
        body.put("trashId", restored.trashId());
        body.put("iconRestored", restored.iconRestored());
        body.put("replacedTrashId", restored.replacedTrashId());
        body.put("replacedExpiresAt", restored.replacedExpiresAt() == null ? null : restored.replacedExpiresAt().toString());
        body.put("coexistsWithOfficial", restored.coexistsWithOfficial());
        body.put("officialVersion", restored.officialVersion());
        body.put("activeSource", restored.activeSource());
        GatewayResponses.writeData(ctx, body);
    }

    private static void exportLocalTrash(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能导出回收站里的本地规则包，请在 Crab 控制台操作。");
        }
        LocalConches.Export export = runtime.localConches().exportTrash(ctx.pathParam("id"));
        ctx.header("Content-Disposition", "attachment; filename=\"" + export.conch() + "-" + export.version() + ".yaml\"");
        GatewayResponses.writeBytes(ctx, 200, "application/yaml", "no-store", export.bytes());
    }

    private static void purgeLocalTrash(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能彻底删除回收站里的本地规则包，请在 Crab 控制台操作。");
        }
        String id = ctx.pathParam("id");
        runtime.localConches().purgeTrash(id, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("id", id, "purged", true));
    }

    private static void emptyLocalTrash(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能清空本地规则包回收站，请在 Crab 控制台操作。");
        }
        int purgedCount = runtime.localConches().emptyTrash(Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("purgedCount", purgedCount));
    }

    private static void exportLocal(CrabRuntime runtime, Context ctx) {
        LocalConches.Export export = runtime.localConches().export(ctx.pathParam("conch"));
        ctx.header("Content-Disposition", "attachment; filename=\"" + export.conch() + "-" + export.version() + ".yaml\"");
        GatewayResponses.writeBytes(ctx, 200, "application/yaml", "no-store", export.bytes());
    }

    private static void submitLocalConch(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.requireUnlocked();
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能向 Reef 提交规则包审批，请在 Crab 控制台操作。");
        }
        String conch = ctx.pathParam("conch");
        String note = null;
        String readme = null;
        byte[] rawBody = RequestBodies.read(ctx.req());
        if (rawBody != null && rawBody.length > 0) {
            JsonNode body = ApiJson.tree(rawBody);
            if (body != null && !body.isNull()) {
                if (!body.isObject()) {
                    throw new IllegalArgumentException("请求体必须是 JSON 对象");
                }
                rejectUnknownFields(body, Set.of("note", "readme"));
                JsonNode noteNode = body.get("note");
                if (noteNode != null && !noteNode.isNull()) {
                    if (!noteNode.isTextual()) {
                        throw new IllegalArgumentException("note 必须是字符串");
                    }
                    String trimmed = noteNode.asText().trim();
                    if (!trimmed.isEmpty()) {
                        note = trimmed;
                    }
                }
                JsonNode readmeNode = body.get("readme");
                if (readmeNode != null && !readmeNode.isNull()) {
                    if (!readmeNode.isTextual()) {
                        throw new IllegalArgumentException("readme 必须是字符串");
                    }
                    if (!readmeNode.asText().isBlank()) {
                        readme = readmeNode.asText();
                    }
                }
            }
        }
        try {
            ConchSync.SubmittedConch submitted = runtime.submitLocalConchToReef(conch, note, readme, Actors.CONSOLE);
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("id", submitted.id());
            out.put("conch", submitted.conch());
            out.put("version", submitted.version());
            out.put("status", submitted.status());
            out.put("submittedBy", submitted.submittedBy());
            out.put("warnings", submitted.warnings());
            GatewayResponses.writeData(ctx, out);
        } catch (ConchSync.SubmissionRejectedException ex) {
            ErrorCode mapped = switch (ex.httpStatus()) {
                case 401 -> ErrorCode.AUTH_FAILED;
                case 403 -> ErrorCode.FORBIDDEN;
                case 409 -> ErrorCode.CONFLICT;
                case 400, 422 -> ErrorCode.INVALID_INPUT;
                default -> ErrorCode.UPSTREAM_ERROR;
            };
            int status = ex.httpStatus() >= 400 && ex.httpStatus() < 600 ? ex.httpStatus() : StatusCodes.of(mapped);
            GatewayResponses.writeError(ctx, status, mapped, ex.getMessage());
        } catch (dev.hermit.crab.sync.SyncException ex) {
            GatewayResponses.writeError(ctx, StatusCodes.of(ErrorCode.NOT_CONFIGURED), ErrorCode.NOT_CONFIGURED, ex.getMessage());
        }
    }

    private static void conchIcon(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        Origin origin = resolveConchSource(runtime, ctx, conch);
        Optional<ConchIcons.StoredIcon> icon = runtime.readConchIcon(origin, conch);
        if (icon.isEmpty()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "icon not found");
            return;
        }
        writeIconResponse(ctx, icon.get());
    }

    private static void conchReadme(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        Origin origin = resolveConchSource(runtime, ctx, conch);
        Optional<ConchReadmes.StoredReadme> readme = runtime.readConchReadme(origin, conch);
        if (readme.isEmpty()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "readme not found");
            return;
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("conch", conch);
        out.put("sha256", readme.get().sha256());
        out.put("markdown", readme.get().markdown());
        GatewayResponses.writeData(ctx, out);
    }

    /**
     * 按需只读返回单个能力的规则包 YAML 原文片段。
     * 仅在控制台且开发者模式开启时可用，避免给普通浏览路径增加任何开销或视觉噪音。
     */
    private static void conchActionYaml(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能查看规则包原文，请在 Crab 控制台操作。");
        }
        if (!runtime.debug().get().enabled()) {
            GatewayResponses.writeError(ctx, 403, ErrorCode.FORBIDDEN, "请先开启开发者模式后再查看规则原文。");
            return;
        }
        String conch = ctx.pathParam("conch");
        String action = ctx.pathParam("action");
        if (conch.isBlank() || action.isBlank()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "not found");
            return;
        }
        Origin origin = resolveConchSource(runtime, ctx, conch);
        String rawYaml;
        String version;
        if (origin == Origin.LOCAL) {
            if (runtime.localConches() == null) {
                GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "本机没有可读的本地规则包 " + conch + "。");
                return;
            }
            LocalConches.Export exported;
            try {
                exported = runtime.localConches().export(conch);
            } catch (LocalConchException ex) {
                GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "本机没有可读的本地规则包 " + conch + "。");
                return;
            }
            rawYaml = new String(exported.bytes(), StandardCharsets.UTF_8);
            version = exported.version();
        } else {
            Optional<InstalledConches.VerifiedYaml> verified = runtime.readOfficialYaml(conch);
            if (verified.isEmpty()) {
                GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "本机没有已安装的正式规则包 " + conch + "。");
                return;
            }
            rawYaml = new String(verified.get().bytes(), StandardCharsets.UTF_8);
            version = verified.get().version();
        }
        Optional<ActionYamlExtractor.Slice> slice = ActionYamlExtractor.extract(rawYaml, action);
        if (slice.isEmpty()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "未在规则包原文中找到能力 " + action + "。");
            return;
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("conch", conch);
        out.put("source", origin == Origin.LOCAL ? "LOCAL" : "REEF");
        out.put("version", version);
        out.put("action", slice.get().action());
        out.put("startLine", slice.get().startLine());
        out.put("endLine", slice.get().endLine());
        out.put("yaml", slice.get().yaml());
        out.put("readOnly", true);
        GatewayResponses.writeData(ctx, out);
    }

    private static void catalogIcon(CrabRuntime runtime, Context ctx) {
        Optional<ConchIcons.StoredIcon> icon = runtime.readCatalogIcon(ctx.pathParam("conch"));
        if (icon.isEmpty()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "icon not found");
            return;
        }
        writeIconResponse(ctx, icon.get());
    }

    private static void catalogReadme(CrabRuntime runtime, Context ctx) {
        String conch = ctx.pathParam("conch");
        Optional<ConchReadmes.StoredReadme> readme = runtime.readCatalogReadme(conch);
        if (readme.isEmpty()) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "readme not found");
            return;
        }
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("conch", conch);
        out.put("sha256", readme.get().sha256());
        out.put("markdown", readme.get().markdown());
        GatewayResponses.writeData(ctx, out);
    }

    private static Origin resolveConchSource(CrabRuntime runtime, Context ctx, String conch) {
        String sourceParam = ctx.queryParam("source");
        if (sourceParam != null && !sourceParam.isBlank()) {
            String upper = sourceParam.trim().toUpperCase(Locale.ROOT);
            if ("LOCAL".equals(upper)) {
                return Origin.LOCAL;
            }
            if ("OFFICIAL".equals(upper) || "REEF".equals(upper)) {
                return Origin.OFFICIAL;
            }
            throw new IllegalArgumentException("source must be LOCAL or REEF");
        }
        ConchRegistry.Active active = runtime.registry().installed(conch).orElse(null);
        if (active != null) {
            return active.origin();
        }
        if (localPackage(runtime, conch) != null) {
            return Origin.LOCAL;
        }
        return Origin.OFFICIAL;
    }

    private static void uploadLocalIcon(CrabRuntime runtime, Context ctx) throws Exception {
        runtime.requireUnlocked();
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能修改本地规则包图标，请在 Crab 控制台操作。");
        }
        String conch = ctx.pathParam("conch");
        byte[] bytes = iconUploadBytes(ctx);
        ConchIcons.UploadResult saved = runtime.saveLocalConchIcon(conch, bytes, Actors.CONSOLE);
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        out.put("conch", saved.conch());
        out.put("iconSha256", saved.iconSha256());
        out.put("contentType", saved.contentType());
        out.put("sizeBytes", saved.sizeBytes());
        out.put("width", saved.width());
        out.put("height", saved.height());
        GatewayResponses.writeData(ctx, out);
    }

    private static void deleteLocalIcon(CrabRuntime runtime, Context ctx) {
        if (apiKeyPresented(ctx)) {
            throw LocalConchException.forbidden("API Key 不能删除本地规则包图标，请在 Crab 控制台操作。");
        }
        String conch = ctx.pathParam("conch");
        boolean deleted = runtime.deleteLocalConchIcon(conch, Actors.CONSOLE);
        GatewayResponses.writeData(ctx, Map.of("conch", conch, "deleted", deleted));
    }

    private static void writeIconResponse(Context ctx, ConchIcons.StoredIcon icon) {
        String etag = "\"" + icon.sha256() + "\"";
        String requestedV = ctx.queryParam("v");
        String cacheControl = requestedV != null && requestedV.equals(icon.sha256())
                ? "private, max-age=31536000, immutable"
                : "private, no-cache";
        ctx.header("ETag", etag);
        ctx.header("X-Content-Type-Options", "nosniff");
        ctx.header("Content-Security-Policy", "default-src 'none'; sandbox");
        if (ifNoneMatchMatches(ctx.header("If-None-Match"), etag)) {
            GatewayResponses.writeNotModified(ctx, cacheControl);
            return;
        }
        GatewayResponses.writeBytes(ctx, 200, icon.contentType(), cacheControl, icon.bytes());
    }

    private static boolean ifNoneMatchMatches(String header, String etag) {
        if (header == null || header.isBlank()) {
            return false;
        }
        for (String part : header.split(",")) {
            String candidate = part.trim();
            if ("*".equals(candidate) || etag.equals(candidate) || ("W/" + etag).equals(candidate)) {
                return true;
            }
        }
        return false;
    }

    private static byte[] iconUploadBytes(Context ctx) throws Exception {
        String type = ctx.contentType();
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("请上传 PNG、WebP 或 JPEG 图标文件");
        }
        String lower = type.toLowerCase(Locale.ROOT);
        if (lower.startsWith("multipart/")) {
            long len = ctx.req().getContentLengthLong();
            if (len > ConchIcon.MAX_BYTES + 16_384L) {
                throw new IllegalArgumentException("图标大小不能超过 64 KiB");
            }
            UploadedFile file = ctx.uploadedFile("file");
            if (file == null) {
                throw new IllegalArgumentException("请通过 file 字段上传图标文件");
            }
            try (InputStream in = file.content()) {
                return readBoundedIcon(in);
            }
        }
        if (lower.startsWith("image/png")
                || lower.startsWith("image/webp")
                || lower.startsWith("image/jpeg")
                || lower.startsWith("application/octet-stream")) {
            long len = ctx.req().getContentLengthLong();
            if (len > ConchIcon.MAX_BYTES) {
                throw new IllegalArgumentException("图标大小不能超过 64 KiB");
            }
            return readBoundedIcon(ctx.req().getInputStream());
        }
        throw new IllegalArgumentException("仅支持 PNG、WebP、JPEG 图标格式");
    }

    private static byte[] readBoundedIcon(InputStream in) throws IOException {
        byte[] chunk = in.readNBytes(ConchIcon.MAX_BYTES + 1);
        if (chunk.length > ConchIcon.MAX_BYTES) {
            throw new IllegalArgumentException("图标大小不能超过 64 KiB");
        }
        return chunk;
    }

    private static byte[] localBody(Context ctx) throws Exception {
        String type = ctx.contentType();
        if (type != null && isYaml(type)) {
            return RequestBodies.read(ctx.req());
        }
        if (type != null && type.toLowerCase(Locale.ROOT).startsWith("multipart/")) {
            if (ctx.req().getContentLengthLong() > RequestBodies.MAX_BYTES) {
                throw new RequestBodies.BodyTooLargeException();
            }
            UploadedFile file = ctx.uploadedFile("file");
            if (file != null) {
                try (InputStream in = file.content()) {
                    return RequestBodies.read(in);
                }
            }
        }
        throw new IllegalArgumentException("file or yaml body is required");
    }

    private static boolean isYaml(String type) {
        String lower = type.toLowerCase(Locale.ROOT);
        return lower.startsWith("text/yaml")
                || lower.startsWith("application/yaml")
                || lower.startsWith("application/x-yaml");
    }

    private static String source(CrabRuntime runtime, String conch) {
        return sourceLabel(runtime.registry().origin(conch));
    }

    private static String sourceLabel(Origin origin) {
        return origin == Origin.LOCAL ? "LOCAL" : "REEF";
    }

    /**
     * Reef dropped this official conch from the manifest. The installed copy stays in the list.
     * {@code reefDisabledAt} is the first time this Crab recorded the tombstone.
     */
    private static void putReefDisabled(CrabRuntime runtime, Origin source, String conch, Map<String, Object> row) {
        boolean official = source != Origin.LOCAL;
        boolean officialOffline = official && runtime.isOfficialOffline(conch);
        boolean reefDisabled = official && !officialOffline && runtime.disabledConches().contains(conch);
        row.put("reefDisabled", reefDisabled);
        row.put("reefDisabledAt", reefDisabled ? runtime.disabledConches().disabledAt(conch) : null);
        row.put("officialOffline", officialOffline);
        row.put("sourceReefLabel", officialOffline ? runtime.officialSourceLabel(conch) : null);
    }

    private static List<Map<String, Object>> issues(List<ValidationIssue> found) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        if (found == null) {
            return rows;
        }
        for (ValidationIssue issue : found) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("code", issue.code());
            row.put("path", issue.path());
            row.put("message", issue.message());
            if (issue.line() != null) {
                row.put("line", issue.line());
            }
            rows.add(row);
        }
        return rows;
    }

    /**
     * Loaded package (with its origin read atomically), or a verified file the current validator will not load.
     * Account and config calls keep working while the package is disabled. The gateway still refuses calls.
     */
    private static ConchRegistry.Active requireActiveConch(CrabRuntime runtime, Context ctx) {
        String name = ctx.pathParam("conch");
        ConchRegistry.Active live = runtime.registry().installed(name).orElse(null);
        if (live != null) {
            return live;
        }
        ConchSync sync = runtime.conchSync();
        if (sync != null) {
            ConchDoc doc = sync.readableInstalled(name).orElse(null);
            if (doc != null) {
                return new ConchRegistry.Active(doc, Origin.OFFICIAL);
            }
        }
        if (runtime.localConches() != null) {
            ConchDoc doc = runtime.localConches().readableDoc(name).orElse(null);
            if (doc != null) {
                return new ConchRegistry.Active(doc, Origin.LOCAL);
            }
        }
        throw new IllegalArgumentException("conch not found");
    }

    static boolean loginPaused(CrabRuntime runtime, Origin source, ConchDoc doc, List<Account> accounts) {
        boolean usesAuth = AuthenticatorChecks.uses(doc);
        for (Account account : accounts) {
            if (runtime.admin().loginPaused(source, doc.conch(), account.account())) {
                return true;
            }
            if (usesAuth) {
                AuthBinding binding = runtime.authenticators().find(new SessionKey(source, doc.conch(), account.account()));
                if (binding != null && runtime.admin().loginPaused(
                        binding.authenticator().origin(),
                        binding.authenticator().conch(),
                        binding.authenticator().account())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * List and detail share this package flag. It is true when the conch has no account, required
     * config or credentials are missing, stored credentials cannot be decrypted, any {@code auth.use}
     * account is unbound or unready, or any account has automatic login paused. An existing account
     * may leave {@code required: false} credentials unset. Account rows do not use this method.
     */
    private static boolean needsConfiguration(
            CrabRuntime runtime,
            Origin source,
            ConchDoc doc,
            List<Account> accounts,
            boolean loginPaused,
            ConsoleAccounts snapshot
    ) {
        if (accounts.isEmpty() || loginPaused) {
            return true;
        }
        var config = snapshot == null ? runtime.admin().storedConfig(source, doc.conch()) : snapshot.config(source, doc.conch());
        if (!DeclaredSettings.missingConfig(doc, config).isEmpty()) {
            return true;
        }
        boolean usesAuth = AuthenticatorChecks.uses(doc);
        for (Account account : accounts) {
            boolean credentialsMissing = snapshot == null
                    ? !runtime.admin().missingCredentials(source, doc, account.account()).isEmpty()
                        || runtime.admin().credentialsUnreadable(source, doc.conch(), account.account())
                    : !DeclaredSettings.missingCredentials(doc, snapshot.fields(account)).isEmpty()
                        || snapshot.unreadable(account);
            if (credentialsMissing) {
                return true;
            }
            if (usesAuth && runtime.authenticators().bindingProblem(
                    new SessionKey(source, doc.conch(), account.account()), doc) != null) {
                return true;
            }
        }
        return false;
    }

    private static List<Map<String, Object>> credentialDecls(ConchDoc doc) {
        if (doc.credentials() == null) {
            return List.of();
        }
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, CredentialField> entry : doc.credentials().entrySet()) {
            CredentialField field = entry.getValue();
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("name", entry.getKey());
            row.put("type", text(field.type()));
            row.put("label", text(field.label()));
            row.put("required", field.required());
            row.put("description", text(field.description()));
            row.put("options", field.options());
            rows.add(row);
        }
        return rows;
    }

    private static List<Map<String, Object>> configDecls(ConchDoc doc) {
        ArrayList<Map<String, Object>> rows = new ArrayList<>();
        for (Map.Entry<String, ConfigField> entry : doc.config().entrySet()) {
            ConfigField field = entry.getValue();
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("name", entry.getKey());
            row.put("type", text(field.type()));
            row.put("label", text(field.label()));
            row.put("required", field.required());
            row.put("description", text(field.description()));
            row.put("options", field.options());
            row.put("defaultValue", field.defaultValue());
            rows.add(row);
        }
        return rows;
    }

    private static Map<String, Object> summary(ApiKeySummary key) {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("id", key.id());
        row.put("name", key.name());
        row.put("prefix", key.prefix());
        row.put("scope", scope(key.scope()));
        row.put("createdAt", key.createdAt());
        row.put("revokedAt", key.revokedAt());
        row.put("lastUsedAt", key.lastUsedAt());
        return row;
    }

    private static Map<String, Object> scope(ApiKeyScope scope) {
        LinkedHashMap<String, Object> row = new LinkedHashMap<>();
        row.put("all", scope.grantsAllOfficial());
        row.put("conches", scope.conches());
        row.put("groups", scope.groups());
        row.put("actions", scope.actions());
        row.put("readOnly", scope.readOnlyOnly());
        row.put("devTools", scope.devTools());
        return row;
    }

    private static Map<String, Object> summary(CallLogStore.CallSummary row) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("traceId", row.traceId());
        body.put("at", row.at());
        body.put("origin", row.origin());
        body.put("conch", row.conch());
        body.put("action", row.action());
        body.put("account", row.account());
        body.put("conchVersion", row.conchVersion());
        body.put("success", row.success());
        body.put("errorCode", row.errorCode());
        body.put("errorMessage", row.errorMessage());
        body.put("durationMs", row.durationMs());
        body.put("apiKeyId", row.apiKeyId());
        body.put("source", row.source());
        body.put("channel", row.channel());
        return body;
    }

    private static String driver(ConchDoc doc) {
        String value = doc.driver();
        return value == null || value.isBlank() ? "http" : value;
    }

    private static Map<String, Object> debug(DebugStateStore.DebugSnapshot snapshot) {
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", snapshot.enabled());
        body.put("expiresAt", snapshot.expiresAt());
        return body;
    }

    private static JsonNode object(Context ctx) throws Exception {
        return ApiJson.objectNode(RequestBodies.read(ctx.req()));
    }

    private static Map<String, String> stringMap(JsonNode node) {
        LinkedHashMap<String, String> values = new LinkedHashMap<>();
        node.fields().forEachRemaining(entry -> {
            if (!entry.getValue().isTextual()) {
                throw new IllegalArgumentException("values must be strings");
            }
            values.put(entry.getKey(), entry.getValue().textValue());
        });
        return values;
    }

    private static String textual(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.textValue();
    }

    private static String requiredText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isTextual() || value.textValue().isBlank()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.textValue();
    }

    private static boolean bool(JsonNode node, String field, boolean fallback) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull()) {
            return fallback;
        }
        if (!value.isBoolean()) {
            throw new IllegalArgumentException(field + " must be a boolean");
        }
        return value.booleanValue();
    }

    private static Set<String> stringSet(JsonNode node) {
        if (node == null || node.isNull()) {
            return Set.of();
        }
        if (!node.isArray()) {
            throw new IllegalArgumentException("expected a list of strings");
        }
        java.util.LinkedHashSet<String> values = new java.util.LinkedHashSet<>();
        for (JsonNode item : node) {
            if (!item.isTextual()) {
                throw new IllegalArgumentException("expected a list of strings");
            }
            values.add(item.textValue());
        }
        return Set.copyOf(values);
    }

    private static int pageNumber(Context ctx) {
        return positive(ctx.queryParam("page"), 1, AuditLog.PAGE_OUT_OF_RANGE);
    }

    private static int auditLimit(Context ctx) {
        String raw = ctx.queryParam("limit");
        if (raw == null || raw.isBlank()) {
            return AuditLog.DEFAULT_LIMIT;
        }
        int limit = positive(raw, -1, AuditLog.LIMIT_OUT_OF_RANGE);
        if (limit < 1 || limit > AuditLog.MAX_LIMIT) {
            throw new IllegalArgumentException(AuditLog.LIMIT_OUT_OF_RANGE);
        }
        return limit;
    }

    private static int positive(String raw, int fallback, String message) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        int parsed;
        try {
            parsed = Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(message);
        }
        if (parsed < 1) {
            throw new IllegalArgumentException(message);
        }
        return parsed;
    }

    private static void rejectUnknownFields(JsonNode body, Set<String> allowed) {
        ArrayList<String> unknown = new ArrayList<>();
        body.fieldNames().forEachRemaining(name -> {
            if (!allowed.contains(name)) {
                unknown.add(name);
            }
        });
        if (unknown.isEmpty()) {
            return;
        }
        unknown.sort(String::compareTo);
        String joined = String.join(", ", unknown);
        if (joined.length() > 120) {
            throw new IllegalArgumentException("unknown field");
        }
        throw new IllegalArgumentException("unknown field: " + joined);
    }

    private static int limit(Context ctx) {
        String raw = ctx.queryParam("limit");
        if (raw == null || raw.isBlank()) {
            return CallLogStore.DEFAULT_LIST_LIMIT;
        }
        int limit;
        try {
            limit = Integer.parseInt(raw);
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException(AuditLog.LIMIT_OUT_OF_RANGE);
        }
        if (limit < 1 || limit > CallLogStore.LIST_LIMIT) {
            throw new IllegalArgumentException(AuditLog.LIMIT_OUT_OF_RANGE);
        }
        return limit;
    }

    private static void approveConsoleCall(CrabRuntime runtime, Context ctx) {
        String id = ctx.pathParam("id").trim();
        var decision = runtime.approveConsoleCall(id).orElse(null);
        if (decision == null) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "审批单不存在或已过期。");
            return;
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("id", decision.approval().id());
        body.put("conch", decision.approval().key().conch());
        body.put("action", decision.approval().key().action());
        body.put("expiresAt", decision.ticketExpiresAt().toString());
        GatewayResponses.writeData(ctx, body);
    }

    private static void rejectConsoleCall(CrabRuntime runtime, Context ctx) {
        String id = ctx.pathParam("id").trim();
        String reason = null;
        String raw = ctx.body();
        if (raw != null && !raw.isBlank()) {
            JsonNode body = ApiJson.tree(raw);
            if (body != null && body.isObject()) {
                JsonNode r = body.get("reason");
                if (r != null && r.isTextual()) {
                    reason = r.asText();
                }
            }
        }
        var rejected = runtime.rejectConsoleCall(id, reason).orElse(null);
        if (rejected == null) {
            GatewayResponses.writeError(ctx, 404, ErrorCode.NOT_FOUND, "审批单不存在或已过期。");
            return;
        }
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("ok", true);
        body.put("id", rejected.id());
        body.put("conch", rejected.key().conch());
        body.put("action", rejected.key().action());
        GatewayResponses.writeData(ctx, body);
    }

    static String clientMessage(RuntimeException ex) {
        return UserMessages.oneLine(ex.getMessage(), "invalid input");
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
