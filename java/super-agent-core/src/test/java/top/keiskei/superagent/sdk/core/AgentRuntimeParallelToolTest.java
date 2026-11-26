package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeParallelToolTest {
    private final InMemorySessionStore store = new InMemorySessionStore();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private final List<AgentRuntime> runtimes = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();

    @AfterEach
    void close() {
        runtimes.forEach(AgentRuntime::close);
        executors.forEach(ExecutorService::shutdownNow);
    }

    @Test
    void independentPowersRunConcurrentlyWhileSameResourceWritesRemainSerialized() throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger active = new AtomicInteger();
        AtomicInteger maxActive = new AtomicInteger();
        Map<String, AtomicInteger> resourceActive = new ConcurrentHashMap<>();
        Map<String, AtomicInteger> resourceMax = new ConcurrentHashMap<>();
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            String resource = String.valueOf(input.get("resource-id"));
            int current = active.incrementAndGet();
            maxActive.accumulateAndGet(current, Math::max);
            int perResource = resourceActive.computeIfAbsent(resource, key -> new AtomicInteger()).incrementAndGet();
            resourceMax.computeIfAbsent(resource, key -> new AtomicInteger()).accumulateAndGet(perResource, Math::max);
            started.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "release timeout");
                return ToolResult.success(context.toolCallId(), Map.of("resource-id", resource), "written");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "interrupted");
            } finally {
                active.decrementAndGet();
                resourceActive.get(resource).decrementAndGet();
            }
        });
        DirectProvider provider = new DirectProvider();
        AgentRuntime runtime = runtime(provider, powers);
        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("write")
                .authorizationMode("auto-approved").build());
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            release.countDown();
        }
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(maxActive).hasValue(2);
        assertThat(resourceMax.get("A")).hasValue(1);
        assertThat(resourceMax.get("B")).hasValue(1);
        assertThat(provider.resultOrder).containsExactly("A", "B", "A", "B");
    }

    @Test
    void unknownParallelOutcomeTakesPrecedenceOverOrdinaryFailure() throws Exception {
        CountDownLatch started = new CountDownLatch(2);
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            started.countDown();
            if ("A".equals(input.get("resource-id"))) {
                throw new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "unknown write");
            }
            throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "ordinary failure");
        });
        AgentRuntime runtime = runtime(new DirectProvider(), powers);
        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("write")
                .authorizationMode("auto-approved").build());
        assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
        awaitStatus(handle.runId(), RunStatus.OUTCOME_UNKNOWN);

        assertThat(store.getRun(handle.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.TOOL_OUTCOME_UNKNOWN);
        assertThat(store.getCheckpoint(handle.runId())).isPresent();
    }

    @Test
    void resourceWritesSerializeAcrossRuntimeInstances() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger entries = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            entries.incrementAndGet();
            started.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "release timeout");
                return ToolResult.success(context.toolCallId(), Map.of("resource-id", input.get("resource-id")), "written");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "interrupted");
            }
        });
        AgentRuntime first = runtime(new DirectProvider(1), powers);
        AgentRuntime second = runtime(new DirectProvider(1), powers);
        RunHandle firstRun = first.start(TaskRequest.builder().entryAgent("supervisor").message("write")
                .authorizationMode("auto-approved").build());
        RunHandle secondRun = null;
        try {
            assertThat(started.await(5, TimeUnit.SECONDS)).isTrue();
            secondRun = second.start(TaskRequest.builder().entryAgent("supervisor").message("write")
                    .authorizationMode("auto-approved").build());
            long deadline = System.currentTimeMillis() + 5_000;
            while (store.getRun(secondRun.runId()).orElseThrow().status() != RunStatus.DISPATCHING
                    && System.currentTimeMillis() < deadline) {
                Thread.sleep(20);
            }
            assertThat(store.getRun(secondRun.runId()).orElseThrow().status()).isEqualTo(RunStatus.DISPATCHING);
            assertThat(entries).hasValue(1);
        } finally {
            release.countDown();
        }
        awaitTerminal(firstRun.runId());
        awaitTerminal(secondRun.runId());
        assertThat(entries).hasValue(2);
        assertThat(store.getRun(firstRun.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.getRun(secondRun.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void preDispatchResourceConflictPersistsAKnownFailure() throws Exception {
        ResourceWriteLock held = store.tryAcquireResourceWrite("system", "resource", "A", "another-run",
                Duration.ofSeconds(5)).orElseThrow();
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(context.toolCallId(), Map.of(), "written");
        });
        AgentRuntime runtime = runtime(new DirectProvider(1), powers,
                YAML.replace("timeout: 10s", "timeout: 250ms"));
        try {
            RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("write")
                    .authorizationMode("auto-approved").build());
            awaitTerminal(handle.runId());
            assertThat(store.listToolExecutions(handle.runId())).hasSize(1);
            ToolExecution execution = store.listToolExecutions(handle.runId()).get(0);
            assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
            assertThat(execution.dispatchPhase()).isEqualTo(ToolExecution.DispatchPhase.RESULT_PERSISTED);
            assertThat(execution.status()).isEqualTo(ToolExecution.ExecutionStatus.FAILED);
            assertThat(execution.resultJson()).contains("TOOL_EXECUTION_FAILED", "Timed out waiting for resource write ownership");
            assertThat(store.eventsAfter(handle.runId(), 0)).noneMatch(event -> "tool.started".equals(event.type()));
            assertThat(calls).hasValue(0);
        } finally {
            store.releaseResourceWrite(held);
        }
    }

    @Test
    void lostResourceOwnershipAfterDispatchBecomesUnknown() throws Exception {
        AtomicLong fencingToken = new AtomicLong();
        PowerRegistry powers = new PowerRegistry().register("write", (context, input) -> {
            fencingToken.set(context.resourceFencingToken());
            store.releaseResourceWrite(new ResourceWriteLock(context.actor().tenantId(), "resource", "A",
                    context.runId() + ":" + context.toolCallId(), context.resourceFencingToken(), Instant.now().plusSeconds(30)));
            return ToolResult.success(context.toolCallId(), Map.of("resource-id", "A"), "written");
        });
        AgentRuntime runtime = runtime(new DirectProvider(1), powers);
        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("write")
                .authorizationMode("auto-approved").build());
        awaitStatus(handle.runId(), RunStatus.OUTCOME_UNKNOWN);

        assertThat(store.listToolExecutions(handle.runId())).hasSize(1);
        ToolExecution execution = store.listToolExecutions(handle.runId()).get(0);
        assertThat(fencingToken).hasValueGreaterThan(0);
        assertThat(execution.dispatchPhase()).isEqualTo(ToolExecution.DispatchPhase.DISPATCH_STARTED);
        assertThat(execution.status()).isEqualTo(ToolExecution.ExecutionStatus.UNKNOWN);
        assertThat(store.eventsAfter(handle.runId(), 0)).noneMatch(event -> "tool.completed".equals(event.type()));
    }

    private AgentRuntime runtime(ModelProvider provider, PowerRegistry powers) {
        return runtime(provider, powers, YAML);
    }

    private AgentRuntime runtime(ModelProvider provider, PowerRegistry powers, String yaml) {
        CompiledAgentGraph graph = new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(yaml.getBytes(StandardCharsets.UTF_8))));
        ExecutorService executor = Executors.newCachedThreadPool();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        executors.add(executor);
        ApprovalManager approvals = new ApprovalManager(store, scheduler, new DefaultRuntimeAccessPolicy(),
                graph.security().getApproval());
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", provider), powers, store, approvals,
                mapper, executor, scheduler, new DefaultRuntimeAccessPolicy(), null, null, new InMemoryBinaryStore());
        runtimes.add(runtime);
        return runtime;
    }

    private void awaitStatus(String runId, RunStatus expected) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            RunStatus status = store.getRun(runId).orElseThrow().status();
            if (status == expected) return;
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

    private static final class DirectProvider implements ModelProvider {
        private final List<String> resultOrder = new CopyOnWriteArrayList<>();
        private final int expectedTools;

        private DirectProvider() { this(4); }
        private DirectProvider(int expectedTools) { this.expectedTools = expectedTools; }

        @Override
        public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }

        @Override
        public ModelResponse complete(ModelRequest request) {
            List<ModelMessage> tools = request.messages().stream().filter(message -> "tool".equals(message.role())).toList();
            if (tools.size() == expectedTools) {
                tools.forEach(message -> {
                    try {
                        resultOrder.add(new ObjectMapper().findAndRegisterModules().readTree(message.content())
                                .path("resource-id").asText());
                    } catch (Exception error) {
                        throw new AssertionError(error);
                    }
                });
                return ModelResponse.text("done");
            }
            if (expectedTools == 1) {
                return new ModelResponse("", List.of(new ModelToolCall("call-a", "power:write",
                        Map.of("resource-id", "A"))), Map.of());
            }
            return new ModelResponse("", List.of(
                    new ModelToolCall("call-a", "power:write", Map.of("resource-id", "A")),
                    new ModelToolCall("call-b", "power:write", Map.of("resource-id", "B")),
                    new ModelToolCall("call-a2", "power:write", Map.of("resource-id", "A")),
                    new ModelToolCall("call-b2", "power:write", Map.of("resource-id", "B"))), Map.of());
        }

        @Override
        public Stream<ModelEvent> completeStream(ModelRequest request) {
            return Stream.of(ModelEvent.completed(complete(request)));
        }
    }

    private static final String YAML = """
            super-agent:
              name: parallel-tool-test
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
                  prompt: {content: write}
                  powers: [write]
              powers:
                write:
                  description: write a resource
                  input-schema:
                    type: object
                    additionalProperties: false
                    required: [resource-id]
                    properties:
                      resource-id: {type: string}
                  handler: {type: bean, bean: writer}
                  policy:
                    side-effect: write
                    idempotent: false
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 10s
            """;
}
