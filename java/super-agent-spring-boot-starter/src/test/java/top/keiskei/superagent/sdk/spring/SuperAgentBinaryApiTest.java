package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.ArtifactRef;
import top.keiskei.superagent.sdk.core.AttachmentRef;
import top.keiskei.superagent.sdk.core.BinaryStore;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.InMemoryBinaryStore;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RunHandle;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.SuperAgentClient;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.TaskRequest;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockMultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SuperAgentBinaryApiTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SuperAgentAutoConfiguration.class))
            .withPropertyValues(
                    "super-agent.models.default.provider=mock",
                    "super-agent.models.default.source=none",
                    "super-agent.models.default.id=mock",
                    "super-agent.agents.supervisor.is-entry=true",
                    "super-agent.agents.supervisor.prompt.content=test")
            .withBean(ActorResolver.class, () -> request -> {
                String user = request.getHeader("X-User-Id") == null ? "alice" : request.getHeader("X-User-Id");
                String tenant = request.getHeader("X-Tenant-Id") == null ? "tenant-a" : request.getHeader("X-Tenant-Id");
                return new Actor(tenant, user, Set.of("super-agent:controlled", "super-agent:agent:*"), null);
            });

    @Test
    void uploadsSessionBoundAttachmentsAndPropagatesThemIntoRuns() throws Exception {
        runner.run(context -> {
            SuperAgentClient client = context.getBean(SuperAgentClient.class);
            SuperAgentController controller = context.getBean(SuperAgentController.class);
            MockHttpServletRequest request = request("alice", "tenant-a");
            String sessionId = (String) controller.createSession(request, "binary-session").get("id");
            MockMultipartFile file = new MockMultipartFile("file", "notes.txt", "text/plain",
                    "quarterly revenue: 42".getBytes(StandardCharsets.UTF_8));

            AttachmentRef attachment = controller.upload(sessionId, file, request);
            assertThat(attachment.sessionId()).isEqualTo(sessionId);
            assertThat(attachment.tenantId()).isEqualTo("tenant-a");
            assertThatThrownBy(() -> controller.upload("another-session", file, request("alice", "tenant-a")))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.SESSION_NOT_FOUND);
            assertThatThrownBy(() -> controller.upload(sessionId, new MockMultipartFile("file", "fake.png", "image/png",
                    "not an image".getBytes(StandardCharsets.UTF_8)), request))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);

            ResponseEntity<?> response = controller.start(new SuperAgentController.RunRequest("supervisor", sessionId,
                    "Summarize", Map.of(), "default", "medium", "controlled", "binary-run",
                    List.of(attachment.id()), Map.of()), request("alice", "tenant-a"), null);
            String runId = ((top.keiskei.superagent.sdk.core.RunHandle) response.getBody()).runId();
            awaitSucceeded(client, runId);

            List<Map<String, Object>> messages = controller.messages(sessionId, request("alice", "tenant-a"));
            assertThat(messages).anySatisfy(message -> {
                assertThat(message.get("role")).isEqualTo("user");
                assertThat((List<?>) message.get("attachments")).hasSize(1);
            });
        });
    }

    @Test
    void protectsArtifactMetadataAndContentByRunOwnership() {
        runner.run(context -> {
            SuperAgentClient client = context.getBean(SuperAgentClient.class);
            SuperAgentController controller = context.getBean(SuperAgentController.class);
            MockHttpServletRequest ownerRequest = request("alice", "tenant-a");
            String sessionId = (String) controller.createSession(ownerRequest, "artifact-session").get("id");
            ResponseEntity<?> response = controller.start(new SuperAgentController.RunRequest("supervisor", sessionId,
                    "Create", Map.of(), "default", "medium", "controlled", "artifact-run", List.of(), Map.of()),
                    ownerRequest, null);
            String runId = ((top.keiskei.superagent.sdk.core.RunHandle) response.getBody()).runId();
            awaitSucceeded(client, runId);
            Run run = client.getRun(runId).orElseThrow();
            ArtifactRef artifact = client.binaries().saveArtifact(run.request().actor().tenantId(), sessionId, runId,
                    "report.txt", "text/plain", "report".getBytes(StandardCharsets.UTF_8));

            assertThat(controller.artifact(artifact.id(), ownerRequest)).isEqualTo(artifact);
            ResponseEntity<byte[]> content = controller.artifactContent(artifact.id(), ownerRequest);
            assertThat(content.getBody()).isEqualTo("report".getBytes(StandardCharsets.UTF_8));
            assertThat(content.getHeaders().getCacheControl()).isEqualTo("no-store, private");
            assertThat(content.getHeaders().getFirst(HttpHeaders.CONTENT_DISPOSITION)).contains("report.txt");
            assertThat(content.getHeaders().getFirst(HttpHeaders.CONTENT_TYPE)).isEqualTo(MediaType.TEXT_PLAIN_VALUE);
            assertThatThrownBy(() -> controller.artifact(artifact.id(), request("bob", "tenant-a")))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.RUN_NOT_FOUND);
            assertThatThrownBy(() -> controller.artifactContent(artifact.id(), request("bob", "tenant-b")))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.RUN_NOT_FOUND);
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void disabledWebFeaturesDoNotLeakThroughEventsOrRestoredMessages() {
        runner.withPropertyValues("super-agent.api.web.features=chat").run(context -> {
            SuperAgentClient client = context.getBean(SuperAgentClient.class);
            top.keiskei.superagent.sdk.core.AgentRuntime runtime = context.getBean(top.keiskei.superagent.sdk.core.AgentRuntime.class);
            SuperAgentController controller = context.getBean(SuperAgentController.class);
            MockHttpServletRequest request = request("alice", "tenant-a");
            Actor actor = context.getBean(ActorResolver.class).resolve(request);
            String sessionId = (String) controller.createSession(request, "feature-session").get("id");
            AttachmentRef attachment = client.binaries().saveAttachment(actor.tenantId(), sessionId,
                    "notes.txt", "text/plain", "notes".getBytes(StandardCharsets.UTF_8));
            RunHandle handle = client.start(TaskRequest.builder().entryAgent("supervisor").sessionId(sessionId)
                    .message("Feature check").authorizationMode("controlled").attachmentIds(List.of(attachment.id()))
                    .actor(actor).build());
            awaitSucceeded(client, handle.runId());
            Run run = client.getRun(handle.runId()).orElseThrow();
            ArtifactRef artifact = client.binaries().saveArtifact(actor.tenantId(), sessionId, run.runId(),
                    "report.txt", "text/plain", "report".getBytes(StandardCharsets.UTF_8));
            runtime.store().appendEvent(run.runId(), "tool.requested", run.runId(),
                    Map.of("toolCallId", "call-1", "tool", "create", "arguments", Map.of()));
            runtime.store().appendEvent(run.runId(), "tool.completed", run.runId(),
                    Map.of("toolCallId", "call-1", "tool", "create", "summary", "done", "output", "ok"));
            runtime.store().appendEvent(run.runId(), "tool.approval.requested", run.runId(),
                    Map.of("approvalId", "approval-1", "tool", "create", "actionHash", "hash"));
            runtime.store().appendEvent(run.runId(), "artifact.created", run.runId(),
                    Map.of("artifactId", artifact.id(), "artifact", Map.of("id", artifact.id(), "name", "report.txt")));

            List<top.keiskei.superagent.sdk.core.AgentEvent> events =
                    (List<top.keiskei.superagent.sdk.core.AgentEvent>) controller.events(run.runId(), 0, false, request);
            assertThat(events).extracting(top.keiskei.superagent.sdk.core.AgentEvent::type)
                    .contains("run.completed")
                    .noneMatch(type -> type.startsWith("tool.") || "artifact.created".equals(type));
            Map<String, Object> restoredRun = controller.run(run.runId(), request);
            assertThat((Map<String, Object>) restoredRun.get("request")).doesNotContainKey("attachmentIds");
            assertThat(controller.messages(sessionId, request))
                    .filteredOn(message -> "user".equals(message.get("role")))
                    .allSatisfy(message -> assertThat((List<?>) message.get("attachments")).isEmpty());
            assertThat(controller.messages(sessionId, request))
                    .filteredOn(message -> "assistant".equals(message.get("role")))
                    .allSatisfy(message -> {
                        assertThat((List<?>) message.get("tools")).isEmpty();
                        assertThat((List<?>) message.get("artifacts")).isEmpty();
                        assertThat(message.get("approval")).isNull();
                        assertThat(message.get("sequence")).isInstanceOf(Number.class);
                        assertThat((Map<String, Object>) message.get("runSettings"))
                                .containsKeys("model", "thinking", "authorizationMode", "context");
                    });
            assertThatThrownBy(() -> controller.artifact(artifact.id(), request))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.UNSUPPORTED_CAPABILITY);
            assertThatThrownBy(() -> controller.decide("approval-1",
                    new SuperAgentController.DecisionRequest("approve", "hash", null), request))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.UNSUPPORTED_CAPABILITY);
        });
    }

    @Test
    void honorsConfiguredUploadLimitsAndAllowsBinaryStoreOverride() {
        runner.withPropertyValues("super-agent.api.web.upload-max-size=1KB")
                .run(context -> {
                    assertThat(context.getBean(BinaryStore.class)).isInstanceOf(InMemoryBinaryStore.class);
                    SuperAgentController controller = context.getBean(SuperAgentController.class);
                    MockHttpServletRequest request = request("alice", "tenant-a");
                    String sessionId = (String) controller.createSession(request, "limit-session").get("id");
                    assertThatThrownBy(() -> controller.upload(sessionId, new MockMultipartFile("file", "large.txt",
                            "text/plain", new byte[2048]), request))
                            .isInstanceOf(SuperAgentException.class)
                            .extracting(error -> ((SuperAgentException) error).getCode())
                            .isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
                });
        BinaryStore custom = new InMemoryBinaryStore();
        runner.withBean(BinaryStore.class, () -> custom).run(context ->
                assertThat(context.getBean(BinaryStore.class)).isSameAs(custom));
    }

    private static MockHttpServletRequest request(String user, String tenant) {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("X-User-Id", user);
        request.addHeader("X-Tenant-Id", tenant);
        request.addHeader(HttpHeaders.ACCEPT, MediaType.APPLICATION_JSON_VALUE);
        return request;
    }

    private static void awaitSucceeded(SuperAgentClient client, String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Run run = client.getRun(runId).orElseThrow();
            if (run.status() == RunStatus.SUCCEEDED) return;
            if (List.of(RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())) {
                throw new AssertionError("Run failed: " + run.error() + " events=" + client.eventsAfter(runId, 0));
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not finish");
    }
}
