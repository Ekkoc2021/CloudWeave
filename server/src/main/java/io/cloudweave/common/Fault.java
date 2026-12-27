package io.cloudweave.common;

import java.util.UUID;

public final class Fault extends RuntimeException {
    public final int status;
    public final String code;

    public Fault(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public static Fault invalid(String message) {
        return new Fault(400, "INPUT_INVALID", message);
    }

    public static Fault missing() {
        return new Fault(404, "NOT_FOUND", "资源不存在或不可见");
    }

    public static Fault forbidden() {
        return new Fault(403, "ACCESS_DENIED", "当前身份没有此权限");
    }

    public static Fault conflict(String message) {
        return new Fault(409, "CONFLICT", message);
    }

    public record Problem(String code, String message, String traceId, boolean retryable) {}

    public Problem problem() {
        return new Problem(
                code, getMessage(), UUID.randomUUID().toString(), status == 503 || status == 429);
    }
}
