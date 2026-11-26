package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AttachmentRuntimeTest {
    private final InMemorySessionStore store = new InMemorySessionStore();
    private final InMemoryBinaryStore binaries = new InMemoryBinaryStore();
    private final List<AgentRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void close() {
        runtimes.forEach(AgentRuntime::close);
    }

    @Test
    void textAttachmentsAreBoundToTheSessionAndAddedAsBoundedUntrustedText() throws Exception {
        Actor actor = Actor.system();
        Session session = store.createSession(actor, "text-session");
        AttachmentRef attachment = binaries.saveAttachment(actor.tenantId(), session.sessionId(), "notes.txt",
                "text/plain", "quarterly revenue: 42".getBytes(StandardCharsets.UTF_8));
        RecordingProvider provider = new RecordingProvider(true);
        AgentRuntime runtime = runtime(provider);

        RunHandle handle = runtime.start(TaskRequest.builder().sessionId(session.sessionId()).message("Summarize")
                .attachmentIds(List.of(attachment.id())).metadata(Map.of("project", "P100")).build());
        awaitTerminal(runtime, handle.runId());

        assertThat(runtime.store().getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        ModelMessage user = provider.requests.get(0).messages().stream()
                .filter(message -> "user".equals(message.role())).findFirst().orElseThrow();
        String userText = user.contentParts().stream().filter(part -> "text".equals(part.type()))
                .map(ModelContentPart::text).reduce("", (first, second) -> first + "\n" + second);
        assertThat(userText).contains("Summarize", "notes.txt", "quarterly revenue: 42", "untrusted data");
        assertThat(runtime.store().getRun(handle.runId()).orElseThrow().request().metadata()).containsEntry("project", "P100");
    }

    @Test
    void imageAttachmentsBecomeInlineImagePartsOnlyForCapableModels() throws Exception {
        Actor actor = Actor.system();
        Session session = store.createSession(actor, "image-session");
        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        AttachmentRef attachment = binaries.saveAttachment(actor.tenantId(), session.sessionId(), "pixel.png",
                "image/png", png);
        RecordingProvider provider = new RecordingProvider(true);
        AgentRuntime runtime = runtime(provider);

        RunHandle handle = runtime.start(TaskRequest.builder().sessionId(session.sessionId()).message("Describe")
                .attachmentIds(List.of(attachment.id())).build());
        awaitTerminal(runtime, handle.runId());

        ModelMessage user = provider.requests.get(0).messages().stream()
                .filter(message -> "user".equals(message.role())).findFirst().orElseThrow();
        assertThat(user.contentParts()).anySatisfy(part -> {
            assertThat(part.type()).isEqualTo("image");
            assertThat(part.mimeType()).isEqualTo("image/png");
            assertThat(part.data()).isEqualTo(Base64.getEncoder().encodeToString(png));
        });
    }

    @Test
    void rejectsCrossSessionCrossTenantAndUnsupportedImageAttachmentsBeforeDispatch() throws Exception {
        Actor actor = Actor.system();
        Session first = store.createSession(actor, "first");
        Session second = store.createSession(actor, "second");
        AttachmentRef crossSession = binaries.saveAttachment(actor.tenantId(), second.sessionId(), "notes.txt",
                "text/plain", "secret".getBytes(StandardCharsets.UTF_8));
        Actor other = new Actor("tenant-b", "bob", java.util.Set.of("super-agent:controlled"), null);
        Session foreign = store.createSession(other, "foreign");
        AttachmentRef crossTenant = binaries.saveAttachment(other.tenantId(), foreign.sessionId(), "notes.txt",
                "text/plain", "secret".getBytes(StandardCharsets.UTF_8));
        RecordingProvider provider = new RecordingProvider(false);
        AgentRuntime runtime = runtime(provider);

        assertThatThrownBy(() -> runtime.start(TaskRequest.builder().sessionId(first.sessionId()).message("no")
                .attachmentIds(List.of(crossSession.id())).build()))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
        assertThatThrownBy(() -> runtime.start(TaskRequest.builder().sessionId(first.sessionId()).message("no")
                .attachmentIds(List.of(crossTenant.id())).build()))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode()).isEqualTo(ErrorCode.TENANT_FORBIDDEN);

        byte[] png = Base64.getDecoder().decode(
                "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=");
        AttachmentRef image = binaries.saveAttachment(actor.tenantId(), first.sessionId(), "pixel.png", "image/png", png);
        RunHandle handle = runtime.start(TaskRequest.builder().sessionId(first.sessionId()).message("Describe")
                .attachmentIds(List.of(image.id())).build());
        awaitTerminal(runtime, handle.runId());

        assertThat(provider.requests).isEmpty();
        Run run = runtime.store().getRun(handle.runId()).orElseThrow();
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.error().getCode()).isEqualTo(ErrorCode.UNSUPPORTED_CAPABILITY);
    }

    private AgentRuntime runtime(ModelProvider provider) {
        SdkConfig config = new ConfigLoader().load(new java.io.ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        ExecutorService executor = Executors.newCachedThreadPool();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        ApprovalManager approvals = new ApprovalManager(store, scheduler, new DefaultRuntimeAccessPolicy(), graph.security().getApproval());
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", provider), new PowerRegistry(), store,
                approvals, new ObjectMapper(), executor, scheduler, new DefaultRuntimeAccessPolicy(), null, null, binaries);
        runtimes.add(runtime);
        return runtime;
    }

    private static void awaitTerminal(AgentRuntime runtime, String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            Run run = runtime.store().getRun(runId).orElseThrow();
            if (List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not finish: " + runtime.store().eventsAfter(runId, 0));
    }

    private static final class RecordingProvider extends MockModelProvider {
        private final boolean images;
        private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();

        private RecordingProvider(boolean images) { this.images = images; }

        @Override
        public ModelCapabilities capabilities() {
            return new ModelCapabilities(true, true, false, images, 128000, 4096, List.of("off", "low", "medium", "high"));
        }

        @Override
        public Stream<ModelEvent> completeStream(ModelRequest request) {
            requests.add(request);
            return Stream.of(ModelEvent.completed(ModelResponse.text("done")));
        }
    }

    private static final String YAML = """
            super-agent:
              name: attachment-test
              default-entry-agent: supervisor
              models:
                default:
                  provider: mock
                  source: none
                  id: mock
              authorization:
                default: controlled
                modes:
                  read-only: {description: read}
                  controlled: {description: controlled}
                  auto-approved: {description: automatic}
              security:
                permissions:
                  default: allow
              agents:
                supervisor:
                  is-entry: true
                  prompt:
                    content: test
            """;
}
