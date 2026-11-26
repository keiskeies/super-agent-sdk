package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimeModelFailoverTest {
    private final InMemorySessionStore store = new InMemorySessionStore();
    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
    private AgentRuntime runtime;

    @AfterEach
    void close() {
        if (runtime != null) runtime.close();
    }

    @Test
    void retryableModelFailureUsesNextCompatibleWhitelistedModel() throws Exception {
        ScriptedProvider primary = failing(ErrorCode.MODEL_RATE_LIMITED);
        ScriptedProvider limited = ScriptedProvider.text("limited");
        ScriptedProvider backup = ScriptedProvider.text("backup answer");
        start(true, primary, limited, backup);

        RunHandle handle = runtime.start(TaskRequest.builder().message("hello").thinking("high")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(primary.calls()).hasValue(1);
        assertThat(limited.calls()).hasValue(0);
        assertThat(backup.calls()).hasValue(1);
        ModelRequest request = backup.requests().get(0);
        assertThat(request.modelAlias()).isEqualTo("backup");
        assertThat(request.resolvedModelId()).isEqualTo("backup-model");
        assertThat(request.thinking()).isEqualTo("high");
        List<AgentEvent> failoverEvents = store.eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "model.failover".equals(event.type())).toList();
        assertThat(failoverEvents).singleElement().satisfies(event -> {
            assertThat(event.payload()).containsEntry("from", "default")
                    .containsEntry("to", "backup")
                    .containsEntry("reason", "MODEL_RATE_LIMITED");
        });
    }

    @Test
    void nonRetryableModelFailureDoesNotFailOver() throws Exception {
        ScriptedProvider primary = failing(ErrorCode.MODEL_AUTH_FAILED);
        ScriptedProvider backup = ScriptedProvider.text("backup answer");
        start(true, primary, ScriptedProvider.text("limited"), backup);

        RunHandle handle = runtime.start(TaskRequest.builder().message("hello").thinking("high")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(store.getRun(handle.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.MODEL_AUTH_FAILED);
        assertThat(backup.calls()).hasValue(0);
        assertThat(store.eventsAfter(handle.runId(), 0)).noneMatch(event -> "model.failover".equals(event.type()));
    }

    @Test
    void partialStreamingOutputPreventsModelSwitching() throws Exception {
        AtomicBoolean streamEmitted = new AtomicBoolean();
        ScriptedProvider primary = new ScriptedProvider(ModelCapabilities.defaults(), request -> ModelResponse.text("unused"),
                request -> Stream.generate(() -> {
                    if (streamEmitted.compareAndSet(false, true)) return ModelEvent.delta("partial");
                    throw new SuperAgentException(ErrorCode.TRANSPORT_ERROR, "stream disconnected");
                }));
        ScriptedProvider backup = ScriptedProvider.text("backup answer");
        start(true, primary, ScriptedProvider.text("limited"), backup);

        RunHandle handle = runtime.start(TaskRequest.builder().message("hello").thinking("high")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(backup.calls()).hasValue(0);
        assertThat(store.eventsAfter(handle.runId(), 0)).noneMatch(event -> "model.failover".equals(event.type()));
        assertThat(store.eventsAfter(handle.runId(), 0)).anySatisfy(event -> {
            assertThat(event.type()).isEqualTo("message.delta");
            assertThat(event.payload()).containsEntry("delta", "partial");
        });
    }

    @Test
    void disabledFailoverKeepsOriginalModelFailure() throws Exception {
        ScriptedProvider primary = failing(ErrorCode.MODEL_TIMEOUT);
        ScriptedProvider backup = ScriptedProvider.text("backup answer");
        start(false, primary, ScriptedProvider.text("limited"), backup);

        RunHandle handle = runtime.start(TaskRequest.builder().message("hello").thinking("high")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(store.getRun(handle.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.MODEL_TIMEOUT);
        assertThat(backup.calls()).hasValue(0);
        assertThat(store.eventsAfter(handle.runId(), 0)).noneMatch(event -> "model.failover".equals(event.type()));
    }

    private void start(boolean enabled, ScriptedProvider primary, ScriptedProvider limited, ScriptedProvider backup) {
        CompiledAgentGraph graph = new ConfigCompiler().compile(new ConfigLoader().load(
                new ByteArrayInputStream(YAML.formatted(enabled).getBytes(StandardCharsets.UTF_8))));
        runtime = new AgentRuntime(graph, Map.of("default", primary, "limited", limited, "backup", backup),
                new PowerRegistry(), store, new ApprovalManager(store), mapper);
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

    private static ScriptedProvider failing(ErrorCode code) {
        return new ScriptedProvider(ModelCapabilities.defaults(), request -> {
            throw new SuperAgentException(code, "model failed");
        });
    }

    private static final class ScriptedProvider implements ModelProvider {
        private final ModelCapabilities capabilities;
        private final Function<ModelRequest, ModelResponse> responder;
        private final Function<ModelRequest, Stream<ModelEvent>> streamer;
        private final AtomicInteger calls = new AtomicInteger();
        private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();

        private ScriptedProvider(ModelCapabilities capabilities, Function<ModelRequest, ModelResponse> responder) {
            this(capabilities, responder, null);
        }

        private ScriptedProvider(ModelCapabilities capabilities, Function<ModelRequest, ModelResponse> responder,
                                 Function<ModelRequest, Stream<ModelEvent>> streamer) {
            this.capabilities = capabilities;
            this.responder = responder;
            this.streamer = streamer;
        }

        private static ScriptedProvider text(String content) {
            return new ScriptedProvider(ModelCapabilities.defaults(), request -> ModelResponse.text(content));
        }

        AtomicInteger calls() { return calls; }

        List<ModelRequest> requests() { return requests; }

        @Override
        public ModelCapabilities capabilities() { return capabilities; }

        @Override
        public ModelResponse complete(ModelRequest request) {
            requests.add(request);
            calls.incrementAndGet();
            return responder.apply(request);
        }

        @Override
        public Stream<ModelEvent> completeStream(ModelRequest request) {
            requests.add(request);
            calls.incrementAndGet();
            return streamer == null
                    ? Stream.of(ModelEvent.completed(responder.apply(request)))
                    : streamer.apply(request);
        }
    }

    private static final String YAML = """
            super-agent:
              name: model-failover-test
              default-entry-agent: supervisor
              models:
                default:
                  provider: mock
                  source: none
                  id: primary-model
                limited:
                  provider: mock
                  source: none
                  id: limited-model
                  capabilities:
                    thinking-levels: [off]
                backup:
                  provider: mock
                  source: none
                  id: backup-model
              failover:
                enabled: %s
                routes:
                  default: [limited, backup]
              runtime:
                timeout: 5s
                max-steps: 3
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
            """;
}
