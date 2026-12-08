package dev.hermit.reef.conch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.pkg.ConchReadme;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.reef.audit.AuditAction;
import dev.hermit.reef.audit.AuditService;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ReefErrorCode;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 包级 Markdown 人工说明（README）服务：独立于签名 ZIP，绝不注入 MCP/OpenAPI。
 */
@Service
public class ConchReadmeService {

    static final String FORBIDDEN_EDIT = "只有管理员或该规则包负责人可以修改使用说明";

    private final ConchVersionLock locks;
    private final ConchRepository conchRepository;
    private final ConchAvailabilityRepository availability;
    private final ConchReadmeRepository readmeRepository;
    private final ConchStorage storage;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public ConchReadmeService(
            ConchVersionLock locks,
            ConchRepository conchRepository,
            ConchAvailabilityRepository availability,
            ConchReadmeRepository readmeRepository,
            ConchStorage storage,
            AuditService auditService,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.locks = locks;
        this.conchRepository = conchRepository;
        this.availability = availability;
        this.readmeRepository = readmeRepository;
        this.storage = storage;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public record ReadmeView(
            String conch,
            String sha256,
            String markdown,
            String updatedBy,
            Instant updatedAt) {
    }

    public record AgentReadmePayload(
            boolean notModified,
            byte[] bytes,
            String sha256,
            String etag) {
    }

    public ReadmeView readForAdmin(String conch, boolean includeUnpublished) {
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        List<VersionRow> rows = conchRepository.listByConch(conch);
        if (rows.isEmpty()) {
            throw notFound();
        }
        if (!includeUnpublished && rows.stream().noneMatch(VersionRow::current)) {
            throw notFound();
        }
        Optional<ConchReadmeRow> rowOpt = readmeRepository.find(conch);
        if (rowOpt.isEmpty()) {
            return new ReadmeView(conch, null, "", null, null);
        }
        ConchReadmeRow row = rowOpt.get();
        byte[] bytes = storage.readReadme(conch, row.sha256());
        if (!ConchHashes.sha256(bytes).equals(row.sha256())) {
            throw internal();
        }
        return new ReadmeView(
                conch,
                row.sha256(),
                new String(bytes, StandardCharsets.UTF_8),
                row.updatedBy(),
                row.updatedAt());
    }

    public ReadmeView save(String actor, boolean admin, String conch, String rawMarkdown) {
        if (actor == null || actor.isBlank()) {
            throw new ApiException(401, ReefErrorCode.UNAUTHORIZED, ReefErrorCode.UNAUTHORIZED.message());
        }
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        Optional<ConchReadme.Validated> validated = parseOptional(rawMarkdown);
        synchronized (locks.monitor(conch)) {
            ReadmeView view = transactions.execute(status -> {
                List<VersionRow> rows = conchRepository.lockConch(conch);
                requireVisibleForWrite(conch, rows, actor, admin);
                if (validated.isEmpty()) {
                    clearInActiveTx(conch, actor, true);
                    return new ReadmeView(conch, null, "", null, null);
                }
                ConchReadme.Validated next = validated.get();
                Instant now = replaceInActiveTx(conch, next, actor, true);
                return new ReadmeView(conch, next.sha256(), next.markdown(), actor, now);
            });
            if (view == null) {
                throw internal();
            }
            return view;
        }
    }

    /** 供审批发布事务调用：调用方已持有 {@code locks.monitor(conch)} 并锁定了版本行。 */
    void promoteFromSubmissionInActiveTx(String conch, ConchReadme.Validated validated, String actor) {
        replaceInActiveTx(conch, validated, actor, false);
    }

    /** 丢弃唯一未发布版本时同步清理孤立说明文件。 */
    void deleteForDiscardedConchInActiveTx(String conch) {
        clearInActiveTx(conch, null, false);
    }

    public AgentReadmePayload readForAgent(String conch, String ifNoneMatch) {
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        if (availability.isDisabled(conch)) {
            throw notFound();
        }
        List<VersionRow> rows = conchRepository.listByConch(conch);
        if (rows.stream().noneMatch(VersionRow::current)) {
            throw notFound();
        }
        ConchReadmeRow row = readmeRepository.find(conch).orElseThrow(ConchReadmeService::notFound);
        String etag = "\"" + row.sha256() + "\"";
        if (ConchDistributionService.noneMatch(ifNoneMatch, etag)) {
            return new AgentReadmePayload(true, null, row.sha256(), etag);
        }
        byte[] bytes = storage.readReadme(conch, row.sha256());
        if (!ConchHashes.sha256(bytes).equals(row.sha256())) {
            throw internal();
        }
        return new AgentReadmePayload(false, bytes, row.sha256(), etag);
    }

    public boolean canEditReadme(String conch, String actor, boolean admin) {
        if (actor == null || actor.isBlank() || !ConchValidator.isConchName(conch)) {
            return false;
        }
        if (admin) {
            return true;
        }
        return conchRepository.isConchMaintainer(conch, actor);
    }

    static Optional<ConchReadme.Validated> parseOptional(String raw) {
        try {
            return ConchReadme.parseOptional(raw);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, ex.getMessage());
        }
    }

