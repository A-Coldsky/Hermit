package dev.hermit.reef.conch;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.hermit.common.validate.ConchValidator;
import dev.hermit.reef.admin.AdminAccount;
import dev.hermit.reef.admin.AdminUsers;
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
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 规则包权威作者（负责人）归属管理与防恶意覆盖校验。
 *
 * <ul>
 *   <li>新建或历史未登记作者的规则包，首次直传或审批发布时自动登记作者为对应提交/上传账号；</li>
 *   <li>已有登记作者的规则包，所有更新路径（直传、提交审批、审批发布）均强制要求作者一致；</li>
 *   <li>管理员可通过 {@link #transfer} 显式转让负责人，以支持人员交接或紧急接管。</li>
 * </ul>
 */
@Service
public class ConchOwnerService {

    static final String OWNER_REQUIRED = "目标负责人不能为空";
    static final String TARGET_USER_NOT_FOUND = "目标用户不存在";
    static final String TARGET_USER_DISABLED = "目标用户已禁用，不能设为负责人";

    private final ConchVersionLock locks;
    private final ConchRepository conchRepository;
    private final ConchOwnerRepository ownerRepository;
    private final AdminUsers adminUsers;
    private final AuditService auditService;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final TransactionTemplate transactions;

    public ConchOwnerService(
            ConchVersionLock locks,
            ConchRepository conchRepository,
            ConchOwnerRepository ownerRepository,
            AdminUsers adminUsers,
            AuditService auditService,
            ObjectMapper objectMapper,
            Clock clock,
            PlatformTransactionManager transactionManager) {
        this.locks = locks;
        this.conchRepository = conchRepository;
        this.ownerRepository = ownerRepository;
        this.adminUsers = adminUsers;
        this.auditService = auditService;
        this.objectMapper = objectMapper;
        this.clock = clock;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    public record TransferResponse(
            String conch,
            String owner,
            String previousOwner,
            String assignedBy,
            Instant assignedAt) {
    }

    /**
     * 管理员显式转让或指定规则包负责人。
     */
    public TransferResponse transfer(String actor, String conch, String rawTargetOwner) {
        if (actor == null || actor.isBlank()) {
            throw new ApiException(401, ReefErrorCode.UNAUTHORIZED, ReefErrorCode.UNAUTHORIZED.message());
        }
        if (!ConchValidator.isConchName(conch)) {
            throw notFound();
        }
        String targetOwner = rawTargetOwner == null ? "" : rawTargetOwner.trim();
        if (targetOwner.isEmpty()) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, OWNER_REQUIRED);
        }
        AdminAccount target = adminUsers.find(targetOwner);
        // Java 侧按原文精确比对，规避 MySQL 默认大小写不敏感排序规则。
        if (target == null || !targetOwner.equals(target.username())) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, TARGET_USER_NOT_FOUND);
        }
        if (target.disabled()) {
            throw new ApiException(400, ReefErrorCode.INVALID_INPUT, TARGET_USER_DISABLED);
        }

        synchronized (locks.monitor(conch)) {
            TransferResponse response = transactions.execute(status -> {
                List<VersionRow> rows = conchRepository.lockConch(conch);
                if (rows.isEmpty()) {
                    throw notFound();
                }
                Optional<ConchOwnerRow> existing = ownerRepository.lock(conch);
                String previousOwner = existing.map(ConchOwnerRow::ownerUsername).orElse(null);
                Instant now = clock.instant();
                ownerRepository.upsert(new ConchOwnerRow(conch, target.username(), actor, now));

                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("previousOwner", previousOwner);
                detail.put("owner", target.username());
                auditService.record(actor, AuditAction.CONCH_OWNER_TRANSFERRED, conch, null, json(detail));
                return new TransferResponse(conch, target.username(), previousOwner, actor, now);
            });
            if (response == null) {
                throw new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
            }
            return response;
        }
    }

    /**
     * 管理员直传校验与认领：调用方已持有 {@code locks.monitor(conch)} 并锁定版本行。
     */
    void assertUploadAuthorOrClaimInActiveTx(String conch, String actor) {
        Optional<ConchOwnerRow> existing = ownerRepository.lock(conch);
        if (existing.isPresent()) {
            String owner = existing.get().ownerUsername();
            if (!owner.equals(actor)) {
                throw new ApiException(
                        403,
                        ReefErrorCode.FORBIDDEN,
                        "该规则包归属作者 " + owner + "，不能由其他账号覆盖更新；如需交接，请先在规则包详情页转让负责人");
            }
            return;
        }
        ownerRepository.upsert(new ConchOwnerRow(conch, actor, actor, clock.instant()));
    }

    /**
     * 提交审批单前的作者校验：仅校验不认领（待审提案不抢占归属权）。
     */
    void assertSubmissionAuthorAllowedInActiveTx(String conch, String submitter) {
        Optional<ConchOwnerRow> existing = ownerRepository.lock(conch);
        if (existing.isPresent()) {
            String owner = existing.get().ownerUsername();
            if (!owner.equals(submitter)) {
                throw new ApiException(
                        403,
                        ReefErrorCode.FORBIDDEN,
                        "该规则包归属作者 " + owner + "，不能由其他用户提交覆盖更新");
            }
        }
    }

    /**
     * 审批发布时的作者强校验与首次认领：调用方已持有 {@code locks.monitor(conch)} 并锁定版本行与停用行。
     */
    void assertSubmissionAuthorOrClaimOnApproveInActiveTx(String conch, String submitter, String approver) {
        Optional<ConchOwnerRow> existing = ownerRepository.lock(conch);
        if (existing.isPresent()) {
            String owner = existing.get().ownerUsername();
            if (!owner.equals(submitter)) {
                throw new ApiException(
                        409,
                        ReefErrorCode.CONFLICT,
                        "审批发布失败：该规则包当前归属作者为 " + owner + "，与提交人 " + submitter
                                + " 不一致；如需改由其维护，请先转让负责人");
            }
            return;
        }
        ownerRepository.upsert(new ConchOwnerRow(conch, submitter, approver, clock.instant()));
    }

    /** 丢弃唯一未发布版本时同步清理孤立归属记录。 */
    void deleteForDiscardedConchInActiveTx(String conch) {
        ownerRepository.lock(conch).ifPresent(ignored -> ownerRepository.delete(conch));
    }

    static String effectiveOwner(String registeredOwner, String yamlOwner) {
        if (registeredOwner != null && !registeredOwner.isBlank()) {
            return registeredOwner;
        }
        if (yamlOwner != null && !yamlOwner.isBlank()) {
            return yamlOwner;
        }
        return null;
    }

    private String json(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (JsonProcessingException ex) {
            throw new ApiException(500, ReefErrorCode.INTERNAL, ReefErrorCode.INTERNAL.message());
        }
    }

    private static ApiException notFound() {
        return new ApiException(404, ReefErrorCode.NOT_FOUND, ReefErrorCode.NOT_FOUND.message());
    }
}
