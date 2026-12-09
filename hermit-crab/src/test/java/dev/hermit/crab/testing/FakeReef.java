package dev.hermit.crab.testing;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import dev.hermit.common.model.CredentialField;
import dev.hermit.common.model.ConchDoc;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import dev.hermit.common.pkg.Ed25519Keys;
import dev.hermit.common.pkg.ConchPackage;
import dev.hermit.common.pkg.VerifiedConch;

public final class FakeReef implements AutoCloseable {

    private static final ObjectMapper JSON = new ObjectMapper();

    private HttpServer server;
    private final int port;
    private volatile boolean listening = true;
    private final KeyPair keys = Ed25519Keys.generate();
    private final Object lock = new Object();
    private final List<Entry> entries = new ArrayList<>();
    private final List<String> paths = new CopyOnWriteArrayList<>();
    private final List<String> reportBodies = new CopyOnWriteArrayList<>();
    private final List<String> submissionBodies = new CopyOnWriteArrayList<>();
    private final Map<String, Integer> downloadStatuses = new LinkedHashMap<>();
    private final Map<String, IconPayload> icons = new LinkedHashMap<>();
    private final Map<String, String> owners = new LinkedHashMap<>();
    private final Map<String, ReadmePayload> readmes = new LinkedHashMap<>();
    private int etagSalt;
    private int manifestStatus = 200;
    private int reportStatus = 200;
    private boolean redirectManifest;
    private String expectedToken;
    private boolean tokenHeaderSeen;
    private boolean tokenMatched;
    private String latestVersion = "1.4.0";
    private String downloadUrl;
    private String minRequiredVersion;
    private int offlineGraceHours = dev.hermit.common.pkg.CrabLease.DEFAULT_OFFLINE_GRACE_HOURS;
    private int versionStatus = 200;
    private boolean signLease = true;
    private volatile boolean replayNextLease;
    private volatile String replayNonce;
    private java.time.Clock leaseClock = java.time.Clock.systemUTC();
    private final java.util.concurrent.atomic.AtomicInteger versionCalls = new java.util.concurrent.atomic.AtomicInteger();

