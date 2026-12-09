package dev.hermit.crab.runtime;

import dev.hermit.common.error.ErrorCode;

/**
 * 受控模式下客户端被锁定时抛出（HTTP 423 Locked，错误码 {@link ErrorCode#CLIENT_LOCKED}）。
 */
public final class ClientLockedException extends RuntimeException {

    private final ClientLeaseGuard.LockReason reason;
    private final String downloadUrl;

    public ClientLockedException(ClientLeaseGuard.LockReason reason, String message, String downloadUrl) {
        super(message == null || message.isBlank() ? "客户端当前已锁定，请打开 Crab 控制台查看原因。" : message);
        this.reason = reason;
        this.downloadUrl = downloadUrl;
    }

    public int status() {
        return StatusCodes.of(ErrorCode.CLIENT_LOCKED);
    }

    public ErrorCode code() {
        return ErrorCode.CLIENT_LOCKED;
    }

    public ClientLeaseGuard.LockReason reason() {
        return reason;
    }

    public String downloadUrl() {
        return downloadUrl;
    }
}
