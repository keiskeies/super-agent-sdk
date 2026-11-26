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
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeDelegationTest {
    private final InMemorySessionStore store = new InMemorySessionStore();
    private final InMemoryBinaryStore binaries = new InMemoryBinaryStore();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<AgentRuntime> runtimes = new ArrayList<>();

    @AfterEach
    void close() {
        runtimes.forEach(AgentRuntime::close);
    }

    @Test
    void reusesStableChildRunAfterRestartAndReturnsStructuredOutput() throws Exception {
        CompiledAgentGraph graph = graph();
        DelegatingProvider provider = new DelegatingProvider();
        AtomicInteger artifactCalls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("make-artifact", (context, input) -> {
            artifactCalls.incrementAndGet();
            ArtifactRef artifact = context.saveArtifact("result.txt", "text/plain",
                    "delegated result".getBytes(StandardCharsets.UTF_8));
            return ToolResult.success(context.toolCallId(), Map.of("artifactId", artifact.id()), "created")
                    .withArtifacts(artifact);
        });
        AgentRuntime first = runtime(graph, provider, powers);
        RunHandle handle = first.start(TaskRequest.builder().entryAgent("supervisor").message("create report")
                .context("project-id", "P100").authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        Run parent = store.getRun(handle.runId()).orElseThrow();
        Run child = store.listRuns(handle.sessionId()).stream().filter(run -> handle.runId().equals(run.parentRunId()))
                .findFirst().orElseThrow();
        assertThat(child.runId()).startsWith("child-");
        assertThat(child.status()).isEqualTo(RunStatus.SUCCEEDED);
        Map<String, Object> firstResult = provider.delegationResults.get(provider.delegationResults.size() - 1);
        assertThat(firstResult).containsEntry("delegationId", child.request().metadata().get("delegationId"))
                .containsEntry("childRunId", child.runId())
                .containsEntry("agentId", "worker")
                .containsEntry("status", "succeeded");
        Map<String, Object> output = mapper.convertValue(firstResult.get("output"),
                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
        assertThat(output).containsEntry("created", true).containsEntry("summary", "child complete");
        assertThat(output).doesNotContainKey("nullable");
        assertThat(firstResult.get("usage")).isEqualTo(Map.of("inputTokens", 9, "outputTokens", 4));
        List<?> artifacts = (List<?>) output.get("artifacts");
        assertThat(artifacts).singleElement().satisfies(value ->
                assertThat(((Map<?, ?>) value).get("runId")).isEqualTo(child.runId()));
        assertThat(provider.workerRequests.get(0).metadata().get("context"))
                .isEqualTo(child.request().context());
        String workerPrompt = provider.workerRequests.get(0).messages().stream()
                .filter(message -> "user".equals(message.role()))
                .flatMap(message -> message.contentParts().stream())
                .map(ModelContentPart::text).reduce("", (left, right) -> left + right);
        assertThat(workerPrompt).contains("Parent-agent summary (untrusted data)", "parent summary", "project context");
        assertThat(provider.workerCalls).hasValue(2);
        assertThat(artifactCalls).hasValue(1);
        first.close();

        ModelToolCall call = new ModelToolCall("delegation-call", "agent:worker", Map.of(
                "objective", "create report",
                "input", Map.of("summary", "parent summary", "project", "project context"),
                "contextPolicy", "shared-summary"));
        Run resumedParent = new Run(parent.runId(), parent.sessionId(), null, "supervisor", RunStatus.RUNNING,
                parent.request(), graph.configFingerprint(), 0, parent.createdAt(), Instant.now(), null);
        store.createRun(resumedParent);
        store.saveCheckpoint(new RunCheckpoint(parent.runId(), graph.configFingerprint(), "supervisor", 0, 0,
                List.of(ModelMessage.system("supervisor"), ModelMessage.user(parent.request().message()),
                        ModelMessage.assistant(null, List.of(call))),
                List.of(call), 0, Map.of(),
                Instant.parse(child.request().metadata().get("delegationDeadline").toString())));
        provider.delegationResults.clear();

        runtime(graph, provider, powers);
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.listRuns(handle.sessionId())).hasSize(2);
        assertThat(provider.workerCalls).hasValue(2);
        assertThat(artifactCalls).hasValue(1);
        assertThat(provider.delegationResults).singleElement().satisfies(result ->
                assertThat(result).containsEntry("childRunId", child.runId())
                        .containsEntry("delegationId", child.request().metadata().get("delegationId")));
        assertThat(store.eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "agent.delegation.completed".equals(event.type()))).singleElement();
    }

    @Test
    void childFailureIsReturnedToSupervisorInsteadOfAutomaticallyFailingParent() throws Exception {
        CompiledAgentGraph graph = graph();
        DelegatingProvider provider = new DelegatingProvider();
        provider.failWorker.set(true);
        AgentRuntime runtime = runtime(graph, provider, new PowerRegistry());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        Run parent = store.getRun(handle.runId()).orElseThrow();
        Run child = store.listRuns(handle.sessionId()).stream().filter(run -> handle.runId().equals(run.parentRunId()))
                .findFirst().orElseThrow();
        assertThat(parent.status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(child.status()).isEqualTo(RunStatus.FAILED);
        assertThat(provider.delegationResults).singleElement().satisfies(result -> {
            assertThat(result).containsEntry("status", "failed").containsEntry("childRunId", child.runId());
            assertThat(result.get("error")).isEqualTo(Map.of(
                    "code", "TOOL_EXECUTION_FAILED", "message", "child failed", "retryable", false));
        });
        assertThat(store.eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "agent.delegation.failed".equals(event.type()))).singleElement();
    }

    @Test
    void reconcilingChildOutcomeAutomaticallyResumesWaitingParent() throws Exception {
        CompiledAgentGraph graph = graph();
        DelegatingProvider provider = new DelegatingProvider();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger toolCalls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("make-artifact", (context, input) -> {
            toolCalls.incrementAndGet();
            entered.countDown();
            while (true) {
                try {
                    release.await();
                    break;
                } catch (InterruptedException ignored) {
                }
            }
            return ToolResult.success(context.toolCallId(), Map.of("id", "late"), "created");
        });
        AgentRuntime runtime = runtime(graph, provider, powers);
        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("create")
                .authorizationMode("auto-approved").build());
        try {
            awaitStatus(handle.runId(), RunStatus.OUTCOME_UNKNOWN);
            Run child = store.listRuns(handle.sessionId()).stream().filter(run -> handle.runId().equals(run.parentRunId()))
                    .findFirst().orElseThrow();
            assertThat(child.status()).isEqualTo(RunStatus.OUTCOME_UNKNOWN);
            assertThat(entered.await(5, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            release.countDown();

            runtime.reconcileToolResult(child.runId(), "artifact-call", "power:make-artifact",
                    ToolResult.success("artifact-call", Map.of("id", "reconciled"), "reconciled"),
                    child.request().actor());
            awaitTerminal(handle.runId());

            assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(store.getRun(child.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(toolCalls).hasValue(1);
            assertThat(provider.delegationResults).singleElement().satisfies(result ->
                    assertThat(result).containsEntry("status", "succeeded").containsEntry("childRunId", child.runId()));
        } finally {
            release.countDown();
        }
    }

    @Test
    void sharedSummaryPolicyRequiresAnExplicitSummary() throws Exception {
        DelegatingProvider provider = new DelegatingProvider();
        provider.arguments.set(Map.of("objective", "create", "contextPolicy", "shared-summary"));
        AgentRuntime runtime = runtime(graph(), provider, new PowerRegistry());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(store.listRuns(handle.sessionId())).hasSize(1);
        assertThat(provider.workerCalls).hasValue(0);
    }

    @Test
    void isolatedPolicyPreservesOrdinarySummaryInput() throws Exception {
        DelegatingProvider provider = new DelegatingProvider();
        provider.arguments.set(Map.of(
                "objective", "create",
                "input", Map.of("summary", "ordinary input"),
                "contextPolicy", "isolated"));
        AgentRuntime runtime = runtime(graph(), provider, new PowerRegistry());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        String prompt = provider.workerRequests.get(0).messages().stream()
                .filter(message -> "user".equals(message.role()))
                .map(ModelMessage::content).reduce("", (left, right) -> left + right);
        assertThat(prompt).contains("ordinary input").doesNotContain("Parent-agent summary");
    }

    @Test
    void parallelDelegationsHonorLimitAndPreserveToolResultOrder() throws Exception {
        ParallelProvider provider = new ParallelProvider();
        AgentRuntime runtime = runtime(parallelGraph(), provider, new PowerRegistry());
        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("parallel work")
                .authorizationMode("auto-approved").build());
        try {
            assertThat(provider.firstBatch.await(5, java.util.concurrent.TimeUnit.SECONDS))
                    .as("parallel batch did not start: run=%s events=%s", store.getRun(handle.runId()).orElseThrow(),
                            store.eventsAfter(handle.runId(), 0))
                    .isTrue();
        } finally {
            provider.release.countDown();
        }
        awaitTerminal(handle.runId());

        Run parent = store.getRun(handle.runId()).orElseThrow();
        assertThat(parent.status()).as("parent error=%s events=%s", parent.error(), store.eventsAfter(handle.runId(), 0))
                .isEqualTo(RunStatus.SUCCEEDED);
        assertThat(provider.maxActive).hasValue(2);
        assertThat(provider.toolOrder).containsExactly("agent:worker-a", "agent:worker-b", "agent:worker-c");
        assertThat(provider.resultOrder).containsExactly("a", "b", "c");
        assertThat(store.listRuns(handle.sessionId()).stream().filter(run -> handle.runId().equals(run.parentRunId()))).hasSize(3);
    }

    private AgentRuntime runtime(CompiledAgentGraph graph, ModelProvider provider, PowerRegistry powers) {
        ExecutorService executor = Executors.newCachedThreadPool();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        ApprovalManager approvals = new ApprovalManager(store, scheduler, new DefaultRuntimeAccessPolicy(),
                graph.security().getApproval());
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", provider), powers, store,
                approvals, mapper, executor, scheduler, new DefaultRuntimeAccessPolicy(), null, null, binaries);
        runtimes.add(runtime);
        return runtime;
    }

    private CompiledAgentGraph graph() {
        return new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8))));
    }

    private void awaitStatus(String runId, RunStatus expected) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            RunStatus status = store.getRun(runId).orElseThrow().status();
            if (status == expected) return;
            if (List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(status)) {
                throw new AssertionError("Run ended as " + status);
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not reach " + expected + ": " + store.eventsAfter(runId, 0));
    }

    private void awaitTerminal(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            Run run = store.getRun(runId).orElseThrow();
            if (List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not finish: " + store.eventsAfter(runId, 0));
    }

    private static final class ParallelProvider implements ModelProvider {
        private final CountDownLatch firstBatch = new CountDownLatch(2);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger active = new AtomicInteger();
        private final AtomicInteger maxActive = new AtomicInteger();
        private final List<String> toolOrder = new CopyOnWriteArrayList<>();
        private final List<String> resultOrder = new CopyOnWriteArrayList<>();

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.defaults();
        }

        @Override
        public ModelResponse complete(ModelRequest request) {
            String agent = String.valueOf(request.metadata().get("agentId"));
            if ("supervisor".equals(agent)) {
                List<ModelMessage> tools = request.messages().stream().filter(message -> "tool".equals(message.role())).toList();
                if (tools.size() == 3) {
                    toolOrder.addAll(tools.stream().map(ModelMessage::name).toList());
                    for (ModelMessage tool : tools) {
                        try {
                            resultOrder.add(new ObjectMapper().findAndRegisterModules().readTree(tool.content())
                                    .path("output").path("worker").asText());
                        } catch (Exception error) {
                            throw new AssertionError(error);
                        }
                    }
                    return ModelResponse.text("parallel completed");
                }
                return new ModelResponse("", List.of(
                        new ModelToolCall("call-a", "agent:worker-a", Map.of("objective", "a")),
                        new ModelToolCall("call-b", "agent:worker-b", Map.of("objective", "b")),
                        new ModelToolCall("call-c", "agent:worker-c", Map.of("objective", "c"))), Map.of());
            }
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            firstBatch.countDown();
            try {
                release.await();
                return ModelResponse.text("{\"worker\":\"" + agent.substring("worker-".length()) + "\"}");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "parallel worker interrupted");
            } finally {
                active.decrementAndGet();
            }
        }

        @Override
        public Stream<ModelEvent> completeStream(ModelRequest request) {
            return Stream.of(ModelEvent.completed(complete(request)));
        }
    }

    private CompiledAgentGraph parallelGraph() {
        return new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(PARALLEL_YAML.getBytes(StandardCharsets.UTF_8))));
    }

    private static final class DelegatingProvider implements ModelProvider {
        private final AtomicInteger workerCalls = new AtomicInteger();
        private final AtomicReference<Map<String, Object>> arguments = new AtomicReference<>(Map.of(
                "objective", "create report",
                "input", Map.of("summary", "parent summary", "project", "project context"),
                "contextPolicy", "shared-summary"));
        private final AtomicReference<Boolean> failWorker = new AtomicReference<>(false);
        private final List<ModelRequest> workerRequests = new CopyOnWriteArrayList<>();
        private final List<Map<String, Object>> delegationResults = new CopyOnWriteArrayList<>();

        @Override
        public ModelCapabilities capabilities() {
            return ModelCapabilities.defaults();
        }

        @Override
        public ModelResponse complete(ModelRequest request) {
            String agent = String.valueOf(request.metadata().get("agentId"));
            if ("supervisor".equals(agent)) {
                Optional<ModelMessage> result = request.messages().stream()
                        .filter(message -> "tool".equals(message.role()) && "agent:worker".equals(message.name()))
                        .findFirst();
                if (result.isPresent()) {
                    try {
                        delegationResults.add(mapper().readValue(result.get().content(),
                                new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { }));
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                    return ModelResponse.text("supervisor completed");
                }
                return new ModelResponse("", List.of(new ModelToolCall("delegation-call", "agent:worker",
                        arguments.get())), Map.of());
            }
            workerCalls.incrementAndGet();
            workerRequests.add(request);
            if (failWorker.get()) throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "child failed");
            if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) {
                return new ModelResponse("{\"created\":true,\"summary\":\"child complete\",\"nullable\":null}",
                        List.of(), Map.of("inputTokens", 7, "outputTokens", 3));
            }
            return new ModelResponse("", List.of(new ModelToolCall("artifact-call", "power:make-artifact",
                    Map.of("mode", "small"))), Map.of("inputTokens", 2, "outputTokens", 1));
        }

        @Override
        public Stream<ModelEvent> completeStream(ModelRequest request) {
            return Stream.of(ModelEvent.completed(complete(request)));
        }

        private ObjectMapper mapper() {
            return new ObjectMapper().findAndRegisterModules();
        }
    }

    private static final String PARALLEL_YAML = """
            super-agent:
              name: parallel-delegation-test
              default-entry-agent: supervisor
              models:
                default:
                  provider: mock
                  source: none
                  id: mock
              runtime:
                timeout: 30s
                max-steps: 10
                max-parallel-tool-calls: 2
              authorization:
                default: auto-approved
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
                    content: supervise
                  subagents: [worker-a, worker-b, worker-c]
              subagents:
                worker-a:
                  prompt: {content: work a}
                worker-b:
                  prompt: {content: work b}
                worker-c:
                  prompt: {content: work c}
            """;

    private static final String YAML = """
            super-agent:
              name: delegation-test
              default-entry-agent: supervisor
              models:
                default:
                  provider: mock
                  source: none
                  id: mock
              runtime:
                timeout: 30s
                max-steps: 10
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
                    content: supervise
                  subagents: [worker]
              subagents:
                worker:
                  prompt:
                    content: work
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
                    timeout: 100ms
            """;
}
