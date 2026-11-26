package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeUsageTest {
    private final InMemorySessionStore store = new InMemorySessionStore();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private AgentRuntime runtime;

    @AfterEach
    void close() {
        if (runtime != null) runtime.close();
    }

    @Test
    void missingProviderUsageIsRecordedAsUnknown() throws Exception {
        SequenceProvider provider = new SequenceProvider(List.of(ModelResponse.text("done")));
        start(provider);

        RunHandle handle = runtime.start(TaskRequest.builder().message("hello")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "model.usage".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload())
                        .containsEntry("modelAlias", "default")
                        .containsEntry("usageStatus", "unknown"));
        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "usage.recorded".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload())
                        .containsEntry("usageStatus", "unknown"));
        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "run.completed".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload().get("usage"))
                        .isEqualTo(Map.of("usageStatus", "unknown")));
    }

    @Test
    void knownProviderUsageRemainsUnchangedAndIsAttributedToModel() throws Exception {
        Map<String, Object> usage = Map.of("inputTokens", 3, "outputTokens", 1);
        SequenceProvider provider = new SequenceProvider(List.of(new ModelResponse("done", List.of(), usage)));
        start(provider);

        RunHandle handle = runtime.start(TaskRequest.builder().message("hello")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "model.usage".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload())
                        .containsEntry("modelAlias", "default")
                        .containsEntry("usageStatus", "known")
                        .containsEntry("inputTokens", 3)
                        .containsEntry("outputTokens", 1));
        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "usage.recorded".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload()).isEqualTo(usage));
    }

    @Test
    void partiallyMissingUsageMarksAggregateAsPartial() throws Exception {
        SequenceProvider provider = new SequenceProvider(List.of(
                new ModelResponse("", List.of(new ModelToolCall("call-1", "power:noop", Map.of())),
                        Map.of("inputTokens", 2)),
                ModelResponse.text("done")));
        AtomicInteger powerCalls = new AtomicInteger();
        start(provider, powerCalls);

        RunHandle handle = runtime.start(TaskRequest.builder().message("hello")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(powerCalls).hasValue(1);
        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "model.usage".equals(event.type()))
                .extracting(event -> event.payload().get("usageStatus"))
                .containsExactly("known", "unknown");
        Map<String, Object> aggregate = Map.of("inputTokens", 2, "usageStatus", "partial");
        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "usage.recorded".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload()).isEqualTo(aggregate));
        assertThat(store.eventsAfter(handle.runId(), 0)).filteredOn(event -> "run.completed".equals(event.type()))
                .singleElement().satisfies(event -> assertThat(event.payload().get("usage")).isEqualTo(aggregate));
    }

    private void start(SequenceProvider provider) {
        start(provider, new AtomicInteger());
    }

    private void start(SequenceProvider provider, AtomicInteger powerCalls) {
        CompiledAgentGraph graph = new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8))));
        PowerRegistry powers = new PowerRegistry().register("noop", (context, input) -> {
            powerCalls.incrementAndGet();
            return ToolResult.success(context.toolCallId(), Map.of(), "done");
        });
        runtime = new AgentRuntime(graph, Map.of("default", provider), powers, store,
                new ApprovalManager(store), mapper);
    }

    private void awaitTerminal(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            Run run = store.getRun(runId).orElseThrow();
            if (List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT)
                    .contains(run.status())) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Run did not finish: " + store.eventsAfter(runId, 0));
    }

    private static final class SequenceProvider implements ModelProvider {
        private final List<ModelResponse> responses;
        private final AtomicInteger calls = new AtomicInteger();
        private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();

        private SequenceProvider(List<ModelResponse> responses) {
            this.responses = List.copyOf(responses);
        }

        @Override
        public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }

        @Override
        public ModelResponse complete(ModelRequest request) {
            requests.add(request);
            return next();
        }

        @Override
        public Stream<ModelEvent> completeStream(ModelRequest request) {
            requests.add(request);
            return Stream.of(ModelEvent.completed(next()));
        }

        private ModelResponse next() {
            int index = calls.getAndIncrement();
            if (index >= responses.size()) throw new AssertionError("Unexpected model call " + index);
            return responses.get(index);
        }
    }

    private static final String YAML = """
            super-agent:
              name: usage-test
              default-entry-agent: supervisor
              models:
                default:
                  provider: mock
                  source: none
                  id: mock
              runtime:
                timeout: 5s
                max-steps: 4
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
                  prompt: {content: answer}
                  powers: [noop]
              powers:
                noop:
                  description: no-op read tool
                  input-schema:
                    type: object
                    additionalProperties: false
                  handler: {type: bean, bean: noop}
                  policy:
                    side-effect: read
                    idempotent: true
                    approval: allow
                    compensation: unsupported
                    retry: never
                    timeout: 1s
            """;
}
