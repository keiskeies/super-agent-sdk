package top.keiskei.superagent.sdk.model.openai;

import top.keiskei.superagent.sdk.core.AgentRuntime;
import top.keiskei.superagent.sdk.core.ApprovalManager;
import top.keiskei.superagent.sdk.core.CompiledAgentGraph;
import top.keiskei.superagent.sdk.core.ConfigCompiler;
import top.keiskei.superagent.sdk.core.ConfigLoader;
import top.keiskei.superagent.sdk.core.InMemorySessionStore;
import top.keiskei.superagent.sdk.core.OutboundNetworkPolicy;
import top.keiskei.superagent.sdk.core.PowerRegistry;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RunHandle;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.TaskRequest;
import top.keiskei.superagent.sdk.core.ToolCallContext;
import top.keiskei.superagent.sdk.core.ToolResult;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class OpenAiAgentRuntimeIntegrationTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void preservesToolCallHistoryAcrossRealStreamingHttpRequests() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        List<JsonNode> requests = new CopyOnWriteArrayList<>();
        AtomicInteger toolCalls = new AtomicInteger();
        server.createContext("/v1/chat/completions", exchange -> {
            JsonNode body = mapper.readTree(exchange.getRequestBody().readAllBytes());
            requests.add(body);
            int requestNumber = requests.size();
            String response = requestNumber == 1 ? """
                    data: {"choices":[{"delta":{"tool_calls":[{"index":0,"id":"call-echo","function":{"name":"power:echo","arguments":"{\\"name\\":\\"demo\\"}"}}]}}]}

                    data: {"choices":[],"usage":{"prompt_tokens":5,"completion_tokens":2,"total_tokens":7}}

                    data: [DONE]

                    """ : """
                    data: {"choices":[{"delta":{"content":"tool "}}]}

                    data: {"choices":[{"delta":{"content":"finished"}}]}

                    data: {"choices":[],"usage":{"prompt_tokens":8,"completion_tokens":3,"total_tokens":11}}

                    data: [DONE]

                    """;
            byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
            exchange.sendResponseHeaders(200, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();

        AgentRuntime runtime = null;
        try {
            SdkConfig config = new ConfigLoader().load(new ByteArrayInputStream(YAML.replace("${BASE_URL}",
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/v1")
                    .replace("${MODEL_PORT}", String.valueOf(server.getAddress().getPort())).getBytes(StandardCharsets.UTF_8)));
            CompiledAgentGraph graph = new ConfigCompiler().compile(config);
            InMemorySessionStore store = new InMemorySessionStore();
            PowerRegistry powers = new PowerRegistry().register("echo", (ToolCallContext context, Map<String, Object> input) -> {
                toolCalls.incrementAndGet();
                return ToolResult.success(context.toolCallId(), input, "echoed");
            });
            OpenAiCompatibleModelProvider provider = new OpenAiCompatibleModelProvider(
                    graph.models().get("default"), "test-key", mapper, null,
                    Duration.ofSeconds(10), Duration.ofSeconds(5),
                    new OutboundNetworkPolicy(config.getSecurity().getNetwork()));
            runtime = new AgentRuntime(graph, Map.of("default", provider), powers, store,
                    new ApprovalManager(store), mapper);

            RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("supervisor").message("run echo")
                    .authorizationMode("auto-approved").build());
            awaitTerminal(runtime, handle.runId());

            Run run = store.getRun(handle.runId()).orElseThrow();
            assertThat(run.status()).isEqualTo(RunStatus.SUCCEEDED);
            assertThat(toolCalls).hasValue(1);
            assertThat(requests).hasSize(2);
            assertThat(requests).allSatisfy(request -> assertThat(request.path("stream").asBoolean()).isTrue());

            JsonNode messages = requests.get(1).path("messages");
            assertThat(messages.size()).isEqualTo(4);
            JsonNode assistant = messages.path(2);
            assertThat(assistant.path("role").asText()).isEqualTo("assistant");
            assertThat(assistant.path("tool_calls").path(0).path("id").asText()).isEqualTo("call-echo");
            assertThat(assistant.path("tool_calls").path(0).path("function").path("name").asText()).isEqualTo("power:echo");
            assertThat(mapper.readTree(assistant.path("tool_calls").path(0).path("function").path("arguments").asText()))
                    .isEqualTo(mapper.valueToTree(Map.of("name", "demo")));
            assertThat(messages.path(3).path("role").asText()).isEqualTo("tool");
            assertThat(messages.path(3).path("tool_call_id").asText()).isEqualTo("call-echo");
            assertThat(messages.path(3).path("name").asText()).isEqualTo("power:echo");
            assertThat(store.eventsAfter(handle.runId(), 0).stream()
                    .filter(event -> "message.delta".equals(event.type()))
                    .map(event -> String.valueOf(event.payload().get("delta"))))
                    .containsExactly("tool ", "finished");
            Map<?, ?> usage = (Map<?, ?>) store.eventsAfter(handle.runId(), 0).stream()
                    .filter(event -> "run.completed".equals(event.type()))
                    .map(event -> event.payload().get("usage"))
                    .findFirst().orElseThrow();
            assertThat(usage.get("prompt_tokens")).isEqualTo(13);
            assertThat(usage.get("completion_tokens")).isEqualTo(5);
            assertThat(usage.get("total_tokens")).isEqualTo(18);
        } finally {
            if (runtime != null) runtime.close(Duration.ofSeconds(2));
            server.stop(0);
        }
    }

    private void awaitTerminal(AgentRuntime runtime, String runId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            Run run = runtime.store().getRun(runId).orElseThrow();
            if (List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Run did not finish: " + runId + " events=" + runtime.store().eventsAfter(runId, 0));
    }

    private static final String YAML = """
            super-agent:
              name: openai-runtime-test
              default-entry-agent: supervisor
              models:
                default:
                  provider: openai-compatible
                  source: inline
                  id: test-model
                  base-url: ${BASE_URL}
                  apiKey:
                    provider: env
                    key: SUPER_AGENT_TEST_API_KEY
              security:
                network:
                  allow-hosts: [127.0.0.1]
                  allowed-ports: [${MODEL_PORT}]
                  allow-http: true
                  deny-private-networks: false
                permissions:
                  default: allow
              agents:
                supervisor:
                  description: worker
                  is-entry: true
                  prompt:
                    content: Use the echo tool.
                  powers: [echo]
              powers:
                echo:
                  description: Echo input
                  input-schema:
                    type: object
                    required: [name]
                    properties:
                      name: {type: string}
                  handler: {type: bean, bean: echo}
                  policy:
                    side-effect: write
                    idempotent: true
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
            """;
}
