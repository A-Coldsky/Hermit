package dev.hermit.crab.runtime;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.util.Locale;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import dev.hermit.common.error.ErrorCode;
import dev.hermit.common.model.Action;
import dev.hermit.common.model.CapabilityKind;
import dev.hermit.common.model.ConchDoc;
import dev.hermit.common.model.McpAuth;
import dev.hermit.common.model.McpUpstream;
import dev.hermit.crab.config.CrabConfig;
import dev.hermit.crab.engine.CrabVersion;
import dev.hermit.crab.engine.EngineSettings;
import dev.hermit.crab.engine.ExecutionRequest;
import dev.hermit.crab.engine.ExecutionResult;
import dev.hermit.crab.engine.InvalidInput;
import dev.hermit.crab.engine.InputPreparer;
import dev.hermit.crab.engine.RuleEngine;
import dev.hermit.crab.engine.SessionKey;
import dev.hermit.crab.engine.SessionManager;
import java.util.TreeMap;
import dev.hermit.common.http.AuthOrigins;
import dev.hermit.common.http.SiteAddress;
import dev.hermit.crab.engine.SessionContention;
import dev.hermit.crab.upstream.McpCallPayload;
import dev.hermit.crab.upstream.McpForwarder;
import dev.hermit.crab.upstream.McpOAuth;
import dev.hermit.crab.upstream.McpRefresh;
import dev.hermit.crab.engine.ConchRegistry;
import dev.hermit.crab.files.FileScope;
import dev.hermit.crab.files.FileStage;
import dev.hermit.crab.files.FileStageSettings;
import dev.hermit.crab.files.FileStageSettingsStore;
import dev.hermit.crab.report.LiveReportSettings;
import dev.hermit.crab.report.ReportQueue;
import dev.hermit.crab.report.ReportSender;
import dev.hermit.crab.report.ReportSettings;
import dev.hermit.crab.report.ReportSettingsStore;
import dev.hermit.crab.secure.CredentialCipher;
import dev.hermit.crab.secure.KnownSecrets;
import dev.hermit.crab.secure.CredentialDecryptException;
import dev.hermit.crab.secure.Redactor;
import dev.hermit.crab.secure.MasterKeyException;
import dev.hermit.crab.secure.MasterKeyProvider;
import dev.hermit.crab.store.Account;
import dev.hermit.crab.store.AccountNotFoundException;
import dev.hermit.crab.store.AccountStore;
import dev.hermit.crab.store.Actors;
import dev.hermit.crab.store.ApiKeyPrincipal;
import dev.hermit.crab.store.ApiKeyService;
import dev.hermit.crab.store.AuditKind;
import dev.hermit.crab.store.AuditLog;
import dev.hermit.crab.store.CallLogStore;
import dev.hermit.crab.store.CapabilitySwitchStore;
import dev.hermit.crab.store.CrabDatabase;
import dev.hermit.crab.store.CrabPaths;
import dev.hermit.crab.tls.OutboundTls;
import dev.hermit.crab.tls.TlsHostStore;
import dev.hermit.crab.tls.TlsTrust;
import dev.hermit.crab.store.CredentialVault;
import dev.hermit.crab.store.CallChannel;
import dev.hermit.crab.store.DebugStateStore;
import dev.hermit.crab.store.DevTraceStore;
import dev.hermit.crab.store.EncryptedLoginSnapshotStore;
import dev.hermit.crab.http.OutboundHttp;
import dev.hermit.crab.store.EncryptedSessionPersistence;
import dev.hermit.crab.store.IdempotencyStore;
import dev.hermit.common.validate.AuthenticatorChecks;
import dev.hermit.crab.store.AuthBinding;
import dev.hermit.crab.store.AuthBindingStore;
import dev.hermit.crab.store.Identity;
import dev.hermit.crab.store.IdentityStore;
import dev.hermit.crab.store.Origin;
import dev.hermit.crab.store.ConchConfigStore;
import dev.hermit.crab.store.ConsolePassword;
import dev.hermit.crab.sync.ConchCatalog;
import dev.hermit.crab.sync.ConchIcons;
import dev.hermit.crab.sync.ConchReadmes;
import dev.hermit.crab.sync.ConchOutcome;
import dev.hermit.crab.sync.CredentialDeclarationChange;
import dev.hermit.crab.sync.DisabledConches;
import dev.hermit.crab.sync.InstalledConches;
import dev.hermit.crab.sync.LocalConches;
import dev.hermit.crab.sync.LoadReport;
import dev.hermit.crab.sync.UpdateResult;
import dev.hermit.crab.sync.ConchSync;
import dev.hermit.crab.sync.SubscriptionCommands;
import dev.hermit.crab.sync.SubscriptionException;
import dev.hermit.crab.sync.Subscriptions;
import dev.hermit.crab.sync.SyncReport;
import dev.hermit.crab.sync.SyncSettings;

/**
 * Composition root for one Crab process. {@link #loadInstalledConches()} verifies packages when a
 * Reef public key is configured and binds sync and report hooks when {@code reef.url}
 * is set. Listeners run after every engine execution.
 */
public final class CrabRuntime implements AutoCloseable, Invoker.CapabilityGate {
    private static final Logger LOG = Logger.getLogger(CrabRuntime.class.getName());
    private static final Duration CALL_LOG_RETENTION = Duration.ofDays(30);
    private static final Duration CONFIG_AUDIT_RETENTION = Duration.ofDays(180);

    private final CrabPaths paths;
    private final CrabConfig rawConfig;
    private final CrabConfig config;
    private final Clock clock;
    private final CrabDatabase database;
    private final CredentialCipher cipher;
    private final AccountStore accounts;
    private final dev.hermit.crab.store.ConchSourceStore conchSources;
    private final CredentialVault vault;
    private final ConchConfigStore conchConfig;
    private final SessionContention contention;
    private final ApiKeyService apiKeys;
    private final ConchRegistry registry = new ConchRegistry();
    private volatile EngineSettings settings;
    private final dev.hermit.crab.store.EngineSettingsStore engineSettingsStore;
    private final SessionManager sessions;
    private final Identities identities;
    private final Authenticators authenticators;
    private final RuleEngine engine;
    private final McpForwarder mcpForwarder;
    private final CallLogStore callLogs;
    private final IdempotencyStore idempotency;
    private final CapabilitySwitchStore switches;
    private final dev.hermit.crab.store.ConchSwitchStore conchSwitches;
    private final Set<String> conchSwitchedOff = ConcurrentHashMap.newKeySet();
    private final DebugStateStore debug;
    private final DevTraceStore devTraces;
    private final ConsolePassword consolePassword;
    private final boolean consolePasswordEnvPresent;
    private final ConsoleSessions consoleSessions;
    private final Set<String> configDisabled;
    private final Set<String> switchDisabled;
    private final List<Runnable> catalogListeners = new CopyOnWriteArrayList<>();
    private final List<java.util.function.Consumer<ConchAdmin.ApiKeyChange>> apiKeyListeners =
            new CopyOnWriteArrayList<>();
    private final TraceMemory traceMemory = new TraceMemory();
    private final DisabledConches disabledConches;
    private final Subscriptions subscriptions;
    private final ConchIcons icons;
    private final ConchReadmes readmes;
    private final Invoker invoker;
    private final ConchAdmin admin;
    private final LocalConches localConches;
    private final String instanceId;
    private final OutboundTls outboundTls;
    private final OutboundTls previousTls;
    private final TlsTrust tlsTrust;
    private final KnownSecrets knownSecrets = KnownSecrets.empty();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean prepared = new AtomicBoolean();
    private final AtomicBoolean serving = new AtomicBoolean();
    private final Object lifecycle = new Object();
    private final Object switchLock = new Object();
    private final Object reefLock = new Object();
    private final Object engineSettingsLock = new Object();
    private final Object passwordLock = new Object();
    private final dev.hermit.crab.store.ReefProfileStore reefProfiles;
    private volatile PublicKey reefKey;
    private volatile String activeReefFingerprint;
    private ConchSync conchSync;
    private LiveReportSettings liveReport;
    private ReportQueue reportQueue;
    private ReportSender reportSender;
    private volatile boolean reportEnabled;
    private volatile int reportIntervalSeconds;
    /** Last completed sync, from startup, the timer, or a manual request. Sync threads write; HTTP threads read. */
    private volatile SyncReport lastSync;
    private final FileStage fileStage;
    private final dev.hermit.crab.engine.LoginInputTickets loginInputTickets;
    private final ConsoleApprovals consoleApprovals;
    private final dev.hermit.crab.recorder.RecorderManager recorder;
    private final ClientLeaseGuard leaseGuard;
    private ScheduledExecutorService scheduler;
    private ScheduledExecutorService syncScheduler;
    private ScheduledExecutorService leaseScheduler;
    private ScheduledExecutorService reportScheduler;
    private ScheduledExecutorService memoryScheduler;
    private ScheduledFuture<?> reportSendTask;

    public interface ExecutionListener {
        void onResult(Invocation invocation, ExecutionResult result);
    }

    private CrabRuntime(
            CrabPaths paths,
            CrabConfig config,
            Function<String, String> environment,
            Clock clock,
            OutboundTls outboundTls,
            OutboundTls previousTls,
            Boolean managedOverride
    ) {
        this.outboundTls = outboundTls;
        this.previousTls = previousTls;
        this.rawConfig = config;
        config = ReefBootstrap.overlay(paths, config);
        this.paths = paths;
        this.config = config;
        this.clock = clock;
        this.reportEnabled = config.reportEnabled();
        this.reportIntervalSeconds = config.reportIntervalSeconds();
        this.database = new CrabDatabase(paths);
        byte[] masterKey;
        try {
            masterKey = loadMasterKey(paths, environment, database);
        } catch (RuntimeException ex) {
            this.database.close();
            throw ex;
        }
        try {
            this.cipher = new CredentialCipher(masterKey);
        } finally {
            Arrays.fill(masterKey, (byte) 0);
        }
        this.reefProfiles = new dev.hermit.crab.store.ReefProfileStore(database.dataSource(), cipher);
        this.accounts = new AccountStore(database.dataSource(), clock);
        this.vault = new CredentialVault(database.dataSource(), cipher, clock);
        if (this.vault.anyUnreadable()) {
            LOG.warning(CredentialDecryptException.MESSAGE + "。主密钥与已保存的凭证不匹配，请重新配置账号凭证。");
        }
        this.conchConfig = new ConchConfigStore(database.dataSource(), clock);
        this.apiKeys = new ApiKeyService(database.dataSource(), clock);
        this.engineSettingsStore = new dev.hermit.crab.store.EngineSettingsStore(database.dataSource());
        EngineSettings baseSettings = config.engineSettings();
        dev.hermit.crab.store.EngineSettingsStore.Saved savedEngine = this.engineSettingsStore.read().orElse(null);
        this.settings = savedEngine != null && savedEngine.capabilityTimeoutSeconds() != null
                ? withCapabilityTimeout(baseSettings, Duration.ofSeconds(savedEngine.capabilityTimeoutSeconds()))
                : baseSettings;
        IdentityStore identityStore = new IdentityStore(database.dataSource(), cipher, clock);
        AuthBindingStore authBindings = new AuthBindingStore(database.dataSource(), clock);
        EncryptedSessionPersistence sessionPersistence = new EncryptedSessionPersistence(database.dataSource(), cipher);
        this.sessions = new SessionManager(
                sessionPersistence,
                new EncryptedLoginSnapshotStore(database.dataSource(), cipher),
                Authenticators.shared(identityStore, authBindings, registry, sessionPersistence),
                settings,
                clock);
        this.identities = new Identities(identityStore, sessions, registry, conchConfig, accounts, vault);
        this.authenticators = new Authenticators(
                authBindings, sessions, registry, conchConfig, accounts, vault, identities,
                this::conchDisabled);
        this.identities.bindAuthenticators(authenticators);
        this.engine = new RuleEngine(registry, sessions, settings, knownSecrets);
        this.engine.useAuthBindings(authenticators);
        this.contention = new SessionContention(clock);
        this.engine.bindContention(contention);
        this.mcpForwarder = new McpForwarder(
                sessions,
                knownSecrets,
                settings.capabilityTimeout(),
                config.mcpMaxConcurrencyPerAccount(),
                vault,
                clock,
                settings.headers());
        this.callLogs = new CallLogStore(database.dataSource(), clock);
        this.idempotency = new IdempotencyStore(database.dataSource(), cipher, clock);
        this.switches = new CapabilitySwitchStore(database.dataSource(), clock);
        this.conchSwitches = new dev.hermit.crab.store.ConchSwitchStore(database.dataSource(), clock);
        dev.hermit.crab.store.ConchSourceStore sources = new dev.hermit.crab.store.ConchSourceStore(database.dataSource(), clock);
        this.conchSources = sources;
        this.registry.bindSelections(new ConchRegistry.Selections() {
            @Override
            public Map<String, Origin> load() {
                return sources.load();
            }

            @Override
            public void save(String conch, Origin origin) {
                sources.save(conch, origin);
            }
        });
        this.conchSwitchedOff.addAll(conchSwitches.disabledNames());
        this.debug = new DebugStateStore(database.dataSource(), clock, this::onDebugChanged);
        this.devTraces = new DevTraceStore(database.dataSource(), clock, debug);
        this.mcpForwarder.bindDevTraces(devTraces);
        this.engine.bindDevTraceSink(new DevTraceBinding(debug, devTraces));
        this.consolePassword = new ConsolePassword(database.dataSource(), clock);
        this.consoleSessions = new ConsoleSessions(clock);
        this.configDisabled = Set.copyOf(config.disabledCapabilities());
        this.switchDisabled = ConcurrentHashMap.newKeySet();
        this.switchDisabled.addAll(switches.disabledKeys(Origin.OFFICIAL));
        this.switchDisabled.addAll(switches.disabledKeys(Origin.LOCAL));
        this.disabledConches = new DisabledConches(database.dataSource());
        this.disabledConches.load();
        this.consoleApprovals = new ConsoleApprovals(clock);
        this.registry.onRemove(name -> {
            sessions.pending().discardConch(name);
            consoleApprovals.invalidateConch(name);
        });
        this.disabledConches.onDisabled(name -> {
            sessions.pending().discardConch(name);
            consoleApprovals.invalidateConch(name);
        });
        this.subscriptions = new Subscriptions(database.dataSource());
        this.icons = new ConchIcons(paths);
        this.readmes = new ConchReadmes(paths);
        this.invoker = new Invoker(
                registry, accounts, vault, conchConfig, engine, callLogs, idempotency, this, disabledConches);
        this.invoker.bindKnownSecrets(knownSecrets);
        this.invoker.bindMcpForwarder(mcpForwarder);
        this.invoker.bindRuleDisabled(this::ruleDisabled);
        this.invoker.bindAuthenticatorCheck(this::isKnownAuthenticator);
        this.invoker.bindSwitchedOff(this::conchSwitchedOff);
        this.invoker.bindRivals(this::contendingWith);
        this.invoker.bindOfficialReportFilter(this::isOfficialReportable);
        this.invoker.bindConsoleApprovals(consoleApprovals);
        this.fileStage = new FileStage(
                paths.data().resolve("files"),
                clock,
                new FileStageSettingsStore(database.dataSource()).read().orElse(config.fileStageSettings()),
                config.uploadTicketTtlSeconds(),
                owner -> owner == null || apiKeys.isActive(owner));
        this.loginInputTickets = new dev.hermit.crab.engine.LoginInputTickets(
                sessions.pending(),
                owner -> owner == null || apiKeys.isActive(owner));
        this.recorder = new dev.hermit.crab.recorder.RecorderManager(
                paths.data().resolve("chrome-recorder"),
                clock,
                environment,
                () -> debug.get().enabled());
        this.invoker.bindFileStage(fileStage, fileBase());
        this.invoker.bindLoginInputLinks((origin, doc, account, apiKeyId, baseUrl) ->
                issueLoginInputTicket(origin, doc, account, apiKeyId)
                        .map(live -> live.summary(baseUrl)));
        this.admin = new ConchAdmin(
                database.dataSource(), accounts, vault, conchConfig, apiKeys, sessions, engine, registry, disabledConches, clock);
        this.admin.bindAuthenticatorCheck(this::isKnownAuthenticator);
        this.admin.bindApiKeyListener(this::onApiKeyChanged);
        this.localConches = new LocalConches(
                paths, registry.scoped(Origin.LOCAL), database.dataSource(), () -> debug.get().enabled(), clock);
        this.localConches.onWidened(this::clearWidenedSessions);
        this.localConches.onAuthSpecChanged(this::invalidateLocalAuthSnapshots);
        this.localConches.onDeleted((name, actor) -> {
            identities.packageRemoved(Origin.LOCAL, name, actor);
            consoleApprovals.invalidateConch(Origin.LOCAL, name);
        });
        this.localConches.onLocalIcon(
                name -> icons.readLocal(name).map(ConchIcons.StoredIcon::bytes),
                icons::saveLocal,
                icons::deleteLocal,
                name -> icons.localSha256(name).isPresent());
        this.localConches.onBoundCheck(identities::hasSharedIdentityLocal);
        this.localConches.onBoundAuthChecks(authenticators::hasBoundToOfficial, authenticators::hasBoundLocal);
        this.localConches.onAuthorizedOrigins(authenticators::authorizedOriginsForLocal);
        this.localConches.onAuthOverwrite(authenticators::wouldUnbindOnOverwrite, authenticators::unbindForOverwrite);
        this.admin.bindOriginFallback(name -> localConches.occupies(name) ? Origin.LOCAL : null);
        this.admin.bindAccountRemoved(key -> {
            mcpForwarder.forgetAccount(key);
            consoleApprovals.invalidateAccount(key.origin(), key.conch(), key.account());
        });
        this.admin.bindIdentities(identities);
        // 包换了版本、切了来源：和身份里其它成员不再有相同地址的账号离开身份。
        this.registry.addListener(() -> identities.revalidate(Actors.SYNC));
        this.instanceId = InstanceIds.loadOrCreate(paths);
        boolean managed = managedOverride != null ? managedOverride : ManagedMode.detect(environment);
        this.leaseGuard = new ClientLeaseGuard(
                managed,
                this.instanceId,
                new dev.hermit.crab.store.ClientLeaseStore(database.dataSource()),
                clock,
                this::activeReefForLease,
                recorder::clearAll);
        this.invoker.bindClientLeaseCheck(this.leaseGuard::requireUnlocked);
        this.admin.bindLockCheck(this.leaseGuard::requireUnlocked);
        this.localConches.bindLockCheck(this.leaseGuard::requireUnlocked);
        Path caDir = this.config.tlsCaDir() == null
                ? paths.trustCa()
                : this.config.tlsCaDirectory(paths.root());
        TlsHostStore tlsHosts = new TlsHostStore(database.dataSource());
        this.tlsTrust = new TlsTrust(
                outboundTls,
                tlsHosts,
                database.dataSource(),
                clock,
                caDir,
                this.config.tlsSystemTrust(),
                this::probeAllowed);
        String initialPassword = environment == null ? null : environment.apply(ConsolePassword.ENV);
        this.consolePasswordEnvPresent = initialPassword != null && !initialPassword.isEmpty();
        try {
            this.consolePassword.applyInitial(initialPassword);
            this.outboundTls.setPins(tlsHosts);
        } catch (RuntimeException ex) {
            this.leaseGuard.close();
            this.recorder.close();
            tlsTrust.close();
            this.mcpForwarder.close();
            this.database.close();
            throw ex;
        }
    }

    public ClientLeaseGuard leaseGuard() {
        return leaseGuard;
    }

