package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.AuditRedactor;
import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ErrorCode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class SuperAgentErrorHandler {
    private final AuditRedactor redactor;

    public SuperAgentErrorHandler(AuditRedactor redactor) {
        this.redactor = redactor;
    }

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<Map<String, Object>> handleBadRequest(HttpMessageNotReadableException error) {
        return ResponseEntity.badRequest().body(Map.of("error", Map.of(
                "code", ErrorCode.PROTOCOL_VALIDATION_FAILED.name(), "message", "Invalid request body",
                "retryable", false, "details", Map.of())));
    }

    @ExceptionHandler(SuperAgentException.class)
    public ResponseEntity<Map<String, Object>> handle(SuperAgentException error) {
        SuperAgentException safe = redactor.redactError(error);
        HttpStatus status = switch (safe.getCode()) {
            case AUTH_FAILED, TOKEN_EXPIRED -> HttpStatus.UNAUTHORIZED;
            case TENANT_FORBIDDEN, TOOL_PERMISSION_DENIED, NETWORK_POLICY_DENIED -> HttpStatus.FORBIDDEN;
            case SESSION_NOT_FOUND, RUN_NOT_FOUND -> HttpStatus.NOT_FOUND;
            case IDEMPOTENCY_CONFLICT, RUN_STATE_CONFLICT -> HttpStatus.CONFLICT;
            case MODEL_RATE_LIMITED, TENANT_QUOTA_EXCEEDED, BACKPRESSURE -> HttpStatus.TOO_MANY_REQUESTS;
            case MODEL_TOOL_CALLING_UNSUPPORTED, MODEL_THINKING_UNSUPPORTED, TOOL_ARGUMENT_INVALID, PROTOCOL_VALIDATION_FAILED -> HttpStatus.UNPROCESSABLE_ENTITY;
            case SESSION_STORE_UNAVAILABLE, MCP_CONNECTION_FAILED -> HttpStatus.SERVICE_UNAVAILABLE;
            case MODEL_TIMEOUT, RUN_TIMEOUT -> HttpStatus.GATEWAY_TIMEOUT;
            default -> HttpStatus.INTERNAL_SERVER_ERROR;
        };
        return ResponseEntity.status(status).body(Map.of("error", Map.of(
                "code", safe.getCode().name(), "message", safe.getMessage(),
                "retryable", safe.isRetryable(), "details", safe.getDetails())));
    }
}
