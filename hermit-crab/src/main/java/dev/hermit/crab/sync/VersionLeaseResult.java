package dev.hermit.crab.sync;

import java.time.Instant;

import dev.hermit.common.pkg.CrabLease;

/**
 * 向 Reef 请求 {@code GET /agent/version} 的结构化结果，用于低频租约续期与最低版本门禁判定。
 */
public sealed interface VersionLeaseResult {

    /** 新版 Reef 返回了带 Ed25519 签名的租约。{@code requestNonce} 是这次请求发出的一次性随机数。 */
    record Signed(
            CrabLease lease,
            String requestNonce,
            String leaseSignature,
            String downloadUrl,
            Instant serverTime
    ) implements VersionLeaseResult {
    }

    /** 老版 Reef 返回了 HTTP 200 版本信息但未包含签名租约（受控模式下不能用于激活或续期）。 */
    record LegacyUnsigned(
            String latestVersion,
            String downloadUrl,
            String minRequiredVersion,
            Integer offlineGraceHours,
            Instant serverTime
    ) implements VersionLeaseResult {
    }

    /** Reef 明确拒绝当前客户端令牌（HTTP 401/403）。 */
    record Unauthorized(int httpStatus) implements VersionLeaseResult {
    }

    /** Reef 返回其它非 200 状态码（如 5xx、404、429）。 */
    record HttpFailure(int httpStatus) implements VersionLeaseResult {
    }

    /** 网络、TLS、超时或响应体解析异常。 */
    record TransportError(String detail) implements VersionLeaseResult {
    }
}
