package dev.hermit.reef.conch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.pkg.ConchIcon;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.reef.audit.AuditAction;
import dev.hermit.reef.audit.AuditService;
import dev.hermit.reef.web.ApiException;
import dev.hermit.reef.web.ReefErrorCode;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class ConchIconService {

    static final String FORBIDDEN_EDIT = "只有管理员或该规则包维护者可以修改图标";

    private final ConchVersionLock locks;
    private final ConchRepository conchRepository;
    private final ConchAvailabilityRepository availability;
    private final ConchIconRepository iconRepository;
    private final ConchStorage storage;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public ConchIconService(
            ConchVersionLock locks,
            ConchRepository conchRepository,
            ConchAvailabilityRepository availability,
            ConchIconRepository iconRepository,
            ConchStorage storage,
            AuditService auditService,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.locks = locks;
        this.conchRepository = conchRepository;
        this.availability = availability;
        this.iconRepository = iconRepository;
        this.storage = storage;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public record IconUploadResponse(
            String conch,
            String iconSha256,
            String contentType,
            int sizeBytes,
            int width,
            int height) {
    }

    public record IconDeleteResponse(String conch, boolean deleted) {
    }

    public record IconPayload(
            boolean notModified,
            byte[] bytes,
            String contentType,
            String sha256,
            String etag) {
    }

    public IconUploadResponse upload(String actor, boolean admin, String conch, byte[] rawBytes) {
        requireActor(actor);
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        ConchIcon.Validated validated = validateBytes(rawBytes);
        synchronized (locks.monitor(conch)) {
            IconUploadResponse response = transactions.execute(status -> {
                List<VersionRow> rows = conchRepository.lockConch(conch);
                requireVisibleForWrite(conch, rows, actor, admin);
                replaceIconInActiveTx(conch, validated, actor, true);
                return new IconUploadResponse(
                        conch,
                        validated.sha256(),
                        validated.contentType(),
                        validated.sizeBytes(),
                        validated.width(),
                        validated.height());
            });
            if (response == null) {
                throw internal();
            }
            return response;
        }
    }

    public IconDeleteResponse delete(String actor, boolean admin, String conch) {
        requireActor(actor);
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        synchronized (locks.monitor(conch)) {
            IconDeleteResponse response = transactions.execute(status -> {
                List<VersionRow> rows = conchRepository.lockConch(conch);
                requireVisibleForWrite(conch, rows, actor, admin);
                Optional<ConchIconRow> existing = iconRepository.lock(conch);
                if (existing.isEmpty()) {
                    return new IconDeleteResponse(conch, false);
                }
                String oldSha = existing.get().sha256();
                iconRepository.delete(conch);
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        storage.deleteIcon(conch, oldSha);
                    }
                });
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("previousSha256", oldSha);
                auditService.record(actor, AuditAction.CONCH_ICON_DELETED, conch, null, json(detail));
                return new IconDeleteResponse(conch, true);
            });
            if (response == null) {
                throw internal();
            }
            return response;
        }
    }

    /**
     * 供审批发布事务调用：调用方已持有 {@code locks.monitor(conch)} 并锁定了版本行和停用行。
     */
    void promoteFromSubmissionInActiveTx(String conch, ConchIcon.Validated validated, String actor) {
        replaceIconInActiveTx(conch, validated, actor, false);
    }

    /**
     * 供丢弃最后一个未发布版本时清理孤立图标：调用方已持有 {@code locks.monitor(conch)} 并在事务内。
     */
    void deleteForDiscardedConchInActiveTx(String conch) {
        Optional<ConchIconRow> existing = iconRepository.lock(conch);
        if (existing.isEmpty()) {
            return;
        }
        String oldSha = existing.get().sha256();
        iconRepository.delete(conch);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                storage.deleteIcon(conch, oldSha);
            }
        });
    }

    public IconPayload readForAdmin(String conch, boolean includeUnpublished, String ifNoneMatch) {
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        List<VersionRow> rows = conchRepository.listByConch(conch);
        if (rows.isEmpty() || (!includeUnpublished && !hasCurrent(rows))) {
            throw notFound();
        }
        ConchIconRow row = iconRepository.find(conch).orElseThrow(ConchIconService::notFound);
        return readPayload(row, ifNoneMatch);
    }

    public IconPayload readForAgent(String conch, String ifNoneMatch) {
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        if (availability.isDisabled(conch)) {
            throw notFound();
        }
        List<VersionRow> rows = conchRepository.listByConch(conch);
        if (!hasCurrent(rows)) {
            throw notFound();
        }
        ConchIconRow row = iconRepository.find(conch).orElseThrow(ConchIconService::notFound);
        return readPayload(row, ifNoneMatch);
    }

    public static org.springframework.http.ResponseEntity<byte[]> toResponseEntity(IconPayload payload,
            boolean immutable) {
        org.springframework.http.HttpHeaders headers = new org.springframework.http.HttpHeaders();
        headers.set(org.springframework.http.HttpHeaders.ETAG, payload.etag());
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
        headers.set(org.springframework.http.HttpHeaders.CACHE_CONTROL,
                immutable ? "private, max-age=31536000, immutable" : "private, no-cache");
        if (payload.notModified()) {
            return org.springframework.http.ResponseEntity.status(org.springframework.http.HttpStatus.NOT_MODIFIED)
                    .headers(headers)
                    .build();
        }
        headers.set(org.springframework.http.HttpHeaders.CONTENT_TYPE, payload.contentType());
        return org.springframework.http.ResponseEntity.ok()
                .headers(headers)
                .body(payload.bytes());
    }

    boolean canEditIcon(String conch, String actor, boolean admin) {
        if (admin) {
            return true;
        }
        return actor != null && !actor.isBlank() && conchRepository.isConchMaintainer(conch, actor);
    }

    static ConchIcon.Validated validateBytes(byte[] rawBytes) {
        try {
            return ConchIcon.validate(rawBytes);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, ex.getMessage());
        }
    }

    static ConchIcon.Validated decodeBase64(String raw) {
        try {
            return ConchIcon.decodeBase64(raw);
        } catch (IllegalArgumentException ex) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, ex.getMessage());
        }
    }

    private void replaceIconInActiveTx(String conch, ConchIcon.Validated validated, String actor, boolean recordAudit) {
        Optional<ConchIconRow> existing = iconRepository.lock(conch);
        String oldSha = existing.map(ConchIconRow::sha256).orElse(null);
        String newSha = validated.sha256();
        storage.writeIcon(conch, newSha, validated.bytes());
        Instant now = clock.instant();
        iconRepository.upsert(new ConchIconRow(
                conch,
                newSha,
                validated.contentType(),
                validated.sizeBytes(),
                validated.width(),
                validated.height(),
                actor,
                now));
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                if (oldSha != null && !oldSha.equals(newSha)) {
                    storage.deleteIcon(conch, oldSha);
                }
            }

            @Override
            public void afterCompletion(int status) {
                if (status != STATUS_COMMITTED && !newSha.equals(oldSha)) {
                    storage.deleteIcon(conch, newSha);
                }
            }
        });
        if (recordAudit) {
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("sha256", newSha);
            detail.put("contentType", validated.contentType());
            detail.put("sizeBytes", validated.sizeBytes());
            detail.put("width", validated.width());
            detail.put("height", validated.height());
            auditService.record(actor, AuditAction.CONCH_ICON_UPDATED, conch, null, json(detail));
        }
    }

    private IconPayload readPayload(ConchIconRow row, String ifNoneMatch) {
        String etag = "\"" + row.sha256() + "\"";
        if (ConchDistributionService.noneMatch(ifNoneMatch, etag)) {
            return new IconPayload(true, null, row.contentType(), row.sha256(), etag);
        }
        byte[] bytes;
        try {
            bytes = storage.readIcon(row.conch(), row.sha256());
        } catch (ConchPathException ex) {
            throw notFound();
        }
        if (!ConchIcon.sha256Hex(bytes).equals(row.sha256())) {
            throw internal();
        }
        return new IconPayload(false, bytes, row.contentType(), row.sha256(), etag);
    }

    private void requireVisibleForWrite(String conch, List<VersionRow> rows, String actor, boolean admin) {
        if (rows.isEmpty()) {
            throw notFound();
        }
        boolean hasPublishedCurrent = hasCurrent(rows);
        if (!admin && !hasPublishedCurrent) {
            throw notFound();
        }
        if (!admin && !conchRepository.isConchMaintainer(conch, actor)) {
            throw new ApiException(403, ReefErrorCode.FORBIDDEN, FORBIDDEN_EDIT);
        }
    }

    private static boolean hasCurrent(List<VersionRow> rows) {
        for (VersionRow row : rows) {
            if (row.current() && "PUBLISHED".equals(row.status())) {
                return true;
            }
        }
        return false;
    }

    private static void requireActor(String actor) {
        if (actor == null || actor.isBlank()) {
            throw new ApiException(401, ReefErrorCode.UNAUTHORIZED, ReefErrorCode.UNAUTHORIZED.message());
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
