package top.keiskei.superagent.sdk.core;

import java.util.Map;

public class SuperAgentException extends RuntimeException {
    private final ErrorCode code;
    private final boolean retryable;
    private final Map<String, Object> details;

    public SuperAgentException(ErrorCode code, String message) {
        this(code, message, false, Map.of());
    }

    public SuperAgentException(ErrorCode code, String message, boolean retryable) {
        this(code, message, retryable, Map.of());
    }

    public SuperAgentException(ErrorCode code, String message, boolean retryable, Map<String, Object> details) {
        super(message);
        this.code = code;
        this.retryable = retryable;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public ErrorCode getCode() { return code; }
    public boolean isRetryable() { return retryable; }
    public Map<String, Object> getDetails() { return details; }
}