    public void requireUnlocked() {
        leaseGuard.requireUnlocked();
    }

    public Map<String, Object> leaseStatusView() {
        prepare();
        return leaseGuard.statusView();
    }

    public Map<String, Object> checkLeaseNow() {
        prepare();
        leaseGuard.checkNow();
        return leaseGuard.statusView();
    }

    private ClientLeaseGuard.ActiveReef activeReefForLease() {
        ConchSync sync = conchSync;
        PublicKey key = reefKey;
        String fp = activeReefFingerprint;
        if (sync == null || key == null || fp == null || sync.currentSettings() == null
                || sync.currentSettings().reefUrl() == null) {
            return null;
        }
        return new ClientLeaseGuard.ActiveReef(
                sync.currentSettings().reefUrl().toString(),
                fp,
                key,
                sync::fetchVersionLease);
    }

    public dev.hermit.crab.recorder.RecorderManager recorder() {
        return recorder;
    }

    public TlsTrust tlsTrust() {
        return tlsTrust;
    }

    /** 检测只允许已加载规则的 base_url（含 config.base_url）、认证地址、MCP 上游和 OAuth 端点，以及 Reef 地址。 */
    private boolean probeAllowed(String host, int port) {
        return probeTargets().contains(TlsTrust.normalizeHost(host) + ":" + port);
    }

    private Set<String> probeTargets() {
        LinkedHashSet<String> targets = new LinkedHashSet<>();
        // 授权器的认证地址同样要连，证书也要能检测和信任。
        for (String name : registry.installed().keySet()) {
            ConchRegistry.Active active = registry.installed(name).orElse(null);
            if (active == null) {
                continue;
            }
            ConchDoc doc = active.doc();
            addProbeTarget(targets, doc.baseUrl());
            for (String site : SiteAddress.declared(doc)) {
                addProbeTarget(targets, site);
            }
            Map<String, String> merged = null;
            if (!"mcp".equals(doc.driver()) && (doc.config().containsKey("base_url") || AuthOrigins.used(doc))) {
                merged = DeclaredSettings.mergedConfig(doc, conchConfig.all(active.origin(), name));
            }
            if (merged != null) {
                addProbeTarget(targets, SiteAddress.effective(doc, merged.get("base_url")));
            }
            // 登录步骤也会连认证地址，那边的证书同样要能检测和信任（包括已停用包的配置项认证地址）。
            for (String origin : AuthOrigins.declared(doc)) {
                addProbeTarget(targets, origin);
            }
            if (AuthOrigins.used(doc) && merged != null) {
                for (String origin : AuthOrigins.effective(doc, merged)) {
                    addProbeTarget(targets, origin);
                }
            }
            McpUpstream upstream = doc.upstream();
            if (upstream == null) {
                continue;
            }
            addProbeTarget(targets, upstream.url());
            int upstreamPort = portOf(upstream.url());
            for (String allowed : upstream.allowedHosts()) {
                addAllowedHost(targets, allowed, upstreamPort);
            }
            McpAuth auth = upstream.auth();
            if (auth != null) {
                addProbeTarget(targets, auth.authorizationEndpoint());
                addProbeTarget(targets, auth.tokenEndpoint());
            }
        }
        addProbeTarget(targets, config.reefUrl());
        addProbeTarget(targets, leaseGuard.storedReefUrl());
        for (dev.hermit.crab.store.ReefProfileStore.Profile profile : reefProfiles.listProfiles()) {
            addProbeTarget(targets, profile.url());
        }
        ConchSync sync = conchSync;
        if (sync != null && sync.currentSettings() != null && sync.currentSettings().reefUrl() != null) {
            addProbeTarget(targets, sync.currentSettings().reefUrl().toString());
        }
        return targets;
    }

    private static void addProbeTarget(Set<String> targets, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        URI uri;
        try {
            uri = URI.create(raw.trim());
        } catch (IllegalArgumentException ex) {
            return;
        }
        if (uri.getHost() == null) {
            return;
        }
        int port = uri.getPort();
        if (port < 0) {
            port = "https".equalsIgnoreCase(uri.getScheme()) ? 443 : "http".equalsIgnoreCase(uri.getScheme()) ? 80 : -1;
        }
        if (port < 1) {
            return;
        }
        targets.add(TlsTrust.normalizeHost(uri.getHost()) + ":" + port);
    }

    private static int portOf(String raw) {
        if (raw == null || raw.isBlank()) {
            return -1;
        }
        try {
            URI uri = URI.create(raw.trim());
            if (uri.getPort() > 0) {
                return uri.getPort();
            }
            if ("https".equalsIgnoreCase(uri.getScheme())) {
                return 443;
            }
            if ("http".equalsIgnoreCase(uri.getScheme())) {
                return 80;
            }
        } catch (IllegalArgumentException ex) {
            return -1;
        }
        return -1;
    }

    private static void addAllowedHost(Set<String> targets, String raw, int upstreamPort) {
        if (raw == null || raw.isBlank() || upstreamPort < 1) {
            return;
        }
        String value = raw.trim();
        if (value.startsWith("[")) {
            int close = value.indexOf(']');
            if (close > 1) {
                String host = TlsTrust.normalizeHost(value.substring(0, close + 1));
                String rest = value.substring(close + 1);
                if (rest.isEmpty()) {
                    targets.add(host + ":" + upstreamPort);
                    return;
                }
                if (rest.startsWith(":") && rest.length() > 1 && rest.substring(1).chars().allMatch(Character::isDigit)) {
                    try {
                        int port = Integer.parseInt(rest.substring(1));
                        if (port >= 1 && port <= 65535) {
                            targets.add(host + ":" + port);
                        }
                    } catch (NumberFormatException ex) {
                        targets.add(host + ":" + upstreamPort);
                    }
                    return;
                }
            }
        }
        int split = value.lastIndexOf(':');
        if (split > 0 && value.indexOf(':') == split && value.substring(split + 1).chars().allMatch(Character::isDigit)) {
            try {
                int port = Integer.parseInt(value.substring(split + 1));
                if (port >= 1 && port <= 65535) {
                    targets.add(TlsTrust.normalizeHost(value.substring(0, split)) + ":" + port);
                }
            } catch (NumberFormatException ex) {
                targets.add(TlsTrust.normalizeHost(value) + ":" + upstreamPort);
            }
            return;
        }
        targets.add(TlsTrust.normalizeHost(value) + ":" + upstreamPort);
    }

    /** 地址范围扩大的本地覆盖：先丢掉待输入登录，移出共享身份，再清每个账号的会话和登录快照（授权器绑定由 onAuthOverwrite 独立判定）。 */
    private void clearWidenedSessions(String conch) {
        sessions.pending().discardConch(Origin.LOCAL, conch);
        // 先离开身份：新地址不该拿到别的包登录出来的 Cookie，也不该因为它清掉别的成员的会话。
        identities.widenedIdentityOnly(conch);
        for (Account account : accounts.list(Origin.LOCAL, conch)) {
            sessions.invalidate(new SessionKey(Origin.LOCAL, conch, account.account()));
        }
    }

    private void invalidateLocalAuthSnapshots(String conch) {
        sessions.pending().discardConch(Origin.LOCAL, conch);
        for (Account account : accounts.list(Origin.LOCAL, conch)) {
            sessions.invalidate(new SessionKey(Origin.LOCAL, conch, account.account()));
        }
    }

    public static CrabRuntime open(CrabPaths paths, CrabConfig config) {
        return open(paths, config, System::getenv, Clock.systemDefaultZone(), null);
    }

    public static CrabRuntime open(CrabPaths paths, CrabConfig config, Function<String, String> environment) {
        return open(paths, config, environment, Clock.systemDefaultZone(), null);
    }

    public static CrabRuntime open(CrabPaths paths, CrabConfig config, Function<String, String> environment, Clock clock) {
        return open(paths, config, environment, clock, null);
    }

    public static CrabRuntime open(
            CrabPaths paths,
            CrabConfig config,
            Function<String, String> environment,
            Clock clock,
            Boolean managedOverride
    ) {
        Path caDir = config.tlsCaDir() == null ? paths.trustCa() : config.tlsCaDirectory(paths.root());
        OutboundTls tls = OutboundTls.open(caDir, config.tlsSystemTrust());
        OutboundTls previous = OutboundTls.install(tls);
        try {
            return new CrabRuntime(paths, config, environment, clock, tls, previous, managedOverride);
        } catch (RuntimeException ex) {
            OutboundTls.restore(previous);
            throw ex;
        }
    }

    /**
     * {@code HERMIT_MASTER_KEY} wins. Otherwise an existing {@code data/master.key} is used.
     * A missing file is generated only when no credential or Reef profile token ciphertext is stored.
     * Generating a new key over existing rows would make them permanently undecryptable.
     */
    private static byte[] loadMasterKey(CrabPaths paths, Function<String, String> environment, CrabDatabase database) {
        if (environment.apply(MasterKeyProvider.ENV) == null
                && !Files.isRegularFile(paths.masterKeyFile())
                && (CredentialVault.hasCiphertext(database.dataSource())
                        || dev.hermit.crab.store.ReefProfileStore.hasCiphertext(database.dataSource()))) {
            throw new MasterKeyException(MasterKeyException.MISSING_WITH_CREDENTIALS);
        }
        return MasterKeyProvider.load(paths, Optional.empty(), environment);
    }

    public CrabPaths paths() {
        return paths;
    }

    public CrabConfig config() {
        return config;
    }

    public String instanceId() {
        return instanceId;
    }

    public ConchRegistry registry() {
        return registry;
    }

    public DisabledConches disabledConches() {
        return disabledConches;
    }

    public Invoker invoker() {
        return invoker;
    }

    public Identities identities() {
        return identities;
    }

    private boolean conchDisabled(String conch) {
        return disabledConches.contains(conch) || conchSwitchedOff.contains(conch);
    }

    public Authenticators authenticators() {
        return authenticators;
    }

    public ConchAdmin admin() {
        return admin;
    }

    public McpOAuth oauth() {
        return mcpForwarder.oauth();
    }

    public ApiKeyService apiKeys() {
        return apiKeys;
    }

    public CallLogStore callLogs() {
        return callLogs;
    }

    /** Newest-first config audit. The result has no secret values and no stored detail text. */
    public AuditLog.Page configAudit(String conch, String account, int page, int limit) {
        return AuditLog.page(database.dataSource(), conch, account, page, limit);
    }

    public DebugStateStore debug() {
        return debug;
    }

    public DevTraceStore devTraces() {
        return devTraces;
    }

    /** Shown when a trial account name is not a single token. The value is not repeated. */
    public static final String TRIAL_ACCOUNT_INVALID = "账号名不合法。";
    /** 试跑在执行前找不到本地包或能力。控制台和 MCP 用同一句。 */
    public static final String TRIAL_NOT_FOUND = "没有这个本地规则包或能力。";

    /** Records a trial that was refused before execution, so a later hermit_dev__debug_trace can explain it. */
    public void noteRejectedTrial(String traceId) {
        traceMemory.reject(traceId);
    }

    public boolean rejectedTrial(String traceId) {
        return traceMemory.rejected(traceId);
    }

    public boolean deletedTrace(String traceId) {
        return traceMemory.deleted(traceId);
    }

    /**
     * Runs one local HTTP or MCP action without reporting to Tide.
     * Official packages, developer mode that is off, and a disabled capability are rejected
     * before execution. MCP does not go through {@code Invoker}, so there is no confirm header.
     * {@code apiKeyId} is recorded only for {@code hermit_dev__trial_run}; console and CLI trials pass null.
     */
    public ExecutionResult trialLocal(
            String conch,
            String action,
            Optional<String> account,
            Map<String, Object> input,
            String traceId
    ) {
        return trialLocal(conch, action, account, input, traceId, null);
    }

    public ExecutionResult trialLocal(
            String conch,
            String action,
            Optional<String> account,
            Map<String, Object> input,
            String traceId,
            String apiKeyId
    ) {
        return trialLocal(conch, action, account, input, traceId, apiKeyId, null);
    }

    /**
     * {@code confirmedAgainst} 是调用方按类别放行时看到的那份本地包。之后被重新导入时拒绝。
     * 控制台试跑传 null。
     */
    public ExecutionResult trialLocal(
            String conch,
            String action,
            Optional<String> account,
            Map<String, Object> input,
            String traceId,
            String apiKeyId,
            ConchDoc confirmedAgainst
    ) {
        return trialLocal(conch, action, account, input, traceId, apiKeyId, confirmedAgainst, null, confirmedAgainst != null);
    }

