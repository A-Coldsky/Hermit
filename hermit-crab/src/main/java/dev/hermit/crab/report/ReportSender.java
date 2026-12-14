package dev.hermit.crab.report;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.logging.Level;
import java.util.logging.Logger;

import dev.hermit.common.report.ReportBatch;
import dev.hermit.common.report.ReportJson;
import dev.hermit.crab.tls.OutboundTls;
import dev.hermit.crab.tls.TransportFailure;

public final class ReportSender {

    private static final Logger LOG = Logger.getLogger(ReportSender.class.getName());
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(30);

    private final LiveReportSettings settings;
    private final ReportQueue queue;
    private final Clock clock;
    private final HttpClient client;
    private Duration backoff = ReportSettings.INITIAL_BACKOFF;
    private Instant notBefore = Instant.EPOCH;

    public ReportSender(ReportSettings settings, ReportQueue queue) {
        this(new LiveReportSettings(settings), queue, Clock.systemUTC());
    }

    public ReportSender(ReportSettings settings, ReportQueue queue, Clock clock) {
        this(new LiveReportSettings(settings), queue, clock);
    }

    public ReportSender(LiveReportSettings settings, ReportQueue queue, Clock clock) {
        this.settings = Objects.requireNonNull(settings, "settings");
        this.queue = Objects.requireNonNull(queue, "queue");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.client = OutboundTls.current().httpClientBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    private ReportSettings settings() {
        return settings.get();
    }

    public FlushResult flushOnce() {
        return send(false);
    }

    public FlushResult confirmAndSend() {
        return send(true);
    }

    public ReportPreview preview() {
        if (!settings().enabled()) {
            return new ReportPreview(emptyBatch(), queue.dropped());
        }
        ReportQueue.Pending pending = queue.peek();
        return new ReportPreview(pending.batch(), queue.dropped());
    }

    /** 在发送互斥锁内清空待发上报并重置退避，保证正在进行的发送完成后再切走目标 Reef。 */
    public void clearPending() {
        synchronized (this) {
            queue.clearAllPending();
            backoff = ReportSettings.INITIAL_BACKOFF;
            notBefore = Instant.EPOCH;
        }
    }

    private FlushResult send(boolean force) {
        synchronized (this) {
            ReportSettings snap = settings();
            ReportQueue.Pending pending = queue.flushAndPeek();
            if (!snap.enabled()) {
                return FlushResult.skipped();
            }
            if (!force && clock.instant().isBefore(notBefore)) {
                return FlushResult.skipped();
            }
            if (pending.isEmpty()) {
                return FlushResult.skipped();
            }
            int status;
            URI uri = endpoint(snap, "agent/reports");
            try {
                status = post(snap, uri, ReportJson.write(pending.batch()));
            } catch (IOException ex) {
                scheduleBackoff();
                TransportFailure.observe(ex, uri.getHost(), TransportFailure.portOf(uri));
                return FlushResult.rejected(0);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                scheduleBackoff();
                LOG.log(Level.WARNING, "report flush interrupted");
                return FlushResult.rejected(0);
            }
            if (status >= 200 && status < 300) {
                queue.ack(pending);
                backoff = ReportSettings.INITIAL_BACKOFF;
                notBefore = Instant.EPOCH;
                return FlushResult.accepted(status);
            }
            scheduleBackoff();
            LOG.log(Level.WARNING, "report flush rejected status={0}", status);
            return FlushResult.rejected(status);
        }
    }

    private int post(ReportSettings snap, URI uri, String json) throws IOException, InterruptedException {
        HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("X-Hermit-Instance", snap.instanceId().toString())
                .header("X-Hermit-Crab-Version", snap.crabVersion())
                .POST(HttpRequest.BodyPublishers.ofString(json));
        snap.token().ifPresent(token -> builder.header("X-Hermit-Token", token));
        HttpResponse<Void> response = client.send(builder.build(), HttpResponse.BodyHandlers.discarding());
        return response.statusCode();
    }

    private void scheduleBackoff() {
        notBefore = clock.instant().plus(backoff);
        Duration doubled = backoff.multipliedBy(2);
        backoff = doubled.compareTo(ReportSettings.MAX_BACKOFF) > 0 ? ReportSettings.MAX_BACKOFF : doubled;
    }

    private ReportBatch emptyBatch() {
        ReportSettings snap = settings();
        return new ReportBatch(
                snap.instanceId().toString(),
                snap.crabVersion(),
                clock.instant(),
                List.of(),
                List.of(),
                List.of());
    }

    private static URI endpoint(ReportSettings snap, String path) {
        String text = snap.reefUrl().toString();
        if (!text.endsWith("/")) {
            text = text + "/";
        }
        return URI.create(text).resolve(path);
    }
}