    static ConchReadme.Validated validateBytes(byte[] rawBytes) {
        try {
            return ConchReadme.validateBytes(rawBytes);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, ex.getMessage());
        }
    }

    static ResponseEntity<byte[]> toAgentResponseEntity(AgentReadmePayload payload) {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.ETAG, payload.etag());
        headers.set(HttpHeaders.CACHE_CONTROL, "private, no-cache");
        headers.set("X-Content-Type-Options", "nosniff");
        if (payload.notModified()) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED).headers(headers).build();
        }
        headers.set(HttpHeaders.CONTENT_TYPE, ConchReadme.CONTENT_TYPE);
        return ResponseEntity.ok().headers(headers).body(payload.bytes());
    }

    private Instant replaceInActiveTx(
            String conch,
            ConchReadme.Validated validated,
            String actor,
            boolean writeAudit) {
        Optional<ConchReadmeRow> existing = readmeRepository.lock(conch);
        String oldSha = existing.map(ConchReadmeRow::sha256).orElse(null);
        boolean wroteNewFile = false;
        try {
            if (!validated.sha256().equals(oldSha)) {
                storage.writeReadme(conch, validated.sha256(), validated.bytes());
                wroteNewFile = true;
            }
            Instant now = clock.instant();
            readmeRepository.upsert(new ConchReadmeRow(
                    conch,
                    validated.sha256(),
                    validated.sizeBytes(),
                    actor,
                    now));
            if (oldSha != null && !oldSha.equals(validated.sha256())) {
                String staleSha = oldSha;
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        storage.deleteReadme(conch, staleSha);
                    }
                });
            }
            if (wroteNewFile) {
                String writtenSha = validated.sha256();
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        if (status != STATUS_COMMITTED) {
                            storage.deleteReadme(conch, writtenSha);
                        }
                    }
                });
            }
            if (writeAudit) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("sha256", validated.sha256());
                detail.put("sizeBytes", validated.sizeBytes());
                auditService.record(actor, AuditAction.CONCH_README_UPDATED, conch, null, json(detail));
            }
            return now;
        } catch (RuntimeException ex) {
            if (wroteNewFile) {
                storage.deleteReadme(conch, validated.sha256());
            }
            throw ex;
        }
    }

    private void clearInActiveTx(String conch, String actor, boolean writeAudit) {
        Optional<ConchReadmeRow> existing = readmeRepository.lock(conch);
        if (existing.isEmpty()) {
            return;
        }
        String oldSha = existing.get().sha256();
        readmeRepository.delete(conch);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                storage.deleteReadme(conch, oldSha);
            }
        });
        if (writeAudit && actor != null) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("previousSha256", oldSha);
            auditService.record(actor, AuditAction.CONCH_README_DELETED, conch, null, json(detail));
        }
    }

    private void requireVisibleForWrite(String conch, List<VersionRow> rows, String actor, boolean admin) {
        if (rows.isEmpty()) {
            throw notFound();
        }
        if (!admin && rows.stream().noneMatch(VersionRow::current)) {
            throw notFound();
        }
        if (!admin && !conchRepository.isConchMaintainer(conch, actor)) {
            throw new ApiException(403, ReefErrorCode.FORBIDDEN, FORBIDDEN_EDIT);
        }
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw internal();
        }
    }

    private static ApiException notFound() {
        return new ApiException(404, ReefErrorCode.NOT_FOUND, ReefErrorCode.NOT_FOUND.message());
    }

    private static ApiException internal() {
        return new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
    }
}
