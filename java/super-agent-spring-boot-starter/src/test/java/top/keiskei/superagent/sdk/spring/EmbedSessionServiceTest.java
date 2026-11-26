package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmbedSessionServiceTest {
    private static final Actor ACTOR = new Actor("tenant-a", "alice", Set.of("reader"), null);
    private static final String CHAT_URL = "https://agent.example/super-agent/ui/chat.html";

    @Test
    void issuesAndExchangesASingleUseSessionBoundCredential() {
        SuperAgentProperties properties = properties();
        EmbedCredentialStore store = new InMemoryEmbedCredentialStore();
        EmbedSessionService service = new EmbedSessionService(properties, store);

        EmbedSessionService.EmbedSession session = service.issue(ACTOR, "https://app.example",
                "supervisor", Map.of("projectId", "P100"), "session-1", CHAT_URL);
        assertThat(session.token()).startsWith("sae_");
        assertThat(session.chatUrl()).isEqualTo(CHAT_URL);
        assertThat(session.allowedParentOrigin()).isEqualTo("https://app.example");
        assertThatThrownBy(() -> service.exchange(session.token(), exchangeRequest("https://evil.example")))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.TENANT_FORBIDDEN);

        EmbedSessionService.EmbedAccess access = service.exchange(session.token(), exchangeRequest("https://app.example"));
        assertThat(access.accessToken()).startsWith("saa_");
        assertThat(access.allowedParentOrigins()).containsExactly("https://app.example");
        assertThat(access.activeSessionId()).isEqualTo("session-1");
        assertThat(access.entryAgent()).isEqualTo("supervisor");
        assertThat(access.context()).containsEntry("projectId", "P100");
        assertThat(service.authenticate(access.accessToken()))
                .isEqualTo(new EmbedSessionService.Authentication(ACTOR, "https://app.example",
                        "supervisor", Map.of("projectId", "P100"), "session-1"));
        assertThatThrownBy(() -> service.exchange(session.token(), exchangeRequest("https://app.example")))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);
    }

    @Test
    void rejectsUntrustedActorsAndInvalidTokenShapes() {
        EmbedSessionService service = new EmbedSessionService(properties(), new InMemoryEmbedCredentialStore());
        assertThatThrownBy(() -> service.issue(new Actor("tenant-a", " ", Set.of(), null),
                "https://app.example", "supervisor", Map.of(), null, CHAT_URL))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);
        assertThatThrownBy(() -> service.issue(ACTOR, "https://app.example/path", "supervisor", Map.of(), null, CHAT_URL))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
        assertThatThrownBy(() -> service.authenticate("saa_invalid!"))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);
        assertThat(service.authenticate(null)).isNull();
    }

    @SuppressWarnings("unchecked")
    @Test
    void bindingsAreDefensivelyCopiedAndValidated() {
        EmbedCredentialStore store = new InMemoryEmbedCredentialStore();
        EmbedSessionService service = new EmbedSessionService(properties(), store);
        Map<String, Object> project = new java.util.HashMap<>();
        project.put("id", "P100");
        Map<String, Object> context = new java.util.HashMap<>();
        context.put("project", project);
        EmbedSessionService.EmbedSession session = service.issue(ACTOR, "https://app.example",
                "supervisor", context, null, CHAT_URL);
        project.put("id", "P200");
        context.put("extra", "changed");

        EmbedSessionService.EmbedAccess access = service.exchange(session.token(), exchangeRequest("https://app.example"));
        assertThat(access.context()).isEqualTo(Map.of("project", Map.of("id", "P100")));
        assertThatThrownBy(() -> ((Map<String, Object>) access.context().get("project")).put("id", "P200"))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> service.issue(ACTOR, "https://app.example", "supervisor",
                Map.of("nested", java.util.Collections.singletonMap("value", null)), null, CHAT_URL))
                .isInstanceOf(SuperAgentException.class);
    }

    @Test
    void normalizesOnlyExactHttpOrigins() {
        assertThat(EmbedSessionService.normalizeOrigin("HTTPS://App.Example:443/"))
                .isEqualTo("https://app.example");
        assertThat(EmbedSessionService.normalizeOrigin("http://[::1]:8080"))
                .isEqualTo("http://[::1]:8080");
        assertThatThrownBy(() -> EmbedSessionService.normalizeOrigin("https://app.example/*"))
                .isInstanceOf(SuperAgentException.class);
        assertThatThrownBy(() -> EmbedSessionService.normalizeOrigin("https://user@app.example"))
                .isInstanceOf(SuperAgentException.class);
    }

    private static SuperAgentProperties properties() {
        SuperAgentProperties properties = new SuperAgentProperties();
        SdkConfig.ApiConfig api = properties.getApi();
        api.getWeb().setAllowedOrigins(List.of("https://app.example"));
        api.getWeb().setEmbedTokenTtl("2m");
        api.getWeb().setAccessTokenTtl("30m");
        return properties;
    }

    private static MockHttpServletRequest exchangeRequest(String origin) {
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/api/super-agent/v1/embed-sessions/exchange");
        request.setScheme("https");
        request.setServerName("agent.example");
        request.setServerPort(443);
        request.addHeader("Origin", origin);
        return request;
    }
}