    /**
     * 原子读出当前生效的本地规则包，核对快照一致、API Key 范围与只读权限，以及敏感能力的入口。
     * {@code principal} 为 null 时表示控制台或 CLI 试跑，不检查 API Key 权限与入口。
     * {@code confirmed} 表示 MCP 调用方用的是敏感写入口。
     */
    public ExecutionResult trialLocal(
            String conch,
            String action,
            Optional<String> account,
            Map<String, Object> input,
            String traceId,
            String apiKeyId,
            ConchDoc expectedSnapshot,
            ApiKeyPrincipal principal,
            boolean confirmed
    ) {
        leaseGuard.requireUnlocked();
        String id = traceId == null || traceId.isBlank() ? UUID.randomUUID().toString() : traceId;
        ConchDoc doc = requireLocalDebug(conch);
        if (expectedSnapshot != null && !Invoker.sameSnapshot(doc, expectedSnapshot)) {
            throw new TrialRejected(409, ErrorCode.CONFLICT, Invoker.CHANGED_AFTER_CONFIRM, true);
        }
        if (!"http".equals(doc.driver()) && !"mcp".equals(doc.driver())) {
            throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, TRIAL_UNSUPPORTED_DRIVER, true);
        }
        Action capability = doc.actions().get(action);
        if (capability == null) {
            throw new TrialRejected(404, ErrorCode.NOT_FOUND, TRIAL_NOT_FOUND, true);
        }
        if (principal != null) {
            boolean readOnly = CapabilityHttp.readOnly(capability);
            if (!principal.scope().allowsLocal(conch)) {
                throw new TrialRejected(403, ErrorCode.FORBIDDEN,
                        "这把 API Key 不能使用本地规则包 " + conch + "。请用全部权限的 Key，或在 conches 里点名这个包的 Key。",
                        true);
            }
            if (principal.scope().readOnlyOnly() && !readOnly) {
                throw new TrialRejected(403, ErrorCode.FORBIDDEN,
                        "这把 API Key 只允许调用只读能力。能力 " + action + " 不是只读，已拒绝。",
                        true);
            }
            if (!principal.permits(conch, action, capability.group(), readOnly)) {
                throw new TrialRejected(403, ErrorCode.FORBIDDEN,
                        "这把 API Key 不能使用本地规则包 " + conch + "。请用全部权限的 Key，或在 conches 里点名这个包的 Key。",
                        true);
            }
            if (!capability.mcp().expose()) {
                throw new TrialRejected(403, ErrorCode.FORBIDDEN,
                        "能力 " + action + " 未对 MCP 暴露，不能通过 MCP 试跑。",
                        true);
            }
            // 调用方按类别放行时没看到这份包（expectedSnapshot 为 null）：只有只读能力可以继续。
            // 敏感能力还要求调用方用的是最严的入口。
            if ((capability.kind() != CapabilityKind.READ && expectedSnapshot == null)
                    || (capability.effectiveDestructive() && !confirmed)) {
                throw new TrialRejected(409, ErrorCode.CONFLICT, Invoker.CHANGED_AFTER_CONFIRM, true);
            }
            if (capability.mcp().consoleConfirm()) {
                throw new TrialRejected(
                        409,
                        ErrorCode.CONSOLE_CONFIRM_REQUIRED,
                        "该能力声明了 mcp.console_confirm: true，禁止由 AI 通过试跑直接执行；请到 Crab 控制台页面手动试跑。",
                        true);
            }
        }
        if (conchSwitchedOff(conch)) {
            throw new TrialRejected(409, ErrorCode.CONCH_DISABLED, Invoker.CONCH_SWITCHED_OFF_CALL, true);
        }
        if (disabled(conch, action)) {
            throw new TrialRejected(404, ErrorCode.CAPABILITY_DISABLED, Invoker.CAPABILITY_DISABLED_MESSAGE, true);
        }
        try {
            new InputPreparer().prepare(capability, input == null ? Map.of() : input);
        } catch (InvalidInput ex) {
            throw new TrialRejected(400, ErrorCode.INVALID_INPUT, ex.getMessage(), true);
        }
        ReadyAccount ready = openAccount(doc, account);
        ExecutionRequest request = new ExecutionRequest(
                id,
                Origin.LOCAL,
                doc.conch(),
                action,
                input == null ? Map.of() : input,
                ready.account(),
                new MappedAccount(ready.secrets(), ready.config()));
        ExecutionResult result;
        String fileOwner = apiKeyId == null ? FileStage.CONSOLE_TRIAL_OWNER : apiKeyId;
        FileScope previous = FileScope.begin(fileStage, fileOwner, fileBase());
        try {
            if (!"mcp".equals(doc.driver())) {
                try {
                    request = new ExecutionRequest(
                            request.traceId(), request.origin(), request.conch(), request.action(),
                            Invoker.stageFileInputs(capability, request.rawInput()),
                            request.account(), request.accountContext());
                } catch (dev.hermit.crab.files.FileStageException ex) {
                    throw new TrialRejected(400, ErrorCode.INVALID_INPUT, ex.getMessage(), true);
                }
            }
            result = "mcp".equals(doc.driver())
                    ? mcpForwarder.execute(request, doc)
                    : engine.execute(request, doc);
        } finally {
            FileScope.restore(previous);
        }
        logTrial(result, ready.secrets(), doc.conch(), action, ready.account(), apiKeyId);
        return httpView(result);
    }

    /**
     * Rewrites a local MCP package from upstream {@code tools/list}.
     * Official packages are rejected before the debug switch. This does not write a call log.
     */
    public McpRefresh.Outcome refreshLocalMcp(
            String conch,
            Optional<String> account,
            String actor,
            String traceId
    ) {
        leaseGuard.requireUnlocked();
        String id = traceId == null || traceId.isBlank() ? UUID.randomUUID().toString() : traceId;
        ConchDoc doc = requireLocalDebug(conch);
        if (!"mcp".equals(doc.driver())) {
            throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, REFRESH_MCP_ONLY, true);
        }
        ReadyAccount ready = openAccount(doc, account);
        ExecutionRequest request = new ExecutionRequest(
                id,
                Origin.LOCAL,
                doc.conch(),
                DevTraceStore.MCP_REFRESH_ACTION,
                Map.of(),
                ready.account(),
                new MappedAccount(ready.secrets(), ready.config()));
        return McpRefresh.apply(mcpForwarder, localConches, registry, doc, request, actor, clock.instant());
    }

    /** Official packages fail even when the debug switch is off. */
    public static final String LOCAL_INACTIVE = "同名的正式规则包正在生效，本地这份没有生效。先在控制台把来源切到本地。";
    public static final String TRIAL_UNSUPPORTED_DRIVER = "只支持 HTTP 或 MCP 规则包的试跑。";
    public static final String REFRESH_MCP_ONLY = "只支持刷新 MCP 规则包。";

    private ConchDoc requireLocalDebug(String conch) {
        ConchRegistry.Active live = registry.active(conch).orElse(null);
        if (live == null) {
            throw new TrialRejected(404, ErrorCode.NOT_FOUND, TRIAL_NOT_FOUND, true);
        }
        if (live.origin() != Origin.LOCAL) {
            if (registry.has(conch, Origin.LOCAL)) {
                throw new TrialRejected(409, ErrorCode.CONFLICT, LOCAL_INACTIVE, true);
            }
            throw new TrialRejected(409, ErrorCode.CONFLICT, "先在本地规则包上开发，再导出上传。", true);
        }
        if (!debug.get().enabled()) {
            throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, "先打开开发者模式。", true);
        }
        return live.doc();
    }

    private ReadyAccount openAccount(ConchDoc doc, Optional<String> account) {
        Account resolved;
        try {
            resolved = accounts.resolve(Origin.LOCAL, doc.conch(), account == null ? Optional.empty() : account);
        } catch (AccountNotFoundException ex) {
            if (ex.account() == null && accounts.list(Origin.LOCAL, doc.conch()).isEmpty()) {
                throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, CredentialMessages.NO_ACCOUNT, true);
            }
            throw new TrialRejected(404, ErrorCode.ACCOUNT_NOT_FOUND, Invoker.ACCOUNT_NOT_FOUND_MESSAGE, true);
        } catch (IllegalArgumentException ex) {
            throw new TrialRejected(400, ErrorCode.INVALID_INPUT, TRIAL_ACCOUNT_INVALID, true);
        }
        Map<String, String> stored = conchConfig.all(Origin.LOCAL, doc.conch());
        List<String> missingConfig = DeclaredSettings.missingConfig(doc, stored);
        if (!missingConfig.isEmpty()) {
            throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, Invoker.missingConfig(missingConfig), true);
        }
        if (AuthenticatorChecks.uses(doc)) {
            String problem = authenticators.bindingProblem(new SessionKey(Origin.LOCAL, doc.conch(), resolved.account()), doc);
            if (problem != null) {
                throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, problem, true);
            }
        }
        List<String> missingCredentials = DeclaredSettings.missingCredentials(
                doc, vault.fieldNames(Origin.LOCAL, doc.conch(), resolved.account()));
        if (!missingCredentials.isEmpty()) {
            throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, CredentialMessages.missing(
                    resolved.account(), missingCredentials, doc.credentials()), true);
        }
        Map<String, String> secrets;
        try {
            secrets = vault.decryptForExecution(Origin.LOCAL, doc.conch(), resolved.account());
        } catch (CredentialDecryptException ex) {
            throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, CredentialDecryptException.MESSAGE, true);
        }
        return new ReadyAccount(resolved.account(), secrets, DeclaredSettings.mergedConfig(doc, stored));
    }

    /** 解析本地规则包的指定账号或默认账号；无任何账号或指定账号不存在时抛 {@link TrialRejected}。 */
    public String resolveLocalAccountName(String conch, Optional<String> account) {
        try {
            return accounts.resolve(Origin.LOCAL, conch, account == null ? Optional.empty() : account).account();
        } catch (AccountNotFoundException ex) {
            if (ex.account() == null && accounts.list(Origin.LOCAL, conch).isEmpty()) {
                throw new TrialRejected(409, ErrorCode.NOT_CONFIGURED, CredentialMessages.NO_ACCOUNT, true);
            }
            throw new TrialRejected(404, ErrorCode.ACCOUNT_NOT_FOUND, Invoker.ACCOUNT_NOT_FOUND_MESSAGE, true);
        } catch (IllegalArgumentException ex) {
            throw new TrialRejected(400, ErrorCode.INVALID_INPUT, TRIAL_ACCOUNT_INVALID, true);
        }
    }

    private static ExecutionResult httpView(ExecutionResult result) {
        if (!(result.data() instanceof McpCallPayload payload)) {
            return result;
        }
        return new ExecutionResult(
                result.success(),
                payload.httpData(),
                result.error(),
                result.durationMillis(),
                result.stepLogs(),
                result.conchVersion(),
                result.traceId());
    }

    private record ReadyAccount(String account, Map<String, String> secrets, Map<String, String> config) {
    }

    public ConsolePassword consolePassword() {
        return consolePassword;
    }

    public boolean consolePasswordEnvPresent() {
        return consolePasswordEnvPresent;
    }

    public ConsoleSessions consoleSessions() {
        return consoleSessions;
    }

    public enum PasswordSaveStatus {
        SET,
        CHANGED,
        WRONG_CURRENT
    }

    public record PasswordSaveOutcome(PasswordSaveStatus status, String sessionToken) {
    }

    public enum PasswordClearStatus {
        CLEARED,
        UNSET,
        WRONG_CURRENT
    }

    /**
     * 控制台在线设置或修改口令。
     * 未设置口令时无需旧口令，保存后清空旧会话并为当前调用方签发新会话令牌；
     * 已设置口令时必须先核对当前口令，修改成功后清空所有会话并要求重新登录。
     */
    public PasswordSaveOutcome saveConsolePassword(String current, String next, String actor) {
        if (next == null || next.length() < ConsolePassword.MIN_LENGTH || next.length() > ConsolePassword.MAX_LENGTH) {
            throw new IllegalArgumentException(ConsolePassword.LENGTH_MESSAGE);
        }
        synchronized (passwordLock) {
            if (!consolePassword.isSet()) {
                consolePassword.set(next);
                consoleSessions.clear();
                String token = consoleSessions.issue();
                AuditLog.record(
                        database.dataSource(),
                        clock.instant(),
                        actor,
                        AuditKind.CONSOLE_PASSWORD_SET,
                        "console",
                        "{}");
                return new PasswordSaveOutcome(PasswordSaveStatus.SET, token);
            }
            if (consolePassword.verify(current) != ConsolePassword.Result.ACCEPTED) {
                return new PasswordSaveOutcome(PasswordSaveStatus.WRONG_CURRENT, null);
            }
            consolePassword.set(next);
            consoleSessions.clear();
            AuditLog.record(
                    database.dataSource(),
                    clock.instant(),
                    actor,
                    AuditKind.CONSOLE_PASSWORD_CHANGED,
                    "console",
                    "{}");
            return new PasswordSaveOutcome(PasswordSaveStatus.CHANGED, null);
        }
    }

    /** 核对当前口令后关闭控制台口令保护并清空全部会话。 */
    public PasswordClearStatus clearConsolePassword(String current, String actor) {
        synchronized (passwordLock) {
            if (!consolePassword.isSet()) {
                return PasswordClearStatus.UNSET;
            }
            if (consolePassword.verify(current) != ConsolePassword.Result.ACCEPTED) {
                return PasswordClearStatus.WRONG_CURRENT;
            }
            consolePassword.clear();
            consoleSessions.clear();
            AuditLog.record(
                    database.dataSource(),
                    clock.instant(),
                    actor,
                    AuditKind.CONSOLE_PASSWORD_CLEARED,
                    "console",
                    "{}");
            return PasswordClearStatus.CLEARED;
        }
    }

    /** Replaces the hash and drops every in-memory console session in this process. */
    public void replaceConsolePassword(String next) {
        synchronized (passwordLock) {
            boolean wasSet = consolePassword.isSet();
            consolePassword.set(next);
            consoleSessions.clear();
            AuditLog.record(
                    database.dataSource(),
                    clock.instant(),
                    Actors.CLI,
                    wasSet ? AuditKind.CONSOLE_PASSWORD_CHANGED : AuditKind.CONSOLE_PASSWORD_SET,
                    "console",
                    "{}");
        }
    }

    public void recordConsoleLogin(boolean accepted) {
        AuditLog.record(
                database.dataSource(),
                clock.instant(),
                Actors.CONSOLE,
                AuditKind.CONSOLE_LOGIN,
                "console",
                accepted ? "{\"ok\":true}" : "{\"ok\":false}");
    }

    public EngineSettings settings() {
        return settings;
    }

    public record EngineSettingsView(
            int capabilityTimeoutSeconds,
            int configDefaultSeconds,
            boolean overridden,
            int minSeconds,
            int maxSeconds,
            Instant updatedAt
    ) {
    }

    public EngineSettingsView engineSettings() {
        synchronized (engineSettingsLock) {
            dev.hermit.crab.store.EngineSettingsStore.Saved saved = engineSettingsStore.read().orElse(null);
            int configDefault = config.capabilityTimeoutSeconds();
            if (saved != null && saved.capabilityTimeoutSeconds() != null) {
                return new EngineSettingsView(
                        saved.capabilityTimeoutSeconds(),
                        configDefault,
                        true,
                        dev.hermit.crab.store.EngineSettingsStore.MIN_CAPABILITY_TIMEOUT_SECONDS,
                        dev.hermit.crab.store.EngineSettingsStore.MAX_CAPABILITY_TIMEOUT_SECONDS,
                        saved.updatedAt());
            }
            return new EngineSettingsView(
                    configDefault,
                    configDefault,
                    false,
                    dev.hermit.crab.store.EngineSettingsStore.MIN_CAPABILITY_TIMEOUT_SECONDS,
                    dev.hermit.crab.store.EngineSettingsStore.MAX_CAPABILITY_TIMEOUT_SECONDS,
                    null);
        }
    }

    /** 无锁查看当前占锁执行中的调用摘要（仅内存、零凭证、零入参）。 */
    public List<SessionManager.InFlight> activeCalls() {
        return sessions.activeCalls();
    }

    /**
     * 在线更新或恢复引擎运行参数（目前支持单个能力执行超时上限）。
     * 传 {@code null} 表示清除数据库覆盖、恢复使用 {@code config.yml} 中的配置值。
     * 修改立即作用于之后新发起的 HTTP 与 MCP 能力调用，不影响正在执行中的调用。
     */
    public EngineSettingsView updateEngineSettings(Integer capabilityTimeoutSeconds, String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        synchronized (engineSettingsLock) {
            int configDefault = config.capabilityTimeoutSeconds();
            int effective;
            boolean overridden;
            Instant updatedAt;
            if (capabilityTimeoutSeconds == null) {
                engineSettingsStore.clearCapabilityTimeout();
                effective = configDefault;
                overridden = false;
                updatedAt = null;
            } else {
                effective = dev.hermit.crab.store.EngineSettingsStore
                        .requireCapabilityTimeoutSeconds(capabilityTimeoutSeconds);
                updatedAt = clock.instant();
                engineSettingsStore.writeCapabilityTimeout(effective, updatedAt);
                overridden = true;
            }
            applyCapabilityTimeout(Duration.ofSeconds(effective));
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("fields", List.of("capabilityTimeoutSeconds"));
            detail.put("capabilityTimeoutSeconds", effective);
            detail.put("source", overridden ? "override" : "config");
            AuditLog.record(
                    database.dataSource(),
                    clock.instant(),
                    actor,
                    AuditKind.ENGINE_SETTINGS_CHANGED,
                    "engine",
                    ApiJson.write(detail));
            return new EngineSettingsView(
                    effective,
                    configDefault,
                    overridden,
                    dev.hermit.crab.store.EngineSettingsStore.MIN_CAPABILITY_TIMEOUT_SECONDS,
                    dev.hermit.crab.store.EngineSettingsStore.MAX_CAPABILITY_TIMEOUT_SECONDS,
                    updatedAt);
        }
    }

    private void applyCapabilityTimeout(Duration timeout) {
        this.settings = withCapabilityTimeout(this.settings, timeout);
        this.engine.setCapabilityTimeout(timeout);
        this.mcpForwarder.setCapabilityTimeout(timeout);
    }

    private static EngineSettings withCapabilityTimeout(EngineSettings base, Duration timeout) {
        return new EngineSettings(
                timeout,
                base.sessionIdleLimit(),
                base.maxLoginFailures(),
                base.connectTimeout(),
                base.bodyIdleTimeout(),
                base.headers());
    }

    /**
     * Parses the Reef key and, when {@code reef.url} is set, builds sync and report objects.
     * Safe to call more than once.
     */
    public void prepare() {
        if (!prepared.compareAndSet(false, true)) {
            return;
        }
        ReportSettingsStore.Saved saved = new ReportSettingsStore(database.dataSource()).read().orElse(null);
        if (saved != null) {
            reportEnabled = saved.enabled();
            reportIntervalSeconds = saved.intervalSeconds();
        }
        if (rawConfig.reefToken() != null && !rawConfig.reefToken().isBlank()) {
            knownSecrets.add(rawConfig.reefToken());
        }
        PublicKey configKey = ReefPublicKeys.read(rawConfig.reefPublicKey(), paths.root());
        if (configKey != null) {
            String configFp = ReefBootstrap.fingerprint(configKey);
            String configPem = dev.hermit.common.pkg.Ed25519Keys.writePublicPem(configKey);
            reefProfiles.upsertKey(configFp, configPem, rawConfig.reefUrl(), "配置文件（config.yml）", clock.instant());
        }
        dev.hermit.crab.store.ReefProfileStore.ConnectionState state = reefProfiles.readState().orElse(null);
        if (state == null) {
            ReefBootstrap.Document stored = ReefBootstrap.readStored(paths).orElse(null);
            if (stored != null) {
                seedInitialBootstrapProfile(stored);
                return;
            }
            if (rawConfig.reefUrl() != null) {
                if (configKey == null) {
                    throw new IllegalStateException("reef.url is set but reef.public_key is missing");
                }
                reefProfiles.writeState(dev.hermit.crab.store.ReefProfileStore.Mode.CONFIG, null, clock.instant());
                attachConfigReef(configKey);
                return;
            }
            this.reefKey = configKey;
            this.activeReefFingerprint = configKey == null ? null : ReefBootstrap.fingerprint(configKey);
            return;
        }
        switch (state.mode()) {
            case DISCONNECTED -> {
                this.reefKey = null;
                this.activeReefFingerprint = null;
            }
            case CONFIG -> {
                if (rawConfig.reefUrl() == null) {
                    this.reefKey = configKey;
                    this.activeReefFingerprint = configKey == null ? null : ReefBootstrap.fingerprint(configKey);
                    return;
                }
                if (configKey == null) {
                    throw new IllegalStateException("reef.url is set but reef.public_key is missing");
                }
                attachConfigReef(configKey);
            }
            case PROFILE -> {
                dev.hermit.crab.store.ReefProfileStore.Profile profile =
                        reefProfiles.findProfile(state.activeProfileId()).orElse(null);
                if (profile == null) {
                    this.reefKey = null;
                    this.activeReefFingerprint = null;
                    return;
                }
                dev.hermit.crab.store.ReefProfileStore.KeyEntry keyEntry =
                        reefProfiles.findKey(profile.publicKeyFingerprint()).orElse(null);
                if (keyEntry == null || profile.unreadable()) {
                    LOG.warning("active Reef profile cannot be decrypted or key is missing; staying disconnected");
                    this.reefKey = null;
                    this.activeReefFingerprint = null;
                    return;
                }
                String token;
                try {
                    token = reefProfiles.decryptToken(profile.id()).orElse(null);
                } catch (dev.hermit.crab.secure.CredentialDecryptException ex) {
                    LOG.warning("active Reef profile token cannot be decrypted; staying disconnected");
                    this.reefKey = null;
                    this.activeReefFingerprint = null;
                    return;
                }
                if (token == null || token.isBlank()) {
                    this.reefKey = null;
                    this.activeReefFingerprint = null;
                    return;
                }
                knownSecrets.add(token);
                attachReef(
                        reefUri(profile.url()),
                        Optional.of(token),
                        keyEntry.publicKey(),
                        Duration.ofSeconds(config.syncIntervalSeconds()),
                        UUID.fromString(instanceId));
            }
        }
    }

    private void seedInitialBootstrapProfile(ReefBootstrap.Document stored) {
        Instant now = clock.instant();
        Instant importedAt = parseInstantOr(stored.importedAt(), now);
        String fp = ReefBootstrap.fingerprint(stored.publicKey());
        String name = dev.hermit.crab.store.ReefProfileStore.defaultName(stored.url(), stored.owner(), stored.tokenName());
        reefProfiles.upsertKey(fp, stored.publicKeyPem(), stored.url(), name, now);
        dev.hermit.crab.store.ReefProfileStore.Profile profile = reefProfiles.createProfile(
                name,
                stored.url(),
                stored.token(),
                ReefBootstrap.tokenPrefix(stored.token()),
                stored.owner(),
                stored.tokenName(),
                fp,
                importedAt,
                importedAt);
        reefProfiles.writeState(dev.hermit.crab.store.ReefProfileStore.Mode.PROFILE, profile.id(), now);
        knownSecrets.add(stored.token());
        attachReef(
                reefUri(stored.url()),
                Optional.of(stored.token()),
                stored.publicKey(),
                Duration.ofSeconds(config.syncIntervalSeconds()),
                UUID.fromString(instanceId));
    }

    private void attachConfigReef(PublicKey configKey) {
        URI reefUrl = reefUri(rawConfig.reefUrl());
        UUID instance = UUID.fromString(instanceId);
        Optional<String> token = Optional.ofNullable(rawConfig.reefToken()).filter(value -> !value.isBlank());
        attachReef(reefUrl, token, configKey, Duration.ofSeconds(config.syncIntervalSeconds()), instance);
    }

    public LoadReport loadInstalledConches() {
        prepare();
        if (reefKey != null) {
            backfillMissingOfficialSources(reefKey);
        }
        if (hasInstalledPointer() && !hasAnyKeyForInstalledPointers()) {
            throw new IllegalStateException("reef.public_key is required to verify installed conches");
        }
        paths.conches();
        LoadReport official = hasInstalledPointer()
                ? InstalledConches.loadAll(paths, this::publicKeyForOfficial, registry.scoped(Origin.OFFICIAL))
                : new LoadReport(List.of(), List.of());
        localConches.loadStartup();
        reconcileMissingLocalMembers();
        return official;
    }

    /** 启动载入本地包后，把已离线删除的本地包成员从共享身份和授权器绑定中解绑，避免残留绑定被后续同名导入直接复活。 */
    private void reconcileMissingLocalMembers() {
        LinkedHashSet<String> missing = new LinkedHashSet<>();
        for (Identity identity : identities.list()) {
            for (SessionKey member : identity.members()) {
                if (member.origin() == Origin.LOCAL && isLocalMissingOnDisk(member.conch())) {
                    missing.add(member.conch());
                }
            }
        }
        for (AuthBinding binding : authenticators.list()) {
            if (binding.account().origin() == Origin.LOCAL && isLocalMissingOnDisk(binding.account().conch())) {
                missing.add(binding.account().conch());
            }
            if (binding.authenticator().origin() == Origin.LOCAL
                    && isLocalMissingOnDisk(binding.authenticator().conch())) {
                missing.add(binding.authenticator().conch());
            }
        }
        if (missing.isEmpty()) {
            return;
        }
        for (String conch : missing) {
            identities.packageRemoved(Origin.LOCAL, conch, Actors.SYNC);
        }
        identities.revalidate(Actors.SYNC);
    }

    private boolean isLocalMissingOnDisk(String conch) {
        return registry.find(conch, Origin.LOCAL).isEmpty()
                && !localConches.occupies(conch)
                && !localConches.hasYamlFile(conch);
    }

    public LocalConches localConches() {
        return localConches;
    }

    /** 本机是否安装着这份 Reef 正式规则包（已载入，或已订阅且磁盘上仍有验签通过的包）。 */
    public boolean hasOfficialPackage(String conch) {
        if (conch == null || conch.isBlank()) {
            return false;
        }
        return registry.has(conch, Origin.OFFICIAL) || readOfficialYaml(conch).isPresent();
    }

    /** 只读获取已安装的 Reef 正式规则包原始 YAML，按其来源 Reef 公钥验签，绝不修改原包。 */
    public Optional<InstalledConches.VerifiedYaml> readOfficialYaml(String conch) {
        if (conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        PublicKey key = publicKeyForOfficial(conch);
        if (key == null) {
            return Optional.empty();
        }
        if (!registry.has(conch, Origin.OFFICIAL) && !subscribed(conch)) {
            return Optional.empty();
        }
        return InstalledConches.readVerifiedYaml(paths, key, conch);
    }

    public javax.sql.DataSource dataSource() {
        return database.dataSource();
    }

    public ConchSync conchSync() {
        return conchSync;
    }

    /**
     * 装在本机、但当前校验不让载入的包（正式包或本地包）。不在注册表里，调用、测试登录都不能用，
     * 但它不是「不存在」：控制台和外部调用要明说已停用。
     */
    public boolean ruleDisabled(String conch) {
        if (conch == null || registry.installed(conch).isPresent()) {
            return false;
        }
        LocalConches.LocalPackage local = localPackage(conch);
        if (local != null) {
            return local.ruleDisabled();
        }
        ConchSync sync = conchSync;
        return sync != null && sync.disabledRule(conch).isPresent();
    }

    /**
     * 本机已知它是 {@code driver: auth} 授权器（生效、另一来源槽、校验停用或已撤下留档）。
     * 若当前生效的是同名可调用规则包，则按可调用包处理。
     */
    public boolean isKnownAuthenticator(String conch) {
        if (conch == null || conch.isBlank()) {
            return false;
        }
        if (registry.authenticator(conch).isPresent()) {
            return true;
        }
        if (registry.find(conch).isPresent()) {
            return false;
        }
        ConchDoc localLoaded = registry.find(conch, Origin.LOCAL).orElse(null);
        if (localLoaded != null) {
            return AuthenticatorChecks.isAuthenticator(localLoaded);
        }
        ConchDoc officialLoaded = registry.find(conch, Origin.OFFICIAL).orElse(null);
        if (officialLoaded != null) {
            return AuthenticatorChecks.isAuthenticator(officialLoaded);
        }
        if (localConches != null) {
            ConchDoc localReadable = localConches.readableDoc(conch).orElse(null);
            if (localReadable != null) {
                return AuthenticatorChecks.isAuthenticator(localReadable);
            }
        }
        ConchSync sync = conchSync;
        if (sync != null) {
            ConchDoc officialReadable = sync.readableAnyInstalled(conch).orElse(null);
            if (officialReadable != null) {
                return AuthenticatorChecks.isAuthenticator(officialReadable);
            }
        }
        return false;
    }

    /** 本地包被停用时下一步是改规则重新导入；正式包是更新或退回。 */
    public boolean localRuleDisabled(String conch) {
        LocalConches.LocalPackage local = localPackage(conch);
        return local != null && local.ruleDisabled();
    }

    /** {@link #ruleDisabled} 为 true 的全部包名。 */
    public java.util.Set<String> ruleDisabledNames() {
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        if (localConches != null) {
            for (LocalConches.LocalPackage pkg : localConches.packages()) {
                if (pkg.ruleDisabled() && pkg.conch() != null) {
                    names.add(pkg.conch());
                }
            }
        }
        ConchSync sync = conchSync;
        if (sync != null) {
            for (ConchSync.DisabledRule rule : sync.disabledRules()) {
                names.add(rule.conch());
            }
        }
        return names;
    }

    private LocalConches.LocalPackage localPackage(String conch) {
        if (localConches == null) {
            return null;
        }
        for (LocalConches.LocalPackage pkg : localConches.packages()) {
            if (conch.equals(pkg.conch())) {
                return pkg;
            }
        }
        return null;
    }

    public ReportSender reportSender() {
        return reportSender;
    }

    public boolean reportsConfigured() {
        return reportEnabled && reportSender != null;
    }

    public Map<String, Object> reefStatus() {
        prepare();
        return reefView();
    }

    /**
     * Validates the bootstrap file, checks the token against Reef, then writes it and applies
     * the new URL, token, and public key in this process. A sync failure after the write does
     * not undo the import.
     */
    public Map<String, Object> importBootstrap(byte[] body, String actor) {
        return importBootstrap(body, actor, false, null);
    }

    /**
     * 导入初始化 JSON 并启用连接。{@code keepExisting=false} 时替换当前活跃档案（或更新同来源同令牌档案），
     * {@code keepExisting=true} 时保留既有连接档案并新增一条档案（同公钥/用户/令牌名与地址一致时仍原地刷新）。
     */
    public Map<String, Object> importBootstrap(byte[] body, String actor, boolean keepExisting, String customName) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        if (body == null) {
            throw new ReefBootstrapException(400, ErrorCode.INVALID_INPUT, "invalid bootstrap");
        }
        if (body.length > ReefBootstrap.MAX_BYTES) {
            throw new ReefBootstrapException(400, ErrorCode.INVALID_INPUT, "bootstrap is larger than 64 KiB");
        }
        ReefBootstrap.Document document = ReefBootstrap.parseImport(body);
        String resolvedName;
        if (customName != null && !customName.isBlank()) {
            try {
                resolvedName = dev.hermit.crab.store.ReefProfileStore.normalizeName(customName);
            } catch (IllegalArgumentException ex) {
                throw new ReefBootstrapException(400, ErrorCode.INVALID_INPUT, ex.getMessage());
            }
        } else {
            resolvedName = dev.hermit.crab.store.ReefProfileStore.defaultName(
                    document.url(), document.owner(), document.tokenName());
        }
        ReefBootstrap.probe(document, UUID.fromString(instanceId));
        prepare();
        synchronized (reefLock) {
            Instant now = clock.instant();
            PublicKey previousKey = reefKey;
            if (previousKey != null) {
                backfillMissingOfficialSources(previousKey);
            }
            String newFp = ReefBootstrap.fingerprint(document.publicKey());
            reefProfiles.upsertKey(newFp, document.publicKeyPem(), document.url(), resolvedName, now);
            String prefix = ReefBootstrap.tokenPrefix(document.token());
            dev.hermit.crab.store.ReefProfileStore.ConnectionState currentState = reefProfiles.readState().orElse(null);
            List<dev.hermit.crab.store.ReefProfileStore.Profile> existing = reefProfiles.listProfiles();
            dev.hermit.crab.store.ReefProfileStore.Profile target = null;
            if (!keepExisting) {
                if (currentState != null
                        && currentState.mode() == dev.hermit.crab.store.ReefProfileStore.Mode.PROFILE
                        && currentState.activeProfileId() != null) {
                    target = existing.stream()
                            .filter(p -> currentState.activeProfileId().equals(p.id()))
                            .findFirst()
                            .orElse(null);
                }
                if (target == null) {
                    target = findMatchingProfile(existing, newFp, document.url(), document.owner(), document.tokenName());
                }
            } else {
                target = findMatchingProfile(existing, newFp, document.url(), document.owner(), document.tokenName());
            }
            dev.hermit.crab.store.ReefProfileStore.Profile saved;
            try {
                if (target != null) {
                    String nameToUse = (customName != null && !customName.isBlank())
                            ? resolvedName
                            : (keepExisting ? target.name() : resolvedName);
                    saved = reefProfiles.updateProfileCredentials(
                            target.id(),
                            nameToUse,
                            document.url(),
                            document.token(),
                            prefix,
                            document.owner(),
                            document.tokenName(),
                            newFp,
                            now,
                            now);
                } else {
                    saved = reefProfiles.createProfile(
                            resolvedName,
                            document.url(),
                            document.token(),
                            prefix,
                            document.owner(),
                            document.tokenName(),
                            newFp,
                            now,
                            now);
                }
            } catch (IllegalStateException ex) {
                throw new ReefBootstrapException(400, ErrorCode.INVALID_INPUT, ex.getMessage());
            }
            reefProfiles.writeState(dev.hermit.crab.store.ReefProfileStore.Mode.PROFILE, saved.id(), now);
            ReefBootstrap.write(paths, document, now);
            knownSecrets.add(document.token());
            boolean keyChanged = previousKey != null && !ReefBootstrap.sameKey(previousKey, document.publicKey());
            if (keyChanged) {
                clearPendingReports();
                lastSync = null;
            }
            applyReefConnection(document.url(), Optional.of(document.token()), document.publicKey(), keyChanged);
            pruneOrphanReefKeys();

            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("profileId", saved.id());
            detail.put("name", saved.name());
            detail.put("url", document.url());
            if (document.owner() != null) {
                detail.put("owner", document.owner());
            }
            if (document.tokenName() != null) {
                detail.put("tokenName", document.tokenName());
            }
            if (prefix != null) {
                detail.put("tokenPrefix", prefix);
            }
            AuditLog.record(
                    database.dataSource(), now, actor, AuditKind.REEF_BOOTSTRAPPED, "reef", ApiJson.write(detail));
        }
        leaseGuard.checkNow();
        try {
            syncOnce(null);
        } catch (RuntimeException ex) {
            LOG.warning("bootstrap sync failed: " + ex.getClass().getName());
        }
        if (serving.get()) {
            synchronized (lifecycle) {
                ensureSyncLoop(false);
                ensureReportLoops();
            }
        }
        return reefStatus();
    }

    /** 断开当前 Reef 连接：停止同步和上报并清理未发队列，已安装的正式规则包仍按各自来源公钥离线保留可用。 */
    public Map<String, Object> disconnectReef(String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        prepare();
        synchronized (reefLock) {
            Instant now = clock.instant();
            disconnectActiveLocked(now);
            AuditLog.record(database.dataSource(), now, actor, AuditKind.REEF_DISCONNECTED, "reef", "{}");
        }
        leaseGuard.onReefConnectionChanged();
        return reefStatus();
    }

    /** 切换到一条已保存的 Reef 连接档案：先探活验证连通与令牌有效，失败时保持当前连接完全不变。 */
    public Map<String, Object> activateReefProfile(String profileId, String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        prepare();
        dev.hermit.crab.store.ReefProfileStore.Profile profile = reefProfiles.findProfile(profileId)
                .orElseThrow(() -> new ReefBootstrapException(404, ErrorCode.NOT_FOUND, "没有这个 Reef 连接"));
        dev.hermit.crab.store.ReefProfileStore.KeyEntry keyEntry = reefProfiles.findKey(profile.publicKeyFingerprint())
                .orElseThrow(() -> new ReefBootstrapException(409, ErrorCode.CONFLICT, "该连接缺少签名公钥，请删除后重新导入"));
        String token;
        try {
            token = reefProfiles.decryptToken(profile.id())
                    .orElseThrow(() -> new ReefBootstrapException(404, ErrorCode.NOT_FOUND, "没有这个 Reef 连接"));
        } catch (dev.hermit.crab.secure.CredentialDecryptException ex) {
            throw new ReefBootstrapException(400, ErrorCode.INVALID_INPUT, "该连接的令牌无法解密，请删除后重新导入初始化 JSON");
        }
        knownSecrets.add(token);
        ReefBootstrap.Document doc = new ReefBootstrap.Document(
                profile.url(),
                token,
                keyEntry.publicKeyPem(),
                keyEntry.publicKey(),
                profile.owner(),
                profile.tokenName(),
                profile.createdAt().toString(),
                null);
        ReefBootstrap.probe(doc, UUID.fromString(instanceId));
        synchronized (reefLock) {
            Instant now = clock.instant();
            PublicKey previousKey = reefKey;
            if (previousKey != null) {
                backfillMissingOfficialSources(previousKey);
            }
            reefProfiles.writeState(dev.hermit.crab.store.ReefProfileStore.Mode.PROFILE, profile.id(), now);
            reefProfiles.touchConnected(profile.id(), now);
            ReefBootstrap.write(paths, doc, now);
            boolean keyChanged = previousKey != null && !ReefBootstrap.sameKey(previousKey, keyEntry.publicKey());
            if (keyChanged) {
                clearPendingReports();
                lastSync = null;
            }
            applyReefConnection(profile.url(), Optional.of(token), keyEntry.publicKey(), keyChanged);
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("profileId", profile.id());
            detail.put("name", profile.name());
            detail.put("url", profile.url());
            if (profile.owner() != null) {
                detail.put("owner", profile.owner());
            }
            AuditLog.record(database.dataSource(), now, actor, AuditKind.REEF_SWITCHED, "reef", ApiJson.write(detail));
        }
        leaseGuard.checkNow();
        try {
            syncOnce(null);
        } catch (RuntimeException ex) {
            LOG.warning("profile switch sync failed: " + ex.getClass().getName());
        }
        if (serving.get()) {
            synchronized (lifecycle) {
                ensureSyncLoop(false);
                ensureReportLoops();
            }
        }
        return reefStatus();
    }

    /** 切换回 config.yml / 环境变量托管的 Reef 连接（先探活，失败不影响当前连接）。 */
    public Map<String, Object> activateConfigReef(String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        prepare();
        if (rawConfig.reefUrl() == null || rawConfig.reefUrl().isBlank()) {
            throw new ReefBootstrapException(409, ErrorCode.NOT_CONFIGURED, "配置文件里没有配置 Reef 连接");
        }
        PublicKey configKey = ReefPublicKeys.read(rawConfig.reefPublicKey(), paths.root());
        if (configKey == null) {
            throw new ReefBootstrapException(409, ErrorCode.NOT_CONFIGURED, "配置文件里缺少 Reef 签名公钥");
        }
        String token = rawConfig.reefToken();
        if (token != null && !token.isBlank()) {
            knownSecrets.add(token);
            ReefBootstrap.Document probeDoc = new ReefBootstrap.Document(
                    rawConfig.reefUrl(),
                    token,
                    dev.hermit.common.pkg.Ed25519Keys.writePublicPem(configKey),
                    configKey,
                    null,
                    null,
                    null,
                    null);
            ReefBootstrap.probe(probeDoc, UUID.fromString(instanceId));
        }
        synchronized (reefLock) {
            Instant now = clock.instant();
            PublicKey previousKey = reefKey;
            if (previousKey != null) {
                backfillMissingOfficialSources(previousKey);
            }
            String configFp = ReefBootstrap.fingerprint(configKey);
            reefProfiles.upsertKey(
                    configFp,
                    dev.hermit.common.pkg.Ed25519Keys.writePublicPem(configKey),
                    rawConfig.reefUrl(),
                    "配置文件（config.yml）",
                    now);
            reefProfiles.writeState(dev.hermit.crab.store.ReefProfileStore.Mode.CONFIG, null, now);
            ReefBootstrap.delete(paths);
            boolean keyChanged = previousKey != null && !ReefBootstrap.sameKey(previousKey, configKey);
            if (keyChanged) {
                clearPendingReports();
                lastSync = null;
            }
            applyReefConnection(
                    rawConfig.reefUrl(),
                    Optional.ofNullable(token).filter(value -> !value.isBlank()),
                    configKey,
                    keyChanged);
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("source", "CONFIG");
            detail.put("url", rawConfig.reefUrl());
            AuditLog.record(database.dataSource(), now, actor, AuditKind.REEF_SWITCHED, "reef", ApiJson.write(detail));
        }
        leaseGuard.checkNow();
        try {
            syncOnce(null);
        } catch (RuntimeException ex) {
            LOG.warning("config reef switch sync failed: " + ex.getClass().getName());
        }
        if (serving.get()) {
            synchronized (lifecycle) {
                ensureSyncLoop(false);
                ensureReportLoops();
            }
        }
        return reefStatus();
    }

    public Map<String, Object> renameReefProfile(String profileId, String name, String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        prepare();
        synchronized (reefLock) {
            Instant now = clock.instant();
            dev.hermit.crab.store.ReefProfileStore.Profile renamed;
            try {
                renamed = reefProfiles.renameProfile(profileId, name, now);
            } catch (IllegalArgumentException ex) {
                int status = "没有这个 Reef 连接".equals(ex.getMessage()) ? 404 : 400;
                ErrorCode code = status == 404 ? ErrorCode.NOT_FOUND : ErrorCode.INVALID_INPUT;
                throw new ReefBootstrapException(status, code, ex.getMessage());
            }
            reefProfiles.findKey(renamed.publicKeyFingerprint()).ifPresent(key ->
                    reefProfiles.upsertKey(key.fingerprint(), key.publicKeyPem(), renamed.url(), renamed.name(), now));
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("profileId", renamed.id());
            detail.put("name", renamed.name());
            AuditLog.record(database.dataSource(), now, actor, AuditKind.REEF_PROFILE_RENAMED, "reef", ApiJson.write(detail));
        }
        return reefStatus();
    }

    public Map<String, Object> deleteReefProfile(String profileId, String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        prepare();
        boolean wasActive;
        synchronized (reefLock) {
            Instant now = clock.instant();
            dev.hermit.crab.store.ReefProfileStore.Profile existing = reefProfiles.findProfile(profileId)
                    .orElseThrow(() -> new ReefBootstrapException(404, ErrorCode.NOT_FOUND, "没有这个 Reef 连接"));
            dev.hermit.crab.store.ReefProfileStore.ConnectionState state = reefProfiles.readState().orElse(null);
            wasActive = state != null
                    && state.mode() == dev.hermit.crab.store.ReefProfileStore.Mode.PROFILE
                    && profileId.equals(state.activeProfileId());
            if (wasActive) {
                disconnectActiveLocked(now);
            }
            reefProfiles.deleteProfile(profileId);
            pruneOrphanReefKeys();
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("profileId", existing.id());
            detail.put("name", existing.name());
            detail.put("url", existing.url());
            AuditLog.record(database.dataSource(), now, actor, AuditKind.REEF_PROFILE_DELETED, "reef", ApiJson.write(detail));
        }
        if (wasActive) {
            leaseGuard.onReefConnectionChanged();
        }
        return reefStatus();
    }

    /** 正式包是否处于离线（未连接 Reef 或来源公钥与当前活跃 Reef 不一致）。单 Reef 正常连接时为 false。 */
    public boolean isOfficialOffline(String conch) {
        if (conch == null || conch.isBlank()) {
            return false;
        }
        String activeFp = activeReefFingerprint;
        if (conchSync == null || activeFp == null) {
            return true;
        }
        String sourceFp = reefProfiles.sourceFingerprint(conch).orElse(null);
        return sourceFp != null && !activeFp.equals(sourceFp);
    }

    /** 离线正式包的来源 Reef 可读标签（优先档案名/地址，退回公钥前 12 位）。 */
    public String officialSourceLabel(String conch) {
        if (conch == null || conch.isBlank()) {
            return null;
        }
        String fp = reefProfiles.sourceFingerprint(conch).orElse(null);
        if (fp == null) {
            return null;
        }
        return reefProfiles.findKey(fp)
                .map(dev.hermit.crab.store.ReefProfileStore.KeyEntry::displayLabel)
                .orElse(fp.length() > 12 ? fp.substring(0, 12) + "…" : fp);
    }

    public static final String READ_ONLY_FILE_UPLOAD = "这把 API Key 只允许调用只读能力，不能上传暂存文件。";
    public static final String FILE_UPLOAD_NO_SCOPE =
            "当前 API Key 授权范围内没有需要上传文件的能力，不能写入文件暂存区。";

    public FileStage fileStage() {
        return fileStage;
    }

    /**
     * 分层实时推导这把 API Key 是否允许向文件暂存区上传文件（同时用于 POST /api/-/files 与 MCP _hermit__create_upload）：
     * <ul>
     *   <li>只读 Key 一律拒绝；</li>
     *   <li>全部权限读写 Key 放行（即使当前尚未安装含 type: file 的包）；</li>
     *   <li>开发者模式打开时，带 devTools 的读写 Key 放行；</li>
     *   <li>其余限定范围读写 Key 实时扫描当前已启用且有权调用的能力，至少包含一个 type: file 入参时自动放行。</li>
     * </ul>
     *
     * @return 允许时返回 {@code null}，否则返回可读拒绝原因
     */
    public String fileUploadDeniedReason(ApiKeyPrincipal principal) {
        if (principal == null) {
            return null;
        }
        if (principal.scope().readOnlyOnly()) {
            return READ_ONLY_FILE_UPLOAD;
        }
        if (principal.scope().grantsAllOfficial()) {
            return null;
        }
        if (principal.scope().devTools() && debug.get().enabled()) {
            return null;
        }
        for (String name : registry.snapshot().keySet()) {
            if (conchSwitchedOff(name)) {
                continue;
            }
            ConchRegistry.Active active = registry.active(name).orElse(null);
            if (active == null) {
                continue;
            }
            if (active.origin() == Origin.LOCAL && !principal.scope().allowsLocal(name)) {
                continue;
            }
            ConchDoc conch = active.doc();
            for (Action action : conch.actions().values()) {
                if (disabled(name, action.name())) {
                    continue;
                }
                if (!principal.permits(name, action.name(), action.group(), CapabilityHttp.readOnly(action))) {
                    continue;
                }
                for (dev.hermit.common.model.ParamSpec spec : action.input().values()) {
                    if (spec.file()) {
                        return null;
                    }
                }
            }
        }
        return FILE_UPLOAD_NO_SCOPE;
    }

    /** 拿不到请求地址时拼下载链接用的前缀：配置的对外地址，否则监听地址。 */
    public String fileBase() {
        if (config.publicUrl() != null) {
            return config.publicUrl();
        }
        String host = config.serverHost();
        if ("0.0.0.0".equals(host) || "::".equals(host)) {
            host = "127.0.0.1";
        }
        return "http://" + (host.contains(":") ? "[" + host + "]" : host) + ":" + config.serverPort();
    }

    public dev.hermit.crab.engine.LoginInputTickets loginInputTickets() {
        return loginInputTickets;
    }

    /** 当前进程内所有尚未过期的待输入验证码等待项（供控制台「待办事项」聚合展示）。 */
    public List<dev.hermit.crab.engine.PendingLogins.Entry> pendingLoginInputs() {
        return sessions.pending().listAll();
    }

    /**
     * 为当前活跃的待输入验证码签发一次性直达票据；业务包走 {@code auth.use} 授权器时
     * 内部自动定位到绑定的授权器账号，但票据对外仅记录业务包名与标题。
     */
    public Optional<dev.hermit.crab.engine.LoginInputTickets.Live> issueLoginInputTicket(
            Origin origin, ConchDoc doc, Optional<String> account, String apiKeyId
    ) {
        if (origin == null || doc == null) {
            return Optional.empty();
        }
        Account resolved = accounts.resolve(origin, doc.conch(), account == null ? Optional.empty() : account);
        if (resolved == null) {
            return Optional.empty();
        }
        return issueLoginInputTicket(origin, doc, resolved.account(), apiKeyId);
    }

    public Optional<dev.hermit.crab.engine.LoginInputTickets.Live> issueLoginInputTicket(
            Origin origin, ConchDoc doc, String account, String apiKeyId
    ) {
        if (origin == null || doc == null || account == null || account.isBlank()) {
            return Optional.empty();
        }
        SessionKey callerKey = new SessionKey(origin, doc.conch(), account);
        SessionKey targetKey = callerKey;
        boolean viaAuth = false;
        if (dev.hermit.common.validate.AuthenticatorChecks.uses(doc)) {
            dev.hermit.crab.store.AuthBinding binding = authenticators.find(callerKey);
            if (binding == null) {
                return Optional.empty();
            }
            targetKey = binding.authenticator();
            viaAuth = true;
        }
        return loginInputTickets.issue(targetKey, apiKeyId, doc.conch(), doc.title(), viaAuth);
    }

    /** 新的有效期只作用于之后存入的文件；上限立即生效，已有文件不会因此被删。 */
    public FileStageSettings updateFileSettings(FileStageSettings settings, String actor) {
        new FileStageSettingsStore(database.dataSource()).write(settings, clock.instant());
        fileStage.updateSettings(settings);
        AuditLog.record(
                database.dataSource(),
                clock.instant(),
                actor,
                AuditKind.FILE_SETTINGS_UPDATED,
                "files",
                "{\"ttlSeconds\":" + settings.ttlSeconds()
                        + ",\"maxFileBytes\":" + settings.maxFileBytes()
                        + ",\"maxTotalBytes\":" + settings.maxTotalBytes() + "}");
        return settings;
    }

    public Map<String, Object> reportSettings() {
        prepare();
        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("enabled", reportEnabled);
        body.put("intervalSeconds", reportIntervalSeconds);
        return body;
    }

    public Map<String, Object> updateReportSettings(boolean enabled, int intervalSeconds, String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        if (intervalSeconds < 60) {
            throw new IllegalArgumentException("report.interval_seconds must be at least 60");
        }
        prepare();
        new ReportSettingsStore(database.dataSource()).write(enabled, intervalSeconds, clock.instant());
        this.reportEnabled = enabled;
        this.reportIntervalSeconds = intervalSeconds;
        LiveReportSettings live = liveReport;
        if (live != null) {
            ReportSettings current = live.get();
            live.set(new ReportSettings(
                    enabled, current.reefUrl(), current.token(), current.instanceId(), current.crabVersion()));
        }
        if (serving.get()) {
            synchronized (lifecycle) {
                rescheduleReportSend();
            }
        }
        LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
        detail.put("enabled", enabled);
        detail.put("intervalSeconds", intervalSeconds);
        AuditLog.record(
                database.dataSource(),
                clock.instant(),
                actor,
                AuditKind.REPORT_SETTINGS_CHANGED,
                "report",
                ApiJson.write(detail));
        return reportSettings();
    }

    public Optional<SyncReport> lastSync() {
        return Optional.ofNullable(lastSync);
    }

    public boolean subscribed(String conch) {
        return subscriptions.contains(conch);
    }

    public ConchCatalog catalog() {
        prepare();
        if (conchSync == null) {
            return new ConchCatalog(false, null, List.of());
        }
        return conchSync.catalog();
    }

    /**
     * Subscribes and syncs. One {@code SYNC_REQUESTED} audit is written after the fresh
     * manifest check and the install sync both succeed.
     */
    public ConchOutcome subscribe(String conch, String actor) {
        prepare();
        leaseGuard.requireUnlocked();
        if (conchSync == null) {
            throw new SubscriptionException(
                    409, ErrorCode.NOT_CONFIGURED, SubscriptionException.NOT_CONFIGURED);
        }
        ConchOutcome outcome = conchSync.subscribe(conch, actor, this::recordCredentialChanges);
        AuditLog.record(database.dataSource(), clock.instant(), actor, AuditKind.SYNC_REQUESTED, "sync", "{}");
        return outcome;
    }

    /**
     * Installs the last synced catalog version when it is higher than the installed version.
     * The caller syncs first; this method does not refetch the manifest.
     */
    public ConchOutcome update(String conch, String actor) {
        prepare();
        leaseGuard.requireUnlocked();
        if (conchSync == null) {
            throw new SubscriptionException(
                    409, ErrorCode.NOT_CONFIGURED, SubscriptionException.NOT_CONFIGURED);
        }
        UpdateResult result = conchSync.update(conch, actor);
        result.credentialChange().ifPresent(change -> recordCredentialChange(change, Actors.SYNC));
        if (result.fromVersion() != null && result.toVersion() != null && reportQueue != null
                && !isKnownAuthenticator(conch)) {
            try {
                reportQueue.enqueueVersionChange(
                        conch,
                        result.fromVersion(),
                        result.toVersion(),
                        ReportQueue.MANUAL_UPDATE,
                        clock.instant());
            } catch (RuntimeException ex) {
                LOG.warning("version change report failed: " + ex.getClass().getName());
            }
        }
        return result.outcome();
    }

    /**
     * Installs the one previous version kept after the last switch. Does not report the change to Reef.
     */
    public ConchOutcome rollback(String conch, String actor) {
        prepare();
        leaseGuard.requireUnlocked();
        if (conchSync == null) {
            throw new SubscriptionException(
                    409, ErrorCode.NOT_CONFIGURED, SubscriptionException.NOT_CONFIGURED);
        }
        UpdateResult result = conchSync.rollback(conch, actor);
        result.credentialChange().ifPresent(change -> recordCredentialChange(change, Actors.SYNC));
        return result.outcome();
    }

    public String previousVersion(String conch) {
        return previousState(conch).version();
    }

    public ConchSync.PreviousState previousState(String conch) {
        if (conchSync == null) {
            return ConchSync.PreviousState.none();
        }
        return conchSync.previousState(conch);
    }

    public void unsubscribe(String conch, String actor) {
        prepare();
        String keyId = officialIconKeyId(conch);
        if (conchSync != null) {
            conchSync.unsubscribe(conch, actor);
        } else {
            SubscriptionCommands.unsubscribe(
                    null, paths, registry.scoped(Origin.OFFICIAL), disabledConches, subscriptions, database.dataSource(),
                    conch, actor, clock);
        }
        icons.clearOfficialRef(keyId, conch);
        readmes.clearOfficial(keyId, conch);
        // 正式包不在了：它的账号离开身份，授权器绑定留着等重新订阅。同名的本地包不受影响。
        identities.packageUnsubscribed(conch, actor);
        pruneOrphanReefKeys();
    }

    public Optional<SyncReport> syncOnce(String requestedBy) {
        prepare();
        if (conchSync == null) {
            if (requestedBy != null) {
                leaseGuard.requireUnlocked();
            }
            return Optional.empty();
        }
        if (requestedBy != null) {
            leaseGuard.checkNow();
        } else {
            leaseGuard.checkIfNeverChecked();
        }
        leaseGuard.requireUnlocked();
        SyncReport report = conchSync.syncOnce();
        if (report == null) {
            return Optional.empty();
        }
        recordCredentialChanges(report);
        if (requestedBy != null) {
            AuditLog.record(database.dataSource(), clock.instant(), requestedBy, AuditKind.SYNC_REQUESTED, "sync", "{}");
        }
        return Optional.of(report);
    }

    void syncQuietly() {
        try {
            syncOnce(null);
        } catch (Exception ex) {
            LOG.warning("conch sync failed: " + ex.getClass().getName());
        }
    }

    void flushQuietly() {
        ReportSender sender = reportSender;
        if (sender == null) {
            return;
        }
        try {
            sender.flushOnce();
        } catch (Exception ex) {
            LOG.warning("report flush failed: " + ex.getClass().getName());
        }
    }

    public Optional<Action> enabledAction(String conch, String action) {
        ConchDoc doc = registry.find(conch).orElse(null);
        if (doc == null) {
            return Optional.empty();
        }
        Action found = doc.actions().get(action);
        if (found == null || disabled(conch, action)) {
            return Optional.empty();
        }
        return Optional.of(found);
    }

    @Override
    public boolean disabled(String conch, String action) {
        String key = conch + "." + action;
        return conchSwitchedOff.contains(conch) || configDisabled.contains(key) || switchDisabled.contains(key);
    }

    /** 只看按能力的开关和 config.yml，不看整包开关。控制台用它显示每个能力自己的状态。 */
    public boolean capabilityDisabled(String conch, String action) {
        String key = conch + "." + action;
        return configDisabled.contains(key) || switchDisabled.contains(key);
    }

    /** 整个规则包是否在本机被停用。按包名，不分来源。 */
    public boolean conchSwitchedOff(String conch) {
        return conch != null && conchSwitchedOff.contains(conch);
    }

    /**
     * 每个已启用、当前生效的 {@code driver: http} 包实际访问的站点（{@code scheme://host:port}）。
     * 配置里填了 {@code base_url} 用它，否则用包里的。同名的本地包和正式包只算生效的那一个。
     */
    public Map<String, String> sites() {
        return sites(conchConfig::all);
    }

    public Map<String, String> sites(BiFunction<Origin, String, Map<String, String>> config) {
        TreeMap<String, String> sites = new TreeMap<>();
        for (String name : registry.snapshot().keySet()) {
            ConchRegistry.Active active = registry.active(name).orElse(null);
            if (active == null || conchSwitchedOff.contains(name)) {
                continue;
            }
            ConchDoc doc = active.doc();
            Map<String, String> merged = DeclaredSettings.mergedConfig(doc, config.apply(active.origin(), name));
            String site = SiteAddress.effective(doc, merged.get("base_url"));
            if (site != null) {
                sites.put(name, site);
            }
        }
        return sites;
    }

    /**
     * 每个已启用、当前生效的 {@code driver: http} 包登录时还要访问的认证地址（{@code auth.origins}，
     * 配置引用按这台 Crab 填的值），不含它自己的站点。没有认证地址的包不在里面。
     */
    public Map<String, List<String>> authOrigins() {
        return authOrigins(conchConfig::all);
    }

    public Map<String, List<String>> authOrigins(BiFunction<Origin, String, Map<String, String>> config) {
        TreeMap<String, List<String>> all = new TreeMap<>();
        for (String name : registry.snapshot().keySet()) {
            ConchRegistry.Active active = registry.active(name).orElse(null);
            if (active == null || conchSwitchedOff.contains(name) || !AuthOrigins.used(active.doc())) {
                continue;
            }
            ConchDoc doc = active.doc();
            Map<String, String> merged = DeclaredSettings.mergedConfig(doc, config.apply(active.origin(), name));
            ArrayList<String> origins = new ArrayList<>(AuthOrigins.effective(doc, merged));
            origins.remove(SiteAddress.effective(doc, merged.get("base_url")));
            if (!origins.isEmpty()) {
                all.put(name, List.copyOf(origins));
            }
        }
        return all;
    }

    /** 和这个包访问同一网站的其它已启用规则包，按包名排序。只用来提示。 */
    public List<String> sameSite(String conch) {
        return sameSite(conch, sites());
    }

    public static List<String> sameSite(String conch, Map<String, String> sites) {
        String site = sites.get(conch);
        if (site == null) {
            return List.of();
        }
        ArrayList<String> peers = new ArrayList<>();
        for (Map.Entry<String, String> entry : sites.entrySet()) {
            if (!entry.getKey().equals(conch) && entry.getValue().equals(site)) {
                peers.add(entry.getKey());
            }
        }
        return List.copyOf(peers);
    }

    /** 和这个包经同一个认证地址登录、但不是同一网站的其它已启用规则包，按包名排序。只用来提示。 */
    public List<String> sameAuth(String conch) {
        return sameAuth(conch, sites(), authOrigins());
    }

    /**
     * 两个包的地址（站点加认证地址）有一项相同、站点又不同：一个包的认证地址是另一个包的认证地址，
     * 或者就是另一个包的站点（那个包本身是门户）。
     */
    public static List<String> sameAuth(
            String conch, Map<String, String> sites, Map<String, List<String>> authOrigins) {
        String site = sites.get(conch);
        List<String> mine = authOrigins.getOrDefault(conch, List.of());
        if (site == null && mine.isEmpty()) {
            return List.of();
        }
        TreeSet<String> candidates = new TreeSet<>(sites.keySet());
        candidates.addAll(authOrigins.keySet());
        ArrayList<String> peers = new ArrayList<>();
        for (String other : candidates) {
            if (other.equals(conch)) {
                continue;
            }
            String otherSite = sites.get(other);
            if (site != null && site.equals(otherSite)) {
                continue;
            }
            List<String> theirs = authOrigins.getOrDefault(other, List.of());
            if ((otherSite != null && mine.contains(otherSite))
                    || (site != null && theirs.contains(site))
                    || !Collections.disjoint(mine, theirs)) {
                peers.add(other);
            }
        }
        return List.copyOf(peers);
    }

    /**
     * 可能在互相顶掉登录的规则包。只留两个包现在仍然都访问那个地址的（站点或认证地址）；
     * 同一对包在几个地址上都告警时只留最近的一条。
     */
    public List<SessionContention.Pair> contention() {
        List<SessionContention.Pair> candidates = contention.active();
        if (candidates.isEmpty()) return List.of();
        Map<String, String> sites = sites();
        Map<String, List<String>> auth = authOrigins();
        ArrayList<SessionContention.Pair> pairs = new ArrayList<>();
        HashSet<List<String>> seen = new HashSet<>();
        for (SessionContention.Pair pair : candidates) {
            if (reaches(pair.first(), pair.site(), sites, auth)
                    && reaches(pair.second(), pair.site(), sites, auth)
                    && seen.add(List.of(pair.first(), pair.second()))) {
                pairs.add(pair);
            }
        }
        return List.copyOf(pairs);
    }

    private static boolean reaches(
            String conch, String address, Map<String, String> sites, Map<String, List<String>> auth) {
        return address.equals(sites.get(conch)) || auth.getOrDefault(conch, List.of()).contains(address);
    }

    private List<String> contendingWith(String conch) {
        TreeSet<String> names = new TreeSet<>();
        for (SessionContention.Pair pair : contention()) {
            if (pair.first().equals(conch)) {
                names.add(pair.second());
            } else if (pair.second().equals(conch)) {
                names.add(pair.first());
            }
        }
        return List.copyOf(names);
    }

    public Set<String> conchSwitchedOffNames() {
        return Set.copyOf(conchSwitchedOff);
    }

    /**
     * 停用要求包已载入。启用不要求：包被退订或删除后，留下的停用标记仍可以清掉。
     * 已经进入执行的调用不会被打断。
     */
    public void setConchDisabled(String conch, boolean disabled, String actor) {
        synchronized (switchLock) {
            // 授权器也能停用：停用后引用它的业务包按没有绑定处理。
            ConchRegistry.Active active = registry.installed(conch).orElse(null);
            boolean loaded = active != null;
            if (disabled ? !loaded : !loaded && !conchSwitchedOff.contains(conch)) {
                throw new IllegalArgumentException("conch not found");
            }
            Origin source = active == null ? Origin.OFFICIAL : active.origin();
            conchSwitches.setDisabled(source, conch, disabled, actor);
            if (disabled) {
                conchSwitchedOff.add(conch);
                consoleApprovals.invalidateConch(conch);
            } else {
                conchSwitchedOff.remove(conch);
            }
        }
        notifyCatalogListeners();
    }

    /** 切换来源的结果。{@code accounts} 和 {@code configKeys} 是复制过去的账号数和配置项数。 */
    public record SourceSwitch(String conch, Origin origin, boolean copied, int accounts, int configKeys) {
    }

    public static final String SOURCE_MISSING = "这个规则包在本机没有这个来源。";

    /**
     * 同名的本地包和正式包之间切换生效的那份。API Key 范围和整包开关按包名，不随来源变。
     * {@code copy} 为 true 时把另一来源的账号、凭证和配置复制到目标来源（只复制目标包声明了的字段，已有的同名值被覆盖）。
     * 不传 {@code copy} 时两边互不影响。
     */
    public SourceSwitch switchSource(String conch, Origin origin, boolean copy, String actor) {
        if (conch == null || origin == null || !registry.has(conch, origin)) {
            throw new IllegalArgumentException(SOURCE_MISSING);
        }
        int copiedAccounts = 0;
        int copiedConfig = 0;
        Origin sourceOrigin = origin == Origin.OFFICIAL ? Origin.LOCAL : Origin.OFFICIAL;
        boolean copied = copy && registry.has(conch, sourceOrigin);
        if (copied) {
            ConchDoc target = registry.find(conch, origin)
                    .orElseThrow(() -> new IllegalArgumentException(SOURCE_MISSING));
            // 先在源来源锁内把要复制的值全部读出并按目标包的声明校验，释放后再获取目标来源锁，避免嵌套锁死锁。
            LinkedHashMap<String, Map<String, String>> secrets = new LinkedHashMap<>();
            LinkedHashMap<String, String> values = new LinkedHashMap<>();
            String fromDefault = null;
            synchronized (dev.hermit.crab.store.ConchLocks.of(database.dataSource(), sourceOrigin, conch)) {
                for (Account account : accounts.list(sourceOrigin, conch)) {
                    LinkedHashMap<String, String> fields = new LinkedHashMap<>();
                    for (Map.Entry<String, String> entry
                            : vault.decryptForExecution(sourceOrigin, conch, account.account()).entrySet()) {
                        // OAuth 令牌由系统写入，不复制；切换后重新连接一次。
                        if (target.credentials() != null
                                && target.credentials().containsKey(entry.getKey())
                                && !dev.hermit.crab.upstream.McpOAuthToken.FIELD.equals(entry.getKey())) {
                            fields.put(entry.getKey(), entry.getValue());
                        }
                    }
                    if (!fields.isEmpty()) {
                        DeclaredSettings.checkCredentialFields(target, fields);
                    }
                    secrets.put(account.account(), fields);
                    if (account.defaultAccount()) {
                        fromDefault = account.account();
                    }
                }
                for (Map.Entry<String, String> entry : conchConfig.all(sourceOrigin, conch).entrySet()) {
                    if (target.config() != null
                            && target.config().containsKey(entry.getKey())
                            && !entry.getValue().isEmpty()) {
                        DeclaredSettings.checkConfigValue(target.config().get(entry.getKey()), entry.getValue());
                        values.put(entry.getKey(), entry.getValue());
                    }
                }
            }
            List<Object> addressesBefore = ConchAdmin.addresses(target, conchConfig.all(origin, conch));
            // 账号、凭证和配置在一个事务里写：中途失败时目标包保持原样。
            String defaultAccount = fromDefault;
            copiedAccounts = dev.hermit.crab.store.ConchLocks.atomic(
                    database.dataSource(), origin, conch, () -> {
                        int written = 0;
                        Set<String> existing = new java.util.HashSet<>();
                        for (Account account : accounts.list(origin, conch)) {
                            existing.add(account.account());
                        }
                        boolean hadAccounts = !existing.isEmpty();
                        String initialDefault = null;
                        for (Map.Entry<String, Map<String, String>> entry : secrets.entrySet()) {
                            boolean created = !existing.contains(entry.getKey());
                            if (created) {
                                Account inserted = accounts.create(origin, conch, entry.getKey(), actor);
                                if (inserted.defaultAccount()) {
                                    initialDefault = inserted.account();
                                }
                            }
                            boolean wroteCredentials = !entry.getValue().isEmpty();
                            if (wroteCredentials) {
                                vault.write(origin, conch, entry.getKey(), entry.getValue(), actor);
                            }
                            if (created || wroteCredentials) {
                                written++;
                            }
                        }
                        // 目标包原来没有账号时，默认账号跟源包一致；原来有账号时不动它的默认账号。
                        if (!hadAccounts && defaultAccount != null && !defaultAccount.equals(initialDefault)) {
                            accounts.setDefault(origin, conch, defaultAccount, actor);
                        }
                        if (!values.isEmpty()) {
                            conchConfig.putAll(origin, conch, values, actor);
                        }
                        return written;
                    });
            copiedConfig = values.size();
            if (copiedConfig > 0) {
                // 先让新 base_url 搬家的账号离开旧共享身份，再清它自己的会话，避免误清旧身份里其它成员的共享会话。
                identities.revalidate(actor);
            }
            for (Map.Entry<String, Map<String, String>> entry : secrets.entrySet()) {
                if (!entry.getValue().isEmpty()) {
                    sessions.invalidate(new dev.hermit.crab.engine.SessionKey(origin, conch, entry.getKey()));
                }
            }
            // 站点或认证地址变了：目标来源的每个账号都不能再带旧站点的会话和登录快照；授权器同时清掉 Cookie 罐与下游换票状态。
            if (copiedConfig > 0
                    && !addressesBefore.equals(ConchAdmin.addresses(target, conchConfig.all(origin, conch)))) {
                boolean authenticator = AuthenticatorChecks.isAuthenticator(target);
                for (Account account : accounts.list(origin, conch)) {
                    dev.hermit.crab.engine.SessionKey key =
                            new dev.hermit.crab.engine.SessionKey(origin, conch, account.account());
                    if (authenticator) {
                        sessions.invalidate(key);
                    } else {
                        sessions.clearAccountLogin(key);
                    }
                }
            }
            // 授权器的凭证换了：和控制台写凭证一样，解除绑到它的业务包账号的自动登录暂停。
            if (AuthenticatorChecks.isAuthenticator(target)) {
                for (Map.Entry<String, Map<String, String>> entry : secrets.entrySet()) {
                    if (!entry.getValue().isEmpty()) {
                        identities.resetConsumerLoginPauses(
                                new dev.hermit.crab.engine.SessionKey(origin, conch, entry.getKey()));
                    }
                }
            }
        }
        boolean changed = registry.origin(conch) != origin;
        if (!registry.activate(conch, origin)) {
            throw new IllegalArgumentException(SOURCE_MISSING);
        }
        if (changed || copied) {
            conchSources.audit(conch, origin, copied, actor);
        }
        notifyCatalogListeners();
        return new SourceSwitch(conch, origin, copied, copiedAccounts, copiedConfig);
    }

    public ConchSync.SubmittedConch submitLocalConchToReef(String conch, String note, String actor) {
        return submitLocalConchToReef(conch, note, null, actor);
    }

    public ConchSync.SubmittedConch submitLocalConchToReef(String conch, String note, String readme, String actor) {
        prepare();
        leaseGuard.requireUnlocked();
        ConchSync sync = conchSync;
        if (sync == null) {
            throw new dev.hermit.crab.sync.SyncException("尚未连接 Reef 服务，请先在「系统设置 → 连接 Reef」配置连接后再提交审批");
        }
        String normalizedReadme = null;
        if (readme != null && !readme.isBlank()) {
            normalizedReadme = dev.hermit.common.pkg.ConchReadme.parseOptional(readme)
                    .map(dev.hermit.common.pkg.ConchReadme.Validated::markdown)
                    .orElse(null);
        }
        LocalConches.Export exported = localConches.export(conch);
        LocalConches.CheckResult checked = localConches.check(exported.bytes());
        if (!checked.ok()) {
            String detail = checked.errors().isEmpty() ? "" : checked.errors().get(0).message();
            throw dev.hermit.crab.sync.LocalConchException.invalid(
                    "本地规则包尚未通过发布校验：" + detail,
                    checked.errors(),
                    checked.warnings(),
                    conch);
        }
        byte[] iconBytes = icons.readLocal(conch).map(ConchIcons.StoredIcon::bytes).orElse(null);
        return sync.submitSubmission(exported.bytes(), note, iconBytes, normalizedReadme);
    }

    public ConchIcons icons() {
        return icons;
    }

    public ConchReadmes readmes() {
        return readmes;
    }

    /** 返回规则包展示用负责人（正式包优先读取 Reef 权威负责人缓存，未缓存时回退 YAML owner）。 */
    public String conchOwner(Origin origin, ConchDoc doc, String conch) {
        if (origin == Origin.OFFICIAL && conch != null && !conch.isBlank()) {
            String cached = readmes.officialOwner(officialIconKeyId(conch), conch).orElse(null);
            if (cached != null && !cached.isBlank()) {
                return cached;
            }
        }
        if (doc != null && doc.owner() != null && !doc.owner().isBlank()) {
            return doc.owner().trim();
        }
        return null;
    }

    /** 返回本机当前已缓存的正式规则包 Markdown 说明 SHA-256（无说明或本地包返回 null）。 */
    public String readmeSha256(Origin origin, String conch) {
        if (origin != Origin.OFFICIAL || conch == null || conch.isBlank()) {
            return null;
        }
        return readmes.officialSha256(officialIconKeyId(conch), conch).orElse(null);
    }

    /** 读取正式规则包的人工说明（Markdown）；若在线已订阅且本地缺失则尝试按需补拉一次。 */
    public Optional<ConchReadmes.StoredReadme> readConchReadme(Origin origin, String conch) {
        if (origin != Origin.OFFICIAL || conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        Optional<ConchReadmes.StoredReadme> localCached = readmes.readOfficial(officialIconKeyId(conch), conch);
        if (localCached.isPresent()) {
            return localCached;
        }
        ConchSync sync = conchSync;
        if (sync != null && subscriptions.contains(conch) && !isOfficialOffline(conch)) {
            return sync.fetchCatalogReadme(conch);
        }
        return Optional.empty();
    }

    /** 读取商店目录条目的 Markdown 人工说明（优先命中本地内容寻址缓存，未命中时向当前 Reef 按需拉取并落盘）。 */
    public Optional<ConchReadmes.StoredReadme> readCatalogReadme(String conch) {
        if (conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        ConchSync sync = conchSync;
        if (sync != null) {
            Optional<ConchReadmes.StoredReadme> fetched = sync.fetchCatalogReadme(conch);
            if (fetched.isPresent()) {
                return fetched;
            }
        }
        return readmes.readOfficial(officialIconKeyId(conch), conch);
    }

    /** 返回本机当前已缓存的规则包图标 SHA-256（无图标或尚未缓存时返回 null）。 */
    public String iconSha256(Origin origin, String conch) {
        if (origin == null || conch == null || conch.isBlank()) {
            return null;
        }
        if (origin == Origin.LOCAL) {
            return icons.localSha256(conch).orElse(null);
        }
        return icons.officialSha256(officialIconKeyId(conch), conch).orElse(null);
    }

    /** 读取指定来源的规则包图标；若为在线且已订阅的正式包且本地缺失则尝试按需补拉一次。 */
    public Optional<ConchIcons.StoredIcon> readConchIcon(Origin origin, String conch) {
        if (origin == null || conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        if (origin == Origin.LOCAL) {
            return icons.readLocal(conch);
        }
        Optional<ConchIcons.StoredIcon> localCached = icons.readOfficial(officialIconKeyId(conch), conch);
        if (localCached.isPresent()) {
            return localCached;
        }
        ConchSync sync = conchSync;
        if (sync != null && subscriptions.contains(conch) && !isOfficialOffline(conch)) {
            return sync.fetchCatalogIcon(conch);
        }
        return Optional.empty();
    }

    /** 读取商店目录条目的图标（优先命中本地内容寻址缓存，未命中时向当前 Reef 按需拉取并落盘）。 */
    public Optional<ConchIcons.StoredIcon> readCatalogIcon(String conch) {
        if (conch == null || conch.isBlank()) {
            return Optional.empty();
        }
        ConchSync sync = conchSync;
        if (sync != null) {
            Optional<ConchIcons.StoredIcon> fetched = sync.fetchCatalogIcon(conch);
            if (fetched.isPresent()) {
                return fetched;
            }
        }
        return icons.readOfficial(officialIconKeyId(conch), conch);
    }

    public ConchIcons.UploadResult saveLocalConchIcon(String conch, byte[] rawBytes, String actor) {
        leaseGuard.requireUnlocked();
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        if (conch == null || !hasLocalConch(conch)) {
            throw new IllegalArgumentException("conch not found");
        }
        ConchIcons.UploadResult saved = icons.saveLocal(conch, rawBytes);
        LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
        detail.put("sha256", saved.iconSha256());
        detail.put("contentType", saved.contentType());
        detail.put("sizeBytes", saved.sizeBytes());
        detail.put("width", saved.width());
        detail.put("height", saved.height());
        AuditLog.record(
                database.dataSource(),
                clock.instant(),
                actor,
                AuditKind.LOCAL_CONCH_ICON_UPDATED,
                "LOCAL/" + conch,
                ApiJson.write(detail));
        return saved;
    }

    public boolean deleteLocalConchIcon(String conch, String actor) {
        if (!Actors.CLI.equals(actor) && !Actors.CONSOLE.equals(actor)) {
            throw new IllegalArgumentException("actor must be cli or console");
        }
        if (conch == null || !hasLocalConch(conch)) {
            throw new IllegalArgumentException("conch not found");
        }
        boolean deleted = icons.deleteLocal(conch);
        if (deleted) {
            AuditLog.record(
                    database.dataSource(),
                    clock.instant(),
                    actor,
                    AuditKind.LOCAL_CONCH_ICON_DELETED,
                    "LOCAL/" + conch,
                    "{}");
        }
        return deleted;
    }

    private boolean hasLocalConch(String conch) {
        return registry.has(conch, Origin.LOCAL)
                || localConches.occupies(conch)
                || localConches.hasYamlFile(conch);
    }

    private String officialIconKeyId(String conch) {
        if (conch != null && !conch.isBlank()) {
            String sourceFp = reefProfiles.sourceFingerprint(conch).orElse(null);
            if (sourceFp != null && !sourceFp.isBlank()) {
                return sourceFp;
            }
        }
        return activeReefFingerprint;
    }

    public record IssueReportPreview(
            boolean canReport,
            String reason,
            ConchSync.IssueReportPayload payload,
            boolean alreadyReported,
            Long reportedIssueId
    ) {
    }

    /**
     * 为一次已落库的失败官方规则调用构造「所见即所发」的脱敏故障反馈预览。
     * 绝不携带 account、apiKeyId、凭证、Cookie、请求头、查询串、请求/响应体或 devTrace 详情。
     */
    public Optional<IssueReportPreview> previewIssueReport(String traceId) {
        prepare();
        CallLogStore.CallDetail detail = callLogs.findByTraceId(traceId).orElse(null);
        if (detail == null) {
            return Optional.empty();
        }
        CallLogStore.CallSummary call = detail.call();
        if (call.success()) {
            return Optional.of(new IssueReportPreview(false, "成功的调用无需提交故障反馈", null, false, null));
        }
        if (!Origin.OFFICIAL.name().equals(call.origin())) {
            return Optional.of(new IssueReportPreview(
                    false,
                    "仅支持向 Reef 反馈官方规则包调用故障（本地规则包请直接在本机修改或复制脱敏诊断）",
                    null,
                    false,
                    null));
        }
        Long reportedId = AuditLog.findReportedIssueId(database.dataSource(), traceId).orElse(null);
        boolean alreadyReported = reportedId != null;
        if (conchSync == null) {
            return Optional.of(new IssueReportPreview(
                    false,
                    "当前未连接 Reef 服务，请先在「系统设置 → 连接 Reef」配置连接后再提交",
                    null,
                    alreadyReported,
                    reportedId));
        }
        if (isOfficialOffline(call.conch())) {
            String label = officialSourceLabel(call.conch());
            String reason = label == null
                    ? "该规则包来自其他 Reef（与当前活跃 Reef 公钥不一致），请切换到对应 Reef 后再提交"
                    : "该规则包来自其他 Reef（" + label + "），请先切换到对应 Reef 后再提交";
            return Optional.of(new IssueReportPreview(false, reason, null, alreadyReported, reportedId));
        }
        if (call.conchVersion() == null || call.conchVersion().isBlank()) {
            return Optional.of(new IssueReportPreview(false, "该条调用记录缺少规则包版本号，无法提交", null, alreadyReported, reportedId));
        }
        if (call.errorCode() == null || call.errorCode().isBlank()) {
            return Optional.of(new IssueReportPreview(false, "该条调用记录缺少错误码，无法提交", null, alreadyReported, reportedId));
        }

        List<ConchSync.IssueReportStep> steps = new ArrayList<>(detail.steps().size());
        for (CallLogStore.StepRow row : detail.steps()) {
            steps.add(new ConchSync.IssueReportStep(
                    row.index(),
                    row.type(),
                    Math.max(0L, row.durationMs()),
                    row.method(),
                    sanitizeIssueStepPath(row.path()),
                    row.status(),
                    row.extractCount()));
        }
        Integer stepIndex = steps.isEmpty() ? null : steps.get(steps.size() - 1).index();
        String stepType = steps.isEmpty() ? null : steps.get(steps.size() - 1).type();
        String errorMessage = sanitizeIssueText(call.errorMessage(), 500);
        ConchSync.IssueReportPayload payload = new ConchSync.IssueReportPayload(
                call.traceId(),
                call.conch(),
                call.conchVersion(),
                call.action(),
                CrabVersion.CURRENT.toString(),
                call.errorCode(),
                errorMessage,
                stepIndex,
                stepType,
                List.copyOf(steps),
                null,
                call.at());
        return Optional.of(new IssueReportPreview(true, null, payload, alreadyReported, reportedId));
    }

    public ConchSync.SubmittedIssueReport submitIssueReportToReef(String traceId, String userNote, String actor) {
        prepare();
        leaseGuard.requireUnlocked();
        IssueReportPreview preview = previewIssueReport(traceId)
                .orElseThrow(() -> new java.util.NoSuchElementException("没有这条调用记录"));
        if (!preview.canReport()) {
            if (conchSync == null || isOfficialOffline(callLogs.findByTraceId(traceId).map(d -> d.call().conch()).orElse(null))) {
                throw new dev.hermit.crab.sync.SyncException(preview.reason());
            }
            throw new IllegalArgumentException(preview.reason());
        }
        String cleanedNote = null;
        if (userNote != null) {
            String trimmed = userNote.trim();
            if (!trimmed.isEmpty()) {
                if (trimmed.length() > 500) {
                    throw new IllegalArgumentException("补充说明不能超过 500 字");
                }
                cleanedNote = sanitizeIssueText(trimmed, 500);
            }
        }
        ConchSync sync = conchSync;
        if (sync == null) {
            throw new dev.hermit.crab.sync.SyncException("当前未连接 Reef 服务，请先在「系统设置 → 连接 Reef」配置连接后再提交");
        }
        ConchSync.IssueReportPayload base = preview.payload();
        ConchSync.IssueReportPayload finalPayload = new ConchSync.IssueReportPayload(
                base.traceId(),
                base.conch(),
                base.conchVersion(),
                base.action(),
                base.crabVersion(),
                base.errorCode(),
                base.errorMessage(),
                base.stepIndex(),
                base.stepType(),
                base.steps(),
                cleanedNote,
                base.occurredAt());
        ConchSync.SubmittedIssueReport submitted = sync.submitIssueReport(finalPayload);
        LinkedHashMap<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("id", submitted.id());
        auditDetail.put("conch", submitted.conch());
        auditDetail.put("conchVersion", submitted.conchVersion());
        auditDetail.put("action", submitted.action());
        auditDetail.put("traceId", submitted.traceId());
        AuditLog.record(
                database.dataSource(),
                clock.instant(),
                actor,
                AuditKind.ISSUE_REPORTED,
                Origin.OFFICIAL.name() + "/" + submitted.conch(),
                ApiJson.write(auditDetail));
        return submitted;
    }

    private static final Pattern ISSUE_PATH_SESSION_PARAM = Pattern.compile(
            "(?i)(;(?:jsessionid|phpsessid|aspsessionid|sid|sessionid)=)([^;/?#]+)");

    private static String sanitizeIssueStepPath(String rawPath) {
        if (rawPath == null || rawPath.isBlank()) {
            return null;
        }
        String value = rawPath.trim();
        int q = value.indexOf('?');
        if (q >= 0) {
            value = value.substring(0, q);
        }
        int f = value.indexOf('#');
        if (f >= 0) {
            value = value.substring(0, f);
        }
        value = ISSUE_PATH_SESSION_PARAM.matcher(value).replaceAll("$1***");
        if (value.isBlank()) {
            return null;
        }
        return value.length() > 256 ? value.substring(0, 256) : value;
    }

    private static String sanitizeIssueText(String raw, int maxLen) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), maxLen));
        for (int i = 0; i < raw.length() && sb.length() < maxLen; i++) {
            char c = raw.charAt(i);
            if (c == 0x7f) {
                continue;
            }
            if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') {
                continue;
            }
            sb.append(c);
        }
        String cleaned = sb.toString().trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    public void setCapabilityDisabled(String conch, String action, boolean disabled, String actor) {
        synchronized (switchLock) {
            ConchRegistry.Active active = registry.active(conch).orElse(null);
            if (active == null || !active.doc().actions().containsKey(action)) {
                throw new IllegalArgumentException("capability not found");
            }
            Origin source = active.origin();
            switches.setDisabled(source, conch, action, disabled, actor);
            // 开关在内存里按「包名.能力」生效。同名的另一份留着停用记录时，启用要一起清掉，
            // 否则重启后又被那条记录停用。
            Origin other = source == Origin.LOCAL ? Origin.OFFICIAL : Origin.LOCAL;
            if (!disabled && switches.disabledKeys(other).contains(conch + "." + action)) {
                switches.setDisabled(other, conch, action, false, actor);
            }
            String key = conch + "." + action;
            if (disabled) {
                switchDisabled.add(key);
                consoleApprovals.invalidateCapability(source, conch, action);
            } else {
                switchDisabled.remove(key);
            }
        }
        notifyCatalogListeners();
    }

    /**
     * 按分组批量启停能力。一级分组同时包含其直属能力与所有下属二级子分组的能力；
     * 底层写入现有能力开关表，不新增数据库表，操作后仍可单独切换某个能力。
     */
    public List<String> setGroupDisabled(String conch, String groupPath, boolean disabled, String actor) {
        List<String> affected;
        synchronized (switchLock) {
            ConchRegistry.Active active = registry.active(conch).orElse(null);
            if (active == null) {
                throw new IllegalArgumentException("conch not found");
            }
            ConchDoc doc = active.doc();
            if (!dev.hermit.common.model.CapabilityGroups.hasGroup(doc, groupPath)) {
                throw new IllegalArgumentException("group not found");
            }
            List<Action> matched = dev.hermit.common.model.CapabilityGroups.actionsInGroup(doc, groupPath);
            ArrayList<String> actionNames = new ArrayList<>(matched.size());
            for (Action action : matched) {
                actionNames.add(action.name());
            }
            if (actionNames.isEmpty()) {
                return List.of();
            }
            Origin source = active.origin();
            switches.setDisabledBatch(source, conch, actionNames, disabled, actor);
            Origin other = source == Origin.LOCAL ? Origin.OFFICIAL : Origin.LOCAL;
            if (!disabled) {
                Set<String> otherDisabled = switches.disabledKeys(other);
                ArrayList<String> clearOther = new ArrayList<>();
                for (String action : actionNames) {
                    if (otherDisabled.contains(conch + "." + action)) {
                        clearOther.add(action);
                    }
                }
                if (!clearOther.isEmpty()) {
                    switches.setDisabledBatch(other, conch, clearOther, false, actor);
                }
            }
            for (String action : actionNames) {
                String key = conch + "." + action;
                if (disabled) {
                    switchDisabled.add(key);
                    consoleApprovals.invalidateCapability(source, conch, action);
                } else {
                    switchDisabled.remove(key);
                }
            }
            affected = List.copyOf(actionNames);
        }
        notifyCatalogListeners();
        return affected;
    }

    /** 高风险能力控制台强确认内存队列。 */
    public ConsoleApprovals consoleApprovals() {
        return consoleApprovals;
    }

    /** 控制台人工批准一次高风险能力调用并写配置审计（不含入参明文）。 */
    public Optional<ConsoleApprovals.ApprovedDecision> approveConsoleCall(String id) {
        Optional<ConsoleApprovals.ApprovedDecision> decision = consoleApprovals.approve(id);
        decision.ifPresent(d -> {
            ConsoleApprovals.PendingApproval entry = d.approval();
            ConsoleApprovals.Key key = entry.key();
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("approvalId", entry.id());
            detail.put("account", key.account());
            detail.put("key", entry.apiKeyName());
            detail.put("channel", entry.channel().name());
            detail.put("version", key.version());
            AuditLog.record(
                    database.dataSource(),
                    clock.instant(),
                    Actors.CONSOLE,
                    AuditKind.CONSOLE_CONFIRM_APPROVED,
                    key.origin().name() + "/" + key.conch() + "/" + key.action(),
                    ApiJson.write(detail));
        });
        return decision;
    }

    /** 控制台人工拒绝一次高风险能力调用并写配置审计。 */
    public Optional<ConsoleApprovals.PendingApproval> rejectConsoleCall(String id, String reason) {
        Optional<ConsoleApprovals.PendingApproval> rejected = consoleApprovals.reject(id);
        rejected.ifPresent(entry -> {
            ConsoleApprovals.Key key = entry.key();
            LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
            detail.put("approvalId", entry.id());
            detail.put("account", key.account());
            detail.put("key", entry.apiKeyName());
            detail.put("channel", entry.channel().name());
            detail.put("version", key.version());
            if (reason != null && !reason.isBlank()) {
                String trimmed = reason.trim();
                detail.put("reason", trimmed.length() > 200 ? trimmed.substring(0, 200) : trimmed);
            }
            AuditLog.record(
                    database.dataSource(),
                    clock.instant(),
                    Actors.CONSOLE,
                    AuditKind.CONSOLE_CONFIRM_REJECTED,
                    key.origin().name() + "/" + key.conch() + "/" + key.action(),
                    ApiJson.write(detail));
        });
        return rejected;
    }

    /** MCP tool-list notifications when a capability switch changes. */
    public void addCatalogListener(Runnable listener) {
        if (listener != null) {
            catalogListeners.add(listener);
        }
    }

    /** MCP notifications when an API key is updated or revoked. */
    public void addApiKeyListener(java.util.function.Consumer<ConchAdmin.ApiKeyChange> listener) {
        if (listener != null) {
            apiKeyListeners.add(listener);
        }
    }

    private void onApiKeyChanged(ConchAdmin.ApiKeyChange change) {
        if (change == null) {
            return;
        }
        if (change.revoked() || change.scopeChanged()) {
            if (fileStage != null) {
                fileStage.invalidateUploadTicketsForOwner(change.apiKeyId());
            }
            if (loginInputTickets != null) {
                loginInputTickets.invalidateOwner(change.apiKeyId());
            }
            if (consoleApprovals != null) {
                consoleApprovals.invalidateApiKey(change.apiKeyId());
            }
        }
        for (java.util.function.Consumer<ConchAdmin.ApiKeyChange> listener : apiKeyListeners) {
            try {
                listener.accept(change);
            } catch (RuntimeException ex) {
                LOG.warning("api key listener failed: " + ex.getClass().getName());
            }
        }
    }

    private void onDebugChanged(boolean enabled, java.util.List<String> deleted) {
        traceMemory.rememberDeleted(deleted);
        if (!enabled) {
            if (localConches != null) {
                localConches.clearGrants();
            }
            if (recorder != null) {
                recorder.clearAll();
            }
        }
    }

    private void notifyCatalogListeners() {
        for (Runnable listener : catalogListeners) {
            try {
                listener.run();
            } catch (RuntimeException ex) {
                LOG.warning("catalog listener failed: " + ex.getClass().getName());
            }
        }
    }

    public void addListener(ExecutionListener listener) {
        invoker.addListener(listener);
    }

    public void startBackground() {
        synchronized (lifecycle) {
            if (closed.get()) {
                return;
            }
            purgeExpired();
            if (scheduler == null) {
                scheduler = scheduler("hermit-crab-retention");
                scheduler.scheduleWithFixedDelay(this::safePurge, 1, 1, TimeUnit.HOURS);
                scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        fileStage.sweep();
                    } catch (RuntimeException ex) {
                        LOG.warning("file stage sweep failed: " + ex.getClass().getName());
                    }
                }, 1, 1, TimeUnit.MINUTES);
                scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        sessions.closeIdleConnections(OutboundHttp.IDLE_CONNECTION_LIMIT);
                    } catch (RuntimeException ex) {
                        LOG.warning("idle connection sweep failed: " + ex.getClass().getName());
                    }
                }, 1, 1, TimeUnit.MINUTES);
                scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        leaseGuard.onLocalClockTick();
                    } catch (RuntimeException ex) {
                        LOG.warning("lease clock tick failed: " + ex.getClass().getName());
                    }
                }, 1, 1, TimeUnit.MINUTES);
            }
        }
    }

    /** Package-visible for lifecycle race regression tests. */
    boolean backgroundRunning() {
        synchronized (lifecycle) {
            return scheduler != null && !scheduler.isShutdown();
        }
    }

    /** Starts retention, sync, and report loops. Safe to call once after HTTP is listening. */
    public void startServing() {
        if (closed.get()) {
            throw new IllegalStateException("runtime is closed");
        }
        prepare();
        synchronized (lifecycle) {
            if (closed.get()) {
                throw new IllegalStateException("runtime is closed");
            }
            if (!serving.compareAndSet(false, true)) {
                return;
            }
            startBackground();
            if (leaseScheduler == null) {
                leaseScheduler = scheduler("hermit-crab-lease");
            }
            leaseGuard.start(leaseScheduler);
            ensureSyncLoop(true);
            ensureReportLoops();
        }
    }

    /** Stops background loops without closing the database. Used when server startup fails. */
    void abandonServing() {
        synchronized (lifecycle) {
            serving.set(false);
            leaseGuard.stop();
            stopScheduler(leaseScheduler);
            leaseScheduler = null;
            ScheduledFuture<?> task = reportSendTask;
            if (task != null) {
                task.cancel(false);
            }
            reportSendTask = null;
            stopScheduler(reportScheduler);
            reportScheduler = null;
            stopScheduler(syncScheduler);
            syncScheduler = null;
            stopScheduler(memoryScheduler);
            memoryScheduler = null;
            stopScheduler(scheduler);
            scheduler = null;
        }
    }

    public void purgeExpired() {
        callLogs.purgeBefore(clock.instant().minus(CALL_LOG_RETENTION));
        idempotency.purgeBefore(clock.instant().minus(IdempotencyStore.TTL));
        AuditLog.purgeBefore(database.dataSource(), clock.instant().minus(CONFIG_AUDIT_RETENTION));
        debug.expire();
        if (debug.get().enabled()) {
            devTraces.deleteExpired(clock.instant());
        } else {
            devTraces.deleteAll();
        }
    }

    private void logTrial(
            ExecutionResult result,
            Map<String, String> secrets,
            String conch,
            String action,
            String account,
            String apiKeyId
    ) {
        String message = null;
        String code = null;
        if (!result.success() && result.error() != null) {
            code = result.error().code().name();
            LinkedHashSet<String> values = new LinkedHashSet<>(knownSecrets.copy());
            if (secrets != null) {
                for (String value : secrets.values()) {
                    if (value != null) {
                        values.add(value);
                    }
                }
            }
            message = Redactor.of(values).redact(result.error().message());
        }
        try {
            callLogs.append(new CallLogStore.NewCall(
                    result.traceId() == null ? "" : result.traceId(),
                    Origin.LOCAL,
                    conch,
                    action,
                    account,
                    result.conchVersion(),
                    result.success(),
                    code,
                    message,
                    result.durationMillis(),
                    apiKeyId,
                    apiKeyId != null ? CallChannel.MCP : CallChannel.CONSOLE), result.stepLogs());
        } catch (RuntimeException ex) {
            LOG.warning("call log failed: " + ex.getClass().getName());
        }
    }

    /**
     * 控制台按需执行 {@code driver: http} 规则包声明的 {@code health_check} 检查项。
     * 仅允许执行同包已声明且未停用的只读（{@code mcp.read_only: true} 且非敏感）且不含 {@code type: file}
     * 入参的能力；每次执行记入本地 {@code call_logs}（{@code channel = CONSOLE}），不上报 Tide。
     */
    public HealthCheckResult runHealthCheck(Origin source, ConchDoc doc, String account) {
        requireUnlocked();
        if (doc == null) {
            throw new IllegalArgumentException("conch not found");
        }
        if ("mcp".equals(doc.driver()) || dev.hermit.common.validate.AuthenticatorChecks.isAuthenticator(doc)) {
            throw new RequestOnlyException(400, ErrorCode.INVALID_INPUT, "仅 driver: http 业务规则包支持健康检查。");
        }
        if (doc.healthCheck().isEmpty()) {
            throw new RequestOnlyException(400, ErrorCode.INVALID_INPUT, "该规则包未声明 health_check 检查项。");
        }
        if (conchSwitchedOff(doc.conch())) {
            throw new RequestOnlyException(409, ErrorCode.CONCH_DISABLED, Invoker.CONCH_SWITCHED_OFF_CALL);
        }
        Account resolved = admin.requireAccount(source, doc.conch(), account);
        Map<String, String> stored = conchConfig.all(source, doc.conch());
        List<String> missingConfig = DeclaredSettings.missingConfig(doc, stored);
        if (!missingConfig.isEmpty()) {
            throw new RequestOnlyException(400, ErrorCode.NOT_CONFIGURED, Invoker.missingConfig(missingConfig));
        }
        SessionKey sessionKey = new SessionKey(source, doc.conch(), resolved.account());
        if (dev.hermit.common.validate.AuthenticatorChecks.uses(doc)) {
            String problem = identities.authenticatorBindingProblem(sessionKey, doc);
            if (problem != null) {
                throw new RequestOnlyException(400, ErrorCode.NOT_CONFIGURED, problem);
            }
        }
        List<String> missingCredentials = admin.missingCredentials(source, doc, resolved.account());
        if (!missingCredentials.isEmpty()) {
            throw new RequestOnlyException(400, ErrorCode.NOT_CONFIGURED,
                    CredentialMessages.missing(resolved.account(), missingCredentials, doc.credentials()));
        }
        Map<String, String> secrets;
        try {
            secrets = vault.decryptForExecution(source, doc.conch(), resolved.account());
        } catch (CredentialDecryptException ex) {
            throw new RequestOnlyException(400, ErrorCode.NOT_CONFIGURED, CredentialDecryptException.MESSAGE);
        }
        Map<String, String> mergedConfig = DeclaredSettings.mergedConfig(doc, stored);
        MappedAccount mapped = new MappedAccount(secrets, mergedConfig);
        InputPreparer preparer = new InputPreparer();
        List<Map<String, Object>> declared = doc.healthCheck();
        int limit = Math.min(declared.size(), dev.hermit.common.validate.HealthCheckChecks.MAX_ITEMS);
        ArrayList<HealthCheckResult.Item> items = new ArrayList<>(limit);
        int passedCount = 0;
        int failedCount = 0;
        int skippedCount = 0;
        boolean loginInputRequired = false;
        boolean blocked = false;
        long totalStart = System.nanoTime();

        for (int i = 0; i < limit; i++) {
            Map<String, Object> raw = declared.get(i);
            Object rawAction = raw == null ? null : raw.get("action");
            String actionName = rawAction instanceof String s ? s.trim() : "";
            Action capability = actionName.isEmpty() ? null : doc.actions().get(actionName);
            String title = capability == null || capability.title() == null ? "" : capability.title();
            Map<String, Object> displayInput = extractHealthCheckInput(raw);

            if (blocked) {
                skippedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, title, displayInput,
                        HealthCheckResult.STATUS_SKIPPED, 0L, null, null, "前置检查因登录或认证受阻，已跳过"));
                continue;
            }
            if (actionName.isEmpty()) {
                failedCount++;
                items.add(new HealthCheckResult.Item(
                        "", "", displayInput,
                        HealthCheckResult.STATUS_FAILED, 0L, null, ErrorCode.INVALID_INPUT.name(), "health_check 项缺少 action"));
                continue;
            }
            if (capability == null) {
                failedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, "", displayInput,
                        HealthCheckResult.STATUS_FAILED, 0L, null, ErrorCode.NOT_FOUND.name(), "能力不存在：" + actionName));
                continue;
            }
            if (capability.kind() != dev.hermit.common.model.CapabilityKind.READ) {
                failedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, title, displayInput,
                        HealthCheckResult.STATUS_FAILED, 0L, null, ErrorCode.INVALID_INPUT.name(),
                        "health_check 仅允许执行只读能力（mcp.read_only: true 且非敏感）"));
                continue;
            }
            if (dev.hermit.common.validate.HealthCheckChecks.hasFileParam(capability)) {
                failedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, title, displayInput,
                        HealthCheckResult.STATUS_FAILED, 0L, null, ErrorCode.INVALID_INPUT.name(),
                        "health_check 不支持包含 type: file 入参的能力"));
                continue;
            }
            if (capabilityDisabled(doc.conch(), actionName)) {
                failedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, title, displayInput,
                        HealthCheckResult.STATUS_FAILED, 0L, null, ErrorCode.CAPABILITY_DISABLED.name(),
                        Invoker.CAPABILITY_DISABLED_MESSAGE));
                continue;
            }
            Object rawInputObj = raw.get("input");
            if (rawInputObj != null && !(rawInputObj instanceof Map<?, ?>)) {
                failedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, title, Map.of(),
                        HealthCheckResult.STATUS_FAILED, 0L, null, ErrorCode.INVALID_INPUT.name(),
                        "health_check.input 必须是映射"));
                continue;
            }
            Map<String, Object> prepared;
            try {
                prepared = preparer.prepare(capability, displayInput);
            } catch (dev.hermit.crab.engine.InvalidInput ex) {
                failedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, title, displayInput,
                        HealthCheckResult.STATUS_FAILED, 0L, null, ErrorCode.INVALID_INPUT.name(), ex.getMessage()));
                continue;
            }

            String traceId = UUID.randomUUID().toString();
            ExecutionRequest request = new ExecutionRequest(
                    traceId, source, doc.conch(), actionName, prepared, resolved.account(), mapped);
            ExecutionResult result = engine.execute(request);
            String errorCode = null;
            String redactedMessage = null;
            if (!result.success() && result.error() != null) {
                errorCode = result.error().code().name();
                redactedMessage = redactMessage(result.error().message(), secrets);
            }
            logHealthCheckCall(source, result, doc.conch(), actionName, resolved.account(), errorCode, redactedMessage);

            if (result.success()) {
                passedCount++;
                items.add(new HealthCheckResult.Item(
                        actionName, title, displayInput,
                        HealthCheckResult.STATUS_PASSED, result.durationMillis(), traceId, null, null));
            } else {
                failedCount++;
                ErrorCode code = result.error() == null ? ErrorCode.INTERNAL : result.error().code();
                if (code == ErrorCode.LOGIN_INPUT_REQUIRED) {
                    loginInputRequired = true;
                    blocked = true;
                } else if (code == ErrorCode.AUTH_FAILED
                        || code == ErrorCode.NOT_CONFIGURED
                        || code == ErrorCode.CLIENT_LOCKED) {
                    blocked = true;
                }
                items.add(new HealthCheckResult.Item(
                        actionName, title, displayInput,
                        HealthCheckResult.STATUS_FAILED, result.durationMillis(), traceId,
                        code.name(), redactedMessage));
            }
        }

        long totalDurationMillis = Math.max(0L, (System.nanoTime() - totalStart) / 1_000_000L);
        return new HealthCheckResult(
                doc.conch(),
                doc.version().toString(),
                CallLogStore.sourceOf(source),
                resolved.account(),
                failedCount == 0 && skippedCount == 0 && passedCount > 0,
                loginInputRequired,
                passedCount,
                failedCount,
                skippedCount,
                totalDurationMillis,
                clock.instant(),
                items);
    }

    private static Map<String, Object> extractHealthCheckInput(Map<String, Object> raw) {
        if (raw == null || !(raw.get("input") instanceof Map<?, ?> map) || map.isEmpty()) {
            return Map.of();
        }
        LinkedHashMap<String, Object> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() != null) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
        }
        return copy;
    }

    private String redactMessage(String raw, Map<String, String> secrets) {
        if (raw == null) {
            return null;
        }
        LinkedHashSet<String> values = new LinkedHashSet<>(knownSecrets.copy());
        if (secrets != null) {
            for (String value : secrets.values()) {
                if (value != null) {
                    values.add(value);
                }
            }
        }
        return Redactor.of(values).redact(raw);
    }

    private void logHealthCheckCall(
            Origin source,
            ExecutionResult result,
            String conch,
            String action,
            String account,
            String code,
            String message
    ) {
        try {
            callLogs.append(new CallLogStore.NewCall(
                    result.traceId() == null ? "" : result.traceId(),
                    source,
                    conch,
                    action,
                    account,
                    result.conchVersion(),
                    result.success(),
                    code,
                    message,
                    result.durationMillis(),
                    null,
                    CallChannel.CONSOLE), result.stepLogs());
        } catch (RuntimeException ex) {
            LOG.warning("health check call log failed: " + ex.getClass().getName());
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            leaseGuard.close();
            recorder.close();
            fileStage.close();
            abandonServing();
            ReportQueue queue = reportQueue;
            if (queue != null) {
                try {
                    queue.flushMemory();
                } catch (RuntimeException ex) {
                    LOG.warning("report memory flush failed: " + ex.getClass().getName());
                }
            }
            mcpForwarder.close();
            sessions.close();
            database.close();
        } finally {
            tlsTrust.close();
            OutboundTls.restore(previousTls);
        }
    }

    private void safePurge() {
        try {
            purgeExpired();
        } catch (RuntimeException ex) {
            LOG.warning("retention failed: " + ex.getClass().getName());
        }
    }

    private void rememberCompletedSync(SyncReport report) {
        if (report != null) {
            lastSync = report;
        }
    }

    private void recordCredentialChanges(SyncReport report) {
        for (CredentialDeclarationChange change : report.credentialChanges()) {
            recordCredentialChange(change, Actors.SYNC);
        }
    }

    private void recordCredentialChange(CredentialDeclarationChange change, String actor) {
        LinkedHashMap<String, Object> detail = new LinkedHashMap<>();
        detail.put("addedRequired", new ArrayList<>(new TreeSet<>(change.addedRequired())));
        detail.put("removed", new ArrayList<>(new TreeSet<>(change.removed())));
        AuditLog.record(
                database.dataSource(),
                clock.instant(),
                actor,
                AuditKind.CREDENTIAL_DECLARATION,
                change.conch(),
                ApiJson.write(detail));
    }

    private boolean hasInstalledPointer() {
        Path root = paths.conches();
        if (!Files.isDirectory(root)) {
            return false;
        }
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : children.filter(Files::isDirectory).toList()) {
                if (Files.isRegularFile(child.resolve("current"))) {
                    return true;
                }
            }
            return false;
        } catch (IOException ex) {
            throw new UncheckedIOException("cannot list installed conches", ex);
        }
    }

    private void attachReef(URI reefUrl, Optional<String> token, PublicKey key, Duration interval, UUID instance) {
        SyncSettings syncSettings = new SyncSettings(reefUrl, token, key, interval, instance);
        ConchSync sync = new ConchSync(
                syncSettings, paths, registry.scoped(Origin.OFFICIAL), vault, database.dataSource(), clock, disabledConches);
        sync.onReport(this::rememberCompletedSync);
        sync.bindSourceTracker(officialSourceTracker());
        sync.bindIcons(icons);
        sync.bindReadmes(readmes);
        sync.bindReleaseSupplier(leaseGuard::cachedRelease);
        sync.bindLockCheck(leaseGuard::requireUnlocked);
        sync.bindAuthRejected(() -> {
            if (leaseGuard.managed()) {
                leaseGuard.checkNow();
            }
        });
        this.conchSync = sync;
        admin.bindStagedDeclarations(sync::stagedDeclaration);
        ReportSettings reportSettings = new ReportSettings(
                reportEnabled, reefUrl, token, instance, CrabVersion.CURRENT.toString());
        this.liveReport = new LiveReportSettings(reportSettings);
        this.reportQueue = new ReportQueue(liveReport, database.dataSource(), clock);
        invoker.bindHooks(reportQueue);
        invoker.bindVersionSuccess(database.dataSource(), clock);
        this.reportSender = new ReportSender(liveReport, reportQueue, clock);
        this.reefKey = key;
        this.activeReefFingerprint = ReefBootstrap.fingerprint(key);
    }

    private void applyReefConnection(String urlText, Optional<String> token, PublicKey key, boolean keyChanged) {
        URI reefUrl = reefUri(urlText);
        UUID instance = UUID.fromString(instanceId);
        if (conchSync == null) {
            attachReef(reefUrl, token, key, Duration.ofSeconds(config.syncIntervalSeconds()), instance);
            return;
        }
        SyncSettings current = conchSync.currentSettings();
        conchSync.retarget(new SyncSettings(
                reefUrl, token, key, current.interval(), current.instanceId()), keyChanged);
        this.reefKey = key;
        this.activeReefFingerprint = ReefBootstrap.fingerprint(key);
        ReportSettings next = new ReportSettings(
                reportEnabled, reefUrl, token, instance, CrabVersion.CURRENT.toString());
        if (liveReport == null) {
            this.liveReport = new LiveReportSettings(next);
            this.reportQueue = new ReportQueue(liveReport, database.dataSource(), clock);
            invoker.bindHooks(reportQueue);
            invoker.bindVersionSuccess(database.dataSource(), clock);
            this.reportSender = new ReportSender(liveReport, reportQueue, clock);
        } else {
            liveReport.set(next);
            if (reportSender == null) {
                this.reportSender = new ReportSender(liveReport, reportQueue, clock);
            }
        }
    }

    private void disconnectActiveLocked(Instant now) {
        PublicKey previousKey = reefKey;
        if (previousKey != null) {
            backfillMissingOfficialSources(previousKey);
        }
        synchronized (lifecycle) {
            stopScheduler(syncScheduler);
            syncScheduler = null;
            if (reportSendTask != null) {
                reportSendTask.cancel(false);
                reportSendTask = null;
            }
            stopScheduler(reportScheduler);
            reportScheduler = null;
            stopScheduler(memoryScheduler);
            memoryScheduler = null;
            clearPendingReports();
            conchSync = null;
            reportSender = null;
            liveReport = null;
            reportQueue = null;
            invoker.bindHooks(null);
            admin.bindStagedDeclarations(conch -> Optional.empty());
            lastSync = null;
            reefKey = null;
            activeReefFingerprint = null;
        }
        ConchSync.clearSyncCache(database.dataSource());
        reefProfiles.writeState(dev.hermit.crab.store.ReefProfileStore.Mode.DISCONNECTED, null, now);
        ReefBootstrap.delete(paths);
    }

    private void clearPendingReports() {
        ReportSender sender = reportSender;
        if (sender != null) {
            sender.clearPending();
            return;
        }
        ReportQueue queue = reportQueue;
        if (queue != null) {
            queue.clearAllPending();
            return;
        }
        if (database != null) {
            ReportQueue.clearPersistedPending(database.dataSource());
        }
    }

    private ConchSync.OfficialSourceTracker officialSourceTracker() {
        return new ConchSync.OfficialSourceTracker() {
            @Override
            public boolean belongsToCurrentReef(String conch) {
                return isOfficialMatchingActiveReef(conch);
            }

            @Override
            public boolean isFromOtherReef(String conch) {
                if (conch == null || conch.isBlank()) {
                    return false;
                }
                String activeFp = activeReefFingerprint;
                if (activeFp == null) {
                    return false;
                }
                String sourceFp = reefProfiles.sourceFingerprint(conch).orElse(null);
                if (sourceFp == null || activeFp.equals(sourceFp)) {
                    return false;
                }
                return registry.has(conch, Origin.OFFICIAL)
                        || subscriptions.contains(conch)
                        || ConchSync.hasCurrentPointer(paths, conch);
            }

            @Override
            public void recordCurrentSource(String conch) {
                String activeFp = activeReefFingerprint;
                if (activeFp != null && conch != null && !conch.isBlank()) {
                    reefProfiles.recordOfficialSource(conch, activeFp, clock.instant());
                }
            }

            @Override
            public PublicKey keyForOfficial(String conch) {
                return publicKeyForOfficial(conch);
            }

            @Override
            public String sourceKeyId(String conch) {
                return officialIconKeyId(conch);
            }

            @Override
            public String activeKeyId() {
                return activeReefFingerprint;
            }
        };
    }

    private boolean isOfficialMatchingActiveReef(String conch) {
        if (conch == null || conch.isBlank()) {
            return false;
        }
        String activeFp = activeReefFingerprint;
        if (conchSync == null || activeFp == null) {
            return false;
        }
        String sourceFp = reefProfiles.sourceFingerprint(conch).orElse(null);
        return sourceFp == null || activeFp.equals(sourceFp);
    }

    private boolean isOfficialReportable(String conch) {
        if (conch == null || conch.isBlank()) {
            return false;
        }
        String activeFp = activeReefFingerprint;
        String sourceFp = reefProfiles.sourceFingerprint(conch).orElse(null);
        if (sourceFp != null) {
            return conchSync != null && activeFp != null && activeFp.equals(sourceFp);
        }
        return reefProfiles.readState()
                .map(state -> state.mode() != dev.hermit.crab.store.ReefProfileStore.Mode.DISCONNECTED)
                .orElse(true);
    }

    private PublicKey publicKeyForOfficial(String conch) {
        if (conch != null && !conch.isBlank()) {
            String fp = reefProfiles.sourceFingerprint(conch).orElse(null);
            if (fp != null) {
                PublicKey key = reefProfiles.findKey(fp)
                        .map(dev.hermit.crab.store.ReefProfileStore.KeyEntry::publicKey)
                        .orElse(null);
                if (key != null) {
                    return key;
                }
            }
        }
        return reefKey;
    }

    private boolean hasAnyKeyForInstalledPointers() {
        Path root = paths.conches();
        if (!Files.isDirectory(root)) {
            return true;
        }
        try (Stream<Path> children = Files.list(root)) {
            for (Path child : children.filter(Files::isDirectory).toList()) {
                if (!Files.isRegularFile(child.resolve("current"))) {
                    continue;
                }
                String conch = child.getFileName().toString();
                if (publicKeyForOfficial(conch) == null) {
                    return false;
                }
            }
            return true;
        } catch (IOException ex) {
            throw new UncheckedIOException("cannot list installed conches", ex);
        }
    }

    private void backfillMissingOfficialSources(PublicKey key) {
        String fp = ReefBootstrap.fingerprint(key);
        if (fp == null) {
            return;
        }
        Instant now = clock.instant();
        String pem = dev.hermit.common.pkg.Ed25519Keys.writePublicPem(key);
        reefProfiles.upsertKey(fp, pem, null, null, now);
        Path root = paths.conches();
        if (Files.isDirectory(root)) {
            try (Stream<Path> children = Files.list(root)) {
                for (Path child : children.filter(Files::isDirectory).toList()) {
                    if (Files.isRegularFile(child.resolve("current"))) {
                        reefProfiles.recordOfficialSourceIfAbsent(child.getFileName().toString(), fp, now);
                    }
                }
            } catch (IOException ex) {
                LOG.warning("failed to scan installed conches for source backfill: " + ex.getClass().getName());
            }
        }
        for (String subscribed : subscriptions.names()) {
            if (subscribed != null && !subscribed.isBlank()) {
                reefProfiles.recordOfficialSourceIfAbsent(subscribed, fp, now);
            }
        }
    }

    private void pruneOrphanReefKeys() {
        LinkedHashSet<String> keep = new LinkedHashSet<>();
        String activeFp = activeReefFingerprint;
        if (activeFp != null) {
            keep.add(activeFp);
        }
        PublicKey configKey = ReefPublicKeys.read(rawConfig.reefPublicKey(), paths.root());
        if (configKey != null) {
            String configFp = ReefBootstrap.fingerprint(configKey);
            if (configFp != null) {
                keep.add(configFp);
            }
        }
        reefProfiles.pruneOrphanKeys(keep);
    }

    private static dev.hermit.crab.store.ReefProfileStore.Profile findMatchingProfile(
            List<dev.hermit.crab.store.ReefProfileStore.Profile> existing,
            String fp,
            String url,
            String owner,
            String tokenName
    ) {
        for (dev.hermit.crab.store.ReefProfileStore.Profile profile : existing) {
            if (Objects.equals(fp, profile.publicKeyFingerprint())
                    && Objects.equals(url, profile.url())
                    && Objects.equals(owner, profile.owner())
                    && Objects.equals(tokenName, profile.tokenName())) {
                return profile;
            }
        }
        return null;
    }

    private static Instant parseInstantOr(String text, Instant fallback) {
        if (text == null || text.isBlank()) {
            return fallback;
        }
        try {
            return Instant.parse(text);
        } catch (RuntimeException ex) {
            return fallback;
        }
    }

    private Map<String, Object> reefView() {
        dev.hermit.crab.store.ReefProfileStore.ConnectionState state = reefProfiles.readState().orElse(null);
        List<dev.hermit.crab.store.ReefProfileStore.Profile> savedProfiles = reefProfiles.listProfiles();
        boolean explicitlyDisconnected = state != null
                && state.mode() == dev.hermit.crab.store.ReefProfileStore.Mode.DISCONNECTED;
        String activeProfileId = state != null
                && state.mode() == dev.hermit.crab.store.ReefProfileStore.Mode.PROFILE
                ? state.activeProfileId()
                : null;
        dev.hermit.crab.store.ReefProfileStore.Profile activeProfile = activeProfileId == null
                ? null
                : savedProfiles.stream().filter(p -> activeProfileId.equals(p.id())).findFirst().orElse(null);

        String url = null;
        String source = null;
        String owner = null;
        String tokenName = null;
        String tokenPrefix = null;
        String fp = null;
        String importedAt = null;
        String activeProfileName = null;

        if (conchSync != null) {
            SyncSettings current = conchSync.currentSettings();
            url = current.reefUrl().toString();
            fp = ReefBootstrap.fingerprint(current.reefKey());
            if (activeProfile != null) {
                source = "BOOTSTRAP";
                owner = activeProfile.owner();
                tokenName = activeProfile.tokenName();
                tokenPrefix = activeProfile.tokenPrefix();
                importedAt = activeProfile.updatedAt() == null ? null : activeProfile.updatedAt().toString();
                activeProfileName = activeProfile.name();
            } else {
                source = "CONFIG";
                tokenPrefix = ReefBootstrap.tokenPrefix(current.token().orElse(null));
                activeProfileName = "配置文件（config.yml）";
            }
        }

        boolean hasConfigConnection = rawConfig.reefUrl() != null && !rawConfig.reefUrl().isBlank()
                && ReefPublicKeys.read(rawConfig.reefPublicKey(), paths.root()) != null;
        Map<String, Object> configConnection = null;
        if (hasConfigConnection) {
            PublicKey cfgKey = ReefPublicKeys.read(rawConfig.reefPublicKey(), paths.root());
            LinkedHashMap<String, Object> cfg = new LinkedHashMap<>();
            cfg.put("url", rawConfig.reefUrl());
            cfg.put("tokenPrefix", ReefBootstrap.tokenPrefix(rawConfig.reefToken()));
            cfg.put("publicKeyFingerprint", ReefBootstrap.fingerprint(cfgKey));
            cfg.put("active", "CONFIG".equals(source));
            configConnection = cfg;
        }

        ArrayList<Map<String, Object>> profileRows = new ArrayList<>();
        for (dev.hermit.crab.store.ReefProfileStore.Profile profile : savedProfiles) {
            LinkedHashMap<String, Object> row = new LinkedHashMap<>();
            row.put("id", profile.id());
            row.put("name", profile.name());
            row.put("url", profile.url());
            row.put("owner", profile.owner());
            row.put("tokenName", profile.tokenName());
            row.put("tokenPrefix", profile.tokenPrefix());
            row.put("publicKeyFingerprint", profile.publicKeyFingerprint());
            row.put("active", conchSync != null && profile.id().equals(activeProfileId));
            row.put("unreadable", profile.unreadable());
            row.put("createdAt", profile.createdAt() == null ? null : profile.createdAt().toString());
            row.put("updatedAt", profile.updatedAt() == null ? null : profile.updatedAt().toString());
            row.put("lastConnectedAt", profile.lastConnectedAt() == null ? null : profile.lastConnectedAt().toString());
            profileRows.add(row);
        }

        LinkedHashMap<String, Object> body = new LinkedHashMap<>();
        body.put("configured", url != null);
        body.put("source", source);
        body.put("url", url);
        body.put("owner", owner);
        body.put("tokenName", tokenName);
        body.put("tokenPrefix", tokenPrefix);
        body.put("publicKeyFingerprint", fp);
        body.put("instanceId", instanceId);
        body.put("importedAt", importedAt);
        body.put("activeProfileId", conchSync != null ? activeProfileId : null);
        body.put("activeProfileName", activeProfileName);
        body.put("explicitlyDisconnected", explicitlyDisconnected);
        body.put("hasConfigConnection", hasConfigConnection);
        body.put("configConnection", configConnection);
        body.put("profiles", profileRows);
        return body;
    }

    private void ensureSyncLoop(boolean immediate) {
        if (conchSync == null || closed.get()) {
            return;
        }
        if (syncScheduler == null) {
            syncScheduler = scheduler("hermit-crab-sync");
            conchSync.start(syncScheduler);
        }
        if (immediate) {
            syncScheduler.execute(this::syncQuietly);
        }
    }

    private void ensureReportLoops() {
        if (closed.get()) {
            return;
        }
        if (reportQueue != null && memoryScheduler == null) {
            memoryScheduler = scheduler("hermit-crab-report-memory");
            long seconds = ReportQueue.MEMORY_FLUSH_INTERVAL.toSeconds();
            memoryScheduler.scheduleWithFixedDelay(this::flushMemoryQuietly, seconds, seconds, TimeUnit.SECONDS);
        }
        rescheduleReportSend();
    }

    private void rescheduleReportSend() {
        if (!serving.get() || reportSender == null || closed.get()) {
            return;
        }
        if (reportScheduler == null) {
            reportScheduler = scheduler("hermit-crab-report");
        }
        ScheduledFuture<?> previous = reportSendTask;
        if (previous != null) {
            previous.cancel(false);
        }
        long seconds = Math.max(60L, reportIntervalSeconds);
        reportSendTask = reportScheduler.scheduleWithFixedDelay(this::flushQuietly, seconds, seconds, TimeUnit.SECONDS);
    }

    private void flushMemoryQuietly() {
        ReportQueue queue = reportQueue;
        if (queue == null) {
            return;
        }
        try {
            queue.flushMemory();
        } catch (RuntimeException ex) {
            LOG.warning("report memory flush failed: " + ex.getClass().getName());
        }
    }

    private static ScheduledExecutorService scheduler(String name) {
        return Executors.newSingleThreadScheduledExecutor(task -> {
            Thread thread = new Thread(task, name);
            thread.setDaemon(true);
            return thread;
        });
    }

    private static void stopScheduler(ScheduledExecutorService executor) {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
    }

    private static URI reefUri(String text) {
        URI uri;
        try {
            uri = URI.create(text);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("reef.url is not a usable http(s) address");
        }
        String scheme = uri.getScheme();
        if (scheme == null || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new IllegalStateException("reef.url is not a usable http(s) address");
        }
        return uri;
    }
}
