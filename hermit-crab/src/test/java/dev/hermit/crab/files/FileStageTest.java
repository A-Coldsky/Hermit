package dev.hermit.crab.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FileStageTest {
    private static final Instant START = Instant.parse("2026-11-20T08:00:00Z");

    @TempDir
    Path temp;

    private final AtomicReference<Instant> now = new AtomicReference<>(START);
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };

    @Test
    void filesBelongToTheKeyThatCreatedThemUnlessTheConsoleUploaded() {
        FileStage stage = new FileStage(temp.resolve("files"), clock, FileStageSettings.defaults());
        StagedFile mine = stage.store(bytes("mine"), "a.txt", "text/plain", "key-1");
        StagedFile shared = stage.store(bytes("shared"), "b.txt", "text/plain", null);

        assertThat(stage.find(mine.fileId(), "key-1")).isPresent();
        assertThat(stage.find(mine.fileId(), "key-2")).isEmpty();
        assertThat(stage.find(mine.fileId(), null)).isEmpty();
        assertThat(stage.find(shared.fileId(), "key-2")).isPresent();
        // 令牌和 fileId 是两个值，互相不能代替。
        assertThat(mine.token()).isNotEqualTo(mine.fileId());
        assertThat(stage.byToken(mine.fileId())).isEmpty();
        assertThat(stage.find(mine.token(), "key-1")).isEmpty();
        assertThat(stage.read(stage.byToken(mine.token()).orElseThrow())).isEqualTo(bytes("mine"));
        assertThat(mine.sha256()).hasSize(64);
    }

    @Test
    void filesExpireAndTheirBytesAreFreed() {
        FileStage stage = new FileStage(temp.resolve("files"), clock, new FileStageSettings(60, 1024, 2048));
        StagedFile file = stage.store(new byte[1024], "a.bin", null, "key-1");
        assertThat(file.expiresAt()).isEqualTo(START.plusSeconds(60));
        assertThat(stage.store(new byte[1024], "b.bin", null, "key-1")).isNotNull();
        assertThatThrownBy(() -> stage.store(new byte[1], "c.bin", null, "key-1"))
                .isInstanceOf(FileStageException.class).hasMessage(FileStage.FULL);
        assertThatThrownBy(() -> stage.store(new byte[1025], "d.bin", null, "key-1"))
                .isInstanceOf(FileStageException.class).hasMessage(FileStage.TOO_LARGE);
        // 失败的那两次不占容量。
        assertThat(stage.usage()).containsEntry("bytes", 2048L).containsEntry("files", 2);

        now.set(START.plus(Duration.ofSeconds(60)));
        assertThat(stage.find(file.fileId(), "key-1")).isEmpty();
        assertThat(stage.byToken(file.token())).isEmpty();
        assertThat(stage.usage()).containsEntry("bytes", 0L).containsEntry("files", 0);
        assertThat(Files.exists(file.path())).isFalse();
        assertThat(stage.store(new byte[1024], "e.bin", null, "key-1")).isNotNull();
    }

    @Test
    void aSpoolIsInvisibleUntilCommittedAndLeavesNothingWhenDiscarded() throws Exception {
        Path dir = temp.resolve("files");
        FileStage stage = new FileStage(dir, clock, new FileStageSettings(60, 1024, 2048));
        FileStage.Spool spool = stage.spool();
        spool.write(new byte[600], 0, 600);
        spool.write(new byte[400], 0, 400);
        // 收的时候就占容量，别人还看不到。
        assertThat(stage.usage()).containsEntry("bytes", 1000L).containsEntry("files", 0);
        assertThatThrownBy(() -> spool.write(new byte[25], 0, 25))
                .isInstanceOf(FileStageException.class).hasMessage(FileStage.TOO_LARGE);
        StagedFile file = spool.commit("a.bin", "application/pdf", "key-1");
        assertThat(file.size()).isEqualTo(1000);
        assertThat(file.sha256()).isEqualTo(stage.store(new byte[1000], "same.bin", null, "key-1").sha256());
        assertThat(stage.read(stage.find(file.fileId(), "key-1").orElseThrow())).isEqualTo(new byte[1000]);
        // 提交之后再 discard 不删文件。
        spool.discard();
        assertThat(stage.find(file.fileId(), "key-1")).isPresent();
        assertThat(stage.usage()).containsEntry("bytes", 2000L).containsEntry("files", 2);

        FileStage.Spool full = stage.spool();
        full.write(new byte[48], 0, 48);
        assertThatThrownBy(() -> full.write(new byte[1], 0, 1))
                .isInstanceOf(FileStageException.class).hasMessage(FileStage.FULL);
        full.discard();
        full.discard();
        assertThat(stage.usage()).containsEntry("bytes", 2000L).containsEntry("files", 2);
        try (java.util.stream.Stream<Path> entries = Files.list(dir)) {
            assertThat(entries.count()).isEqualTo(2);
        }
    }

    @Test
    void emptyFilesAreLimitedByCount() {
        FileStage stage = new FileStage(temp.resolve("files"), clock, FileStageSettings.defaults());
        for (int i = 0; i < FileStage.MAX_FILES; i++) {
            stage.store(new byte[0], "empty", null, "key-1");
        }
        assertThatThrownBy(() -> stage.store(new byte[0], "empty", null, "key-1"))
                .isInstanceOf(FileStageException.class).hasMessage(FileStage.FULL);
    }

    @Test
    void aNewTtlOnlyAppliesToLaterFiles() {
        FileStage stage = new FileStage(temp.resolve("files"), clock, FileStageSettings.defaults());
        StagedFile before = stage.store(bytes("a"), "a", null, null);
        stage.updateSettings(new FileStageSettings(60, 1024, 2048));
        StagedFile after = stage.store(bytes("b"), "b", null, null);
        assertThat(before.expiresAt()).isEqualTo(START.plusSeconds(3600));
        assertThat(after.expiresAt()).isEqualTo(START.plusSeconds(60));
    }

    @Test
    void restartClearsTheDirectory() throws Exception {
        Path dir = temp.resolve("files");
        FileStage first = new FileStage(dir, clock, FileStageSettings.defaults());
        StagedFile file = first.store(bytes("old"), "a.txt", null, null);
        assertThat(Files.exists(file.path())).isTrue();

        FileStage second = new FileStage(dir, clock, FileStageSettings.defaults());
        assertThat(Files.exists(file.path())).isFalse();
        assertThat(second.find(file.fileId(), null)).isEmpty();
        assertThat(second.list()).isEmpty();
    }

    @Test
    void uploadedNamesNeverBecomePaths() {
        FileStage stage = new FileStage(temp.resolve("files"), clock, FileStageSettings.defaults());
        StagedFile file = stage.store(bytes("x"), "../../etc/passwd\r\nX: y", "text/html\r\nX: y", null);
        assertThat(file.path().getParent()).isEqualTo(temp.resolve("files"));
        assertThat(file.path().getFileName().toString()).isEqualTo(file.fileId());
        assertThat(file.name()).doesNotContain("/", "\\", "\r", "\n");
        assertThat(file.mime()).doesNotContain("\r", "\n");
        assertThat(stage.store(bytes("x"), null, null, null).name()).isNotBlank();
        // 200 个字符处正好切在表情中间：不留半个代理对。
        String cut = stage.store(bytes("x"), "a".repeat(199) + "😀.txt", null, null).name();
        assertThat(cut).isEqualTo("a".repeat(199));
        assertThat(new String(cut.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8)).isEqualTo(cut);
    }

    @Test
    void inlineDataUrisAreLimitedTo256KiB() {
        String small = "data:text/plain;name=a.txt;base64," + Base64.getEncoder().encodeToString(bytes("hello"));
        FileStage.Inline inline = FileStage.inline(small).orElseThrow();
        assertThat(inline.bytes()).isEqualTo(bytes("hello"));
        assertThat(inline.name()).isEqualTo("a.txt");
        assertThat(inline.mime()).isEqualTo("text/plain");
        assertThat(FileStage.inline("f_abc")).isEmpty();

        String large = "data:application/octet-stream;base64,"
                + Base64.getEncoder().encodeToString(new byte[FileStage.INLINE_LIMIT + 1]);
        assertThatThrownBy(() -> FileStage.inline(large)).isInstanceOf(FileStageException.class);
        assertThatThrownBy(() -> FileStage.inline("data:text/plain;base64,***"))
                .isInstanceOf(FileStageException.class);
    }

    @Test
    void activeSpoolsCountAgainstMaxFilesAndReleaseCleanly() {
        FileStage stage = new FileStage(temp.resolve("files"), clock, FileStageSettings.defaults());
        for (int i = 0; i < FileStage.MAX_FILES - 1; i++) {
            stage.store(new byte[0], "empty-" + i, null, "key-1");
        }
        FileStage.Spool pending = stage.spool();
        assertThatThrownBy(stage::spool)
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.FULL);
        assertThatThrownBy(() -> stage.store(new byte[0], "over", null, "key-1"))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.FULL);

        // 丢弃两次不能把 activeSpools 减成负数，从而放进超出上限的文件。
        pending.discard();
        pending.discard();

        FileStage.Spool last = stage.spool();
        assertThatThrownBy(stage::spool)
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.FULL);
        StagedFile committed = last.commit("last.bin", null, "key-1");
        assertThat(stage.find(committed.fileId(), "key-1")).isPresent();
        assertThatThrownBy(stage::spool)
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.FULL);
    }

    @Test
    void inlineDataUriWithInvalidPercentEncodedNameThrowsFileStageException() {
        String encoded = Base64.getEncoder().encodeToString(bytes("hello"));
        assertThatThrownBy(() -> FileStage.inline("data:text/plain;name=%ZZ;base64," + encoded))
                .isInstanceOf(FileStageException.class)
                .hasMessage("data URI 文件名编码无效");
        assertThatThrownBy(() -> FileStage.inline("data:text/plain;name=bad%;base64," + encoded))
                .isInstanceOf(FileStageException.class)
                .hasMessage("data URI 文件名编码无效");
    }

    @Test
    void consoleTrialOwnerFilesStayIsolatedFromApiKeysWhileSharedConsoleUploadsRemainVisible() {
        FileStage stage = new FileStage(temp.resolve("trial-owner"), clock, FileStageSettings.defaults());
        StagedFile trialFile = stage.store(bytes("trial-only"), "trial.bin", "application/octet-stream",
                FileStage.CONSOLE_TRIAL_OWNER);
        StagedFile consoleShared = stage.store(bytes("shared"), "shared.txt", "text/plain", null);
        StagedFile keyFile = stage.store(bytes("key-only"), "key.txt", "text/plain", "key-1");

        // 控制台试跑产生的文件只有 CONSOLE_TRIAL_OWNER 可按 fileId 访问，任何真实 API Key 和 null 都拿不到。
        assertThat(stage.find(trialFile.fileId(), FileStage.CONSOLE_TRIAL_OWNER)).isPresent();
        assertThat(stage.find(trialFile.fileId(), "key-1")).isEmpty();
        assertThat(stage.find(trialFile.fileId(), "key-2")).isEmpty();
        assertThat(stage.find(trialFile.fileId(), null)).isEmpty();
        assertThat(stage.byToken(trialFile.token())).isPresent();

        // 控制台显式上传的文件（owner == null）对所有 API Key 和试跑均可见。
        assertThat(stage.find(consoleShared.fileId(), "key-1")).isPresent();
        assertThat(stage.find(consoleShared.fileId(), FileStage.CONSOLE_TRIAL_OWNER)).isPresent();

        // 真实 API Key 上传的文件对试跑不可见。
        assertThat(stage.find(keyFile.fileId(), FileStage.CONSOLE_TRIAL_OWNER)).isEmpty();
    }

    /** 回归：multipart 上传读正文前只查不占，同一张票据的并发请求可以各自把正文解析到磁盘。 */
    @Test
    void beginUploadTicketHoldsTheTicketUntilItIsFinishedOrFailed() {
        FileStage stage = new FileStage(
                temp.resolve("ticket-begin"), clock, new FileStageSettings(3600, 1024, 4096), 600, owner -> true);
        FileStage.UploadTicket ticket = stage.createUploadTicket("key-1", "a.txt", "text/plain");

        assertThat(stage.beginUploadTicket(ticket.token()).maxFileBytes()).isEqualTo(1024);
        assertThatThrownBy(() -> stage.beginUploadTicket(ticket.token()))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(409));
        assertThatThrownBy(() -> stage.completeUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(bytes("dup")), null, null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(409));

        stage.failUploadTicket(ticket.token());
        // 没占住的票据不记失败。
        stage.failUploadTicket(ticket.token());
        assertThatThrownBy(() -> stage.finishUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(bytes("x")), null, null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(404));

        for (int i = 1; i < FileStage.MAX_TICKET_FAILURES - 1; i++) {
            stage.beginUploadTicket(ticket.token());
            stage.failUploadTicket(ticket.token());
        }
        stage.beginUploadTicket(ticket.token());
        StagedFile saved = stage.finishUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(bytes("ok")), null, null);
        assertThat(saved.fileId()).isEqualTo(ticket.fileId());
        assertThat(stage.inspectUploadTicket(ticket.token())).isEmpty();

        FileStage.UploadTicket spent = stage.createUploadTicket("key-1", null, null);
        for (int i = 0; i < FileStage.MAX_TICKET_FAILURES; i++) {
            stage.beginUploadTicket(spent.token());
            stage.failUploadTicket(spent.token());
        }
        assertThatThrownBy(() -> stage.beginUploadTicket(spent.token()))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(404));
    }

    /** 回归：正文解析跨过票据有效期时，中途查一次状态会把占住的票据删掉，随后的写入变成 404。 */
    @Test
    void ticketHeldByAnUploadIsNotDroppedWhenItExpiresMidway() {
        FileStage stage = new FileStage(
                temp.resolve("ticket-expiry"), clock, new FileStageSettings(3600, 1024, 4096), 600, owner -> true);
        FileStage.UploadTicket ticket = stage.createUploadTicket("key-1", "a.txt", "text/plain");
        stage.beginUploadTicket(ticket.token());
        now.set(START.plusSeconds(601));

        assertThat(stage.inspectUploadTicket(ticket.token())).isPresent();
        assertThatThrownBy(() -> stage.beginUploadTicket(ticket.token()))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(409));
        assertThatThrownBy(() -> stage.require(ticket.fileId(), "key-1"))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.PENDING_UPLOAD);
        StagedFile saved = stage.finishUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(bytes("ok")), null, null);
        assertThat(saved.fileId()).isEqualTo(ticket.fileId());

        // 过期后失败的上传不放回，票据直接作废。
        now.set(START);
        FileStage.UploadTicket late = stage.createUploadTicket("key-1", null, null);
        stage.beginUploadTicket(late.token());
        now.set(START.plusSeconds(601));
        stage.failUploadTicket(late.token());
        assertThat(stage.inspectUploadTicket(late.token())).isEmpty();
    }

    @Test
    void uploadTicketLifecycleSupportsRetryBlocksConcurrencyAndBurnsOnCommit() throws Exception {
        FileStage stage = new FileStage(
                temp.resolve("ticket-life"), clock, new FileStageSettings(3600, 1024, 4096), 600, owner -> true);
        FileStage.UploadTicket ticket = stage.createUploadTicket("key-1", "报销单.pdf", "application/pdf");
        assertThat(ticket.fileId()).startsWith("f_");
        assertThat(stage.inspectUploadTicket(ticket.token())).isPresent();

        // Anti-race: same Key gets PENDING_UPLOAD, other Key gets opaque MISSING.
        assertThatThrownBy(() -> stage.require(ticket.fileId(), "key-1"))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.PENDING_UPLOAD);
        assertThatThrownBy(() -> stage.require(ticket.fileId(), "key-2"))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.MISSING);

        // Oversized upload fails without burning ticket and cleans up spool bytes.
        assertThatThrownBy(() -> stage.completeUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(new byte[2048]), null, null))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.TOO_LARGE);
        assertThat(stage.usage()).containsEntry("bytes", 0L).containsEntry("files", 0);
        assertThat(stage.inspectUploadTicket(ticket.token())).isPresent();

        // Concurrent upload on the same ticket returns 409 CONFLICT.
        java.util.concurrent.CountDownLatch started = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        java.io.InputStream slow = new java.io.InputStream() {
            private boolean sent;

            @Override
            public int read() {
                started.countDown();
                try {
                    release.await();
                } catch (InterruptedException ex) {
                    Thread.currentThread().interrupt();
                }
                if (sent) {
                    return -1;
                }
                sent = true;
                return 'X';
            }
        };
        java.util.concurrent.CompletableFuture<StagedFile> first = java.util.concurrent.CompletableFuture.supplyAsync(
                () -> stage.completeUploadTicket(ticket.token(), slow, null, null));
        assertThat(started.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
        assertThatThrownBy(() -> stage.completeUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(bytes("dup")), null, null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(409))
                .hasMessage(FileStage.TICKET_CONFLICT);
        release.countDown();

        StagedFile committed = first.get(5, java.util.concurrent.TimeUnit.SECONDS);
        assertThat(committed.fileId()).isEqualTo(ticket.fileId());
        assertThat(committed.name()).isEqualTo("报销单.pdf");
        assertThat(committed.mime()).isEqualTo("application/pdf");
        assertThat(stage.require(ticket.fileId(), "key-1").size()).isEqualTo(1);
        assertThat(stage.inspectUploadTicket(ticket.token())).isEmpty();
        assertThatThrownBy(() -> stage.completeUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(bytes("again")), null, null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(404))
                .hasMessage(FileStage.TICKET_MISSING);

        // Five consecutive failures automatically burn the ticket.
        FileStage.UploadTicket fragile = stage.createUploadTicket("key-1", null, null);
        for (int i = 0; i < FileStage.MAX_TICKET_FAILURES; i++) {
            assertThatThrownBy(() -> stage.completeUploadTicket(
                    fragile.token(), new java.io.ByteArrayInputStream(new byte[2048]), null, null))
                    .isInstanceOf(FileStageException.class)
                    .hasMessage(FileStage.TOO_LARGE);
        }
        assertThat(stage.inspectUploadTicket(fragile.token())).isEmpty();
        assertThatThrownBy(() -> stage.completeUploadTicket(
                fragile.token(), new java.io.ByteArrayInputStream(bytes("ok")), null, null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(404));
    }

    @Test
    void uploadTicketsRespectExpiryPerOwnerLimitAndKeyRevocation() {
        java.util.concurrent.atomic.AtomicBoolean keyActive = new java.util.concurrent.atomic.AtomicBoolean(true);
        FileStage stage = new FileStage(
                temp.resolve("ticket-limits"), clock, FileStageSettings.defaults(), 300,
                owner -> "key-1".equals(owner) ? keyActive.get() : true);

        // Per-owner cap of 20 pending tickets
        FileStage.UploadTicket first = null;
        for (int i = 0; i < FileStage.MAX_TICKETS_PER_OWNER; i++) {
            FileStage.UploadTicket created = stage.createUploadTicket("key-1", "f" + i + ".txt", null);
            if (first == null) {
                first = created;
            }
        }
        assertThatThrownBy(() -> stage.createUploadTicket("key-1", "overflow.txt", null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(429))
                .hasMessage(FileStage.TOO_MANY_TICKETS);
        // Other owner still unaffected
        FileStage.UploadTicket other = stage.createUploadTicket("key-2", "other.txt", null);
        assertThat(stage.inspectUploadTicket(other.token())).isPresent();

        // Revoking key-1 invalidates its tickets immediately
        keyActive.set(false);
        FileStage.UploadTicket revokedTicket = first;
        assertThat(stage.inspectUploadTicket(revokedTicket.token())).isEmpty();
        assertThatThrownBy(() -> stage.require(revokedTicket.fileId(), "key-1"))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.MISSING);
        assertThatThrownBy(() -> stage.createUploadTicket("key-1", "new.txt", null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(403));

        // Expiry invalidates key-2's ticket
        now.set(START.plusSeconds(301));
        assertThat(stage.inspectUploadTicket(other.token())).isEmpty();
        assertThatThrownBy(() -> stage.completeUploadTicket(
                other.token(), new java.io.ByteArrayInputStream(bytes("late")), null, null))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(404));
        assertThatThrownBy(() -> stage.require(other.fileId(), "key-2"))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.MISSING);
    }

    @Test
    void uploadTicketIgnoresCurlDefaultFormUrlencodedMime() {
        FileStage stage = new FileStage(temp.resolve("ticket-curl-mime"), clock, FileStageSettings.defaults());

        FileStage.UploadTicket withSuggested = stage.createUploadTicket("key-1", "报销单.pdf", "application/pdf");
        StagedFile savedWithSuggested = stage.completeUploadTicket(
                withSuggested.token(),
                new java.io.ByteArrayInputStream(bytes("%PDF-1.7")),
                null,
                "application/x-www-form-urlencoded");
        assertThat(savedWithSuggested.name()).isEqualTo("报销单.pdf");
        assertThat(savedWithSuggested.mime()).isEqualTo("application/pdf");

        FileStage.UploadTicket withoutSuggested = stage.createUploadTicket("key-1", "raw.bin", null);
        StagedFile savedFallback = stage.completeUploadTicket(
                withoutSuggested.token(),
                new java.io.ByteArrayInputStream(bytes("RAW")),
                null,
                "application/x-www-form-urlencoded; charset=utf-8");
        assertThat(savedFallback.mime()).isEqualTo("application/octet-stream");

        FileStage.UploadTicket explicitOverride = stage.createUploadTicket("key-1", "img.png", "application/octet-stream");
        StagedFile savedExplicit = stage.completeUploadTicket(
                explicitOverride.token(),
                new java.io.ByteArrayInputStream(bytes("PNG")),
                null,
                "image/png");
        assertThat(savedExplicit.mime()).isEqualTo("image/png");
    }

    @Test
    void beginUploadTicketPreChecksCapacityAndValidatesTokenFirst() {
        FileStageSettings tight = new FileStageSettings(3600, 1024, 1024);
        FileStage stage = new FileStage(temp.resolve("ticket-cap"), clock, tight);
        FileStage.UploadTicket ticket = stage.createUploadTicket("key-1", "a.bin", null);

        // 先占去 600 字节 -> beginUploadTicket 返回的 maxFileBytes 应收窄到剩余 424 字节。
        StagedFile first = stage.store(new byte[600], "used.bin", "application/octet-stream", "key-1");
        FileStage.UploadTicket started = stage.beginUploadTicket(ticket.token());
        assertThat(started.maxFileBytes()).isEqualTo(424L);
        stage.failUploadTicket(ticket.token());

        // 再占满剩余 424 字节（总计 1024/1024）：
        StagedFile second = stage.store(new byte[424], "rest.bin", "application/octet-stream", "key-1");
        // 未授权无效票据必须仍返回 404，不能泄露暂存区已满状态。
        assertThatThrownBy(() -> stage.beginUploadTicket("bogus-token"))
                .isInstanceOf(FileStageException.class)
                .satisfies(ex -> assertThat(((FileStageException) ex).status()).isEqualTo(404));
        // 合法票据在满仓时直接拒收 FULL，且票据回到 PENDING 供清理后重试。
        assertThatThrownBy(() -> stage.beginUploadTicket(ticket.token()))
                .isInstanceOf(FileStageException.class)
                .hasMessage(FileStage.FULL);
        assertThat(stage.inspectUploadTicket(ticket.token())).isPresent();

        stage.delete(first.fileId());
        stage.delete(second.fileId());
        FileStage.UploadTicket afterFree = stage.beginUploadTicket(ticket.token());
        assertThat(afterFree.maxFileBytes()).isEqualTo(1024L);
        StagedFile saved = stage.finishUploadTicket(
                ticket.token(), new java.io.ByteArrayInputStream(bytes("ok")), null, null);
        assertThat(saved.size()).isEqualTo(2);
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
