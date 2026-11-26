package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AgentRuntimeTest {
    private static final Actor APPROVER = new Actor("system", "approver", Set.of("super-agent:admin"), "test");
    private AgentRuntime runtime;

    @AfterEach
    void close() { if (runtime != null) runtime.close(); }

    @Test
    void runsSupervisorSubagentsAndApprovals() throws Exception {
        Fixture fixture = fixture();
        AtomicInteger apiCalls = new AtomicInteger();
        fixture.powers.register("api-create", (ctx, input) -> {
            apiCalls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "api created");
        });
        fixture.powers.register("ui-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of("id", "ui-1"), "ui created"));
        fixture.powers.register("case-list-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of("id", "flow-1"), "flow created"));
        runtime = fixture.runtime;

        RunHandle handle = runtime.start(TaskRequest.builder().message("创建登录 API 和 UI 测试")
                .context("project_id", "P100").authorizationMode("controlled").build());
        approveUntilTerminal(handle.runId());

        Run run = runtime.store().getRun(handle.runId()).orElseThrow();
        assertThat(run.status()).as(run.error() == null ? "no error" : run.error().getCode() + ": " + run.error().getMessage() + " " + run.error().getDetails()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(apiCalls).hasValue(1);
        assertThat(runtime.store().listRuns(handle.sessionId())).hasSize(3);
        assertThat(runtime.store().eventsAfter(handle.runId(), 0).stream().map(AgentEvent::type))
                .contains("agent.delegation.started", "agent.delegation.completed", "tool.approval.requested",
                        "tool.approval.decided", "run.completed");
    }

    @Test
    void readOnlyModeBlocksWriteTools() throws Exception {
        Fixture fixture = fixture();
        AtomicInteger calls = new AtomicInteger();
        fixture.powers.register("api-create", (ctx, input) -> { calls.incrementAndGet(); return ToolResult.success(ctx.toolCallId(), Map.of(), "ok"); });
        fixture.powers.register("case-list-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of(), "ok"));
        runtime = fixture.runtime;
        RunHandle handle = runtime.start(TaskRequest.builder().message("创建登录 API 和 UI 测试").authorizationMode("read-only").build());
        awaitTerminal(handle.runId());
        assertThat(runtime.store().getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(calls).hasValue(0);
    }

    @Test
    void autoApprovedModeCompletesWithoutApproval() throws Exception {
        Fixture fixture = fixture();
        fixture.powers.register("api-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "ok"));
        fixture.powers.register("ui-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of("id", "ui-1"), "ok"));
        fixture.powers.register("case-list-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of("id", "flow-1"), "ok"));
        runtime = fixture.runtime;
        RunHandle handle = runtime.start(TaskRequest.builder().message("创建登录 API 和 UI 测试").authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());
        Run run = runtime.store().getRun(handle.runId()).orElseThrow();
        assertThat(run.status()).as(run.error() == null ? "no error" : run.error().getCode() + ": " + run.error().getMessage() + " " + run.error().getDetails()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(runtime.store().listApprovals(handle.runId())).isEmpty();
    }

    @Test
    void writeDispatchFailsClosedWhenStoreCannotCoordinateResources() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore delegate = new InMemorySessionStore();
        SessionStore store = (SessionStore) java.lang.reflect.Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[] {SessionStore.class},
                (proxy, method, args) -> {
                    if ("supportsResourceWriteCoordination".equals(method.getName())) return false;
                    return method.invoke(delegate, args);
                });
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "created");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        List<ToolExecution> executions = runtime.store().listToolExecutions(handle.runId());
        assertThat(executions).hasSize(1);
        ToolExecution execution = executions.get(0);
        assertThat(execution.status()).isEqualTo(ToolExecution.ExecutionStatus.FAILED);
        assertThat(execution.resultJson()).contains("TOOL_EXECUTION_FAILED",
                "SessionStore does not support resource write coordination");
        assertThat(runtime.store().eventsAfter(handle.runId(), 0)).noneMatch(event -> "tool.started".equals(event.type()));
        assertThat(calls).hasValue(0);
    }

    @Test
    void actorAuthorizationCeilingIsPersistedAndEnforced() throws Exception {
        Fixture fixture = fixture();
        AtomicInteger calls = new AtomicInteger();
        fixture.powers.register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of(), "created");
        });
        runtime = fixture.runtime;
        Actor reader = new Actor("tenant-a", "reader", Set.of(
                DefaultRuntimeAccessPolicy.READ_ONLY_ROLE,
                DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "api-agent"), null);

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .context("project-id", "P100").authorizationMode("auto-approved").actor(reader).build());
        awaitTerminal(handle.runId());

        Run run = runtime.store().getRun(handle.runId()).orElseThrow();
        assertThat(run.request().authorizationMode()).isEqualTo("read-only");
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.error().getCode()).isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
        assertThat(calls).hasValue(0);
        assertThat(runtime.store().eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "run.queued".equals(event.type())).findFirst().orElseThrow().payload())
                .containsEntry("requestedAuthorization", "auto-approved")
                .containsEntry("authorization", "read-only");
    }

    @Test
    void redactsAuditEventsAndPersistedToolStateButExecutesRawArguments() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicReference<Map<String, Object>> received = new AtomicReference<>();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            received.set(input);
            return ToolResult.success(ctx.toolCallId(), Map.of("password", "output-secret"), "created");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider() {
            @Override
            public ModelResponse complete(ModelRequest request) {
                if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) {
                    return ModelResponse.text("done");
                }
                return new ModelResponse("", List.of(new ModelToolCall("secret-call", "power:api-create",
                        Map.of("project-id", "P100", "name", "login", "api-key", "input-secret",
                                "nested", Map.of("access_token", "token-secret")))), Map.of());
            }
        }), powers, store, new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(received.get()).containsEntry("api-key", "input-secret");
        ToolExecution execution = store.listToolExecutions(handle.runId()).get(0);
        assertThat(execution.arguments().toString()).doesNotContain("input-secret", "token-secret");
        assertThat(execution.resultJson()).doesNotContain("output-secret");
        String events = new ObjectMapper().findAndRegisterModules().writeValueAsString(store.eventsAfter(handle.runId(), 0));
        assertThat(events).doesNotContain("input-secret", "token-secret", "output-secret");
        assertThat(events).contains("[REDACTED]");
    }

    @Test
    void selectedSkillLoadsBodyFirstAndReadsReferencesOnlyOnDemand(@TempDir Path directory) throws Exception {
        Files.writeString(directory.resolve("SKILL.md"), """
                ---
                name: api-testing
                description: API testing checklist
                allowed-tools: [power:read]
                ---
                Follow this checklist.
                references/../references/check.md
                """);
        Files.createDirectories(directory.resolve("references"));
        Files.writeString(directory.resolve("references/check.md"), "Verify status codes and errors.");
        SdkConfig config = config();
        SdkConfig.SkillConfig skill = new SdkConfig.SkillConfig();
        skill.setPath(directory.resolve("SKILL.md").toUri().toString());
        config.setSkills(Map.of("api-testing", skill));
        config.getSubagents().get("api-agent").setSkills(List.of("api-testing"));
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger modelCalls = new AtomicInteger();
        AtomicBoolean referenceDescriptorSeen = new AtomicBoolean();
        runtime = new AgentRuntime(new ConfigCompiler().compile(config), Map.of("default", new MockModelProvider() {
            @Override
            public ModelResponse complete(ModelRequest request) {
                referenceDescriptorSeen.set(request.tools().stream().anyMatch(tool -> tool.name().equals("skill-reference:api-testing")));
                int call = modelCalls.getAndIncrement();
                if (call == 0) {
                    return new ModelResponse("", List.of(new ModelToolCall("skill-call", "skill:api-testing", Map.of())), Map.of());
                }
                if (call == 1) {
                    return new ModelResponse("", List.of(new ModelToolCall("reference-call", "skill-reference:api-testing",
                            Map.of("path", "references/check.md"))), Map.of());
                }
                return ModelResponse.text("done");
            }
        }), new PowerRegistry(), store, new ApprovalManager(store), new ObjectMapper());
        assertThat(runtime.tools("api-agent").stream().map(ToolDescriptor::name))
                .contains("skill:api-testing").doesNotContain("skill-reference:api-testing");

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("test API")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        Run run = store.getRun(handle.runId()).orElseThrow();
        assertThat(run.status()).as(run.error() == null ? "no error" : run.error().getCode() + ": " + run.error().getMessage()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(referenceDescriptorSeen).isTrue();
        List<ToolExecution> executions = store.listToolExecutions(handle.runId());
        assertThat(executions).hasSize(2);
        assertThat(executions).allMatch(execution -> execution.status() == ToolExecution.ExecutionStatus.SUCCEEDED);
        com.fasterxml.jackson.databind.JsonNode data = new ObjectMapper().readTree(executions.get(0).resultJson()).path("data");
        assertThat(data.path("skill").asText()).isEqualTo("api-testing");
        assertThat(data.path("body").asText()).contains("Follow this checklist.");
        assertThat(data.path("availableReferences").size()).isEqualTo(1);
        assertThat(data.path("availableReferences").get(0).asText()).isEqualTo("references/check.md");
        assertThat(executions.get(0).resultJson()).doesNotContain("Verify status codes and errors.");
        com.fasterxml.jackson.databind.JsonNode reference = new ObjectMapper().readTree(executions.get(1).resultJson()).path("data");
        assertThat(reference.path("path").asText()).isEqualTo("references/check.md");
        assertThat(reference.path("content").asText()).isEqualTo("Verify status codes and errors.");
        assertThat(reference.path("contentHash").asText()).matches("sha256:[0-9a-f]{64}");
    }

    @Test
    void skillReferencesShareOneMibRunBudget(@TempDir Path directory) throws Exception {
        Files.createDirectories(directory.resolve("references"));
        StringBuilder body = new StringBuilder("# Budget\n");
        for (int index = 0; index < 5; index++) {
            Files.writeString(directory.resolve("references/" + index + ".md"), "x".repeat(256 * 1024));
            body.append("\nreferences/").append(index).append(".md\n");
        }
        Files.writeString(directory.resolve("SKILL.md"), """
                ---
                name: budget-skill
                description: Reference budget
                ---
                """ + body);
        SdkConfig config = config();
        SdkConfig.SkillConfig skill = new SdkConfig.SkillConfig();
        skill.setPath(directory.resolve("SKILL.md").toUri().toString());
        config.setSkills(Map.of("budget-skill", skill));
        config.getSubagents().get("api-agent").setSkills(List.of("budget-skill"));
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger modelCalls = new AtomicInteger();
        runtime = new AgentRuntime(new ConfigCompiler().compile(config), Map.of("default", new MockModelProvider() {
            @Override
            public ModelResponse complete(ModelRequest request) {
                int call = modelCalls.getAndIncrement();
                if (call == 0) {
                    return new ModelResponse("", List.of(new ModelToolCall("skill-call", "skill:budget-skill", Map.of())), Map.of());
                }
                if (call <= 5) {
                    return new ModelResponse("", List.of(new ModelToolCall("reference-" + call,
                            "skill-reference:budget-skill", Map.of("path", "references/" + (call - 1) + ".md"))), Map.of());
                }
                return ModelResponse.text("done");
            }
        }), new PowerRegistry(), store, new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("budget")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        Run run = store.getRun(handle.runId()).orElseThrow();
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.error().getCode()).isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        assertThat(store.listToolExecutions(handle.runId())).hasSize(6);
        assertThat(store.listToolExecutions(handle.runId()).subList(0, 5))
                .allMatch(execution -> execution.status() == ToolExecution.ExecutionStatus.SUCCEEDED);
        assertThat(store.listToolExecutions(handle.runId()).get(5).status())
                .isEqualTo(ToolExecution.ExecutionStatus.FAILED);
    }

    @Test
    void mcpPowerWrapperPrecedesDirectToolAndSharesCapabilityIdentity() throws Exception {
        SdkConfig config = config();
        Map<String, Object> schema = Map.of("type", "object", "required", List.of("message"),
                "properties", Map.of("message", Map.of("type", "string")));
        SdkConfig.McpConfig mcp = mcpConfig();
        config.setMcps(Map.of("local", mcp));
        config.getPowers().put("remote-echo", mcpPower(schema));
        config.getSubagents().get("api-agent").setPowers(List.of("remote-echo"));
        config.getSubagents().get("api-agent").setMcps(List.of("local"));
        RecordingMcpTransport transport = new RecordingMcpTransport(schema);
        ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();
        McpClientRegistry registry = new McpClientRegistry(mapper, config.getMcps(), null, null, Map.of("local", transport));
        registry.start();
        AtomicReference<String> requestedTool = new AtomicReference<>("power:remote-echo");
        InMemorySessionStore store = new InMemorySessionStore();
        ApprovalManager approvals = new ApprovalManager(store);
        runtime = new AgentRuntime(new ConfigCompiler().compile(config), Map.of("default", new MockModelProvider() {
            @Override
            public ModelResponse complete(ModelRequest request) {
                if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) return ModelResponse.text("done");
                return new ModelResponse("", List.of(new ModelToolCall("mcp-call", requestedTool.get(), Map.of("message", "hello"))), Map.of());
            }
        }), new PowerRegistry(), store, approvals, mapper,
                java.util.concurrent.Executors.newCachedThreadPool(), java.util.concurrent.Executors.newSingleThreadScheduledExecutor(),
                approvals.accessPolicy(), null, registry);

        List<ToolDescriptor> tools = runtime.tools("api-agent");
        assertThat(tools).filteredOn(tool -> tool.capabilityId().equals(registry.capabilityId("local", "echo")))
                .singleElement().extracting(ToolDescriptor::name).isEqualTo("power:remote-echo");
        RunHandle first = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("echo")
                .authorizationMode("auto-approved").build());
        awaitTerminal(first.runId());
        RunHandle second = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("echo again")
                .authorizationMode("auto-approved").build());
        awaitTerminal(second.runId());

        assertThat(store.getRun(first.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.getRun(second.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        ToolExecution firstExecution = store.listToolExecutions(first.runId()).get(0);
        ToolExecution secondExecution = store.listToolExecutions(second.runId()).get(0);
        assertThat(firstExecution.capabilityId()).isEqualTo(registry.capabilityId("local", "echo"));
        assertThat(firstExecution.idempotencyKey()).isEqualTo(secondExecution.idempotencyKey());
        assertThat(transport.calls).hasValue(1);

        requestedTool.set("mcp:local/echo");
        RunHandle hidden = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("bypass wrapper")
                .authorizationMode("auto-approved").build());
        awaitTerminal(hidden.runId());
        assertThat(store.getRun(hidden.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.TOOL_NOT_FOUND);
        assertThat(transport.calls).hasValue(1);
    }

    @Test
    void mcpPowerWrapperWithDifferentSchemaIsRejected() {
        SdkConfig config = config();
        config.setMcps(Map.of("local", mcpConfig()));
        SdkConfig.PowerConfig conflict = mcpPower(Map.of("type", "object",
                "properties", Map.of("different", Map.of("type", "string"))));
        conflict.getPolicy().remove("idempotency-scope");
        config.getPowers().put("remote-echo", conflict);
        config.getSubagents().get("api-agent").setPowers(List.of("remote-echo"));
        config.getSubagents().get("api-agent").setMcps(List.of("local"));
        Map<String, Object> schema = Map.of("type", "object", "properties", Map.of("message", Map.of("type", "string")));
        McpClientRegistry registry = new McpClientRegistry(new ObjectMapper(), config.getMcps(), null, null,
                Map.of("local", new RecordingMcpTransport(schema)));
        registry.start();
        InMemorySessionStore store = new InMemorySessionStore();
        ApprovalManager approvals = new ApprovalManager(store);
        runtime = new AgentRuntime(new ConfigCompiler().compile(config), Map.of("default", new MockModelProvider()),
                new PowerRegistry(), store, approvals, new ObjectMapper(),
                java.util.concurrent.Executors.newCachedThreadPool(), java.util.concurrent.Executors.newSingleThreadScheduledExecutor(),
                approvals.accessPolicy(), null, registry);

        assertThatThrownBy(() -> runtime.tools("api-agent"))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.TOOL_CAPABILITY_CONFLICT);
    }

    private static SdkConfig.McpConfig mcpConfig() {
        SdkConfig.McpConfig config = new SdkConfig.McpConfig();
        config.setTransport("in-process");
        config.setTrust("trusted-preinstalled");
        return config;
    }

    private static SdkConfig.PowerConfig mcpPower(Map<String, Object> schema) {
        SdkConfig.PowerConfig power = new SdkConfig.PowerConfig();
        power.setDescription("Wrapped MCP echo");
        power.setInputSchema(schema);
        SdkConfig.HandlerConfig handler = new SdkConfig.HandlerConfig();
        handler.setType("mcp");
        handler.setServer("local");
        handler.setTool("echo");
        power.setHandler(handler);
        power.setPolicy(new java.util.LinkedHashMap<>(Map.of("side-effect", "read", "idempotent", true, "approval", "allow",
                "compensation", "manual", "retry", "never", "timeout", "5s", "idempotency-scope", List.of("message"))));
        return power;
    }

    private static final class RecordingMcpTransport implements McpTransport {
        private final Map<String, Object> schema;
        private final AtomicInteger calls = new AtomicInteger();

        private RecordingMcpTransport(Map<String, Object> schema) { this.schema = schema; }

        @Override
        public McpInitializeResult initialize(Duration timeout) {
            return new McpInitializeResult(McpJsonRpc.REQUESTED_PROTOCOL_VERSION, "fake", "1.0");
        }

        @Override
        public List<McpToolDefinition> listTools(Duration timeout) {
            return List.of(new McpToolDefinition("local", "echo", "Echo", schema, Map.of(), "read", true, "hash"));
        }

        @Override
        public Map<String, Object> callTool(String name, Map<String, Object> arguments, Duration timeout) {
            calls.incrementAndGet();
            return Map.of("content", List.of(Map.of("type", "text", "text", "ok")));
        }

        @Override
        public void close() { }
    }

    @Test
    void requestAuthorizationOverrideCanBeDisabled() {
        SdkConfig config = config();
        config.getAuthorization().setAllowRequestOverride(false);
        runtime = fixture(config).runtime;

        assertThatThrownBy(() -> runtime.start(TaskRequest.builder().message("create")
                .authorizationMode("auto-approved").build()))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
    }

    @Test
    void agentEntryRequiresAnExplicitActorGrant() {
        runtime = fixture().runtime;
        Actor actor = new Actor("tenant-a", "user-a", Set.of(), null);

        assertThatThrownBy(() -> runtime.start(TaskRequest.builder().message("create").actor(actor).build()))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
    }

    @Test
    void modelCannotExecuteAToolHiddenFromTheAgent() throws Exception {
        SdkConfig config = config();
        config.getSubagents().get("api-agent").getTools().setDeny(List.of("power:api-create"));
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of(), "created");
        });
        runtime = new AgentRuntime(graph, Map.of("default", directPowerProvider("power:api-create")),
                powers, store, new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
        assertThat(calls).hasValue(0);
    }

    @Test
    void globalDenyCannotBeBypassedByAutoApprovedMode() throws Exception {
        SdkConfig config = config();
        config.getSecurity().getPermissions().setRules(List.of(permissionRule("power:api-create", "deny")));
        Fixture fixture = fixture(config);
        AtomicInteger calls = new AtomicInteger();
        fixture.powers.register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of(), "created");
        });
        runtime = fixture.runtime;

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(runtime.store().getRun(handle.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
        assertThat(runtime.store().listApprovals(handle.runId())).isEmpty();
        assertThat(calls).hasValue(0);
    }

    @Test
    void explicitAskRuleStillRequiresApprovalInAutoApprovedMode() throws Exception {
        SdkConfig config = config();
        config.getSecurity().getPermissions().setRules(List.of(permissionRule("power:api-create", "ask")));
        Fixture fixture = fixture(config);
        AtomicInteger calls = new AtomicInteger();
        fixture.powers.register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of(), "created");
        });
        runtime = fixture.runtime;

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("auto-approved").build());
        awaitStatus(handle.runId(), RunStatus.WAITING_APPROVAL);
        Approval approval = runtime.store().listApprovals(handle.runId()).stream()
                .filter(item -> item.status() == Approval.ApprovalStatus.PENDING).findFirst().orElseThrow();
        assertThat(calls).hasValue(0);
        assertThat(runtime.store().eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "tool.authorization".equals(event.type())).findFirst().orElseThrow().payload())
                .containsEntry("effect", "ask");

        runtime.approvals().decide(APPROVER, approval.approvalId(), true, approval.actionHash(), "approved");
        awaitTerminal(handle.runId());
        assertThat(runtime.store().getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls).hasValue(1);
    }

    @Test
    void actorResourcePolicyCanDenyAnOtherwiseAllowedTool() throws Exception {
        RuntimeAccessPolicy policy = new RuntimeAccessPolicy() {
            private final DefaultRuntimeAccessPolicy defaults = new DefaultRuntimeAccessPolicy();

            @Override
            public String maximumAuthorizationMode(Actor actor) {
                return defaults.maximumAuthorizationMode(actor);
            }

            @Override
            public boolean canEnterAgent(Actor actor, String agentId) {
                return defaults.canEnterAgent(actor, agentId);
            }

            @Override
            public PermissionEffect resourceEffect(Actor actor, String agentId, String toolName,
                                                   Map<String, Object> arguments, Map<String, Object> runContext) {
                return "P100".equals(arguments.get("project-id")) ? PermissionEffect.DENY : PermissionEffect.ALLOW;
            }

            @Override
            public ApprovalDecision canApprove(Actor approver, Approval approval, Run run) {
                return defaults.canApprove(approver, approval, run);
            }
        };
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of(), "created");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store, java.util.concurrent.Executors.newSingleThreadScheduledExecutor(), policy,
                        graph.security().getApproval()), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .context("project-id", "P100").authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
        assertThat(calls).hasValue(0);
    }

    @Test
    void approvalRequiresBothRolesAndBindsTheDecisionToTheAction() {
        InMemorySessionStore store = new InMemorySessionStore();
        Actor requester = new Actor("tenant-a", "alice", Set.of(
                "super-agent:approver:power:api-create",
                "super-agent:resource-approver:project:P100"), null);
        Session session = store.createSession(requester, null);
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("create").authorizationMode("controlled").actor(requester).build();
        Run run = new Run("approval-security-run", session.sessionId(), null, "api-agent", RunStatus.WAITING_APPROVAL,
                request, "sha256:config", 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(run);
        SdkConfig.ApprovalConfig approvalConfig = new SdkConfig.ApprovalConfig();
        approvalConfig.setForbidSelfApproval(false);
        java.util.concurrent.ScheduledExecutorService scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        ApprovalManager manager = new ApprovalManager(store, scheduler, new DefaultRuntimeAccessPolicy(), approvalConfig);
        try {
            ApprovalManager.PendingApproval pending = manager.request(new ApprovalRequest(run.runId(), "call-api",
                    "power:api-create", Map.of("project-id", "P100"), "sha256:bound-action",
                    java.time.Instant.now().plusSeconds(30), requester, "api-agent", "project", "P100"), Duration.ofSeconds(30));
            Approval approval = pending.approval();
            Actor toolOnly = new Actor("tenant-a", "tool-approver", Set.of("super-agent:approver:power:api-create"), null);
            Actor resourceOnly = new Actor("tenant-a", "resource-approver", Set.of("super-agent:resource-approver:project:P100"), null);
            Actor both = new Actor("tenant-a", "approver", Set.of("super-agent:approver:power:api-create",
                    "super-agent:resource-approver:project:P100"), null);
            Actor crossTenant = new Actor("tenant-b", "approver", both.roles(), null);

            assertPermissionDenied(() -> manager.decide(requester, approval.approvalId(), true, approval.actionHash(), "self"));
            assertPermissionDenied(() -> manager.decide(toolOnly, approval.approvalId(), true, approval.actionHash(), "tool only"));
            assertPermissionDenied(() -> manager.decide(resourceOnly, approval.approvalId(), true, approval.actionHash(), "resource only"));
            assertPermissionDenied(() -> manager.decide(crossTenant, approval.approvalId(), true, approval.actionHash(), "cross tenant"));
            assertPermissionDenied(() -> manager.decide(both, approval.approvalId(), true, "sha256:other-action", "wrong action"));

            Approval decided = manager.decide(both, approval.approvalId(), true, approval.actionHash(), "verified");
            assertThat(decided.status()).isEqualTo(Approval.ApprovalStatus.APPROVED);
            assertThat(decided.decidedBy()).isEqualTo(both);
            assertThat(decided.decisionReason()).isEqualTo("verified");
            assertThat(decided.requestedBy()).isEqualTo(requester);
            assertThat(decided.agentId()).isEqualTo("api-agent");
            assertThat(decided.resourceType()).isEqualTo("project");
            assertThat(decided.resourceId()).isEqualTo("P100");
            assertThat(manager.consume(approval.approvalId(), approval.actionHash()).status())
                    .isEqualTo(Approval.ApprovalStatus.CONSUMED);
            assertThatThrownBy(() -> manager.decide(both, approval.approvalId(), true, approval.actionHash(), "again"))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        } finally {
            manager.close();
        }
    }

    @Test
    void approvalRejectsRequesterMetadataThatDoesNotMatchTheRun() {
        InMemorySessionStore store = new InMemorySessionStore();
        Actor requester = new Actor("tenant-a", "alice", Set.of(), null);
        Actor impostor = new Actor("tenant-a", "mallory", Set.of(), null);
        Session session = store.createSession(requester, null);
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("create").authorizationMode("controlled").actor(requester).build();
        Run run = new Run("approval-binding-run", session.sessionId(), null, "api-agent", RunStatus.WAITING_APPROVAL,
                request, "sha256:config", 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(run);
        java.util.concurrent.ScheduledExecutorService scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        ApprovalManager manager = new ApprovalManager(store, scheduler);
        try {
            Approval approval = manager.request(new ApprovalRequest(run.runId(), "call-api", "power:api-create",
                    Map.of(), "sha256:action", java.time.Instant.now().plusSeconds(30), impostor,
                    "api-agent", null, null), Duration.ofSeconds(30)).approval();
            Actor admin = new Actor("tenant-a", "admin", Set.of("super-agent:admin"), null);
            assertPermissionDenied(() -> manager.decide(admin, approval.approvalId(), true, approval.actionHash(), "approved"));
        } finally {
            manager.close();
        }
    }

    @Test
    void approvalDecisionReasonsAreRedactedBeforePersistence() {
        InMemorySessionStore store = new InMemorySessionStore();
        Actor requester = new Actor("tenant-a", "alice", Set.of(), null);
        Session session = store.createSession(requester, null);
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("create").authorizationMode("controlled").actor(requester).build();
        Run run = new Run("approval-reason-run", session.sessionId(), null, "api-agent", RunStatus.WAITING_APPROVAL,
                request, "sha256:config", 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(run);
        java.util.concurrent.ScheduledExecutorService scheduler = java.util.concurrent.Executors.newSingleThreadScheduledExecutor();
        ApprovalManager manager = new ApprovalManager(store, scheduler);
        Actor admin = new Actor("tenant-a", "admin", Set.of("super-agent:admin"), null);
        try {
            Approval secret = requestApproval(manager, run, requester, "call-secret");
            Approval normal = requestApproval(manager, run, requester, "call-normal");
            Approval absent = requestApproval(manager, run, requester, "call-null");

            manager.decide(admin, secret.approvalId(), true, secret.actionHash(), "password=secret-value");
            manager.decide(admin, normal.approvalId(), true, normal.actionHash(), "verified");
            manager.decide(admin, absent.approvalId(), true, absent.actionHash(), null);

            assertThat(store.getApproval(secret.approvalId()).orElseThrow().decisionReason())
                    .isEqualTo("password=[REDACTED]");
            assertThat(store.getApproval(normal.approvalId()).orElseThrow().decisionReason()).isEqualTo("verified");
            assertThat(store.getApproval(absent.approvalId()).orElseThrow().decisionReason()).isNull();
            assertThat(store.eventsAfter(run.runId(), 0).stream()
                    .filter(event -> "tool.approval.decided".equals(event.type()))
                    .map(event -> String.valueOf(event.payload().get("reason"))))
                    .containsExactlyInAnyOrder("password=[REDACTED]", "verified", "");
        } finally {
            manager.close();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void approvalCancellationRedactsPersistedReasonForAtomicAndFallbackStores(boolean atomic) {
        InMemorySessionStore delegate = new InMemorySessionStore();
        SessionStore store = atomic ? delegate : (SessionStore) Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[]{SessionStore.class}, (proxy, method, args) -> {
                    if ("supportsAtomicApprovalLifecycle".equals(method.getName())) return false;
                    if ("expireRunApprovals".equals(method.getName())) return List.of();
                    return method.invoke(delegate, args);
                });
        Actor requester = new Actor("tenant-a", "alice", Set.of(), null);
        Session session = delegate.createSession(requester, null);
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("create").authorizationMode("controlled").actor(requester).build();
        Run run = new Run("approval-cancel-reason-run", session.sessionId(), null, "api-agent", RunStatus.WAITING_APPROVAL,
                request, "sha256:config", 0, java.time.Instant.now(), java.time.Instant.now(), null);
        delegate.createRun(run);
        ApprovalManager manager = new ApprovalManager(store);
        try {
            ApprovalManager.PendingApproval pending = manager.request(new ApprovalRequest(run.runId(), "call-api",
                    "power:api-create", Map.of("project-id", "P100"), "sha256:call-api",
                    java.time.Instant.now().plusSeconds(30), requester, run.agentId(), "project", "P100"),
                    Duration.ofSeconds(30));
            Approval approval = pending.approval();
            AuditRedactor redactor = new AuditRedactor(null);

            manager.cancelRun(run.runId(), "password=secret-value", redactor);

            assertThat(pending.decision().join()).isFalse();
            Approval expired = delegate.getApproval(approval.approvalId()).orElseThrow();
            assertThat(expired.status()).isEqualTo(Approval.ApprovalStatus.EXPIRED);
            assertThat(expired.decisionReason()).isEqualTo("password=[REDACTED]");
            if (atomic) {
                assertThat(delegate.eventsAfter(run.runId(), 0).stream()
                        .filter(event -> "tool.approval.decided".equals(event.type()))
                        .map(event -> String.valueOf(event.payload().get("reason"))))
                        .containsExactly("password=[REDACTED]");
            }
        } finally {
            manager.close();
        }
    }

    @Test
    void runtimeConfiguresApprovalManagerWithItsDataPolicy() throws Exception {
        SdkConfig config = config();
        config.getSecurity().getDataPolicy().setDeny(new ArrayList<>(List.of("reason")));
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        ApprovalManager manager = new ApprovalManager(store);
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) ->
                ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "created"));
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                manager, new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("controlled").build());
        awaitStatus(handle.runId(), RunStatus.WAITING_APPROVAL);
        Approval approval = pendingApproval(handle.runId());
        manager.decide(APPROVER, approval.approvalId(), true, approval.actionHash(), "password=secret-value");
        awaitTerminal(handle.runId());

        assertThat(store.getApproval(approval.approvalId()).orElseThrow().decisionReason())
                .isEqualTo("password=[REDACTED]");
        assertThat(store.eventsAfter(handle.runId(), 0).stream()
                .filter(event -> "tool.approval.decided".equals(event.type()))
                .map(event -> String.valueOf(event.payload().get("reason")))).containsExactly("[REDACTED]");
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
    }

    @Test
    void durableCancellationAfterApprovalConsumptionPreventsToolDispatch() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        InMemorySessionStore delegate = new InMemorySessionStore();
        AtomicBoolean cancelledAfterConsumption = new AtomicBoolean();
        SessionStore store = (SessionStore) Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[]{SessionStore.class}, (proxy, method, args) -> {
                    Object result = method.invoke(delegate, args);
                    if ("consumeApproval".equals(method.getName())
                            && cancelledAfterConsumption.compareAndSet(false, true)) {
                        Approval consumed = (Approval) result;
                        delegate.requestRunCancellation(consumed.runId(), "cancel after consumption");
                    }
                    return result;
                });
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "late"), "late");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("controlled").build());
        awaitStatus(handle.runId(), RunStatus.WAITING_APPROVAL);
        Approval approval = pendingApproval(handle.runId());
        runtime.approvals().decide(APPROVER, approval.approvalId(), true, approval.actionHash(), "approved");
        awaitTerminal(handle.runId());

        assertThat(cancelledAfterConsumption).isTrue();
        assertThat(store.getApproval(approval.approvalId()).orElseThrow().status())
                .isEqualTo(Approval.ApprovalStatus.CONSUMED);
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(calls).hasValue(0);
        assertThat(store.listToolExecutions(handle.runId())).isEmpty();
    }

    @Test
    void durableCancellationAtDispatchAdmissionPreventsPhysicalDispatch() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        InMemorySessionStore delegate = new InMemorySessionStore();
        AtomicBoolean cancelledAtAdmission = new AtomicBoolean();
        SessionStore store = (SessionStore) Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[]{SessionStore.class}, (proxy, method, args) -> {
                    if ("saveToolExecution".equals(method.getName()) && args.length == 3
                            && ((ToolExecution) args[0]).dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED
                            && cancelledAtAdmission.compareAndSet(false, true)) {
                        delegate.requestRunCancellation(((ToolExecution) args[0]).runId(), "cancel at dispatch admission");
                    }
                    return method.invoke(delegate, args);
                });
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "late"), "late");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("controlled").build());
        awaitStatus(handle.runId(), RunStatus.WAITING_APPROVAL);
        Approval approval = pendingApproval(handle.runId());
        runtime.approvals().decide(APPROVER, approval.approvalId(), true, approval.actionHash(), "approved");
        awaitTerminal(handle.runId());

        assertThat(cancelledAtAdmission).isTrue();
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(calls).hasValue(0);
        assertThat(store.listToolExecutions(handle.runId())).singleElement().satisfies(execution -> {
            assertThat(execution.dispatchPhase()).isEqualTo(ToolExecution.DispatchPhase.INTENT_PERSISTED);
            assertThat(execution.status()).isEqualTo(ToolExecution.ExecutionStatus.PENDING);
        });
        assertThat(store.getToolOutcome(handle.runId(), approval.toolCallId())).isEmpty();
    }

    @ParameterizedTest
    @EnumSource(value = RunStatus.class, names = {"WAITING_APPROVAL", "RUNNING", "CANCEL_REQUESTED"},
            mode = EnumSource.Mode.EXCLUDE)
    void approvedToolDoesNotDispatchFromNonRunnableState(RunStatus blockedStatus) throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        InMemorySessionStore delegate = new InMemorySessionStore();
        AtomicReference<RunStatus> observedStatus = new AtomicReference<>();
        AtomicInteger postConsumptionReads = new AtomicInteger();
        CountDownLatch guardHandled = new CountDownLatch(1);
        SessionStore store = (SessionStore) Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[]{SessionStore.class}, (proxy, method, args) -> {
                    Object result = method.invoke(delegate, args);
                    if ("consumeApproval".equals(method.getName())) {
                        Approval consumed = (Approval) result;
                        Run current = delegate.getRun(consumed.runId()).orElseThrow();
                        delegate.updateRun(new Run(current.runId(), current.sessionId(), current.parentRunId(),
                                current.agentId(), blockedStatus, current.request(), current.configFingerprint(),
                                current.sequence(), current.createdAt(), java.time.Instant.now(), null));
                        observedStatus.set(blockedStatus);
                    }
                    if ("getRun".equals(method.getName()) && observedStatus.get() != null
                            && postConsumptionReads.incrementAndGet() == 2) {
                        guardHandled.countDown();
                    }
                    return result;
                });
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "late"), "late");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("controlled").build());
        awaitStatus(handle.runId(), RunStatus.WAITING_APPROVAL);
        Approval approval = pendingApproval(handle.runId());
        runtime.approvals().decide(APPROVER, approval.approvalId(), true, approval.actionHash(), "approved");
        assertThat(guardHandled.await(2, TimeUnit.SECONDS))
                .as("post-consumption reads: %s", postConsumptionReads.get()).isTrue();
        if (blockedStatus != RunStatus.OUTCOME_UNKNOWN) awaitTerminal(handle.runId());

        RunStatus expectedStatus = blockedStatus == RunStatus.QUEUED || blockedStatus == RunStatus.DISPATCHING
                ? RunStatus.FAILED : blockedStatus;
        assertThat(observedStatus).hasValue(blockedStatus);
        assertThat(store.getApproval(approval.approvalId()).orElseThrow().status())
                .isEqualTo(Approval.ApprovalStatus.CONSUMED);
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(expectedStatus);
        assertThat(calls).hasValue(0);
        assertThat(store.listToolExecutions(handle.runId())).isEmpty();
    }

    @Test
    void repeatedToolCallIdsInDifferentRunsDoNotReuseResultsOrBypassApproval() throws Exception {
        Fixture fixture = fixture();
        AtomicInteger calls = new AtomicInteger();
        fixture.powers.register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "api-" + calls.get()), "created");
        });
        runtime = fixture.runtime;

        RunHandle automatic = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("创建 API 测试")
                .context("project_id", "P100").authorizationMode("auto-approved").build());
        awaitTerminal(automatic.runId());
        assertThat(runtime.store().getRun(automatic.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls).hasValue(1);

        RunHandle controlled = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("创建 API 测试")
                .context("project_id", "P100").authorizationMode("controlled").build());
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline
                && runtime.store().getRun(controlled.runId()).orElseThrow().status() != RunStatus.WAITING_APPROVAL) {
            Thread.sleep(20);
        }
        assertThat(runtime.store().getRun(controlled.runId()).orElseThrow().status()).isEqualTo(RunStatus.WAITING_APPROVAL);
        assertThat(calls).hasValue(1);
        Approval approval = runtime.store().listApprovals(controlled.runId()).stream()
                .filter(item -> item.status() == Approval.ApprovalStatus.PENDING).findFirst().orElseThrow();
        runtime.approvals().decide(APPROVER, approval.approvalId(), true, approval.actionHash(), "approved");
        awaitTerminal(controlled.runId());
        assertThat(runtime.store().getRun(controlled.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls).hasValue(2);
    }

    @Test
    void preservesAssistantToolCallsInStreamingFollowUpRequest() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        InMemorySessionStore store = new InMemorySessionStore();
        RecordingMockModelProvider provider = new RecordingMockModelProvider();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) ->
                ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "created"));
        runtime = new AgentRuntime(graph, Map.of("default", provider), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("创建 API 测试")
                .authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(provider.requests).hasSize(2);
        List<ModelMessage> followUp = provider.requests.get(1).messages();
        assertThat(followUp).extracting(ModelMessage::role).containsExactly("system", "user", "assistant", "tool");
        assertThat(followUp.get(2).toolCalls()).containsExactly(new ModelToolCall("call-api-agent", "power:api-create",
                Map.of("project-id", "P100", "name", "登录接口")));
        assertThat(followUp.get(3).toolCallId()).isEqualTo("call-api-agent");
        assertThat(followUp.get(3).name()).isEqualTo("power:api-create");
    }

    @Test
    void emitsStreamingDeltasBeforeCompletionAndClosesStream() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicBoolean waiting = new AtomicBoolean();
        ModelProvider streaming = new ModelProvider() {
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }
            @Override public ModelResponse complete(ModelRequest request) { throw new AssertionError("streaming provider used complete()"); }
            @Override public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                return java.util.stream.Stream.of(ModelEvent.delta("partial"),
                                ModelEvent.completed(ModelResponse.text("done")))
                        .peek(event -> {
                            if ("completed".equals(event.type()) && waiting.compareAndSet(false, true)) {
                                try {
                                    release.await();
                                } catch (InterruptedException error) {
                                    Thread.currentThread().interrupt();
                                    throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Interrupted");
                                }
                            }
                        })
                        .onClose(closed::countDown);
            }
        };
        runtime = new AgentRuntime(graph, Map.of("default", streaming), new PowerRegistry(), store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().message("stream").authorizationMode("auto-approved").build());
        awaitEvent(handle.runId(), "message.delta");

        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        release.countDown();
        awaitTerminal(handle.runId());
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.eventsAfter(handle.runId(), 0).stream().filter(event -> "message.delta".equals(event.type()))
                .map(event -> String.valueOf(event.payload().get("delta")))).containsExactly("partial");
    }

    @Test
    void cancellationInterruptsAndClosesActiveModelStream() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger events = new AtomicInteger();
        ModelProvider streaming = new ModelProvider() {
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }
            @Override public ModelResponse complete(ModelRequest request) { throw new AssertionError("streaming provider used complete()"); }
            @Override public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                return java.util.stream.Stream.<ModelEvent>generate(() -> {
                    if (events.getAndIncrement() == 0) return ModelEvent.delta("partial");
                    try {
                        new CountDownLatch(1).await();
                    } catch (InterruptedException error) {
                        interrupted.countDown();
                        Thread.currentThread().interrupt();
                        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Interrupted");
                    }
                    return ModelEvent.completed(ModelResponse.text("late"));
                }).onClose(closed::countDown);
            }
        };
        runtime = new AgentRuntime(graph, Map.of("default", streaming), new PowerRegistry(), store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().message("stream").authorizationMode("auto-approved").build());
        awaitEvent(handle.runId(), "message.delta");
        runtime.cancel(handle.runId());
        awaitTerminal(handle.runId());

        assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void timeoutInterruptsAndClosesActiveModelStream() throws Exception {
        SdkConfig config = config();
        config.getAgents().get("supervisor").getLimits().setTimeout("100ms");
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch interrupted = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        AtomicInteger events = new AtomicInteger();
        ModelProvider streaming = new ModelProvider() {
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }
            @Override public ModelResponse complete(ModelRequest request) { throw new AssertionError("streaming provider used complete()"); }
            @Override public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                return java.util.stream.Stream.<ModelEvent>generate(() -> {
                    if (events.getAndIncrement() == 0) return ModelEvent.delta("partial");
                    try {
                        new CountDownLatch(1).await();
                    } catch (InterruptedException error) {
                        interrupted.countDown();
                        Thread.currentThread().interrupt();
                        throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Interrupted");
                    }
                    return ModelEvent.completed(ModelResponse.text("late"));
                }).onClose(closed::countDown);
            }
        };
        runtime = new AgentRuntime(graph, Map.of("default", streaming), new PowerRegistry(), store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().message("stream").authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(closed.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.TIMED_OUT);
    }

    @Test
    void rejectsModelStreamWithoutCompletedResponse() throws Exception {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config());
        InMemorySessionStore store = new InMemorySessionStore();
        ModelProvider streaming = new ModelProvider() {
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }
            @Override public ModelResponse complete(ModelRequest request) { throw new AssertionError("streaming provider used complete()"); }
            @Override public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                return java.util.stream.Stream.of(ModelEvent.delta("partial"));
            }
        };
        runtime = new AgentRuntime(graph, Map.of("default", streaming), new PowerRegistry(), store,
                new ApprovalManager(store), new ObjectMapper());

        RunHandle handle = runtime.start(TaskRequest.builder().message("stream").authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());

        Run run = store.getRun(handle.runId()).orElseThrow();
        assertThat(run.status()).isEqualTo(RunStatus.FAILED);
        assertThat(run.error().getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
    }

    @Test
    void timesOutSlowModelRequest() throws Exception {
        SdkConfig config = config();
        config.getAgents().get("supervisor").getLimits().setTimeout("100ms");
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        ApprovalManager approvals = new ApprovalManager(store);
        ModelProvider slow = new ModelProvider() {
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }
            @Override public ModelResponse complete(ModelRequest request) {
                try { Thread.sleep(5_000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return ModelResponse.text("too late");
            }
            @Override public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                try { Thread.sleep(5_000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                return java.util.stream.Stream.of(ModelEvent.completed(ModelResponse.text("too late")));
            }
        };
        runtime = new AgentRuntime(graph, Map.of("default", slow), new PowerRegistry(), store, approvals, new ObjectMapper());
        RunHandle handle = runtime.start(TaskRequest.builder().message("slow").authorizationMode("auto-approved").build());
        awaitTerminal(handle.runId());
        assertThat(runtime.store().getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.TIMED_OUT);
    }

    @Test
    void closeCancelsActiveRunsAndWaitsForWorkers() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch interrupted = new CountDownLatch(1);
        ModelProvider blocking = new ModelProvider() {
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }
            @Override public ModelResponse complete(ModelRequest request) {
                entered.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException error) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return ModelResponse.text("late");
            }
            @Override public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                entered.countDown();
                try {
                    new CountDownLatch(1).await();
                } catch (InterruptedException error) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                }
                return java.util.stream.Stream.of(ModelEvent.completed(ModelResponse.text("late")));
            }
        };
        runtime = new AgentRuntime(graph, Map.of("default", blocking), new PowerRegistry(), store,
                new ApprovalManager(store), new ObjectMapper());
        RunHandle handle = runtime.start(TaskRequest.builder().message("slow").authorizationMode("auto-approved").build());
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();

        runtime.close(Duration.ofSeconds(2));

        assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
        assertThatThrownBy(() -> runtime.start(TaskRequest.builder().message("late").build()))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
    }

    @Test
    void parentCancellationReachesChildRun() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        ApprovalManager approvals = new ApprovalManager(store);
        ModelProvider slowChild = new ModelProvider() {
            private final MockModelProvider mock = new MockModelProvider();
            @Override public ModelCapabilities capabilities() { return ModelCapabilities.defaults(); }
            @Override public ModelResponse complete(ModelRequest request) {
                if ("api-agent".equals(request.metadata().get("agentId"))) {
                    try { Thread.sleep(5_000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                return mock.complete(request);
            }
            @Override public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                if ("api-agent".equals(request.metadata().get("agentId"))) {
                    try { Thread.sleep(5_000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
                }
                return mock.completeStream(request);
            }
        };
        runtime = new AgentRuntime(graph, Map.of("default", slowChild), new PowerRegistry(), store, approvals, new ObjectMapper());
        RunHandle handle = runtime.start(TaskRequest.builder().message("创建登录 API 和 UI 测试").authorizationMode("auto-approved").build());
        AtomicReference<String> childId = new AtomicReference<>();
        long deadline = System.currentTimeMillis() + 2_000;
        while (System.currentTimeMillis() < deadline && childId.get() == null) {
            childId.set(store.listRuns(handle.sessionId()).stream()
                    .filter(run -> run.parentRunId() != null && "api-agent".equals(run.agentId()))
                    .map(Run::runId).findFirst().orElse(null));
            Thread.sleep(10);
        }
        assertThat(childId.get()).isNotNull();
        runtime.cancel(handle.runId());
        awaitTerminal(handle.runId());
        awaitTerminal(childId.get());
        assertThat(store.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
        assertThat(store.getRun(childId.get()).orElseThrow().status()).isEqualTo(RunStatus.CANCELLED);
    }

    @Test
    void runTimeoutExpiresPendingApprovalBeforeTerminalTransition() throws Exception {
        SdkConfig config = config();
        config.getRuntime().setTimeout("150ms");
        Fixture fixture = fixture(config);
        AtomicInteger calls = new AtomicInteger();
        fixture.powers.register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "late"), "late");
        });
        runtime = fixture.runtime;

        RunHandle handle = runtime.start(TaskRequest.builder().entryAgent("api-agent").message("create")
                .authorizationMode("controlled").build());
        awaitEvent(handle.runId(), "tool.approval.requested");
        awaitTerminal(handle.runId());

        Run run = runtime.store().getRun(handle.runId()).orElseThrow();
        List<Approval> approvals = runtime.store().listApprovals(handle.runId());
        assertThat(approvals).hasSize(1);
        Approval approval = approvals.get(0);
        List<AgentEvent> events = runtime.store().eventsAfter(handle.runId(), 0);
        assertThat(run.status()).isEqualTo(RunStatus.TIMED_OUT);
        assertThat(run.error().getCode()).isEqualTo(ErrorCode.RUN_TIMEOUT);
        assertThat(approval.status()).isEqualTo(Approval.ApprovalStatus.EXPIRED);
        assertThat(approval.decisionReason()).isEqualTo("Run timed out");
        assertThat(calls).hasValue(0);
        assertThat(events).extracting(AgentEvent::type)
                .containsSubsequence("tool.approval.decided", "run.timed_out");
    }

    @Test
    void marksTimedOutToolOutcomeUnknown() throws Exception {
        SdkConfig config = config();
        config.getPowers().get("api-create").getPolicy().put("timeout", "50ms");
        Fixture fixture = fixture(config);
        fixture.powers.register("api-create", (ctx, input) -> {
            try { Thread.sleep(5_000); } catch (InterruptedException ignored) { Thread.currentThread().interrupt(); }
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "late"), "late");
        });
        fixture.powers.register("ui-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of("id", "ui"), "ok"));
        fixture.powers.register("case-list-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of("id", "flow"), "ok"));
        runtime = fixture.runtime;
        RunHandle handle = runtime.start(TaskRequest.builder().message("创建登录 API 和 UI 测试").authorizationMode("auto-approved").build());
        awaitStatus(handle.runId(), RunStatus.OUTCOME_UNKNOWN);
        Run child = runtime.store().listRuns(handle.sessionId()).stream().filter(run -> "api-agent".equals(run.agentId())).findFirst().orElseThrow();
        assertThat(child.status()).isEqualTo(RunStatus.OUTCOME_UNKNOWN);
        assertThat(runtime.store().listToolExecutions(child.runId())).anyMatch(execution -> execution.status() == ToolExecution.ExecutionStatus.UNKNOWN);
    }

    @Test
    void duplicateIdempotencyKeyReturnsSameRun() {
        Fixture fixture = fixture();
        fixture.powers.register("api-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of(), "ok"));
        fixture.powers.register("ui-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of(), "ok"));
        fixture.powers.register("case-list-create", (ctx, input) -> ToolResult.success(ctx.toolCallId(), Map.of(), "ok"));
        runtime = fixture.runtime;
        RunHandle first = runtime.start(TaskRequest.builder().message("same").idempotencyKey("same-key").authorizationMode("auto-approved").build());
        RunHandle second = runtime.start(TaskRequest.builder().message("same").idempotencyKey("same-key").authorizationMode("auto-approved").build());
        assertThat(second.runId()).isEqualTo(first.runId());
    }

    @Test
    void restartRecoveryDoesNotBlindlyRerunInterruptedWork() {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.createSession(Actor.system(), "restart-session");
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).message("interrupted").authorizationMode("auto-approved").build();
        Run queued = new Run("queued-run", session.sessionId(), null, "supervisor", RunStatus.QUEUED, request,
                graph.configFingerprint(), 0, java.time.Instant.now(), java.time.Instant.now(), null);
        Run dispatching = new Run("dispatch-run", session.sessionId(), null, "supervisor", RunStatus.DISPATCHING, request,
                graph.configFingerprint(), 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(queued);
        store.createRun(dispatching);
        store.saveToolExecution(new ToolExecution("call-1", "dispatch-run", "power:api-create", "power:api-create",
                Map.of(), "dispatch-run:call-1", ToolExecution.DispatchPhase.DISPATCH_STARTED,
                ToolExecution.ExecutionStatus.RUNNING, null, java.time.Instant.now(), java.time.Instant.now()));
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), new PowerRegistry(), store,
                new ApprovalManager(store), new ObjectMapper());
        assertThat(store.getRun("queued-run").orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(store.getRun("queued-run").orElseThrow().error().getCode()).isEqualTo(ErrorCode.RUNTIME_RESTARTED);
        assertThat(store.getRun("dispatch-run").orElseThrow().status()).isEqualTo(RunStatus.OUTCOME_UNKNOWN);
        assertThat(store.getToolExecution("dispatch-run", "call-1").orElseThrow().status()).isEqualTo(ToolExecution.ExecutionStatus.UNKNOWN);
    }

    @Test
    void restartDoesNotResumeUnknownOutcomeWithoutReconciliation() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.createSession(Actor.system(), "unknown-restart-session");
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("interrupted").authorizationMode("auto-approved").build();
        Run run = new Run("unknown-run", session.sessionId(), null, "api-agent", RunStatus.OUTCOME_UNKNOWN, request,
                graph.configFingerprint(), 0, java.time.Instant.now(), java.time.Instant.now(), null);
        ModelToolCall call = new ModelToolCall("call-api", "power:api-create",
                Map.of("project-id", "P100", "name", "登录接口"));
        store.createRun(run);
        store.saveCheckpoint(new RunCheckpoint(run.runId(), graph.configFingerprint(), "api-agent", 0, 0,
                List.of(ModelMessage.system("api"), ModelMessage.user(request.message())), List.of(call), 0,
                Map.of(), java.time.Instant.now().plusSeconds(30)));
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "created");
        });
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper(), executor, scheduler);
        executor.submit(() -> { }).get(5, TimeUnit.SECONDS);

        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.OUTCOME_UNKNOWN);
        assertThat(store.eventsAfter(run.runId(), 0)).noneMatch(event -> "run.resumed".equals(event.type()));
        assertThat(calls).hasValue(0);
        RunLease lease = store.acquireRunLease(run.runId(), "after-recovery", Duration.ofSeconds(5)).orElseThrow();
        assertThat(store.renewRunLease(lease, Duration.ofSeconds(5))).isPresent();
        store.releaseRunLease(lease);
    }

    @Test
    void restartRestoresPendingApprovalAndConsumesItOnce() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.createSession(Actor.system(), "approval-restart-session");
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("创建 API 测试").authorizationMode("controlled").build();
        ModelToolCall call = new ModelToolCall("call-api", "power:api-create",
                Map.of("project-id", "P100", "name", "登录接口"));
        Run run = new Run("approval-run", session.sessionId(), null, "api-agent", RunStatus.WAITING_APPROVAL,
                request, graph.configFingerprint(), 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(run);
        store.saveCheckpoint(new RunCheckpoint(run.runId(), graph.configFingerprint(), "api-agent", 0, 0,
                List.of(ModelMessage.system("api"), ModelMessage.user(request.message())), List.of(call), 0,
                Map.of(), java.time.Instant.now().plusSeconds(30)));
        String actionHash = actionHash(graph, run, call);
        Approval approval = new Approval("approval-1", run.runId(), call.id(), call.name(), actionHash,
                Approval.ApprovalStatus.PENDING, java.time.Instant.now().plusSeconds(30), "写操作需要审批");
        store.createApproval(approval);
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "created");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        runtime.approvals().decide(APPROVER, approval.approvalId(), true, actionHash, "approved");
        awaitTerminal(run.runId());

        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls).hasValue(1);
        assertThat(store.getApproval(approval.approvalId()).orElseThrow().status()).isEqualTo(Approval.ApprovalStatus.CONSUMED);
        assertThat(store.getCheckpoint(run.runId())).isEmpty();
    }

    @Test
    void restartResumesAlreadyApprovedActionWithoutDuplicatingExecution() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.createSession(Actor.system(), "approved-restart-session");
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("创建 API 测试").authorizationMode("controlled").build();
        ModelToolCall call = new ModelToolCall("call-api", "power:api-create",
                Map.of("project-id", "P100", "name", "登录接口"));
        Run run = new Run("approved-run", session.sessionId(), null, "api-agent", RunStatus.WAITING_APPROVAL,
                request, graph.configFingerprint(), 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(run);
        store.saveCheckpoint(new RunCheckpoint(run.runId(), graph.configFingerprint(), "api-agent", 0, 0,
                List.of(ModelMessage.system("api"), ModelMessage.user(request.message())), List.of(call), 0,
                Map.of(), java.time.Instant.now().plusSeconds(30)));
        String actionHash = actionHash(graph, run, call);
        store.createApproval(new Approval("approval-2", run.runId(), call.id(), call.name(), actionHash,
                Approval.ApprovalStatus.APPROVED, java.time.Instant.now().plusSeconds(30), "写操作需要审批"));
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "created");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        awaitTerminal(run.runId());
        assertThat(store.getRun(run.runId()).orElseThrow().status()).as("run error: %s", store.getRun(run.runId()).orElseThrow().error() == null ? null
                : store.getRun(run.runId()).orElseThrow().error().getCode() + ": " + store.getRun(run.runId()).orElseThrow().error().getMessage()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls).hasValue(1);
    }

    @Test
    void restartRestoresRejectedApprovalWithoutExecutingTheTool() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.createSession(Actor.system(), "rejected-restart-session");
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("创建 API 测试").authorizationMode("controlled").build();
        ModelToolCall call = new ModelToolCall("call-api", "power:api-create",
                Map.of("project-id", "P100", "name", "登录接口"));
        Run run = new Run("rejected-run", session.sessionId(), null, "api-agent", RunStatus.WAITING_APPROVAL,
                request, graph.configFingerprint(), 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(run);
        store.saveCheckpoint(new RunCheckpoint(run.runId(), graph.configFingerprint(), "api-agent", 0, 0,
                List.of(ModelMessage.system("api"), ModelMessage.user(request.message())), List.of(call), 0,
                Map.of(), java.time.Instant.now().plusSeconds(30)));
        String actionHash = actionHash(graph, run, call);
        Approval approval = new Approval("approval-rejected", run.runId(), call.id(), call.name(), actionHash,
                Approval.ApprovalStatus.PENDING, java.time.Instant.now().plusSeconds(30), "写操作需要审批");
        store.createApproval(approval);
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "api-1"), "created");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        runtime.approvals().decide(APPROVER, approval.approvalId(), false, actionHash, "rejected");
        awaitTerminal(run.runId());

        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.FAILED);
        assertThat(store.getRun(run.runId()).orElseThrow().error().getCode()).isEqualTo(ErrorCode.APPROVAL_TIMEOUT);
        assertThat(calls).hasValue(0);
        assertThat(store.getApproval(approval.approvalId()).orElseThrow().status()).isEqualTo(Approval.ApprovalStatus.REJECTED);
        assertThat(store.getCheckpoint(run.runId())).isEmpty();
    }

    @Test
    void restartReusesPersistedToolResultInsteadOfDispatchingAgain() throws Exception {
        SdkConfig config = config();
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        Session session = store.createSession(Actor.system(), "result-restart-session");
        TaskRequest request = TaskRequest.builder().sessionId(session.sessionId()).entryAgent("api-agent")
                .message("创建 API 测试").authorizationMode("auto-approved").build();
        ModelToolCall call = new ModelToolCall("call-api", "power:api-create",
                Map.of("project-id", "P100", "name", "登录接口"));
        Run run = new Run("result-run", session.sessionId(), null, "api-agent", RunStatus.RUNNING,
                request, graph.configFingerprint(), 0, java.time.Instant.now(), java.time.Instant.now(), null);
        store.createRun(run);
        store.saveCheckpoint(new RunCheckpoint(run.runId(), graph.configFingerprint(), "api-agent", 0, 0,
                List.of(ModelMessage.system("api"), ModelMessage.user(request.message())), List.of(call), 0,
                Map.of(), java.time.Instant.now().plusSeconds(30)));
        store.saveToolExecution(new ToolExecution(call.id(), run.runId(), "power:api-create", call.name(), call.arguments(),
                run.runId() + ":" + call.id(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.SUCCEEDED,
                "{\"ok\":true,\"data\":{\"id\":\"api-1\"},\"summary\":\"created\",\"artifacts\":null,\"usage\":{}}",
                java.time.Instant.now(), java.time.Instant.now()));
        AtomicInteger calls = new AtomicInteger();
        PowerRegistry powers = new PowerRegistry().register("api-create", (ctx, input) -> {
            calls.incrementAndGet();
            return ToolResult.success(ctx.toolCallId(), Map.of("id", "duplicate"), "duplicate");
        });
        runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store,
                new ApprovalManager(store), new ObjectMapper());

        awaitTerminal(run.runId());
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(calls).hasValue(0);
    }

    private String actionHash(CompiledAgentGraph graph, Run run, ModelToolCall call) {
        Map<String, Object> action = new java.util.LinkedHashMap<>();
        action.put("runId", run.runId());
        action.put("actor", run.request().actor());
        action.put("agentId", run.agentId());
        action.put("tool", call.name());
        action.put("arguments", call.arguments());
        action.put("authorization", run.request().authorizationMode());
        action.put("resourceType", "project");
        action.put("resourceId", String.valueOf(call.arguments().get("project-id")));
        action.put("configFingerprint", graph.configFingerprint());
        try {
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(CanonicalJson.stringify(new ObjectMapper(), action).getBytes(StandardCharsets.UTF_8));
            return "sha256:" + java.util.HexFormat.of().formatHex(digest);
        } catch (Exception error) {
            throw new AssertionError(error);
        }
    }

    private void approveUntilTerminal(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 10_000;
        while (System.currentTimeMillis() < deadline) {
            runtime.store().listRuns(runtime.store().getRun(runId).orElseThrow().sessionId()).stream()
                    .flatMap(run -> runtime.store().listApprovals(run.runId()).stream())
                    .filter(approval -> approval.status() == Approval.ApprovalStatus.PENDING)
                    .forEach(approval -> runtime.decideApproval(APPROVER, approval.approvalId(), true, approval.actionHash(), "approved"));
            if (runtime.store().getRun(runId).map(run -> List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())).orElse(false)) return;
            Thread.sleep(25);
        }
        throw new AssertionError("Run did not finish: " + runId + " status=" + runtime.store().getRun(runId).map(Run::status).orElse(null)
                + " events=" + runtime.store().eventsAfter(runId, 0));
    }

    private void awaitTerminal(String runId) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (runtime.store().getRun(runId).map(run -> List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())).orElse(false)) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not finish: " + runId + " status=" + runtime.store().getRun(runId).map(Run::status).orElse(null)
                + " events=" + runtime.store().eventsAfter(runId, 0));
    }

    private SdkConfig config() {
        return new ConfigLoader().load(new ByteArrayInputStream(YAML.getBytes(StandardCharsets.UTF_8)));
    }

    private Fixture fixture() { return fixture(config()); }

    private Fixture fixture(SdkConfig config) {
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        InMemorySessionStore store = new InMemorySessionStore();
        ApprovalManager approvals = new ApprovalManager(store, java.util.concurrent.Executors.newSingleThreadScheduledExecutor(),
                new DefaultRuntimeAccessPolicy(), graph.security().getApproval());
        PowerRegistry powers = new PowerRegistry();
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", new MockModelProvider()), powers, store, approvals, new ObjectMapper());
        return new Fixture(runtime, powers);
    }

    private static ModelProvider directPowerProvider(String toolName) {
        return new MockModelProvider() {
            @Override
            public ModelResponse complete(ModelRequest request) {
                if (request.messages().stream().anyMatch(message -> "tool".equals(message.role()))) {
                    return ModelResponse.text("done");
                }
                return new ModelResponse("", List.of(new ModelToolCall("direct-call", toolName,
                        Map.of("project-id", "P100", "name", "登录接口"))), Map.of());
            }
        };
    }

    private static SdkConfig.PermissionRule permissionRule(String tool, String effect) {
        SdkConfig.PermissionRule rule = new SdkConfig.PermissionRule();
        rule.getMatch().setTools(List.of(tool));
        rule.setEffect(effect);
        return rule;
    }

    private Approval requestApproval(ApprovalManager manager, Run run, Actor requester, String toolCallId) {
        return manager.request(new ApprovalRequest(run.runId(), toolCallId, "power:api-create",
                Map.of("project-id", "P100"), "sha256:" + toolCallId, java.time.Instant.now().plusSeconds(30),
                requester, run.agentId(), "project", "P100"), Duration.ofSeconds(30)).approval();
    }

    private Approval pendingApproval(String runId) {
        return runtime.store().listApprovals(runId).stream()
                .filter(approval -> approval.status() == Approval.ApprovalStatus.PENDING)
                .findFirst().orElseThrow();
    }

    private void awaitStatus(String runId, RunStatus status) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (runtime.store().getRun(runId).orElseThrow().status() == status) return;
            Thread.sleep(20);
        }
        throw new AssertionError("Run did not reach " + status + ": " + runId + " events=" + runtime.store().eventsAfter(runId, 0));
    }

    private static void assertPermissionDenied(Runnable action) {
        assertThatThrownBy(action::run)
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.TOOL_PERMISSION_DENIED);
    }

    private void awaitEvent(String runId, String type) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (runtime.store().eventsAfter(runId, 0).stream().anyMatch(event -> type.equals(event.type()))) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Event did not arrive: " + type + " events=" + runtime.store().eventsAfter(runId, 0));
    }

    private static final class RecordingMockModelProvider extends MockModelProvider {
        private final List<ModelRequest> requests = new CopyOnWriteArrayList<>();

        @Override
        public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
            requests.add(request);
            return super.completeStream(request);
        }
    }

    private record Fixture(AgentRuntime runtime, PowerRegistry powers) { }

    private static final String YAML = """
            super-agent:
              name: runtime-test
              default-entry-agent: supervisor
              models:
                default:
                  provider: mock
                  source: none
                  id: mock
              authorization:
                default: controlled
                modes:
                  read-only:
                    description: read
                  controlled:
                    description: controlled
                  auto-approved:
                    description: auto
              security:
                permissions:
                  default: allow
              agents:
                supervisor:
                  description: supervisor
                  is-entry: true
                  prompt:
                    content: supervise
                  subagents: [api-agent, ui-agent]
                  powers: [case-list-create]
              subagents:
                api-agent:
                  description: api
                  prompt:
                    content: api
                  powers: [api-create]
                ui-agent:
                  description: ui
                  prompt:
                    content: ui
                  powers: [ui-create]
              powers:
                api-create:
                  description: api
                  input-schema:
                    type: object
                    required: [project-id, name]
                    properties:
                      project-id: {type: string}
                      name: {type: string}
                  handler: {type: bean, bean: api}
                  policy:
                    side-effect: write
                    idempotent: true
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
                ui-create:
                  description: ui
                  input-schema:
                    type: object
                    required: [project-id, name, page-url, selector]
                    properties:
                      project-id: {type: string}
                      name: {type: string}
                      page-url: {type: string}
                      selector: {type: string}
                  handler: {type: bean, bean: ui}
                  policy:
                    side-effect: write
                    idempotent: false
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
                case-list-create:
                  description: flow
                  input-schema:
                    type: object
                    required: [project-id, api-list, ui-list]
                    properties:
                      project-id: {type: string}
                      api-list: {type: array, items: {type: object}}
                      ui-list: {type: array, items: {type: object}}
                  handler: {type: bean, bean: flow}
                  policy:
                    side-effect: write
                    idempotent: true
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
            """;
}
