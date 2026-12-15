package dev.hermit.crab.recorder;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.stream.Stream;

import dev.hermit.common.error.ErrorCode;

/**
 * Memory-only, developer-mode-only manager for browser recording sessions and confirmed redacted snapshots.
 * Never persists captures to H2 or uploads to Reef; turning off developer mode or closing Crab wipes
 * all sessions, terminates any launched browser process, and clears all snapshots.
 */
public final class RecorderManager implements AutoCloseable {
    public static final int MAX_SNAPSHOTS = 10;
    /** 一份快照里全部请求体和响应体的字符数合计上限。 */
    public static final long MAX_SNAPSHOT_TOTAL_CHARS = 16L * 1024 * 1024;
    public static final int MAX_SESSION_ENTRIES = CdpNetworkCollector.DEFAULT_MAX_ENTRIES;
    public static final int MIN_SESSION_ENTRIES = CdpNetworkCollector.MIN_MAX_ENTRIES;
    public static final int MAX_SESSION_ENTRIES_LIMIT = CdpNetworkCollector.MAX_ALLOWED_ENTRIES;
    public static final int DEFAULT_PAGE_SIZE = 50;
    public static final int MAX_PAGE_SIZE = 200;
    private static final String DEV_MODE_REQUIRED = "先打开开发者模式。";

    public enum SessionState {
        IDLE,
        RECORDING,
        STOPPED
    }

    public record StartRequest(
            String mode,
            String startUrl,
            String browserPath,
            String debugEndpoint,
            boolean headless,
            boolean ignoreCertErrors,
            Integer maxEntries
    ) {
        public StartRequest(
                String mode,
                String startUrl,
                String browserPath,
                String debugEndpoint,
                boolean headless
        ) {
            this(mode, startUrl, browserPath, debugEndpoint, headless, false, null);
        }

        public StartRequest(
                String mode,
                String startUrl,
                String browserPath,
                String debugEndpoint,
                boolean headless,
                boolean ignoreCertErrors
        ) {
            this(mode, startUrl, browserPath, debugEndpoint, headless, ignoreCertErrors, null);
        }
    }

    public record RecorderStatus(
            boolean devMode,
            SessionState state,
            String sessionId,
            String mode,
            String source,
            String startUrl,
            Instant startedAt,
            Instant stoppedAt,
            int totalEntries,
            int businessEntries,
            int maxEntries,
            int droppedEntries,
            boolean browserConnected,
            String disconnectReason,
            List<BrowserDetector.DetectedBrowser> browsers,
            boolean defaultRemoteDebuggingDetected,
            List<CaptureSnapshot> snapshots
    ) {
    }

    public record OriginCount(String origin, int count) {
    }

    public record EntrySummary(
            String id,
            int index,
            Instant startedAt,
            long durationMs,
            String method,
            String url,
            String origin,
            String path,
            String resourceType,
            boolean staticAsset,
            int status,
            String statusText,
            String mimeType,
            String redirectTo,
            boolean binary,
            String contentDisposition,
            long responseBytes,
            String errorText,
            boolean hasRequestBody,
            boolean hasResponseBody
    ) {
    }

    public record EntryPage(
            List<EntrySummary> entries,
            int total,
            int page,
            int pageSize,
            int totalBeforeFilter,
            List<OriginCount> origins
    ) {
    }

    public record EntryIdList(List<String> ids, int total) {
    }

    private static final long BROWSER_CACHE_SECONDS = 30L;

    private final Path profileBaseDir;
    private final Clock clock;
    private final Function<String, String> environment;
    private final BooleanSupplier devModeEnabled;

    private final Object lock = new Object();
    private List<BrowserDetector.DetectedBrowser> cachedBrowsers;
    private Instant browsersCachedAt;
    private SessionState state = SessionState.IDLE;
    private String sessionId;
    private String mode;
    private String source;
    private String startUrl;
    private Instant startedAt;
    private Instant stoppedAt;
    private int sessionMaxEntries = MAX_SESSION_ENTRIES;
    private int stoppedBusinessCount;
    private int stoppedDroppedEntries;
    private BrowserLauncher.LaunchedBrowser launchedBrowser;
    private CdpNetworkCollector collector;
    private List<RecordedEntry> stoppedEntries = List.of();
    private final LinkedHashMap<String, CaptureSnapshot> snapshots = new LinkedHashMap<>();

