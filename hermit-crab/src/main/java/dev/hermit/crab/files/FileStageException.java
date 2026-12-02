package dev.hermit.crab.files;

/** 消息可以直接给调用方看。 */
public final class FileStageException extends RuntimeException {
    private final int status;

    public FileStageException(String message) {
        this(400, message);
    }

    public FileStageException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int status() {
        return status;
    }
}
