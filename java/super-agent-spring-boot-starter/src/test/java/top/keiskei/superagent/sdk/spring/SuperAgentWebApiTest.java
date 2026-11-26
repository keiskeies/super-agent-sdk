package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.AuditRedactor;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RunHandle;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.Session;
import top.keiskei.superagent.sdk.core.SuperAgentClient;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SuperAgentWebApiTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SuperAgentAutoConfiguration.class))
            .withPropertyValues(
                    "super-agent.models.default.provider=mock",
                    "super-agent.models.default.source=none",
                    "super-agent.models.default.id=mock",
                    "super-agent.agents.supervisor.is-entry=true",
                    "super-agent.agents.supervisor.prompt.content=test",
                    "super-agent.initialization.context[0].id=projectId",
                    "super-agent.initialization.context[0].payload-key=project.id",
                    "super-agent.api.web.allowed-origins[0]=https://app.example")
            .withBean(ActorResolver.class, () -> request -> new Actor("tenant-a",
                    request.getHeader("X-User-Id") == null ? "host" : request.getHeader("X-User-Id"),
                    Set.of("super-agent:controlled", "super-agent:agent:*"), null));

    @Test
    void embeddedAccessUsesTheTrustedActorAndBoundSession() throws Exception {
        runner.run(context -> {
            SuperAgentClient client = context.getBean(SuperAgentClient.class);
            SuperAgentController controller = context.getBean(SuperAgentController.class);
            MockHttpServletRequest issuer = issuer("alice");
            String sessionId = (String) controller.createSession(issuer, "embed-session").get("id");
            String otherSessionId = (String) controller.createSession(issuer, "other-session").get("id");
            EmbedSessionService.EmbedSession embed = controller.issueEmbedSession(
                    new SuperAgentController.EmbedSessionRequest("supervisor", Map.of("projectId", "P100"),
                            "https://app.example", sessionId), issuer);
            assertThat(embed.chatUrl()).isEqualTo("http://localhost/super-agent/ui/chat.html");
            assertThat(embed.allowedParentOrigin()).isEqualTo("https://app.example");
            MockHttpServletRequest exchangeRequest = new MockHttpServletRequest("POST", "/embed-sessions/exchange");
            exchangeRequest.addHeader("Origin", "https://app.example");
            EmbedSessionService.EmbedAccess access = controller.exchangeEmbedSession(
                    new SuperAgentController.EmbedExchangeRequest(embed.token()), exchangeRequest);
            assertThat(access.context()).isEqualTo(Map.of("project", Map.of("id", "P100")));
            assertThat(access.entryAgent()).isEqualTo("supervisor");
            MockHttpServletRequest embedded = new MockHttpServletRequest();
            embedded.addHeader("Authorization", "Bearer " + access.accessToken());

            Map<String, Object> bootstrap = controller.bootstrap(embedded);
            assertThat(bootstrap.get("user")).isEqualTo(Map.of("authenticated", true, "id", "alice", "tenantId", "tenant-a"));
            assertThat(bootstrap.get("activeSessionId")).isEqualTo(sessionId);
            assertThat(bootstrap.get("allowedParentOrigins")).isEqualTo(List.of("https://app.example"));
            assertThat(controller.createSession(embedded, null)).containsEntry("id", sessionId);
            assertThat(controller.sessions(embedded)).extracting(Session::sessionId).containsExactly(sessionId);
            assertThatThrownBy(() -> controller.messages(otherSessionId, embedded))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.SESSION_NOT_FOUND);
            assertThatThrownBy(() -> controller.issueEmbedSession(
                    new SuperAgentController.EmbedSessionRequest("supervisor", Map.of(),
                            "https://app.example", null), embedded))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.TENANT_FORBIDDEN);
            assertThatThrownBy(() -> controller.start(new SuperAgentController.RunRequest("supervisor", "other-session",
                    "Hello", Map.of("project", Map.of("id", "P100")), "default", "medium", "controlled", "embed-run", List.of(), Map.of()), embedded, null))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.SESSION_NOT_FOUND);
            assertThatThrownBy(() -> controller.start(new SuperAgentController.RunRequest("other-agent", null,
                    "Hello", Map.of("project", Map.of("id", "P100")), "default", "medium", "controlled", "tampered-agent", List.of(), Map.of()), embedded, null))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.TENANT_FORBIDDEN);
            assertThatThrownBy(() -> controller.start(new SuperAgentController.RunRequest(null, null,
                    "Hello", Map.of("project", Map.of("id", "P200")), "default", "medium", "controlled", "tampered-context", List.of(), Map.of()), embedded, null))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.TENANT_FORBIDDEN);

            ResponseEntity<?> response = controller.start(new SuperAgentController.RunRequest(null, null,
                    "Hello", Map.of("project", Map.of("id", "P100")), "default", "medium", "controlled", "embed-run", List.of(), Map.of()), embedded, null);
            String runId = ((RunHandle) response.getBody()).runId();
            Run run = awaitSucceeded(client, runId);
            assertThat(run.request().actor()).isEqualTo(new Actor("tenant-a", "alice",
                    Set.of("super-agent:controlled", "super-agent:agent:*"), null));
            assertThat(run.request().sessionId()).isEqualTo(sessionId);
            assertThat(run.request().context()).isEqualTo(Map.of("project", Map.of("id", "P100")));
            ResponseEntity<?> otherResponse = controller.start(new SuperAgentController.RunRequest("supervisor", otherSessionId,
                    "Hello", Map.of(), "default", "medium", "controlled", "other-run", List.of(), Map.of()), issuer, null);
            String otherRunId = ((RunHandle) otherResponse.getBody()).runId();
            assertThatThrownBy(() -> controller.run(otherRunId, embedded))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.RUN_NOT_FOUND);
        });
    }

    @Test
    void usesConfiguredPublicBaseUrlInsteadOfRequestOrForwardedHeaders() {
        runner.withPropertyValues("super-agent.api.public-base-url=https://public.example/root/")
                .run(context -> {
                    SuperAgentController controller = context.getBean(SuperAgentController.class);
                    MockHttpServletRequest request = issuer("alice");
                    request.setScheme("http");
                    request.setServerName("internal.example");
                    request.setServerPort(8080);
                    request.addHeader("X-Forwarded-Host", "attacker.example");
                    request.addHeader("X-Forwarded-Proto", "https");

                    Map<String, Object> bootstrap = controller.bootstrap(request);
                    assertThat(bootstrap.get("apiBase"))
                            .isEqualTo("https://public.example/root/api/super-agent/v1");
                    EmbedSessionService.EmbedSession embed = controller.issueEmbedSession(
                            new SuperAgentController.EmbedSessionRequest("supervisor", Map.of(),
                                    "https://app.example", null), request);
                    assertThat(embed.chatUrl())
                            .isEqualTo("https://public.example/root/super-agent/ui/chat.html");
                });
    }

    @Test
    void mapsDegradedStorageToServiceUnavailable() {
        SuperAgentErrorHandler handler = new SuperAgentErrorHandler(new AuditRedactor(null));
        ResponseEntity<Map<String, Object>> response = handler.handle(new SuperAgentException(
                ErrorCode.SESSION_STORE_UNAVAILABLE, "Session storage is degraded"));

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
        assertThat(response.getBody()).containsEntry("error", Map.of(
                "code", "SESSION_STORE_UNAVAILABLE", "message", "Session storage is degraded",
                "retryable", false, "details", Map.of()));
    }

    @Test
    void packagesTheRootWebAssetsWithoutServingStaleCopies() throws Exception {
        for (String name : List.of("chat.html", "embed.js", "embed-demo.html")) {
            ClassPathResource packaged = new ClassPathResource("META-INF/super-agent/web/" + name);
            assertThat(packaged.exists()).isTrue();
            assertThat(packaged.getContentAsByteArray())
                    .isEqualTo(Files.readAllBytes(Path.of("..", "..", "web", name)));
        }
    }

    private static MockHttpServletRequest issuer(String user) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-User-Id", user);
        return request;
    }

    private static Run awaitSucceeded(SuperAgentClient client, String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Run run = client.getRun(runId).orElseThrow();
            if (run.status() == RunStatus.SUCCEEDED) return run;
            if (List.of(RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())) {
                throw new AssertionError("Run failed: " + run.error());
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not finish");
    }
}