    public RecorderManager(
            Path profileBaseDir,
            Clock clock,
            Function<String, String> environment,
            BooleanSupplier devModeEnabled
    ) {
        this.profileBaseDir = profileBaseDir;
        this.clock = clock == null ? Clock.systemUTC() : clock;
        this.environment = environment == null ? System::getenv : environment;
        this.devModeEnabled = devModeEnabled == null ? () -> false : devModeEnabled;
        sweepStaleProfiles();
    }

    public RecorderStatus status() {
        boolean enabled = devModeEnabled.getAsBoolean();
        if (!enabled) {
            clearAll();
        }
        List<BrowserDetector.DetectedBrowser> browsers = detectBrowsersCached();
        boolean recordingNow;
        synchronized (lock) {
            recordingNow = state == SessionState.RECORDING;
        }
        boolean defaultPort = false;
        if (!recordingNow) {
            List<Path> defaultPorts = BrowserDetector.findDefaultDevToolsActivePorts(
                    System.getProperty("os.name", ""),
                    environment,
                    System.getProperty("user.home", ""));
            defaultPort = BrowserLauncher.hasLiveDefaultDevToolsPort(defaultPorts);
        }
        synchronized (lock) {
            int total;
            int business;
            int maxCap;
            int dropped;
            if (state == SessionState.RECORDING && collector != null) {
                total = collector.entryCount();
                business = collector.businessEntryCount();
                maxCap = collector.maxEntries();
                dropped = collector.droppedEntries();
            } else if (state == SessionState.STOPPED) {
                total = stoppedEntries.size();
                business = stoppedBusinessCount;
                maxCap = sessionMaxEntries;
                dropped = stoppedDroppedEntries;
            } else {
                total = 0;
                business = 0;
                maxCap = MAX_SESSION_ENTRIES;
                dropped = 0;
            }
            boolean connected = state == SessionState.RECORDING && collector != null && collector.isConnected();
            String reason = state == SessionState.RECORDING && collector != null ? collector.disconnectReason() : null;
            return new RecorderStatus(
                    enabled,
                    state,
                    sessionId,
                    mode,
                    source,
                    startUrl,
                    startedAt,
                    stoppedAt,
                    total,
                    business,
                    maxCap,
                    dropped,
                    connected,
                    reason,
                    browsers,
                    defaultPort,
                    List.copyOf(snapshots.values()));
        }
    }

    private List<BrowserDetector.DetectedBrowser> detectBrowsersCached() {
        Instant now = clock.instant();
        synchronized (lock) {
            if (cachedBrowsers != null && browsersCachedAt != null
                    && (!cachedBrowsers.isEmpty() || state == SessionState.RECORDING)
                    && !now.isAfter(browsersCachedAt.plusSeconds(BROWSER_CACHE_SECONDS))) {
                return cachedBrowsers;
            }
        }
        List<BrowserDetector.DetectedBrowser> fresh = BrowserDetector.detect(
                System.getProperty("os.name", ""),
                environment,
                System.getProperty("user.home", ""));
        synchronized (lock) {
            cachedBrowsers = fresh;
            browsersCachedAt = now;
        }
        return fresh;
    }

