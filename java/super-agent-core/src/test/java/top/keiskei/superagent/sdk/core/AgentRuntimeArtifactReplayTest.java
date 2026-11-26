package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeArtifactReplayTest {
    private static final String YAML = """
            super-agent:
              name: artifact-replay-runtime-test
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
                  auto-approved: {description: auto}
              security:
                permissions:
                  default: allow
              agents:
                worker:
                  description: worker
                  is-entry: true
                  prompt:
                    content: work
                  powers: [write]
              powers:
                write:
                  description: write
                  input-schema:
                    type: object
                    required: [project-id]
                    properties:
                      project-id: {type: string}
                  handler: {type: bean, bean: write}
                  policy:
                    side-effect: write
                    idempotent: true
                    idempotency-scope: [project-id]
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 5s
            """;

    @Test
    void clonesArtifactsAndRewritesReferencesWhenBusinessResultReplaysAcrossSessions() throws Exception {
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        SessionStore store = new InMemorySessionStore();
        BinaryStore binaries = new InMemoryBinaryStore();
        CompiledAgentGraph graph = new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8))));
        AtomicInteger toolCalls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            toolCalls.incrementAndGet();
            ArtifactRef artifact = context.saveArtifact("result.txt", "text/plain",
                    "created-once".getBytes(StandardCharsets.UTF_8));
            return ToolResult.success(context.toolCallId(), Map.of(
                            "artifactId", artifact.id(), "nested", Map.of("artifact", artifact)), "written")
                    .withArtifacts(List.of(artifact));
        });
        ApprovalManager approvals = new ApprovalManager(store);
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", provider()), powers, store,
                approvals, mapper, Executors.newCachedThreadPool(), Executors.newSingleThreadScheduledExecutor(),
                approvals.accessPolicy(), null, null, binaries);
        Actor actor = new Actor("tenant-a", "alice",
                Set.of("super-agent:agent:worker", "super-agent:auto-approved"), null);
        try {
            RunHandle first = runtime.start(TaskRequest.builder().entryAgent("worker").message("write")
                    .authorizationMode("auto-approved").actor(actor).build());
            awaitStatus(store, first.runId(), RunStatus.SUCCEEDED);
            ToolExecution original = store.getToolExecution(first.runId(), "write-call").orElseThrow();
            List<ArtifactRef> originalArtifacts = binaries.artifacts(first.runId());
            assertThat(originalArtifacts).hasSize(1);
            assertThat(toolCalls).hasValue(1);

            RunHandle second = runtime.start(TaskRequest.builder().entryAgent("worker").message("write")
                    .authorizationMode("auto-approved").actor(actor).build());
            awaitStatus(store, second.runId(), RunStatus.SUCCEEDED);
            ToolExecution replay = store.getToolExecution(second.runId(), "write-call").orElseThrow();
            List<ArtifactRef> replayArtifacts = binaries.artifacts(second.runId());

            assertThat(second.sessionId()).isNotEqualTo(first.sessionId());
            assertThat(toolCalls).hasValue(1);
            assertThat(replayArtifacts).hasSize(1);
            ArtifactRef cloned = replayArtifacts.get(0);
            assertThat(cloned.id()).isNotEqualTo(originalArtifacts.get(0).id());
            assertThat(cloned.sessionId()).isEqualTo(second.sessionId());
            assertThat(cloned.runId()).isEqualTo(second.runId());
            assertThat(cloned.sha256()).isEqualTo(originalArtifacts.get(0).sha256());
            assertThat(binaries.artifactContent(cloned.id())).isEqualTo("created-once".getBytes(StandardCharsets.UTF_8));
            assertThat(replay.resultJson()).contains(cloned.id(), "\"runId\":\"" + second.runId() + "\"")
                    .doesNotContain(originalArtifacts.get(0).id());
            assertThat(store.eventsAfter(second.runId(), 0).stream()
                    .filter(event -> "artifact.created".equals(event.type()))
                    .map(event -> event.payload().get("artifactId"))).containsExactly(cloned.id());
        } finally {
            runtime.close();
        }
    }

    private static ModelProvider provider() {
        return new ModelProvider() {
            @Override
            public ModelCapabilities capabilities() {
                return new ModelCapabilities(true, false, false, false, 128000, 4096, List.of("off"));
            }

            @Override
            public ModelResponse complete(ModelRequest request) {
                if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) {
                    return ModelResponse.text("done");
                }
                return new ModelResponse("", List.of(new ModelToolCall("write-call", "power:write",
                        Map.of("project-id", "P100"))), Map.of());
            }

            @Override
            public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                throw new UnsupportedOperationException("Non-streaming test provider");
            }
        };
    }

    private static void awaitStatus(SessionStore store, String runId, RunStatus expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            RunStatus status = store.getRun(runId).orElseThrow().status();
            if (status == expected) return;
            if (status == RunStatus.FAILED || status == RunStatus.CANCELLED
                    || status == RunStatus.TIMED_OUT || status == RunStatus.OUTCOME_UNKNOWN) {
                throw new AssertionError("Run ended as " + status + ": "
                        + store.getRun(runId).orElseThrow().error());
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not reach " + expected + ": " + runId);
    }
}