    public FakeReef() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        port = server.getAddress().getPort();
        downloadUrl = base() + "/agent/crab.jar";
        server.createContext("/", this::handle);
        server.start();
    }

    public URI base() {
        return URI.create("http://127.0.0.1:" + port + "/");
    }

    /** Stop accepting connections so clients fail immediately. {@link #listen()} binds the same URL again. */
    public void disconnect() {
        if (!listening) {
            return;
        }
        listening = false;
        server.stop(0);
    }

    /** Bind {@link #base()} again after {@link #disconnect()}. */
    public void listen() throws IOException {
        if (listening) {
            return;
        }
        IOException last = null;
        for (int attempt = 0; attempt < 20; attempt++) {
            try {
                HttpServer next = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
                next.createContext("/", this::handle);
                next.start();
                server = next;
                listening = true;
                return;
            } catch (IOException ex) {
                last = ex;
                try {
                    Thread.sleep(50);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ex;
                }
            }
        }
        throw last;
    }

    public KeyPair keys() {
        return keys;
    }

    public void expectToken(String token) {
        expectedToken = token;
    }

    public boolean tokenHeaderSeen() {
        return tokenHeaderSeen;
    }

    public boolean tokenMatched() {
        return tokenMatched;
    }

    public void manifestStatus(int status) {
        manifestStatus = status;
    }

    /** Next downloads of {@code conch} return {@code status} and an empty body. 200 serves the package. */
    public void downloadStatus(String conch, int status) {
        synchronized (lock) {
            if (status == 200) {
                downloadStatuses.remove(conch);
            } else {
                downloadStatuses.put(conch, status);
            }
        }
    }

    public void redirectManifest() {
        redirectManifest = true;
    }

    public void reportStatus(int status) {
        reportStatus = status;
    }

    public void bustEtag() {
        synchronized (lock) {
            etagSalt++;
        }
    }

    public String latestVersion() {
        return latestVersion;
    }

    public String downloadUrl() {
        return downloadUrl;
    }

    public List<String> paths() {
        return List.copyOf(paths);
    }

    public List<String> reportBodies() {
        return List.copyOf(reportBodies);
    }

    public List<String> submissionBodies() {
        return List.copyOf(submissionBodies);
    }

    public int iconFetches(String conch) {
        String target = "/agent/conches/" + conch + "/icon";
        int count = 0;
        for (String path : paths) {
            if (target.equals(path)) {
                count++;
            }
        }
        return count;
    }

    public void setIcon(String conch, String contentType, byte[] body) {
        synchronized (lock) {
            icons.put(conch, new IconPayload(sha256(body), contentType, body.clone()));
        }
    }

    public void setTamperedIcon(String conch, String declaredSha256, String contentType, byte[] body) {
        synchronized (lock) {
            icons.put(conch, new IconPayload(declaredSha256, contentType, body.clone()));
        }
    }

    public void removeIcon(String conch) {
        synchronized (lock) {
            icons.remove(conch);
        }
    }

    public int readmeFetches(String conch) {
        String target = "/agent/conches/" + conch + "/readme";
        int count = 0;
        for (String path : paths) {
            if (target.equals(path)) {
                count++;
            }
        }
        return count;
    }

    public void setOwner(String conch, String owner) {
        synchronized (lock) {
            if (owner == null || owner.isBlank()) {
                owners.remove(conch);
            } else {
                owners.put(conch, owner);
            }
        }
    }

    public void setReadme(String conch, String markdown) {
        synchronized (lock) {
            byte[] bytes = markdown.getBytes(StandardCharsets.UTF_8);
            readmes.put(conch, new ReadmePayload(sha256(bytes), bytes));
        }
    }

    public void setTamperedReadme(String conch, String declaredSha256, String markdown) {
        synchronized (lock) {
            readmes.put(conch, new ReadmePayload(declaredSha256, markdown.getBytes(StandardCharsets.UTF_8)));
        }
    }

    public void removeReadme(String conch) {
        synchronized (lock) {
            readmes.remove(conch);
        }
    }

    public int downloads() {
        int count = 0;
        for (String path : paths) {
            if (path.startsWith("/agent/conches/")
                    && !"/agent/conches/manifest".equals(path)
                    && !path.endsWith("/icon")
                    && !path.endsWith("/readme")) {
                count++;
            }
        }
        return count;
    }

    public void publish(String yaml) {
        byte[] zip = ConchPackage.write(yaml.getBytes(StandardCharsets.UTF_8), keys.getPrivate());
        VerifiedConch verified = ConchPackage.readVerified(zip, keys.getPublic());
        put(entryFrom(verified, zip));
    }

    public void publishSignedBy(String yaml, PrivateKey privateKey, java.security.PublicKey publicKey) {
        byte[] zip = ConchPackage.write(yaml.getBytes(StandardCharsets.UTF_8), privateKey);
        VerifiedConch verified = ConchPackage.readVerified(zip, publicKey);
        put(entryFrom(verified, zip));
    }

    public void publishTamperedSignature(String yaml) {
        byte[] zip = ConchPackage.write(yaml.getBytes(StandardCharsets.UTF_8), keys.getPrivate());
        VerifiedConch verified = ConchPackage.readVerified(zip, keys.getPublic());
        Map<String, byte[]> files = unzip(zip);
        byte[] signature = files.get("signature.sig");
        signature[0] ^= 0x01;
        put(new Entry(
                verified.conchDoc().conch(),
                verified.manifest().version(),
                verified.manifest().sha256(),
                verified.manifest().minCrabVersion(),
                verified.conchDoc().title(),
                requiredNames(verified.conchDoc()),
                rezip(files)));
    }

    public void publishWrongSha(String yaml) {
        byte[] zip = ConchPackage.write(yaml.getBytes(StandardCharsets.UTF_8), keys.getPrivate());
        VerifiedConch verified = ConchPackage.readVerified(zip, keys.getPublic());
        put(new Entry(
                verified.conchDoc().conch(),
                verified.manifest().version(),
                "0000000000000000000000000000000000000000000000000000000000000000",
                verified.manifest().minCrabVersion(),
                verified.conchDoc().title(),
                requiredNames(verified.conchDoc()),
                zip));
    }

    public void catalog(String conch, String version) {
        put(new Entry(conch, version, "abc", "1.0.0", "标题", List.of(), new byte[0]));
    }

    public void publishOversize(String conch) {
        byte[] body = new byte[1024 * 1024 + 1];
        put(new Entry(conch, "1.0.0", "abc", "1.0.0", "标题", List.of(), body));
    }

    public void remove(String conch) {
        synchronized (lock) {
            entries.removeIf(entry -> entry.conch.equals(conch));
        }
    }

    @Override
    public void close() {
        if (!listening) {
            return;
        }
        listening = false;
        server.stop(0);
    }

    private void put(Entry entry) {
        synchronized (lock) {
            entries.removeIf(existing -> existing.conch.equals(entry.conch));
            entries.add(entry);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        paths.add(path);
        try {
            if (!authorized(exchange)) {
                return;
            }
            String method = exchange.getRequestMethod();
            if ("GET".equals(method) && "/agent/conches/manifest".equals(path)) {
                manifest(exchange);
                return;
            }
            if ("GET".equals(method) && "/agent/version".equals(path)) {
                version(exchange);
                return;
            }
            if ("POST".equals(method) && "/agent/reports".equals(path)) {
                reports(exchange);
                return;
            }
            if ("POST".equals(method) && "/agent/submissions".equals(path)) {
                submission(exchange);
                return;
            }
            if ("GET".equals(method) && path.startsWith("/agent/conches/") && path.endsWith("/icon")) {
                icon(exchange, path);
                return;
            }
            if ("GET".equals(method) && path.startsWith("/agent/conches/") && path.endsWith("/readme")) {
                readme(exchange, path);
                return;
            }
            if ("GET".equals(method) && path.startsWith("/agent/conches/")) {
                download(exchange, path);
                return;
            }
            send(exchange, 404, new byte[0], null, null);
        } finally {
            exchange.close();
        }
    }

    private boolean authorized(HttpExchange exchange) throws IOException {
        String instance = exchange.getRequestHeaders().getFirst("X-Hermit-Instance");
        if (instance == null || instance.isBlank()) {
            send(exchange, 400, new byte[0], null, null);
            return false;
        }
        String token = exchange.getRequestHeaders().getFirst("X-Hermit-Token");
        if (token != null) {
            tokenHeaderSeen = true;
        }
        if (expectedToken != null) {
            if (!expectedToken.equals(token)) {
                send(exchange, 401, new byte[0], null, null);
                return false;
            }
            tokenMatched = true;
        }
        return true;
    }

    private void manifest(HttpExchange exchange) throws IOException {
        if (redirectManifest) {
            exchange.getResponseHeaders().set("Location", "/agent/stolen");
            exchange.sendResponseHeaders(302, -1);
            return;
        }
        if (manifestStatus != 200) {
            send(exchange, manifestStatus, new byte[0], null, null);
            return;
        }
        String etag;
        byte[] body;
        synchronized (lock) {
            etag = etag();
            body = manifestBody();
        }
        String ifNoneMatch = exchange.getRequestHeaders().getFirst("If-None-Match");
        if (etag.equals(ifNoneMatch)) {
            send(exchange, 304, null, null, etag);
            return;
        }
        send(exchange, 200, body, "application/json", etag);
    }

    public FakeReef minRequiredVersion(String version) {
        this.minRequiredVersion = version;
        return this;
    }

    public FakeReef latestVersion(String version) {
        this.latestVersion = version;
        return this;
    }

    public FakeReef downloadUrl(String url) {
        this.downloadUrl = url;
        return this;
    }

    public FakeReef offlineGraceHours(int hours) {
        this.offlineGraceHours = hours;
        return this;
    }

    public FakeReef versionStatus(int status) {
        this.versionStatus = status;
        return this;
    }

    public FakeReef signLease(boolean enabled) {
        this.signLease = enabled;
        return this;
    }

    public FakeReef leaseClock(java.time.Clock clock) {
        this.leaseClock = clock;
        return this;
    }

    /** 从下一次起原样重放同一份租约（同一个随机数），模拟中间人回放旧响应。 */
    public FakeReef replayLease() {
        this.replayNextLease = true;
        return this;
    }

    public int versionCalls() {
        return versionCalls.get();
    }

    private void version(HttpExchange exchange) throws IOException {
        versionCalls.incrementAndGet();
        if (versionStatus != 200) {
            send(exchange, versionStatus, new byte[0], null, null);
            return;
        }
        String instanceId = exchange.getRequestHeaders().getFirst("X-Hermit-Instance");
        java.time.Instant now = leaseClock.instant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
        ObjectNode data = JSON.createObjectNode();
        if (latestVersion == null) {
            data.putNull("latestVersion");
        } else {
            data.put("latestVersion", latestVersion);
        }
        if (downloadUrl == null) {
            data.putNull("downloadUrl");
        } else {
            data.put("downloadUrl", downloadUrl);
        }
        if (minRequiredVersion == null) {
            data.putNull("minRequiredVersion");
        } else {
            data.put("minRequiredVersion", minRequiredVersion);
        }
        data.put("offlineGraceHours", offlineGraceHours);
        data.put("serverTime", now.toString());
        if (signLease && instanceId != null && !instanceId.isBlank()) {
            dev.hermit.common.pkg.CrabLease lease = dev.hermit.common.pkg.CrabLease.issue(
                    instanceId, now, offlineGraceHours, minRequiredVersion, latestVersion,
                    replayNonce != null ? replayNonce
                            : exchange.getRequestHeaders().getFirst(dev.hermit.common.pkg.CrabLease.NONCE_HEADER));
            if (replayNextLease && replayNonce == null) {
                replayNonce = lease.nonce();
            }
            data.set("lease", JSON.valueToTree(lease.toCanonicalMap()));
            data.put("leaseSignature", lease.signBase64(keys.getPrivate()));
        }
        send(exchange, 200, envelope(data).toString().getBytes(StandardCharsets.UTF_8), "application/json", null);
    }

    private void reports(HttpExchange exchange) throws IOException {
        reportBodies.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        send(exchange, reportStatus, new byte[0], null, null);
    }

    private void submission(HttpExchange exchange) throws IOException {
        String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        submissionBodies.add(raw);
        ObjectNode data = JSON.createObjectNode();
        data.put("id", submissionBodies.size());
        data.put("conch", "submitted");
        data.put("version", "1.0.0");
        data.put("status", "PENDING");
        data.put("submittedBy", "alice");
        data.putArray("warnings");
        send(exchange, 200, envelope(data).toString().getBytes(StandardCharsets.UTF_8), "application/json", null);
    }

    private void icon(HttpExchange exchange, String path) throws IOException {
        String rest = path.substring("/agent/conches/".length(), path.length() - "/icon".length());
        IconPayload payload;
        synchronized (lock) {
            payload = icons.get(rest);
        }
        if (payload == null) {
            send(exchange, 404, new byte[0], null, null);
            return;
        }
        send(exchange, 200, payload.body, payload.contentType, "\"" + payload.manifestSha256 + "\"");
    }

    private void readme(HttpExchange exchange, String path) throws IOException {
        String rest = path.substring("/agent/conches/".length(), path.length() - "/readme".length());
        ReadmePayload payload;
        synchronized (lock) {
            payload = readmes.get(rest);
        }
        if (payload == null) {
            send(exchange, 404, new byte[0], null, null);
            return;
        }
        send(exchange, 200, payload.body, "text/markdown; charset=utf-8", "\"" + payload.manifestSha256 + "\"");
    }

    private void download(HttpExchange exchange, String path) throws IOException {
        String rest = path.substring("/agent/conches/".length());
        int slash = rest.indexOf('/');
        if (slash < 0) {
            send(exchange, 404, new byte[0], null, null);
            return;
        }
        String conch = rest.substring(0, slash);
        String version = rest.substring(slash + 1);
        Integer forced;
        Entry match;
        synchronized (lock) {
            forced = downloadStatuses.get(conch);
            match = entries.stream()
                    .filter(entry -> entry.conch.equals(conch) && entry.version.equals(version))
                    .findFirst()
                    .orElse(null);
        }
        if (forced != null) {
            send(exchange, forced, new byte[0], null, null);
            return;
        }
        if (match == null) {
            send(exchange, 404, new byte[0], null, null);
            return;
        }
        send(exchange, 200, match.body, "application/zip", null);
    }

    private byte[] manifestBody() {
        ArrayNode data = JSON.createArrayNode();
        entries.stream().sorted(Comparator.comparing(entry -> entry.conch)).forEach(entry -> {
            ObjectNode node = data.addObject();
            node.put("conch", entry.conch);
            node.put("version", entry.version);
            node.put("sha256", entry.sha256);
            node.put("minCrabVersion", entry.minCrabVersion);
            node.put("title", entry.title);
            IconPayload icon = icons.get(entry.conch);
            if (icon != null && icon.manifestSha256 != null) {
                node.put("iconSha256", icon.manifestSha256);
            }
            String owner = owners.get(entry.conch);
            if (owner != null && !owner.isBlank()) {
                node.put("owner", owner);
            }
            ReadmePayload readme = readmes.get(entry.conch);
            if (readme != null && readme.manifestSha256 != null) {
                node.put("readmeSha256", readme.manifestSha256);
            }
            ArrayNode credentials = node.putArray("requiredCredentials");
            for (String name : entry.requiredCredentials) {
                credentials.add(name);
            }
        });
        return envelope(data).toString().getBytes(StandardCharsets.UTF_8);
    }

    private String etag() {
        StringBuilder payload = new StringBuilder();
        entries.stream()
                .sorted(Comparator.comparing(entry -> entry.conch))
                .forEach(entry -> {
                    IconPayload icon = icons.get(entry.conch);
                    String owner = owners.get(entry.conch);
                    ReadmePayload readme = readmes.get(entry.conch);
                    payload.append(entry.conch).append('|').append(entry.version).append('|')
                            .append(entry.sha256).append('|').append(String.join(",", entry.requiredCredentials))
                            .append('|').append(icon == null ? "" : icon.manifestSha256)
                            .append('|').append(owner == null ? "" : owner)
                            .append('|').append(readme == null ? "" : readme.manifestSha256)
                            .append('|').append(etagSalt).append('\n');
                });
        return "\"" + sha256(payload.toString().getBytes(StandardCharsets.UTF_8)) + "\"";
    }

    private static Entry entryFrom(VerifiedConch verified, byte[] zip) {
        return new Entry(
                verified.conchDoc().conch(),
                verified.manifest().version(),
                verified.manifest().sha256(),
                verified.manifest().minCrabVersion(),
                verified.conchDoc().title(),
                requiredNames(verified.conchDoc()),
                zip);
    }

    private static List<String> requiredNames(ConchDoc doc) {
        if (doc.credentials() == null || doc.credentials().isEmpty()) {
            return List.of();
        }
        List<String> names = new ArrayList<>();
        for (Map.Entry<String, CredentialField> field : doc.credentials().entrySet()) {
            if (field.getValue() != null && field.getValue().required()) {
                names.add(field.getKey());
            }
        }
        names.sort(String::compareTo);
        return List.copyOf(names);
    }

    private static ObjectNode envelope(com.fasterxml.jackson.databind.JsonNode data) {
        ObjectNode root = JSON.createObjectNode();
        root.put("success", true);
        root.set("data", data);
        root.putNull("error");
        root.put("traceId", "trace-reef");
        return root;
    }

    private static void send(HttpExchange exchange, int status, byte[] body, String contentType, String etag)
            throws IOException {
        if (etag != null) {
            exchange.getResponseHeaders().set("ETag", etag);
        }
        if (contentType != null) {
            exchange.getResponseHeaders().set("Content-Type", contentType);
        }
        if (body == null) {
            exchange.sendResponseHeaders(status, -1);
            return;
        }
        exchange.sendResponseHeaders(status, body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private static String sha256(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.security.GeneralSecurityException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static Map<String, byte[]> unzip(byte[] zip) {
        LinkedHashMap<String, byte[]> files = new LinkedHashMap<>();
        try (ZipInputStream in = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = in.getNextEntry()) != null) {
                files.put(entry.getName(), in.readAllBytes());
            }
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        return files;
    }

    private static byte[] rezip(Map<String, byte[]> files) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(buffer)) {
            for (String name : List.of("conch.yaml", "manifest.json", "signature.sig")) {
                zip.putNextEntry(new ZipEntry(name));
                zip.write(files.get(name));
                zip.closeEntry();
            }
        } catch (IOException ex) {
            throw new IllegalStateException(ex);
        }
        return buffer.toByteArray();
    }

    private record Entry(
            String conch,
            String version,
            String sha256,
            String minCrabVersion,
            String title,
            List<String> requiredCredentials,
            byte[] body) {
    }

    private record IconPayload(String manifestSha256, String contentType, byte[] body) {
    }

    private record ReadmePayload(String manifestSha256, byte[] body) {
    }
}