    public RecorderStatus start(StartRequest request) {
        requireDevMode();
        String modeValue = request == null || request.mode() == null || request.mode().isBlank()
                ? "launch"
                : request.mode().trim().toLowerCase(Locale.ROOT);
        if (!"launch".equals(modeValue) && !"attach".equals(modeValue)) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, "录制模式只支持 launch（启动独立浏览器）或 attach（连接本机调试浏览器）。");
        }
        int effectiveMaxEntries = normalizeMaxEntries(request == null ? null : request.maxEntries());

        String id = "rec_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String normalizedUrl = request == null ? "about:blank" : BrowserLauncher.normalizeStartUrl(request.startUrl());

        synchronized (lock) {
            if (state == SessionState.RECORDING) {
                throw new RecorderException(409, ErrorCode.CONFLICT, "当前已有正在进行的录制会话，请先停止录制。");
            }
        }

        BrowserLauncher.LaunchedBrowser browser = null;
        CdpNetworkCollector newCollector = null;
        try {
            URI wsUri;
            String navigateUrl = null;
            if ("launch".equals(modeValue)) {
                Path executable = resolveLaunchExecutable(request == null ? null : request.browserPath());
                Path profileDir = profileBaseDir.resolve(id);
                // Launch on about:blank so CDP Network.enable finishes before navigating to startUrl,
                // guaranteeing the very first login/redirect hop is captured.
                browser = BrowserLauncher.launch(executable, profileDir, "about:blank", request != null && request.headless());
                wsUri = browser.wsUri();
                if (!"about:blank".equalsIgnoreCase(normalizedUrl)) {
                    navigateUrl = normalizedUrl;
                }
            } else {
                wsUri = BrowserLauncher.resolveAttachUri(request == null ? null : request.debugEndpoint());
                if (!"about:blank".equalsIgnoreCase(normalizedUrl)) {
                    navigateUrl = normalizedUrl;
                }
            }
            newCollector = CdpNetworkCollector.connect(
                    wsUri, clock, effectiveMaxEntries, navigateUrl, request != null && request.ignoreCertErrors());
        } catch (RuntimeException ex) {
            if (newCollector != null) {
                newCollector.close();
            }
            if (browser != null) {
                browser.close();
            }
            throw ex;
        }

        synchronized (lock) {
            if (!devModeEnabled.getAsBoolean()) {
                newCollector.close();
                if (browser != null) {
                    browser.close();
                }
                throw new RecorderException(409, ErrorCode.NOT_CONFIGURED, DEV_MODE_REQUIRED);
            }
            if (state == SessionState.RECORDING) {
                newCollector.close();
                if (browser != null) {
                    browser.close();
                }
                throw new RecorderException(409, ErrorCode.CONFLICT, "当前已有正在进行的录制会话，请先停止录制。");
            }
            this.state = SessionState.RECORDING;
            this.sessionId = id;
            this.mode = modeValue;
            this.source = "launch".equals(modeValue) ? "chrome_launch" : "chrome_attach";
            this.startUrl = normalizedUrl;
            this.startedAt = clock.instant();
            this.stoppedAt = null;
            this.sessionMaxEntries = effectiveMaxEntries;
            this.stoppedBusinessCount = 0;
            this.stoppedDroppedEntries = 0;
            this.launchedBrowser = browser;
            this.collector = newCollector;
            this.stoppedEntries = List.of();
        }
        return status();
    }

    public RecorderStatus stop() {
        requireDevMode();
        CdpNetworkCollector activeCollector;
        BrowserLauncher.LaunchedBrowser activeBrowser;
        synchronized (lock) {
            if (state != SessionState.RECORDING) {
                return status();
            }
            activeCollector = this.collector;
            activeBrowser = this.launchedBrowser;
            this.collector = null;
            this.launchedBrowser = null;
        }

        List<RecordedEntry> collected = List.of();
        int dropped = 0;
        int maxCap = MAX_SESSION_ENTRIES;
        boolean gracefulCloseRequested = false;
        try {
            if (activeCollector != null) {
                gracefulCloseRequested = activeBrowser != null;
                collected = activeCollector.finishAndCollect(gracefulCloseRequested);
                dropped = activeCollector.droppedEntries();
                maxCap = activeCollector.maxEntries();
            }
        } finally {
            if (activeBrowser != null) {
                activeBrowser.close(gracefulCloseRequested);
            }
        }

        int businessCount = countBusiness(collected);
        synchronized (lock) {
            this.stoppedEntries = collected;
            this.stoppedBusinessCount = businessCount;
            this.sessionMaxEntries = maxCap;
            this.stoppedDroppedEntries = dropped;
            this.state = SessionState.STOPPED;
            this.stoppedAt = clock.instant();
        }
        return status();
    }

    public RecorderStatus importHar(byte[] bytes, String fileName) {
        return importHar(bytes, fileName, null);
    }

    public RecorderStatus importHar(byte[] bytes, String fileName, Integer maxEntries) {
        requireDevMode();
        int effectiveMaxEntries = normalizeMaxEntries(maxEntries);
        synchronized (lock) {
            if (state == SessionState.RECORDING) {
                throw new RecorderException(409, ErrorCode.CONFLICT, "正在录制浏览器，请先停止录制再导入 HAR 文件。");
            }
        }
        HarImporter.ParseResult parsed = HarImporter.parseWithStats(bytes, effectiveMaxEntries);
        if (parsed.entries().isEmpty()) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, "HAR 文件中没有可解析的 HTTP(S) 请求记录。");
        }
        String id = "har_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        Instant now = clock.instant();
        synchronized (lock) {
            if (!devModeEnabled.getAsBoolean()) {
                throw new RecorderException(409, ErrorCode.NOT_CONFIGURED, DEV_MODE_REQUIRED);
            }
            if (state == SessionState.RECORDING) {
                throw new RecorderException(409, ErrorCode.CONFLICT, "正在录制浏览器，请先停止录制再导入 HAR 文件。");
            }
            this.state = SessionState.STOPPED;
            this.sessionId = id;
            this.mode = "import";
            this.source = "har_import";
            this.startUrl = fileName == null || fileName.isBlank() ? "imported.har" : fileName.trim();
            this.startedAt = now;
            this.stoppedAt = now;
            this.sessionMaxEntries = effectiveMaxEntries;
            this.stoppedEntries = parsed.entries();
            this.stoppedBusinessCount = parsed.businessEntries();
            this.stoppedDroppedEntries = parsed.droppedEntries();
        }
        return status();
    }

    public List<RecordedEntry> listSessionEntries(boolean includeStatic) {
        requireDevMode();
        List<RecordedEntry> current;
        synchronized (lock) {
            current = currentEntriesLocked();
        }
        ArrayList<RecordedEntry> out = new ArrayList<>();
        int index = 0;
        for (RecordedEntry raw : current) {
            if (!includeStatic && raw.staticAsset()) {
                continue;
            }
            index++;
            out.add(CaptureRedactor.redactEntry(raw, index, Set.of(), CaptureRedactor.DEFAULT_PREVIEW_BODY_CHARS));
        }
        return List.copyOf(out);
    }

    /**
     * 服务端分页与筛选查询：仅对列表展示需要的 URL/路径做轻量脱敏，不对请求体/响应体重复脱敏。
     */
    public EntryPage querySessionEntries(
            boolean includeStatic,
            String originFilter,
            String keyword,
            Integer pageParam,
            Integer pageSizeParam
    ) {
        requireDevMode();
        int page = pageParam == null ? 1 : pageParam;
        int pageSize = pageSizeParam == null ? DEFAULT_PAGE_SIZE : pageSizeParam;
        if (page < 1) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, "page 必须是大于等于 1 的整数。");
        }
        if (pageSize < 1 || pageSize > MAX_PAGE_SIZE) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT,
                    "pageSize 必须在 1 到 " + MAX_PAGE_SIZE + " 之间。");
        }
        String originWanted = originFilter == null ? "" : originFilter.trim();
        String q = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);

        List<RecordedEntry> current;
        synchronized (lock) {
            current = currentEntriesLocked();
        }

        LinkedHashMap<String, Integer> originCounts = new LinkedHashMap<>();
        int totalBeforeFilter = 0;
        int matchedCount = 0;
        long offsetLong = (long) (page - 1) * pageSize;
        long endLong = offsetLong + pageSize;
        ArrayList<EntrySummary> pageItems = new ArrayList<>(Math.min(pageSize, current.size()));

        for (RecordedEntry raw : current) {
            if (!includeStatic && raw.staticAsset()) {
                continue;
            }
            totalBeforeFilter++;
            if (raw.origin() != null && !raw.origin().isEmpty()) {
                originCounts.merge(raw.origin(), 1, Integer::sum);
            }
            if (!originWanted.isEmpty() && !originWanted.equals(raw.origin())) {
                continue;
            }
            String redactedUrl = null;
            if (!q.isEmpty()) {
                boolean quickHit = containsIgnoreCase(raw.method(), q)
                        || Integer.toString(raw.status()).contains(q)
                        || containsIgnoreCase(raw.resourceType(), q);
                if (!quickHit) {
                    redactedUrl = CaptureRedactor.redactUrlPreview(raw.url());
                    if (!containsIgnoreCase(redactedUrl, q)) {
                        continue;
                    }
                }
            }
            if (matchedCount >= offsetLong && matchedCount < endLong) {
                String url = redactedUrl != null ? redactedUrl : CaptureRedactor.redactUrlPreview(raw.url());
                pageItems.add(toEntrySummary(raw, totalBeforeFilter, url));
            }
            matchedCount++;
        }

        ArrayList<OriginCount> origins = new ArrayList<>(originCounts.size());
        for (Map.Entry<String, Integer> e : originCounts.entrySet()) {
            origins.add(new OriginCount(e.getKey(), e.getValue()));
        }
        return new EntryPage(List.copyOf(pageItems), matchedCount, page, pageSize, totalBeforeFilter, List.copyOf(origins));
    }

    /** 仅返回当前筛选条件下的请求 ID 列表，供跨页全选与停止录制后自动勾选使用。 */
    public EntryIdList listMatchingEntryIds(boolean includeStatic, String originFilter, String keyword) {
        requireDevMode();
        String originWanted = originFilter == null ? "" : originFilter.trim();
        String q = keyword == null ? "" : keyword.trim().toLowerCase(Locale.ROOT);

        List<RecordedEntry> current;
        synchronized (lock) {
            current = currentEntriesLocked();
        }
        ArrayList<String> ids = new ArrayList<>();
        for (RecordedEntry raw : current) {
            if (!includeStatic && raw.staticAsset()) {
                continue;
            }
            if (!originWanted.isEmpty() && !originWanted.equals(raw.origin())) {
                continue;
            }
            if (!q.isEmpty()) {
                boolean quickHit = containsIgnoreCase(raw.method(), q)
                        || Integer.toString(raw.status()).contains(q)
                        || containsIgnoreCase(raw.resourceType(), q);
                if (!quickHit && !containsIgnoreCase(CaptureRedactor.redactUrlPreview(raw.url()), q)) {
                    continue;
                }
            }
            ids.add(raw.id());
        }
        return new EntryIdList(List.copyOf(ids), ids.size());
    }

    private static EntrySummary toEntrySummary(RecordedEntry raw, int displayIndex, String redactedUrl) {
        String redactedPath = CaptureRedactor.redactPathPreview(raw.path());
        String redactedRedirect = raw.redirectTo() == null ? null : CaptureRedactor.redactUrlPreview(raw.redirectTo());
        boolean hasReqBody = raw.requestBody() != null && !raw.requestBody().isEmpty();
        boolean hasRespBody = !raw.binary() && raw.responseBody() != null && !raw.responseBody().isEmpty();
        return new EntrySummary(
                raw.id(),
                displayIndex,
                raw.startedAt(),
                raw.durationMs(),
                raw.method(),
                redactedUrl,
                raw.origin(),
                redactedPath,
                raw.resourceType(),
                raw.staticAsset(),
                raw.status(),
                raw.statusText(),
                raw.mimeType(),
                redactedRedirect,
                raw.binary(),
                raw.contentDisposition(),
                raw.responseBytes(),
                raw.errorText(),
                hasReqBody,
                hasRespBody);
    }

    private static boolean containsIgnoreCase(String value, String lowerNeedle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(lowerNeedle);
    }

    private static int normalizeMaxEntries(Integer raw) {
        if (raw == null) {
            return MAX_SESSION_ENTRIES;
        }
        if (raw < MIN_SESSION_ENTRIES || raw > MAX_SESSION_ENTRIES_LIMIT) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT,
                    "单次采集上限必须在 " + MIN_SESSION_ENTRIES + " 到 " + MAX_SESSION_ENTRIES_LIMIT + " 条之间。");
        }
        return raw;
    }

    public Optional<RecordedEntry> getSessionEntry(String entryId) {
        return getSessionEntryWithReport(entryId, Set.of()).map(CaptureRedactor.RedactionResult::entry);
    }

    public Optional<CaptureRedactor.RedactionResult> getSessionEntryWithReport(
            String entryId,
            Collection<String> unmaskKeys
    ) {
        requireDevMode();
        if (entryId == null || entryId.isBlank()) {
            return Optional.empty();
        }
        List<RecordedEntry> current;
        synchronized (lock) {
            current = currentEntriesLocked();
        }
        for (RecordedEntry raw : current) {
            if (entryId.equals(raw.id())) {
                return Optional.of(CaptureRedactor.redactEntryWithReport(
                        raw, raw.index(), Set.of(), unmaskKeys, CaptureRedactor.DEFAULT_PREVIEW_BODY_CHARS));
            }
        }
        return Optional.empty();
    }

    public CaptureRedactor.RedactionPreview previewRedaction(List<String> entryIds) {
        requireDevMode();
        LinkedHashSet<String> wanted = normalizeEntryIds(entryIds);
        List<RecordedEntry> current;
        synchronized (lock) {
            current = currentEntriesLocked();
        }
        ArrayList<RecordedEntry> selectedRaw = new ArrayList<>();
        for (RecordedEntry entry : current) {
            if (wanted.contains(entry.id())) {
                selectedRaw.add(entry);
            }
        }
        if (selectedRaw.isEmpty()) {
            throw new RecorderException(404, ErrorCode.NOT_FOUND, "勾选的请求记录不存在，请刷新列表后重试。");
        }
        return CaptureRedactor.inspectEntries(selectedRaw);
    }

    private static LinkedHashSet<String> normalizeEntryIds(List<String> entryIds) {
        if (entryIds == null || entryIds.isEmpty()) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, "请至少勾选一条请求。");
        }
        LinkedHashSet<String> wanted = new LinkedHashSet<>();
        for (String id : entryIds) {
            if (id != null && !id.isBlank()) {
                wanted.add(id.trim());
            }
        }
        if (wanted.isEmpty()) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, "请至少勾选一条请求。");
        }
        return wanted;
    }

    public RecorderStatus clearSession() {
        requireDevMode();
        CdpNetworkCollector activeCollector;
        BrowserLauncher.LaunchedBrowser activeBrowser;
        synchronized (lock) {
            activeCollector = this.collector;
            activeBrowser = this.launchedBrowser;
            this.collector = null;
            this.launchedBrowser = null;
            this.state = SessionState.IDLE;
            this.sessionId = null;
            this.mode = null;
            this.source = null;
            this.startUrl = null;
            this.startedAt = null;
            this.stoppedAt = null;
            this.sessionMaxEntries = MAX_SESSION_ENTRIES;
            this.stoppedBusinessCount = 0;
            this.stoppedDroppedEntries = 0;
            this.stoppedEntries = List.of();
        }
        closeQuietly(activeCollector, activeBrowser);
        return status();
    }

    public CaptureSnapshot createSnapshot(
            String rawTitle,
            List<String> entryIds,
            Collection<String> extraSecrets
    ) {
        return createSnapshot(rawTitle, entryIds, extraSecrets, null, List.of());
    }

    /** @param maxBodyChars 快照里单条正文保留的字符数；{@code null} 用默认值。 */
    public CaptureSnapshot createSnapshot(
            String rawTitle,
            List<String> entryIds,
            Collection<String> extraSecrets,
            Integer maxBodyChars
    ) {
        return createSnapshot(rawTitle, entryIds, extraSecrets, maxBodyChars, List.of());
    }

    /**
     * @param maxBodyChars 快照里单条正文保留的字符数；{@code null} 用默认值。
     * @param unmaskKeys   控制台用户显式取消勾选的业务字段名（强制脱敏红线字段会被服务端拒绝）。
     */
    public CaptureSnapshot createSnapshot(
            String rawTitle,
            List<String> entryIds,
            Collection<String> extraSecrets,
            Integer maxBodyChars,
            Collection<String> unmaskKeys
    ) {
        requireDevMode();
        int bodyChars = maxBodyChars == null ? CaptureRedactor.DEFAULT_SNAPSHOT_BODY_CHARS : maxBodyChars;
        if (bodyChars < CaptureRedactor.MIN_SNAPSHOT_BODY_CHARS || bodyChars > CaptureRedactor.MAX_SNAPSHOT_BODY_CHARS) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT,
                    "maxBodyChars 必须在 " + CaptureRedactor.MIN_SNAPSHOT_BODY_CHARS + " 到 "
                            + CaptureRedactor.MAX_SNAPSHOT_BODY_CHARS + " 之间。");
        }
        List<String> validatedUnmaskKeys;
        try {
            validatedUnmaskKeys = CaptureRedactor.validateUnmaskKeys(unmaskKeys);
        } catch (IllegalArgumentException ex) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, ex.getMessage());
        }
        if (entryIds == null || entryIds.isEmpty()) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, "请至少勾选一条请求再生成脱敏快照。");
        }
        LinkedHashSet<String> wanted = new LinkedHashSet<>();
        for (String id : entryIds) {
            if (id != null && !id.isBlank()) {
                wanted.add(id.trim());
            }
        }
        if (wanted.isEmpty()) {
            throw new RecorderException(400, ErrorCode.INVALID_INPUT, "请至少勾选一条请求再生成脱敏快照。");
        }

        List<RecordedEntry> current;
        String currentSource;
        synchronized (lock) {
            current = currentEntriesLocked();
            currentSource = this.source == null ? "chrome_launch" : this.source;
        }
        ArrayList<RecordedEntry> selectedRaw = new ArrayList<>();
        for (RecordedEntry entry : current) {
            if (wanted.contains(entry.id())) {
                selectedRaw.add(entry);
            }
        }
        if (selectedRaw.isEmpty()) {
            throw new RecorderException(404, ErrorCode.NOT_FOUND, "勾选的请求记录不存在，请刷新列表后重试。");
        }

        ArrayList<RecordedEntry> redacted = new ArrayList<>(selectedRaw.size());
        LinkedHashSet<String> appliedUnmaskKeys = new LinkedHashSet<>();
        boolean hasRedirects = false;
        boolean hasDownloads = false;
        boolean hasUploads = false;
        int idx = 0;
        long totalChars = 0;
        for (RecordedEntry raw : selectedRaw) {
            idx++;
            CaptureRedactor.RedactionResult result = CaptureRedactor.redactEntryWithReport(
                    raw, idx, extraSecrets, validatedUnmaskKeys, bodyChars);
            RecordedEntry clean = result.entry();
            appliedUnmaskKeys.addAll(result.appliedUnmaskKeys());
            totalChars += clean.requestBody() == null ? 0 : clean.requestBody().length();
            totalChars += clean.responseBody() == null ? 0 : clean.responseBody().length();
            if (totalChars > MAX_SNAPSHOT_TOTAL_CHARS) {
                throw new RecorderException(400, ErrorCode.INVALID_INPUT,
                        "勾选的请求正文合计超过 " + MAX_SNAPSHOT_TOTAL_CHARS / (1024 * 1024)
                                + " MiB 字符。请少勾选一些请求，或调低「单条正文保留」后再生成快照。");
            }
            if (clean.redirectTo() != null && !clean.redirectTo().isBlank()) {
                hasRedirects = true;
            }
            if (CaptureRedactor.looksLikeDownload(clean.mimeType(), clean.contentDisposition())) {
                hasDownloads = true;
            }
            if (looksLikeUpload(clean)) {
                hasUploads = true;
            }
            redacted.add(clean);
        }

        List<String> origins = CaptureRedactor.extractOrigins(redacted);
        List<String> cookieNames = CaptureRedactor.extractCookieNames(redacted);
        String title = (rawTitle == null || rawTitle.isBlank())
                ? defaultTitle(origins)
                : trimTitle(rawTitle);
        String snapshotId = "cap_" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        CaptureSnapshot snapshot = new CaptureSnapshot(
                snapshotId,
                title,
                clock.instant(),
                currentSource,
                origins,
                cookieNames,
                hasRedirects,
                hasDownloads,
                hasUploads,
                redacted,
                List.copyOf(appliedUnmaskKeys));

        synchronized (lock) {
            if (!devModeEnabled.getAsBoolean()) {
                throw new RecorderException(409, ErrorCode.NOT_CONFIGURED, DEV_MODE_REQUIRED);
            }
            snapshots.put(snapshotId, snapshot);
            while (snapshots.size() > MAX_SNAPSHOTS) {
                String oldestKey = snapshots.keySet().iterator().next();
                snapshots.remove(oldestKey);
            }
        }
        return snapshot;
    }

    public List<CaptureSnapshot> listSnapshots() {
        if (!devModeEnabled.getAsBoolean()) {
            clearAll();
            return List.of();
        }
        synchronized (lock) {
            return List.copyOf(snapshots.values());
        }
    }

    public Optional<CaptureSnapshot> getSnapshot(String snapshotId) {
        if (!devModeEnabled.getAsBoolean()) {
            clearAll();
            return Optional.empty();
        }
        if (snapshotId == null || snapshotId.isBlank()) {
            return Optional.empty();
        }
        synchronized (lock) {
            return Optional.ofNullable(snapshots.get(snapshotId.trim()));
        }
    }

    public byte[] exportHar(String snapshotId) {
        requireDevMode();
        CaptureSnapshot snapshot = getSnapshot(snapshotId).orElseThrow(() -> new RecorderException(
                404, ErrorCode.NOT_FOUND, "抓包快照不存在或已清除。"));
        return HarWriter.write(snapshot);
    }

    public boolean deleteSnapshot(String snapshotId) {
        requireDevMode();
        if (snapshotId == null || snapshotId.isBlank()) {
            return false;
        }
        synchronized (lock) {
            return snapshots.remove(snapshotId.trim()) != null;
        }
    }

    /**
     * Stops any active recording, terminates any launched Chrome process, removes temp profiles,
     * and wipes both the session buffer and all memory snapshots.
     */
    public void clearAll() {
        CdpNetworkCollector activeCollector;
        BrowserLauncher.LaunchedBrowser activeBrowser;
        synchronized (lock) {
            activeCollector = this.collector;
            activeBrowser = this.launchedBrowser;
            this.collector = null;
            this.launchedBrowser = null;
            this.state = SessionState.IDLE;
            this.sessionId = null;
            this.mode = null;
            this.source = null;
            this.startUrl = null;
            this.startedAt = null;
            this.stoppedAt = null;
            this.sessionMaxEntries = MAX_SESSION_ENTRIES;
            this.stoppedBusinessCount = 0;
            this.stoppedDroppedEntries = 0;
            this.stoppedEntries = List.of();
            this.snapshots.clear();
        }
        closeQuietly(activeCollector, activeBrowser);
        sweepStaleProfiles();
    }

    @Override
    public void close() {
        clearAll();
    }

    private void requireDevMode() {
        if (!devModeEnabled.getAsBoolean()) {
            clearAll();
            throw new RecorderException(409, ErrorCode.NOT_CONFIGURED, DEV_MODE_REQUIRED);
        }
    }

    private Path resolveLaunchExecutable(String explicitPath) {
        if (explicitPath != null && !explicitPath.isBlank()) {
            return BrowserDetector.validateExecutable(explicitPath);
        }
        List<BrowserDetector.DetectedBrowser> detected = BrowserDetector.detect(
                System.getProperty("os.name", ""),
                environment,
                System.getProperty("user.home", ""));
        if (detected.isEmpty()) {
            throw new RecorderException(409, ErrorCode.NOT_CONFIGURED,
                    "未自动检测到本机 Chrome / Edge / Chromium 浏览器。请手动填写浏览器可执行文件路径，或改用「连接本机已开启的调试浏览器」/「导入本地 .har 文件」。");
        }
        return BrowserDetector.validateExecutable(detected.get(0).path());
    }

    private List<RecordedEntry> currentEntriesLocked() {
        if (state == SessionState.RECORDING && collector != null) {
            return collector.snapshotEntries();
        }
        return stoppedEntries;
    }

    private static int countBusiness(List<RecordedEntry> entries) {
        int count = 0;
        for (RecordedEntry entry : entries) {
            if (!entry.staticAsset()) {
                count++;
            }
        }
        return count;
    }

    private static String defaultTitle(List<String> origins) {
        if (origins != null && !origins.isEmpty()) {
            return trimTitle(origins.get(0));
        }
        return "浏览器抓包";
    }

    private static String trimTitle(String raw) {
        String trimmed = raw.trim().replaceAll("\\s+", " ");
        return trimmed.length() > 80 ? trimmed.substring(0, 80) : trimmed;
    }

    private static boolean looksLikeUpload(RecordedEntry entry) {
        if (entry == null || entry.requestHeaders() == null) {
            return false;
        }
        String ct = null;
        for (RecordedEntry.HeaderPair header : entry.requestHeaders()) {
            if ("content-type".equalsIgnoreCase(header.name())) {
                ct = header.value();
                break;
            }
        }
        if (ct == null || ct.isBlank()) {
            return false;
        }
        String lower = ct.toLowerCase(java.util.Locale.ROOT);
        return lower.startsWith("multipart/") || lower.startsWith("application/octet-stream");
    }

    private static void closeQuietly(
            CdpNetworkCollector collector,
            BrowserLauncher.LaunchedBrowser browser
    ) {
        boolean gracefulCloseRequested = false;
        if (collector != null) {
            try {
                gracefulCloseRequested = browser != null;
                collector.close(gracefulCloseRequested);
            } catch (RuntimeException ignored) {
                // Best-effort cleanup.
            }
        }
        if (browser != null) {
            try {
                browser.close(gracefulCloseRequested);
            } catch (RuntimeException ignored) {
                // Best-effort cleanup.
            }
        }
    }

    private void sweepStaleProfiles() {
        if (profileBaseDir == null || !Files.isDirectory(profileBaseDir)) {
            return;
        }
        try (Stream<Path> children = Files.list(profileBaseDir)) {
            children.forEach(BrowserLauncher::deleteDirectoryQuietly);
        } catch (IOException ignored) {
            // Best-effort cleanup on startup/shutdown.
        }
    }
}
