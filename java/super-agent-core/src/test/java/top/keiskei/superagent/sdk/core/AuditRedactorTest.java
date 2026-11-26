package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class AuditRedactorTest {
    @Test
    void recursivelyMasksSensitiveFieldsWithoutMutatingExecutionArguments() {
        Map<String, Object> input = Map.of("name", "demo", "credentials", Map.of(
                "apiKey", "raw-key", "password", "raw-password"), "items", List.of(
                Map.of("access_token", "raw-token", "safe", "visible")));
        SdkConfig.DataPolicyConfig config = new SdkConfig.DataPolicyConfig();
        config.setDeny(List.of("customerPrivate"));
        AuditRedactor redactor = new AuditRedactor(config);

        Map<String, Object> output = redactor.redactMap(Map.of("input", input,
                "customerPrivateNote", "classified", "nested", new String[]{"Bearer abc.def"}));

        assertThat(output).containsEntry("customerPrivateNote", "[REDACTED]");
        assertThat(output.get("nested")).isEqualTo(List.of("Bearer [REDACTED]"));
        assertThat(output.toString()).doesNotContain("raw-key", "raw-password", "raw-token", "classified", "abc.def");
        assertThat(input.toString()).contains("raw-key", "raw-password", "raw-token");
    }

    @Test
    void masksCredentialsEmbeddedInTextAndErrors() {
        AuditRedactor redactor = new AuditRedactor(null);
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxIn0.signature";
        String text = "url=https://user:pass@example.com/a authorization=Bearer%20abc api_key=xyz "
                + "cookie=session=123 jwt=" + jwt + " -----BEGIN PRIVATE KEY-----\nprivate\n-----END PRIVATE KEY-----";
        SuperAgentException error = new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, text,
                true, Map.of("token", "raw", "message", "password=hunter2"));

        String safeText = redactor.redactText(text);
        SuperAgentException safeError = redactor.redactError(error);

        assertThat(safeText).doesNotContain("user:pass", "abc", "xyz", "session=123", jwt, "private");
        assertThat(safeError.getMessage()).doesNotContain("pass", "abc", "xyz", jwt, "private");
        assertThat(safeError.getDetails()).containsEntry("token", "[REDACTED]")
                .containsEntry("message", "password=[REDACTED]");
        assertThat(safeError.getCode()).isEqualTo(error.getCode());
        assertThat(safeError.isRetryable()).isTrue();
    }
}
