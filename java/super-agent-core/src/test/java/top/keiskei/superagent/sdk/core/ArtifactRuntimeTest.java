package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class ArtifactRuntimeTest {
    private final InMemorySessionStore store = new InMemorySessionStore();
    private final InMemoryBinaryStore binaries = new InMemoryBinaryStore();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<AgentRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void close() {
        runtimes.forEach(AgentRuntime::close);
    }

    @Test
    void toolsCreateArtifactsOnlyForTheirOwnRunAndEmitOneEvent() throws Exception {
        RecordingProvider provider = new RecordingProvider();
        AtomicReference<ArtifactRef> created = new AtomicReference<>();
        AtomicReference<ToolCallContext> receivedContext = new AtomicReference<>();
        PowerRegistry powers = new PowerRegistry().register("make-artifact", (context, input) -> {
            receivedContext.set(context);
            ArtifactRef artifact = context.saveArtifact("report.txt", "text/plain",
                    "artifact body".getBytes(StandardCharsets.UTF_8));
            created.set(artifact);
            return ToolResult.success(context.toolCallId(), Map.of("artifactId", artifact.id()), "created")
                    .withArtifacts(artifact);
        });
        AgentRuntime runtime = runtime(provider, powers);

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("worker").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(runtime, handle.runId());

        Run run = store.getRun(handle.runId()).orElseThrow();
        ArtifactRef artifact = created.get();
        assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(receivedContext.get().runId()).isEqualTo(handle.runId());
        assertThat(receivedContext.get().sessionId()).isEqualTo(handle.sessionId());
        assertThat(artifact.tenantId()).isEqualTo(run.request().actor().tenantId());
        assertThat(artifact.sessionId()).isEqualTo(handle.sessionId());
        assertThat(artifact.runId()).isEqualTo(handle.runId());
        assertThat(binaries.artifacts(handle.runId())).containsExactly(artifact);
        assertThat(binaries.artifactContent(artifact.id())).isEqualTo("artifact body".getBytes(StandardCharsets.UTF_8));
        assertThat(store.eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "artifact.created".equals(event.type())).toList())
                .singleElement().satisfies(event -> assertThat(event.payload()).containsEntry("artifactId", artifact.id()));
        assertThat(store.listToolExecutions(handle.runId()).get(0).resultJson()).contains(artifact.id());
    }

    @Test
    void rejectsCrossRunAndForgedArtifactReferences() throws Exception {
        RecordingProvider provider = new RecordingProvider();
        PowerRegistry powers = new PowerRegistry().register("make-artifact", (context, input) -> {
            if ("cross-run".equals(input.get("mode"))) {
                ArtifactRef foreign = context.binaryStore().saveArtifact(context.actor().tenantId(),
                        context.sessionId(), "another-run", "report.txt", "text/plain",
                        "foreign".getBytes(StandardCharsets.UTF_8));
                return ToolResult.success(context.toolCallId(), Map.of(), "created").withArtifacts(foreign);
            }
            ArtifactRef artifact = context.saveArtifact("report.txt", "text/plain",
                    "owned".getBytes(StandardCharsets.UTF_8));
            ArtifactRef forged = new ArtifactRef(artifact.id(), "another-tenant", artifact.sessionId(),
                    artifact.runId(), artifact.name(), artifact.mimeType(), artifact.size(), artifact.sha256(),
                    artifact.createdAt(), artifact.expiresAt());
            return ToolResult.success(context.toolCallId(), Map.of(), "created").withArtifacts(forged);
        });
        AgentRuntime runtime = runtime(provider, powers);

        for (String mode : List.of("cross-run", "forged")) {
            RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("worker").message(mode)
                    .authorizationMode("auto-approved").build());
            awaitTerminal(runtime, handle.runId());
            Run run = store.getRun(handle.runId()).orElseThrow();
            assertThat(run.status()).isEqualTo(RunStatus.FAILED);
            assertThat(run.error().getCode()).isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
            assertThat(store.eventsAfter(handle.runId(), 0).stream()
                    .filter(event -> "artifact.created".equals(event.type()))).isEmpty();
        }
    }

    @Test
    void largeToolOutputIsStoredAsAnArtifactAndBoundedBeforeReturningToTheModel() throws Exception {
        RecordingProvider provider = new RecordingProvider();
        String largeOutput = "x".repeat(70 * 1024);
        PowerRegistry powers = new PowerRegistry().register("make-artifact", (context, input) ->
                ToolResult.success(context.toolCallId(), Map.of("payload", largeOutput), "large result"));
        AgentRuntime runtime = runtime(provider, powers);

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("worker").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(runtime, handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        List<ArtifactRef> artifacts = binaries.artifacts(handle.runId());
        assertThat(artifacts).hasSize(1);
        assertThat(binaries.artifactContent(artifacts.get(0).id())).isEqualTo(
                mapper.writeValueAsBytes(Map.of("payload", largeOutput)));
        ModelMessage toolMessage = provider.requests.get(1).messages().stream()
                .filter(message -> "tool".equals(message.role())).findFirst().orElseThrow();
        Map<String, Object> output = mapper.readValue(toolMessage.content(),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        assertThat(output).containsEntry("artifactId", artifacts.get(0).id())
                .containsEntry("truncated", true)
                .containsEntry("summary", "large result");
        assertThat(toolMessage.content().getBytes(StandardCharsets.UTF_8).length).isLessThan(1024);
        assertThat(store.eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "artifact.created".equals(event.type()))).hasSize(1);
    }

    @Test
    void checkpointRecoveryRestoresTheResultWithoutRedispatchOrDuplicateArtifactEvents() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        Actor actor = Actor.system();
        Session session = store.createSession(actor, "artifact-recovery-session");
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("worker")
                .message("create").authorizationMode("auto-approved").build();
        ModelToolCall call = new ModelToolCall("artifact-call", "power:make-artifact", Map.of("mode", "small"));
        Run run = new Run("artifact-recovery-run", session.sessionId(), null, "worker", RunStatus.RUNNING,
                request, graph.configFingerprint(), 0, Instant.now(), Instant.now(), null);
        store.createRun(run);
        ArtifactRef artifact = binaries.saveArtifact(actor.tenantId(), session.sessionId(), run.runId(),
                "report.txt", "text/plain", "recovered".getBytes(StandardCharsets.UTF_8));
        store.saveCheckpoint(new RunCheckpoint(run.runId(), graph.configFingerprint(), "worker", 0, 0,
                List.of(ModelMessage.system("worker"), ModelMessage.user(request.message())), List.of(call), 0,
                Map.of(), Instant.now().plusSeconds(30)));
        String resultJson = mapper.writeValueAsString(Map.of("ok", true, "data", Map.of("artifactId", artifact.id()),
                "summary", "created", "artifacts", List.of(artifact), "usage", Map.of()));
        store.saveToolExecution(new ToolExecution(call.id(), run.runId(), "power:make-artifact", call.name(),
                call.arguments(), run.runId() + ":" + call.id(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED, resultJson, Instant.now(), Instant.now()));
        store.appendEvent(run.runId(), "artifact.created", run.runId(), Map.of("artifactId", artifact.id()));
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("make-artifact", (context, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(context.toolCallId(), Map.of(), "duplicate");
        });
        AgentRuntime runtime = runtime(new RecordingProvider(), powers);

        awaitTerminal(runtime, run.runId());

        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls).hasValue(0);
        assertThat(store.eventsAfter(run.runId(), 0).stream()
                .filter(event -> "artifact.created".equals(event.type()))).hasSize(1);
    }

    @Test
    void malformedArtifactCollectionsFailWithoutEmittingArtifactEvents() throws Exception {
        RecordingProvider provider = new RecordingProvider();
        PowerRegistry powers = new PowerRegistry().register("make-artifact", (context, input) ->
                ToolResult.success(context.toolCallId(), Map.of(), "invalid").withArtifacts(List.of("not-a-reference")));
        AgentRuntime runtime = runtime(provider, powers);

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("worker").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(runtime, handle.runId());

        Run failed = store.getRun(handle.runId()).orElseThrow();
        SuperAgentException error = failed.error();
        assertThat(error).isNotNull();
        assertThat(failed.status()).isEqualTo(RunStatus.FAILED);
        assertThat(error.getCode()).isEqualTo(ErrorCode.TOOL_EXECUTION_FAILED);
        assertThat(store.eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "artifact.created".equals(event.type()))).isEmpty();
    }

    private AgentRuntime runtime(ModelProvider provider, PowerRegistry powers) {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        ExecutorService executor = Executors.newCachedThreadPool();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        ApprovalManager approvals = new ApprovalManager(store, scheduler, new DefaultRuntimeAccessPolicy(),
                graph.security().getApproval());
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", provider), powers, store,
                approvals, mapper, executor, scheduler, new DefaultRuntimeAccessPolicy(), null, null, binaries);
        runtimes.add(runtime);
        return runtime;
    }

    private static SdkConfig config() {
        return new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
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
        private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public ModelResponse complete(ModelRequest request) {
            requests.add(request);
            if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) {
                return ModelResponse.text("done");
            }
            String mode = request.messages().stream().filter(message -> "user".equals(message.role()))
                    .map(ModelMessage::content).findFirst().orElse("small");
            return new ModelResponse("", List.of(new ModelToolCall("artifact-call", "power:make-artifact",
                    Map.of("mode", mode))), Map.of());
        }
    }

    private static final String YAML = """
            super-agent:
              name: artifact-test
              default-entry-agent: worker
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
                worker:
                  is-entry: true
                  prompt:
                    content: test
                  powers: [make-artifact]
              powers:
                make-artifact:
                  description: create an artifact
                  input-schema:
                    type: object
                    required: [mode]
                    properties:
                      mode: {type: string}
                  handler: {type: bean, bean: artifacts}
                  policy:
                    side-effect: write
                    idempotent: true
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
            """;
}
