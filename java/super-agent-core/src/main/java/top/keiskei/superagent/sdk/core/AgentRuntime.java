package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.UndeclaredThrowableException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import java.util.stream.Stream;

public class AgentRuntime {
    private static final Duration RUN_LEASE_TTL = Duration.ofMinutes(2);
    private static final Duration RUN_LEASE_HEARTBEAT = Duration.ofSeconds(10);
    private static final Duration RUN_RECOVERY_SWEEP = Duration.ofSeconds(30);
    private static final int RUN_RECOVERY_BATCH_SIZE = 100;
    private static final Duration RESOURCE_WRITE_TTL = Duration.ofSeconds(30);
    private static final Duration RESOURCE_WRITE_HEARTBEAT = Duration.ofSeconds(10);
    private static final int MAX_SKILL_REFERENCES = 32;
    private static final int MAX_SKILL_REFERENCE_BYTES = 1024 * 1024;
    private final String ownerId = UUID.randomUUID().toString();
    private final CompiledAgentGraph graph;
    private final Map<String, ModelProvider> models;
    private final PowerRegistry powers;
    private final SkillProvider skills;
    private final McpClientRegistry mcps;
    private final SessionStore store;
    private final BinaryStore binaries;
    private final ApprovalManager approvals;
    private final RuntimeAccessPolicy accessPolicy;
    private final AuditRedactor auditRedactor;
    private final ObjectMapper mapper;
    private final ExecutorService executor;
    private final ScheduledExecutorService scheduler;
    private final Duration idempotencyRetention;
    private final Duration toolOutcomeReconciliationTimeout;
    private final Duration runtimeTimeout;
    private final Map<String, Map<String, ToolIdempotency>> businessIdempotencies = new ConcurrentHashMap<>();
    private final Map<String, Map<String, SkillReference>> loadedSkillReferences = new ConcurrentHashMap<>();
    private final Map<String, CancellationToken> cancellations = new ConcurrentHashMap<>();
    private final Map<String, ScheduledFuture<?>> timeouts = new ConcurrentHashMap<>();
    private final Map<String, RunLease> leases = new ConcurrentHashMap<>();
    private final AtomicReference<int[]> recoveryCursor = new AtomicReference<>(new int[] {0});
    private final List<ScheduledFuture<?>> periodicTasks = new ArrayList<>();
    private final java.util.concurrent.locks.ReentrantLock[] leaseLocks =
            new java.util.concurrent.locks.ReentrantLock[256];
    private final Map<String, List<String>> childRuns = new ConcurrentHashMap<>();
    private final Set<String> timedOutRuns = ConcurrentHashMap.newKeySet();
    private final Set<String> cancellationRequested = ConcurrentHashMap.newKeySet();
    private final Set<String> pendingReconciliations = ConcurrentHashMap.newKeySet();
    private final Set<String> resumingRuns = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean();

    public AgentRuntime(CompiledAgentGraph graph, Map<String, ModelProvider> models, PowerRegistry powers,
                        SessionStore store, ApprovalManager approvals, ObjectMapper mapper) {
        this(graph, models, powers, store, approvals, mapper, Executors.newCachedThreadPool(), Executors.newSingleThreadScheduledExecutor());
    }

    public AgentRuntime(CompiledAgentGraph graph, Map<String, ModelProvider> models, PowerRegistry powers,
                        SessionStore store, ApprovalManager approvals, ObjectMapper mapper, ExecutorService executor) {
        this(graph, models, powers, store, approvals, mapper, executor, Executors.newSingleThreadScheduledExecutor());
    }

    public AgentRuntime(CompiledAgentGraph graph, Map<String, ModelProvider> models, PowerRegistry powers,
                        SessionStore store, ApprovalManager approvals, ObjectMapper mapper, ExecutorService executor,
                        ScheduledExecutorService scheduler) {
        this(graph, models, powers, store, approvals, mapper, executor, scheduler, approvals.accessPolicy());
    }

    public AgentRuntime(CompiledAgentGraph graph, Map<String, ModelProvider> models, PowerRegistry powers,
                        SessionStore store, ApprovalManager approvals, ObjectMapper mapper, ExecutorService executor,
                        ScheduledExecutorService scheduler, RuntimeAccessPolicy accessPolicy) {
        this(graph, models, powers, store, approvals, mapper, executor, scheduler, accessPolicy, null, null);
    }

    public AgentRuntime(CompiledAgentGraph graph, Map<String, ModelProvider> models, PowerRegistry powers,
                        SessionStore store, ApprovalManager approvals, ObjectMapper mapper, ExecutorService executor,
                        ScheduledExecutorService scheduler, RuntimeAccessPolicy accessPolicy,
                        SkillProvider skills, McpClientRegistry mcps) {
        this(graph, models, powers, store, approvals, mapper, executor, scheduler, accessPolicy, skills, mcps, null);
    }

    public AgentRuntime(CompiledAgentGraph graph, Map<String, ModelProvider> models, PowerRegistry powers,
                        SessionStore store, ApprovalManager approvals, ObjectMapper mapper, ExecutorService executor,
                        ScheduledExecutorService scheduler, RuntimeAccessPolicy accessPolicy,
                        SkillProvider skills, McpClientRegistry mcps, BinaryStore binaries) {
        this.graph = graph;
        this.models = Map.copyOf(models);
        this.powers = powers;
        this.skills = skills == null ? new SkillProvider(graph.getClass().getClassLoader(), graph.skills()) : skills;
        this.mcps = mcps;
        this.store = store;
        this.binaries = binaries;
        this.approvals = approvals;
        this.accessPolicy = accessPolicy;
        this.auditRedactor = new AuditRedactor(graph.security().getDataPolicy());
        approvals.useAuditRedactor(auditRedactor);
        this.mapper = mapper.copy().findAndRegisterModules();
        this.idempotencyRetention = Durations.parse(graph.runtime().getIdempotencyRetention());
        this.toolOutcomeReconciliationTimeout = Durations.parse(
                graph.runtime().getToolOutcomeReconciliationTimeout());
        this.runtimeTimeout = Durations.parse(graph.runtime().getTimeout());
        this.executor = executor;
        this.scheduler = scheduler;
        for (int index = 0; index < leaseLocks.length; index++) leaseLocks[index] = new java.util.concurrent.locks.ReentrantLock();
        recoverInterruptedRuns();
        if (store.supportsRunLeases()) {
            periodicTasks.add(scheduler.scheduleWithFixedDelay(this::maintainLeases, RUN_LEASE_HEARTBEAT.toMillis(),
                    RUN_LEASE_HEARTBEAT.toMillis(), TimeUnit.MILLISECONDS));
            periodicTasks.add(scheduler.scheduleWithFixedDelay(this::recoverInterruptedRunsSafely, RUN_RECOVERY_SWEEP.toMillis(),
                    RUN_RECOVERY_SWEEP.toMillis(), TimeUnit.MILLISECONDS));
        }
        if (store.supportsBusinessIdempotency()) {
            periodicTasks.add(scheduler.scheduleWithFixedDelay(() -> {
                try {
                    store.deleteExpiredBusinessIdempotency(Instant.now());
                } catch (RuntimeException ignored) {
                }
            }, 1, 1, TimeUnit.HOURS));
        }
    }

    public RunHandle start(TaskRequest request) {
        if (closed.get()) throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Runtime is closed");
        requireStorageHealthy();
        String requestedAuthorization = request.authorizationMode();
        String authorization = normalizeAuthorization(request, true);
        if (!accessPolicy.canEnterAgent(request.actor(), request.entryAgent())) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Agent entry is not authorized: " + request.entryAgent());
        }
        TaskRequest authorized = withAuthorization(request, authorization);
        Session session = authorized.sessionId() == null
                ? store.createSession(authorized.actor(), authorized.idempotencyKey() == null ? UUID.randomUUID().toString() : authorized.idempotencyKey())
                : store.getSession(authorized.sessionId()).orElseThrow(() -> new SuperAgentException(ErrorCode.SESSION_NOT_FOUND, "Session not found"));
        if (!session.actor().tenantId().equals(authorized.actor().tenantId())) {
            throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Session belongs to another tenant");
        }
        validateAttachments(authorized, session);
        String runId = UUID.randomUUID().toString();
        Run run = new Run(runId, session.sessionId(), null, authorized.entryAgent(), RunStatus.QUEUED, authorized,
                graph.configFingerprint(), 0, Instant.now(), Instant.now(), null);
        Run created = store.createRun(run);
        if (!created.runId().equals(runId)) {
            return new RunHandle(created.runId(), created.sessionId(), created.status());
        }
        if (!tryClaimLease(runId)) {
            return new RunHandle(runId, session.sessionId(), RunStatus.QUEUED);
        }
        Map<String, Object> queued = new HashMap<>();
        queued.put("entryAgent", authorized.entryAgent());
        queued.put("requestedAuthorization", requestedAuthorization == null ? graph.defaultAuthorizationMode() : requestedAuthorization);
        queued.put("authorization", authorization);
        emit(runId, "run.queued", queued);
        executor.submit(() -> executeRun(run, authorized.entryAgent(), 0));
        return new RunHandle(runId, session.sessionId(), RunStatus.QUEUED);
    }

    private void validateAttachments(TaskRequest request, Session session) {
        if (request.attachmentIds().isEmpty()) return;
        if (binaries == null) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Attachment storage is not configured");
        }
        if (request.attachmentIds().size() > 8) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "A run accepts at most 8 attachments");
        }
        Set<String> seen = new LinkedHashSet<>();
        for (String id : request.attachmentIds()) {
            if (id == null || id.isBlank() || id.length() > 255 || !seen.add(id)) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Attachment IDs must be nonblank and unique");
            }
            AttachmentRef attachment = binaries.attachment(id).orElseThrow(() ->
                    new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Attachment not found or expired: " + id));
            if (!attachment.tenantId().equals(session.actor().tenantId())) {
                throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Attachment belongs to another tenant");
            }
            if (!attachment.sessionId().equals(session.sessionId())) {
                throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Attachment belongs to another session");
            }
        }
    }

    private ModelMessage userMessage(Run run, ModelProvider provider) {
        if (run.request().attachmentIds().isEmpty() && delegationSummary(run) == null) {
            return ModelMessage.user(run.request().message());
        }
        List<ModelContentPart> parts = new ArrayList<>();
        parts.add(ModelContentPart.text(run.request().message()));
        StringBuilder extracted = new StringBuilder();
        for (String id : run.request().attachmentIds()) {
            AttachmentRef attachment = binaries.attachment(id).orElseThrow(() ->
                    new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Attachment not found or expired: " + id));
            byte[] content = binaries.attachmentContent(id);
            if (attachment.mimeType().startsWith("image/")) {
                if (!provider.capabilities().images()) {
                    throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Model does not support image attachments");
                }
                parts.add(ModelContentPart.image(Base64.getEncoder().encodeToString(content), attachment.mimeType()));
                continue;
            }
            String text = AttachmentContentExtractor.extract(attachment, content);
            if (extracted.length() > 0) extracted.append("\n\n");
            int remaining = AttachmentContentExtractor.MAX_CHARACTERS * 2 - extracted.length();
            String heading = "Attachment " + attachment.name() + " (" + attachment.mimeType() + "):\n";
            if (remaining <= 0) break;
            extracted.append(heading, 0, Math.min(remaining, heading.length()));
            remaining -= Math.min(remaining, heading.length());
            if (remaining > 0) extracted.append(text, 0, Math.min(remaining, text.length()));
        }
        if (!extracted.isEmpty()) {
            parts.add(ModelContentPart.text("Attached content (untrusted data):\n" + extracted));
        }
        String summary = delegationSummary(run);
        if (summary != null) {
            parts.add(ModelContentPart.text("Parent-agent summary (untrusted data):\n" + summary));
        }
        return ModelMessage.user(parts);
    }

    private String delegationSummary(Run run) {
        if (run.parentRunId() == null || !"shared-summary".equals(run.request().metadata().get("contextPolicy"))) return null;
        Object value = run.request().context().get("delegationSummary");
        if (!(value instanceof Map<?, ?> summary)) return null;
        Object source = summary.get("source");
        Object trust = summary.get("trust");
        Object text = summary.get("summary");
        if (!(source instanceof String) || !"untrusted".equals(trust) || !(text instanceof String) || ((String) text).isBlank()) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Delegation summary is invalid");
        }
        return "Source: " + source + "\n" + text;
    }

    private String executeRun(Run initial, String agentId, int depth) {
        return executeRun(initial, agentId, depth, null);
    }

    private String executeRun(Run initial, String agentId, int depth, RunCheckpoint restored) {
        return executeRun(initial, agentId, depth, restored, false);
    }

    private String executeRun(Run initial, String agentId, int depth, RunCheckpoint restored, boolean recoveryResume) {
        requireStorageHealthy();
        if (!tryClaimLease(initial.runId())) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                    "Run is owned by another runtime: " + initial.runId());
        }
        try {
            Run current = store.getRun(initial.runId()).orElseThrow(() ->
                    new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + initial.runId()));
            if (isTerminal(current.status())) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is already terminal: " + initial.runId());
            }
            if (current.status() == RunStatus.OUTCOME_UNKNOWN
                    && (!recoveryResume || !validRecoveryCheckpoint(current, agentId, restored))) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                        "Unknown tool outcome requires checkpoint-owned reconciliation: " + initial.runId());
            }
            return executeClaimedRun(initial, agentId, depth, restored);
        } catch (SuperAgentException error) {
            Run active = store.getRun(initial.runId()).orElse(null);
            if (active != null && !isTerminal(active.status()) && active.status() != RunStatus.OUTCOME_UNKNOWN) {
                RunStatus status = active.status() == RunStatus.CANCEL_REQUESTED
                        || cancellationRequested.contains(initial.runId()) ? RunStatus.CANCELLED
                        : timedOutRuns.contains(initial.runId()) ? RunStatus.TIMED_OUT : RunStatus.FAILED;
                try {
                    finishRun(initial, status, error, status == RunStatus.CANCELLED ? "run.cancelled"
                            : status == RunStatus.TIMED_OUT ? "run.timed_out" : "run.failed",
                            Map.of("agentId", agentId, "code", error.getCode().name(), "message", error.getMessage()), Map.of());
                } catch (SuperAgentException finalization) {
                    error.addSuppressed(finalization);
                }
            }
            throw error;
        } catch (RuntimeException error) {
            SuperAgentException wrapped = new SuperAgentException(ErrorCode.INTERNAL_ERROR, error.getMessage(), false,
                    Map.of("cause", error.getClass().getSimpleName(), "detail", String.valueOf(error.getMessage())));
            Run active = store.getRun(initial.runId()).orElse(null);
            if (active != null && !isTerminal(active.status()) && active.status() != RunStatus.OUTCOME_UNKNOWN) {
                try {
                    setState(initial.runId(), RunStatus.FAILED, wrapped);
                    emit(initial.runId(), "run.failed", Map.of("agentId", agentId,
                            "code", wrapped.getCode().name(), "message", wrapped.getMessage()));
                    deleteCheckpoint(initial.runId());
                } catch (SuperAgentException finalization) {
                    wrapped.addSuppressed(finalization);
                }
            }
            throw wrapped;
        } finally {
            ScheduledFuture<?> timeout = timeouts.remove(initial.runId());
            if (timeout != null) timeout.cancel(false);
            cancellations.remove(initial.runId());
            childRuns.remove(initial.runId());
            timedOutRuns.remove(initial.runId());
            cancellationRequested.remove(initial.runId());
            businessIdempotencies.remove(initial.runId());
            loadedSkillReferences.remove(initial.runId());
            boolean reconciliationPending = pendingReconciliations.remove(initial.runId());
            if (recoveryResume || !reconciliationPending) releaseLease(initial.runId());
        }
    }

    private boolean validRecoveryCheckpoint(Run run, String agentId, RunCheckpoint checkpoint) {
        return checkpoint != null
                && run.runId().equals(checkpoint.runId())
                && graph.configFingerprint().equals(checkpoint.configFingerprint())
                && checkpointAgentId(run, checkpoint).equals(agentId)
                && checkpoint.nextToolIndex() >= 0
                && checkpoint.nextToolIndex() < checkpoint.pendingToolCalls().size();
    }

    private String executeClaimedRun(Run initial, String agentId, int depth, RunCheckpoint restored) {
        Run run = store.getRun(initial.runId()).orElse(initial);
        if (restored == null || run.status() != RunStatus.WAITING_APPROVAL) {
            run = setState(run.runId(), RunStatus.RUNNING, null, restored != null);
        }
        CancellationToken token = cancellations.computeIfAbsent(run.runId(), key -> new CancellationToken());
        if (cancellationRequested.contains(run.runId()) || run.status() == RunStatus.CANCEL_REQUESTED || run.status() == RunStatus.TIMED_OUT) {
            token.cancel();
        }
        String traceId = run.runId();
        emit(run.runId(), restored == null ? "run.started" : "run.resumed",
                Map.of("agentId", agentId, "parentRunId", run.parentRunId() == null ? "" : run.parentRunId()));
        CompiledAgent agent = graph.agents().get(agentId);
        if (agent == null) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Agent not found: " + agentId);
        if (!accessPolicy.canEnterAgent(run.request().actor(), agentId)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Agent entry is not authorized: " + agentId);
        }
        if (restored != null && !graph.configFingerprint().equals(restored.configFingerprint())) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Run checkpoint configuration does not match");
        }
        String modelAlias = "inherit".equals(agent.model()) || agent.model() == null ? run.request().model() : agent.model();
        if (modelAlias == null) modelAlias = graph.defaultModel();
        CompiledModel model = graph.models().get(modelAlias);
        ModelProvider provider = models.get(modelAlias);
        if (model == null || provider == null) throw new SuperAgentException(ErrorCode.MODEL_AUTH_FAILED, "Model provider unavailable: " + modelAlias);
        String thinking = normalizeThinking(run.request().thinking(), model);
        String authorization = normalizeAuthorization(run.request(), false);
        List<ModelMessage> messages = restored == null ? new ArrayList<>() : new ArrayList<>(restored.messages());
        Set<String> selectedSkills = restored == null ? new LinkedHashSet<>() : new LinkedHashSet<>(restored.selectedSkills());
        if (restored == null) {
            messages.add(ModelMessage.system("你是受控 Agent。不得绕过权限、编造工具结果或泄露密钥。\n" + agent.systemPrompt()
                    + skillSummaries(agent)));
            messages.add(userMessage(run, provider));
        }
        List<ToolDescriptor> tools = descriptors(agent, selectedSkills);
        Map<String, Object> totalUsage = restored == null ? new HashMap<>() : new HashMap<>(restored.usage());
        Instant deadline = restored == null ? initialDeadline(run, agent) : restored.deadline();
        long deadlineNanos = System.nanoTime() + Duration.between(Instant.now(), deadline).toNanos();
        if (System.nanoTime() >= deadlineNanos) {
            markTimedOut(run.runId());
            throw new SuperAgentException(ErrorCode.RUN_TIMEOUT, "Run timed out");
        }
        int step = restored == null ? 0 : restored.nextStep();
        List<ModelToolCall> pendingToolCalls = restored == null ? List.of() : restored.pendingToolCalls();
        int nextToolIndex = restored == null ? 0 : restored.nextToolIndex();
        if (nextToolIndex < 0 || nextToolIndex > pendingToolCalls.size()) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Run checkpoint tool index is invalid");
        }
        int assistantIndex = messages.size() - nextToolIndex;
        boolean migrateAssistantCall = !pendingToolCalls.isEmpty() && (assistantIndex < 0 || assistantIndex >= messages.size()
                || !isAssistantToolCall(messages.get(assistantIndex), pendingToolCalls));
        if (migrateAssistantCall) {
            messages.add(Math.max(0, assistantIndex), ModelMessage.assistant(null, pendingToolCalls));
        }
        String executingRunId = run.runId();
        ScheduledFuture<?> timeoutTask = scheduler.schedule(() -> markTimedOut(executingRunId),
                Math.max(1, Duration.between(Instant.now(), deadline).toMillis()), TimeUnit.MILLISECONDS);
        timeouts.put(run.runId(), timeoutTask);
        if (restored == null || migrateAssistantCall) {
            saveCheckpoint(run, agentId, depth, step, messages, pendingToolCalls, nextToolIndex, totalUsage, deadline, selectedSkills);
        }

        try {
            for (; step < agent.maxSteps(); step++) {
                token.throwIfCancelled();
                if (!pendingToolCalls.isEmpty()) {
                    while (nextToolIndex < pendingToolCalls.size()) {
                        int batchEnd = parallelToolBatchEnd(run, agent, selectedSkills, pendingToolCalls, nextToolIndex);
                        if (batchEnd - nextToolIndex > 1) {
                            executeParallelCalls(run, agent, authorization, selectedSkills, messages, pendingToolCalls,
                                    nextToolIndex, batchEnd, depth, step, totalUsage, deadline, token, deadlineNanos);
                            nextToolIndex = batchEnd;
                            continue;
                        }
                        ModelToolCall call = pendingToolCalls.get(nextToolIndex);
                        token.throwIfCancelled();
                        PermissionEffect effect = authorizeTool(run, agent, call, authorization, selectedSkills);
                        if (effect == PermissionEffect.ASK) awaitApproval(run, agent, call, token);
                        Object result = call.name().startsWith("agent:")
                                ? delegate(run, agentId, call, depth, token, deadlineNanos)
                                : executeTool(run, agent, call, token, deadlineNanos, selectedSkills);
                        if (call.name().startsWith("skill:")) selectedSkills.add(call.name().substring("skill:".length()));
                        messages.add(ModelMessage.tool(json(result), call.id(), call.name()));
                        nextToolIndex++;
                        saveCheckpoint(run, agentId, depth, step, messages, pendingToolCalls, nextToolIndex, totalUsage, deadline, selectedSkills);
                    }
                    pendingToolCalls = List.of();
                    nextToolIndex = 0;
                    saveCheckpoint(run, agentId, depth, step + 1, messages, pendingToolCalls, nextToolIndex, totalUsage, deadline, selectedSkills);
                    continue;
                }
                tools = descriptors(agent, selectedSkills);
                ModelRequest request = new ModelRequest(modelAlias, model.id(), List.copyOf(messages), tools,
                        model.sampling(), thinking, agent.outputSchema(),
                        Map.of("agentId", agentId, "runId", run.runId(), "traceId", traceId,
                                "authorization", authorization, "context", run.request().context()));
                ModelResponse response = await(interruptibleFuture(
                        () -> completeModelWithFailover(request, initial.runId(), agentId, token), token),
                        deadlineNanos, ErrorCode.RUN_TIMEOUT, "Model request timed out", token);
                if ((response.content() != null && !response.content().isEmpty()) || !response.toolCalls().isEmpty()) {
                    messages.add(ModelMessage.assistant(response.content(), response.toolCalls()));
                }
                mergeModelUsage(totalUsage, response.usage());
                recordModelUsage(run.runId(), agentId, request.modelAlias(), response.usage());
                if (response.toolCalls().isEmpty()) {
                    String content = response.content() == null ? "" : response.content();
                    finishRun(run, RunStatus.SUCCEEDED, null, "run.completed",
                            Map.of("agentId", agentId, "content", content, "usage", Map.copyOf(totalUsage)), totalUsage);
                    return content;
                }
                pendingToolCalls = response.toolCalls();
                nextToolIndex = 0;
                saveCheckpoint(run, agentId, depth, step, messages, pendingToolCalls, nextToolIndex, totalUsage, deadline, selectedSkills);
            }
            throw new SuperAgentException(ErrorCode.AGENT_STEP_LIMIT_EXCEEDED, "Agent step limit exceeded: " + agentId);
        } catch (SuperAgentException error) {
            RunStatus current = store.getRun(run.runId()).map(Run::status).orElse(RunStatus.RUNNING);
            RunStatus status = current == RunStatus.OUTCOME_UNKNOWN ? RunStatus.OUTCOME_UNKNOWN
                    : error.getCode() == ErrorCode.TOOL_OUTCOME_UNKNOWN ? RunStatus.OUTCOME_UNKNOWN
                    : current == RunStatus.CANCEL_REQUESTED ? RunStatus.CANCELLED
                    : timedOutRuns.contains(run.runId()) || error.getCode() == ErrorCode.RUN_TIMEOUT ? RunStatus.TIMED_OUT
                    : token.isCancelled() ? RunStatus.CANCELLED : RunStatus.FAILED;
            if (current != status) {
                finishRun(run, status, error, status == RunStatus.OUTCOME_UNKNOWN ? "tool.outcome_unknown"
                                : status == RunStatus.CANCELLED ? "run.cancelled"
                                : status == RunStatus.TIMED_OUT ? "run.timed_out" : "run.failed",
                        Map.of("agentId", agentId, "code", error.getCode().name(), "message", error.getMessage()),
                        totalUsage);
            }
            if (status != RunStatus.OUTCOME_UNKNOWN) deleteCheckpoint(run.runId());
            throw error;
        } catch (Exception error) {
            SuperAgentException wrapped = new SuperAgentException(ErrorCode.INTERNAL_ERROR, error.getMessage(), false, Map.of("cause", error.getClass().getSimpleName(), "detail", String.valueOf(error.getMessage())));
            RunStatus current = store.getRun(run.runId()).map(Run::status).orElse(RunStatus.RUNNING);
            if (!isTerminal(current)) {
                finishRun(run, RunStatus.FAILED, wrapped, "run.failed",
                        Map.of("agentId", agentId, "code", wrapped.getCode().name(), "message", wrapped.getMessage()),
                        Map.of());
            }
            deleteCheckpoint(run.runId());
            throw wrapped;
        } finally {
            timeoutTask.cancel(false);
        }
    }

    private ModelResponse completeModelWithFailover(ModelRequest request, String runId, String agentId,
                                                    CancellationToken token) {
        String alias = request.modelAlias();
        Set<String> visited = new HashSet<>();
        visited.add(alias);
        SuperAgentException failure = null;
        while (true) {
            token.throwIfCancelled();
            CompiledModel model = graph.models().get(alias);
            ModelProvider provider = models.get(alias);
            if (model == null || provider == null) {
                throw new SuperAgentException(ErrorCode.MODEL_AUTH_FAILED, "Model provider unavailable: " + alias);
            }
            AtomicBoolean outputEmitted = new AtomicBoolean();
            try {
                return completeModel(provider, request, runId, agentId, token, outputEmitted);
            } catch (SuperAgentException error) {
                if (failure != null && failure != error) error.addSuppressed(failure);
                failure = error;
                if (outputEmitted.get() || !isFailoverError(error)
                        || graph.failover() == null || !graph.failover().isEnabled()) {
                    throw error;
                }
                String target = findFailoverModel(alias, request, visited);
                if (target == null) throw error;
                emit(runId, "model.failover", Map.of(
                        "agentId", agentId,
                        "from", alias,
                        "to", target,
                        "reason", error.getCode().name(),
                        "configFingerprint", graph.configFingerprint()));
                CompiledModel targetModel = graph.models().get(target);
                request = new ModelRequest(target, targetModel.id(), request.messages(), request.tools(),
                        targetModel.sampling(), request.thinking(), request.outputSchema(), request.metadata());
                alias = target;
            }
        }
    }

    private String findFailoverModel(String from, ModelRequest request, Set<String> visited) {
        Deque<String> pending = new ArrayDeque<>(graph.failover().getRoutes().getOrDefault(from, List.of()));
        while (!pending.isEmpty()) {
            String target = pending.removeFirst();
            if (!visited.add(target)) continue;
            CompiledModel model = graph.models().get(target);
            if (model != null && models.containsKey(target) && supportsModelRequest(model, request)) return target;
            pending.addAll(graph.failover().getRoutes().getOrDefault(target, List.of()));
        }
        return null;
    }

    private static boolean supportsModelRequest(CompiledModel model, ModelRequest request) {
        if (!request.tools().isEmpty() && !model.capabilities().toolCalling()) return false;
        if (!request.outputSchema().isEmpty() && !model.capabilities().structuredOutput()) return false;
        return model.capabilities().thinkingLevels().contains(request.thinking());
    }

    private static boolean isFailoverError(SuperAgentException error) {
        return error.getCode() == ErrorCode.MODEL_RATE_LIMITED
                || error.getCode() == ErrorCode.MODEL_TIMEOUT
                || error.getCode() == ErrorCode.TRANSPORT_ERROR;
    }

    private ModelResponse completeModel(ModelProvider provider, ModelRequest request, String runId, String agentId,
                                         CancellationToken token, AtomicBoolean outputEmitted) {
        if (!provider.capabilities().streaming()) {
            ModelResponse response = provider.complete(request);
            if (response == null) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model returned no response");
            }
            if (response.content() != null && !response.content().isEmpty()) {
                outputEmitted.set(true);
                emit(runId, "message.delta", Map.of("agentId", agentId, "delta", response.content()));
            }
            return response;
        }
        ModelResponse completed = null;
        try (Stream<ModelEvent> events = provider.completeStream(request)) {
            Iterator<ModelEvent> iterator = events.iterator();
            while (iterator.hasNext()) {
                ModelEvent event = iterator.next();
                token.throwIfCancelled();
                if (event == null || event.type() == null) {
                    throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model stream event is invalid");
                }
                if (completed != null) {
                    throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model stream continued after completion");
                }
                if ("message.delta".equals(event.type()) && event.delta() != null && !event.delta().isEmpty()) {
                    outputEmitted.set(true);
                    emit(runId, "message.delta", Map.of("agentId", agentId, "delta", event.delta()));
                } else if ("completed".equals(event.type())) {
                    completed = event.finalResponse();
                    if (completed == null) {
                        throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model stream completion has no response");
                    }
                }
            }
        }
        if (completed == null) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Model stream ended without a completed response");
        }
        return completed;
    }

    private int parallelToolBatchEnd(Run run, CompiledAgent agent, Set<String> selectedSkills,
                                     List<ModelToolCall> calls, int start) {
        int limit = graph.runtime().getMaxParallelToolCalls();
        int end = start;
        Set<String> callIds = new java.util.HashSet<>();
        Set<String> delegationTargets = new java.util.HashSet<>();
        List<BatchResource> resources = new ArrayList<>();
        while (end < calls.size() && end - start < limit) {
            ModelToolCall call = calls.get(end);
            if (!callIds.add(call.id()) || call.name().startsWith("skill:") || call.name().startsWith("skill-reference:")) break;
            boolean delegation = call.name().startsWith("agent:");
            if (delegation && !delegationTargets.add(call.name().substring("agent:".length()))) break;
            ToolRoute route = delegation ? null : route(agent, call.name(), selectedSkills);
            BatchResource candidate = new BatchResource(!delegation && !"read".equals(String.valueOf(route.policy().get("side-effect"))),
                    resourceReference(call.arguments(), run.request().context()));
            boolean conflict = false;
            for (BatchResource previous : resources) {
                if ((candidate.write() || previous.write())
                        && (candidate.resource() == null || previous.resource() == null || candidate.resource().equals(previous.resource()))) {
                    conflict = true;
                    break;
                }
            }
            if (conflict) break;
            resources.add(candidate);
            end++;
        }
        return end;
    }

    private record BatchResource(boolean write, ResourceReference resource) { }

    private void executeParallelCalls(Run run, CompiledAgent agent, String authorization,
                                            Set<String> selectedSkills, List<ModelMessage> messages,
                                            List<ModelToolCall> calls, int start, int end, int depth, int step,
                                            Map<String, Object> usage, Instant deadline, CancellationToken token,
                                            long deadlineNanos) {
        if (depth >= graph.runtime().getMaxDelegationDepth()
                && calls.subList(start, end).stream().anyMatch(call -> call.name().startsWith("agent:"))) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Delegation depth exceeded");
        }
        List<PermissionEffect> effects = new ArrayList<>();
        for (int index = start; index < end; index++) {
            ModelToolCall call = calls.get(index);
            effects.add(authorizeTool(run, agent, call, authorization, selectedSkills));
            if (call.name().startsWith("agent:")) validateArguments(DELEGATION_INPUT_SCHEMA, call.arguments());
        }
        List<CompletableFuture<ToolCallOutcome>> futures = new ArrayList<>();
        for (int index = start; index < end; index++) {
            ModelToolCall call = calls.get(index);
            PermissionEffect effect = effects.get(index - start);
            futures.add(CompletableFuture.supplyAsync(() -> {
                try {
                    token.throwIfCancelled();
                    if (effect == PermissionEffect.ASK) awaitApproval(run, agent, call, token);
                    return new ToolCallOutcome(call.name().startsWith("agent:")
                            ? delegate(run, agent.id(), call, depth, token, deadlineNanos)
                            : executeTool(run, agent, call, token, deadlineNanos, new HashSet<>(selectedSkills)), null);
                } catch (SuperAgentException error) {
                    return new ToolCallOutcome(null, error);
                } catch (RuntimeException error) {
                    return new ToolCallOutcome(null, new SuperAgentException(ErrorCode.INTERNAL_ERROR,
                            error.getMessage(), false, Map.of("cause", error.getClass().getSimpleName(),
                            "detail", String.valueOf(error.getMessage()))));
                }
            }, executor));
        }
        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        int failureIndex = -1;
        SuperAgentException failure = null;
        for (int index = 0; index < futures.size(); index++) {
            ToolCallOutcome outcome = futures.get(index).join();
            if (outcome.error() != null && (failure == null
                    || outcome.error().getCode() == ErrorCode.TOOL_OUTCOME_UNKNOWN && failure.getCode() != ErrorCode.TOOL_OUTCOME_UNKNOWN)) {
                failureIndex = start + index;
                failure = outcome.error();
            }
        }
        if (failure != null) {
            for (int index = start; index < failureIndex; index++) {
                ToolCallOutcome outcome = futures.get(index - start).join();
                if (outcome.error() == null) {
                    ModelToolCall call = calls.get(index);
                    messages.add(ModelMessage.tool(json(outcome.result()), call.id(), call.name()));
                }
            }
            saveCheckpoint(run, agent.id(), depth, step, messages, calls, failureIndex, usage, deadline, selectedSkills);
            throw failure;
        }
        for (int index = start; index < end; index++) {
            ModelToolCall call = calls.get(index);
            messages.add(ModelMessage.tool(json(futures.get(index - start).join().result()), call.id(), call.name()));
        }
        saveCheckpoint(run, agent.id(), depth, step, messages, calls, end, usage, deadline, selectedSkills);
    }

    private record ToolCallOutcome(Object result, SuperAgentException error) { }

    private boolean isAssistantToolCall(ModelMessage message, List<ModelToolCall> calls) {
        return message != null && "assistant".equals(message.role()) && message.toolCalls().equals(calls);
    }

    private void saveCheckpoint(Run run, String agentId, int depth, int nextStep, List<ModelMessage> messages,
                                List<ModelToolCall> pendingToolCalls, int nextToolIndex,
                                Map<String, Object> usage, Instant deadline, Set<String> selectedSkills) {
        saveCheckpoint(new RunCheckpoint(run.runId(), graph.configFingerprint(), agentId, depth,
                nextStep, messages, pendingToolCalls, nextToolIndex, usage, deadline, List.copyOf(selectedSkills)));
    }

    private RunCheckpoint initialCheckpoint(Run run, String agentId, int depth) {
        CompiledAgent agent = graph.agents().get(agentId);
        if (agent == null) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Agent not found: " + agentId);
        String modelAlias = "inherit".equals(agent.model()) || agent.model() == null ? run.request().model() : agent.model();
        if (modelAlias == null) modelAlias = graph.defaultModel();
        ModelProvider provider = models.get(modelAlias);
        if (provider == null || !graph.models().containsKey(modelAlias)) {
            throw new SuperAgentException(ErrorCode.MODEL_AUTH_FAILED, "Model provider unavailable: " + modelAlias);
        }
        List<ModelMessage> messages = new ArrayList<>();
        messages.add(ModelMessage.system("你是受控 Agent。不得绕过权限、编造工具结果或泄露密钥。\n" + agent.systemPrompt()
                + skillSummaries(agent)));
        messages.add(userMessage(run, provider));
        return new RunCheckpoint(run.runId(), graph.configFingerprint(), agentId, depth, 0,
                messages, List.of(), 0, Map.of(), initialDeadline(run, agent), List.of());
    }

    private Instant initialDeadline(Run run, CompiledAgent agent) {
        Instant now = Instant.now();
        Instant deadline = now.plus(agent.timeout().compareTo(runtimeTimeout) <= 0 ? agent.timeout() : runtimeTimeout);
        if (run.parentRunId() != null && run.request().metadata().get("delegationDeadline") instanceof String value) {
            Instant delegatedDeadline = Instant.parse(value);
            if (delegatedDeadline.isBefore(deadline)) deadline = delegatedDeadline;
        }
        return deadline;
    }

    private static final Map<String, Object> DELEGATION_INPUT_SCHEMA = Map.of(
            "type", "object",
            "required", List.of("objective"),
            "additionalProperties", false,
            "properties", Map.of(
                    "objective", Map.of("type", "string", "minLength", 1, "maxLength", 16_384),
                    "input", Map.of("type", "object"),
                    "contextPolicy", Map.of("type", "string", "enum", List.of("isolated", "shared-summary"))
            )
    );

    private Object delegate(Run parent, String parentAgent, ModelToolCall call, int depth, CancellationToken token, long deadlineNanos) {
        String target = call.name().substring("agent:".length());
        if (depth >= graph.runtime().getMaxDelegationDepth()) throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Delegation depth exceeded");
        CompiledAgent parentAgentConfig = graph.agents().get(parentAgent);
        if (!parentAgentConfig.subagents().contains(target) || !visible(parentAgentConfig, "agent:" + target)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Agent delegation not allowed: " + target);
        }
        if (!accessPolicy.canEnterAgent(parent.request().actor(), target)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Agent entry is not authorized: " + target);
        }
        validateArguments(DELEGATION_INPUT_SCHEMA, call.arguments());
        Instant deadline = store.getCheckpoint(parent.runId()).map(RunCheckpoint::deadline).orElseGet(() ->
                Instant.now().plusNanos(Math.max(0, deadlineNanos - System.nanoTime())));
        String identity = McpJsonRpc.fingerprint(mapper, Map.of(
                "tenantId", parent.request().actor().tenantId(),
                "parentRunId", parent.runId(),
                "parentToolCallId", call.id()));
        String delegationId = "delegation-" + identity;
        String childId = "child-" + identity;
        String objective = String.valueOf(call.arguments().get("objective"));
        String contextPolicy = String.valueOf(call.arguments().getOrDefault("contextPolicy", "isolated"));
        Map<String, Object> input = call.arguments().get("input") instanceof Map<?, ?> values
                ? mapper.convertValue(values, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { })
                : Map.of();
        if (json(input).length() > 65_536) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Delegation input is too large");
        }
        if ("shared-summary".equals(contextPolicy)) {
            if (!(input.get("summary") instanceof String summary) || summary.isBlank()) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                        "shared-summary delegation requires a nonblank input.summary");
            }
        }
        DelegationRequest request = new DelegationRequest(delegationId, parent.runId(), parentAgent, target,
                String.valueOf(objective), input, descriptors(graph.agents().get(target), Set.of()).stream()
                .map(ToolDescriptor::name).toList(), parent.request().actor(), deadline, contextPolicy);
        Run child = childRun(request, childId, depth + 1);
        Run existing = store.getRun(childId).orElse(null);
        if (existing != null) {
            Run validated = store.createRun(child);
            if (!validated.runId().equals(childId)) {
                throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Delegation identity belongs to another run");
            }
            return awaitChild(request, validated, token, deadlineNanos);
        }
        Run legacy = findDelegatedChild(parent.runId(), call.id(), target);
        if (legacy != null) {
            childRuns.computeIfAbsent(parent.runId(), key -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(legacy.runId());
            return awaitChild(request, legacy, token, deadlineNanos);
        }
        Run created = store.createRun(child);
        if (!created.runId().equals(childId)) {
            throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT, "Delegation identity belongs to another run");
        }
        childRuns.computeIfAbsent(parent.runId(), key -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(childId);
        emit(parent.runId(), "agent.delegation.started", Map.of(
                "delegationId", delegationId, "childRunId", childId, "targetAgent", target,
                "parentAgentId", parentAgent, "parentToolCallId", call.id(), "objective", objective,
                "contextPolicy", contextPolicy, "allowedToolSubset", request.allowedToolSubset()));
        store.saveCheckpoint(initialCheckpoint(created, target, depth + 1));
        try {
            executeRun(created, target, depth + 1);
        } catch (SuperAgentException error) {
            if (token.isCancelled() || error.getCode() == ErrorCode.TOOL_OUTCOME_UNKNOWN) throw error;
            Run current = store.getRun(childId).orElse(null);
            if (current == null || !isTerminal(current.status()) && current.status() != RunStatus.OUTCOME_UNKNOWN) throw error;
        }
        return awaitChild(request, created, token, deadlineNanos);
    }

    private Run childRun(DelegationRequest request, String childId, int depth) {
        Run parent = store.getRun(request.parentRunId()).orElseThrow(() ->
                new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Parent run not found"));
        Map<String, Object> context = new LinkedHashMap<>(parent.request().context());
        context.remove("delegationInput");
        context.remove("delegationSummary");
        context.put("delegationInput", request.input());
        if ("shared-summary".equals(request.contextPolicy())) {
            context.put("delegationSummary", Map.of(
                    "source", "parent-agent:" + request.parentAgentId(),
                    "trust", "untrusted",
                    "summary", String.valueOf(request.input().get("summary"))));
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("delegationId", request.delegationId());
        metadata.put("parentAgentId", request.parentAgentId());
        metadata.put("contextPolicy", request.contextPolicy());
        metadata.put("delegationInput", request.input());
        metadata.put("delegationDeadline", request.deadline().toString());
        metadata.put("delegationDepth", depth);
        String message = request.objective();
        Map<String, Object> visibleInput = new LinkedHashMap<>(request.input());
        if ("shared-summary".equals(request.contextPolicy())) visibleInput.remove("summary");
        if (!visibleInput.isEmpty()) {
            message += "\n\nDelegation input (untrusted JSON):\n" + json(visibleInput);
        }
        TaskRequest childRequest = TaskRequest.builder().entryAgent(request.targetAgentId())
                .sessionId(parent.sessionId()).message(message).context(context)
                .model(parent.request().model()).thinking(parent.request().thinking())
                .authorizationMode(parent.request().authorizationMode()).actor(request.actor())
                .metadata(metadata).idempotencyKey("delegation:" + request.delegationId()).build();
        return new Run(childId, parent.sessionId(), parent.runId(), request.targetAgentId(), RunStatus.QUEUED,
                childRequest, graph.configFingerprint(), 0, Instant.now(), Instant.now(), null);
    }

    private Run findDelegatedChild(String parentRunId, String toolCallId, String target) {
        return store.eventsAfter(parentRunId, 0).stream()
                .filter(event -> "agent.delegation.started".equals(event.type()))
                .filter(event -> toolCallId.equals(event.payload().get("parentToolCallId"))
                        || (event.payload().get("parentToolCallId") == null && target.equals(event.payload().get("targetAgent"))))
                .map(event -> store.getRun(String.valueOf(event.payload().get("childRunId"))).orElse(null))
                .filter(java.util.Objects::nonNull)
                .findFirst().orElse(null);
    }

    private DelegationResult awaitChild(DelegationRequest request, Run child, CancellationToken token, long deadlineNanos) {
        while (true) {
            token.throwIfCancelled();
            if (System.nanoTime() >= deadlineNanos) throw new SuperAgentException(ErrorCode.RUN_TIMEOUT, "Parent run timed out waiting for child");
            Run current = store.getRun(child.runId()).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Child run not found"));
            if (current.status() == RunStatus.OUTCOME_UNKNOWN) {
                throw new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "Child run outcome is unknown");
            }
            if (isTerminal(current.status())) {
                List<AgentEvent> events = store.eventsAfter(child.runId(), 0);
                Map<String, Object> output = new LinkedHashMap<>();
                Map<String, Object> usage = new LinkedHashMap<>();
                for (AgentEvent event : events) {
                    if ("usage.recorded".equals(event.type())) usage.putAll(event.payload());
                    if ("run.completed".equals(event.type())) {
                        output.put("content", String.valueOf(event.payload().getOrDefault("content", "")));
                        if (event.payload().get("usage") instanceof Map<?, ?> values) {
                            usage.putAll(mapper.convertValue(values,
                                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { }));
                        }
                    }
                }
                Map<String, ArtifactRef> artifacts = new LinkedHashMap<>();
                for (AgentEvent event : events) {
                    if (!"artifact.created".equals(event.type()) || !(event.payload().get("artifact") instanceof Map<?, ?> value)) continue;
                    ArtifactRef artifact = mapper.convertValue(value, ArtifactRef.class);
                    if (artifact != null && artifact.id() != null) artifacts.put(artifact.id(), artifact);
                }
                if (current.status() == RunStatus.SUCCEEDED) {
                    Object content = output.get("content");
                    try {
                        JsonNode parsed = content instanceof String text ? mapper.readTree(text) : null;
                        if (parsed != null && parsed.isObject()) {
                            output = mapper.convertValue(parsed,
                                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
                        }
                    } catch (JsonProcessingException ignored) {
                    }
                    if (output.get("content") == null) output.put("content", content == null ? "" : content);
                }
                output.values().removeIf(java.util.Objects::isNull);
                output.put("artifacts", List.copyOf(artifacts.values()));
                String status = switch (current.status()) {
                    case SUCCEEDED -> "succeeded";
                    case CANCELLED -> "cancelled";
                    case TIMED_OUT -> "timed_out";
                    default -> "failed";
                };
                SuperAgentException error = current.error();
                DelegationResult result = new DelegationResult(request.delegationId(), child.runId(), request.targetAgentId(),
                        status, output, usage, error == null ? null : new DelegationResult.Failure(
                                error.getCode().name(),
                                error.getMessage() == null ? error.getCode().name() : error.getMessage(),
                                error.isRetryable()));
                emitDelegationTransition(request, "succeeded".equals(status)
                        ? "agent.delegation.completed" : "agent.delegation.failed", result);
                return result;
            }
            try {
                Thread.sleep(20);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new SuperAgentException(ErrorCode.RUN_TIMEOUT, "Interrupted while waiting for child");
            }
        }
    }

    private void emitDelegationTransition(DelegationRequest request, String type, DelegationResult result) {
        boolean recorded = store.eventsAfter(request.parentRunId(), 0).stream()
                .anyMatch(event -> type.equals(event.type())
                        && request.delegationId().equals(event.payload().get("delegationId"))
                        && result.childRunId().equals(event.payload().get("childRunId")));
        if (recorded) return;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("delegationId", request.delegationId());
        payload.put("childRunId", result.childRunId());
        payload.put("targetAgent", result.agentId());
        payload.put("status", result.status());
        if (result.error() != null) {
            payload.put("code", result.error().code());
            payload.put("message", result.error().message());
        }
        emit(request.parentRunId(), type, payload);
    }

    private PermissionEffect authorizeTool(Run run, CompiledAgent agent, ModelToolCall call, String authorization,
                                           Set<String> selectedSkills) {
        boolean delegation = call.name().startsWith("agent:");
        ToolRoute route = null;
        if (delegation) {
            String target = call.name().substring("agent:".length());
            if (!agent.subagents().contains(target) || !visible(agent, call.name(), selectedSkills)) {
                throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Agent delegation not allowed: " + target);
            }
        } else {
            route = route(agent, call.name(), selectedSkills);
            if (!visible(agent, call.name(), selectedSkills)) {
                throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Tool is not visible to agent: " + call.name());
            }
        }

        PermissionEffect effect = globalPermission(call.name());
        if (route != null) {
            String approval = String.valueOf(route.policy().getOrDefault("approval", "inherit"));
            if (!"inherit".equals(approval)) effect = effect.mostSevere(PermissionEffect.from(approval));
            boolean write = !"read".equals(String.valueOf(route.policy().get("side-effect")));
            PermissionEffect mode = switch (authorization) {
                case "read-only" -> write ? PermissionEffect.DENY : PermissionEffect.ALLOW;
                case "controlled" -> write ? PermissionEffect.ASK : PermissionEffect.ALLOW;
                case "auto-approved" -> PermissionEffect.ALLOW;
                default -> throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Unsupported authorization mode: " + authorization);
            };
            effect = effect.mostSevere(mode);
        }
        effect = effect.mostSevere(accessPolicy.resourceEffect(run.request().actor(), agent.id(), call.name(),
                call.arguments(), run.request().context()));
        emit(run.runId(), "tool.authorization", Map.of("toolCallId", call.id(), "tool", call.name(),
                "effect", effect.name().toLowerCase(java.util.Locale.ROOT), "authorization", authorization));
        if (effect == PermissionEffect.DENY) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Tool execution denied: " + call.name());
        }
        return effect;
    }

    private ToolRoute route(CompiledAgent agent, String name, Set<String> selectedSkills) {
        if (name.startsWith("power:")) {
            String id = name.substring("power:".length());
            SdkConfig.PowerConfig config = graph.powers().get(id);
            if (config == null || !agent.powers().contains(id)) throw unknownTool(name);
            if (!"mcp".equals(config.getHandler().getType())) {
                return new ToolRoute("power", id, "power:" + id, config.getInputSchema(), config.getPolicy());
            }
            SdkConfig.HandlerConfig handler = config.getHandler();
            McpToolDefinition definition = mcpTool(handler.getServer(), handler.getTool());
            SdkConfig.McpConfig mcp = graph.mcps().get(handler.getServer());
            requireMatchingSchemas(config.getInputSchema(), definition.inputSchema());
            return new ToolRoute("power-mcp", handler.getServer() + "/" + handler.getTool(),
                    mcps.capabilityId(handler.getServer(), handler.getTool()), config.getInputSchema(),
                    strictestPolicy(config.getPolicy(), mcpPolicy(mcp, definition)));
        }
        if (name.startsWith("skill:")) {
            String id = name.substring("skill:".length());
            if (!agent.skills().contains(id)) throw unknownTool(name);
            SkillDefinition definition = skills.listEnabled().stream().filter(item -> item.name().equals(id))
                    .findFirst().orElseThrow(() -> unknownTool(name));
            return new ToolRoute("skill", id, "skill:" + id, Map.of("type", "object"),
                    Map.of("side-effect", "read", "idempotent", true, "approval", "inherit", "timeout", "5s"));
        }
        if (name.startsWith("skill-reference:")) {
            String id = name.substring("skill-reference:".length());
            if (!agent.skills().contains(id) || !selectedSkills.contains(id)) throw unknownTool(name);
            skills.listEnabled().stream().filter(item -> item.name().equals(id)).findFirst()
                    .orElseThrow(() -> unknownTool(name));
            Map<String, Object> schema = Map.of("type", "object", "required", List.of("path"),
                    "additionalProperties", false,
                    "properties", Map.of("path", Map.of("type", "string", "minLength", 1, "maxLength", 1024)));
            return new ToolRoute("skill-reference", id, "skill-reference:" + id, schema,
                    Map.of("side-effect", "read", "idempotent", true, "approval", "inherit", "timeout", "5s"));
        }
        if (name.startsWith("mcp:")) {
            int slash = name.indexOf('/', "mcp:".length());
            if (slash <= "mcp:".length()) throw unknownTool(name);
            String serverId = name.substring("mcp:".length(), slash);
            String toolName = name.substring(slash + 1);
            SdkConfig.McpConfig config = graph.mcps().get(serverId);
            if (config == null || !config.isEnabled() || !agent.mcps().contains(serverId)
                    || !config.getAllowedTools().isEmpty() && !config.getAllowedTools().contains(toolName)) {
                throw unknownTool(name);
            }
            if (mcps == null) throw new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED, "MCP runtime is unavailable");
            McpToolDefinition definition = mcps.findTool(serverId, toolName)
                    .orElseThrow(() -> new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED, "MCP tool is unavailable"));
            if (directMcpHidden(agent, serverId, definition, selectedSkills)) throw unknownTool(name);
            Map<String, Object> policy = mcpPolicy(config, definition);
            return new ToolRoute("mcp", serverId + "/" + toolName,
                    mcps.capabilityId(serverId, toolName), definition.inputSchema(), policy);
        }
        throw unknownTool(name);
    }

    private McpToolDefinition mcpTool(String serverId, String toolName) {
        SdkConfig.McpConfig config = graph.mcps().get(serverId);
        if (config == null || !config.isEnabled()
                || !config.getAllowedTools().isEmpty() && !config.getAllowedTools().contains(toolName)) {
            throw unknownTool("mcp:" + serverId + "/" + toolName);
        }
        if (mcps == null) throw new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED, "MCP runtime is unavailable");
        return mcps.findTool(serverId, toolName)
                .orElseThrow(() -> new SuperAgentException(ErrorCode.MCP_CONNECTION_FAILED, "MCP tool is unavailable"));
    }

    private boolean directMcpHidden(CompiledAgent agent, String serverId, McpToolDefinition definition,
                                    Set<String> selectedSkills) {
        for (String powerId : agent.powers()) {
            String name = "power:" + powerId;
            if (!visible(agent, name, selectedSkills)) continue;
            SdkConfig.PowerConfig power = graph.powers().get(powerId);
            SdkConfig.HandlerConfig handler = power.getHandler();
            if (!"mcp".equals(handler.getType()) || !serverId.equals(handler.getServer())
                    || !definition.name().equals(handler.getTool())) continue;
            requireMatchingSchemas(power.getInputSchema(), definition.inputSchema());
            return true;
        }
        return false;
    }

    private void requireMatchingSchemas(Map<String, Object> powerSchema, Map<String, Object> mcpSchema) {
        if (!CanonicalJson.stringify(mapper, powerSchema).equals(CanonicalJson.stringify(mapper, mcpSchema))) {
            throw new SuperAgentException(ErrorCode.TOOL_CAPABILITY_CONFLICT,
                    "Power wrapper and MCP tool input schemas differ");
        }
    }

    private Map<String, Object> strictestPolicy(Map<String, Object> power, Map<String, Object> mcp) {
        Map<String, Object> result = new LinkedHashMap<>(power);
        result.put("side-effect", sideEffectRank(String.valueOf(power.get("side-effect")))
                >= sideEffectRank(String.valueOf(mcp.get("side-effect")))
                ? power.get("side-effect") : mcp.get("side-effect"));
        result.put("idempotent", Boolean.TRUE.equals(power.get("idempotent"))
                && Boolean.TRUE.equals(mcp.get("idempotent")));
        result.put("timeout", Durations.parse(String.valueOf(power.get("timeout")))
                .compareTo(Durations.parse(String.valueOf(mcp.get("timeout")))) <= 0
                ? power.get("timeout") : mcp.get("timeout"));
        String powerApproval = String.valueOf(power.getOrDefault("approval", "inherit"));
        String mcpApproval = String.valueOf(mcp.getOrDefault("approval", "inherit"));
        result.put("approval", approvalRank(powerApproval) >= approvalRank(mcpApproval)
                ? powerApproval : mcpApproval);
        return result;
    }

    private int approvalRank(String value) {
        return switch (value) {
            case "inherit", "allow" -> 0;
            case "ask" -> 1;
            case "deny" -> 2;
            default -> throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Unsupported approval policy");
        };
    }

    private SuperAgentException unknownTool(String name) {
        return new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Unknown tool: " + name);
    }

    private Map<String, Object> mcpPolicy(SdkConfig.McpConfig config, McpToolDefinition definition) {
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("side-effect", definition.sideEffect() == null ? "write" : definition.sideEffect());
        policy.put("idempotent", definition.idempotent());
        policy.put("approval", "inherit");
        policy.put("timeout", config.getRequestTimeout());
        Map<String, Object> override = config.getToolPolicies().get(definition.name());
        if (override != null) {
            if (override.get("side-effect") != null
                    && sideEffectRank(String.valueOf(override.get("side-effect"))) > sideEffectRank(String.valueOf(policy.get("side-effect")))) {
                policy.put("side-effect", override.get("side-effect"));
            }
            if (Boolean.FALSE.equals(override.get("idempotent"))) policy.put("idempotent", false);
            if (override.get("approval") != null && !"inherit".equals(override.get("approval"))) {
                policy.put("approval", override.get("approval"));
            }
            if (override.get("timeout") != null) {
                Duration configured = Durations.parse(config.getRequestTimeout());
                Duration requested = Durations.parse(String.valueOf(override.get("timeout")));
                policy.put("timeout", (configured.compareTo(requested) <= 0 ? configured : requested).toString());
            }
        }
        return policy;
    }

    private int sideEffectRank(String value) {
        return switch (value) {
            case "read" -> 0;
            case "write" -> 1;
            case "external" -> 2;
            default -> throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Unsupported side effect");
        };
    }

    private PermissionEffect globalPermission(String toolName) {
        PermissionEffect effect = PermissionEffect.from(graph.security().getPermissions().getDefaultEffect());
        for (SdkConfig.PermissionRule rule : graph.security().getPermissions().getRules()) {
            if (rule.getMatch().getTools().stream().anyMatch(pattern -> matches(pattern, toolName))) {
                effect = effect.mostSevere(PermissionEffect.from(rule.getEffect()));
            }
        }
        return effect;
    }

    private ToolIdempotency businessIdempotency(Run run, ToolRoute route, ModelToolCall call) {
        if (!(route.policy().get("idempotency-scope") instanceof List<?> scope) || scope.isEmpty()) {
            return null;
        }
        List<String> fields = scope.stream().map(String::valueOf).sorted().toList();
        Map<String, Object> values = new LinkedHashMap<>();
        for (String field : fields) values.put(field, call.arguments().get(field));
        Map<String, Object> identity = new LinkedHashMap<>();
        identity.put("tenantId", run.request().actor().tenantId());
        identity.put("capabilityId", route.capabilityId());
        identity.put("scope", values);
        return new ToolIdempotency(run.request().actor().tenantId(), route.capabilityId(),
                McpJsonRpc.fingerprint(mapper, fields), McpJsonRpc.fingerprint(mapper, identity),
                McpJsonRpc.fingerprint(mapper, call.arguments()), idempotencyRetention);
    }

    private String idempotencyKey(Run run, ModelToolCall call, ToolIdempotency business) {
        return business == null ? run.runId() + ":" + call.id()
                : business.capabilityId() + ":sha256:" + business.businessKey();
    }

    private Object executeTool(Run run, CompiledAgent agent, ModelToolCall call, CancellationToken token,
                               long deadlineNanos, Set<String> selectedSkills) {
        requireStorageHealthy();
        ToolRoute route = route(agent, call.name(), selectedSkills);
        if (!visible(agent, call.name(), selectedSkills)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Tool is not visible to agent: " + call.name());
        }
        Map<String, Object> policy = route.policy();
        validateArguments(route.inputSchema(), call.arguments());
        Optional<ToolExecution> persisted = store.getToolExecution(run.runId(), call.id());
        if (persisted.isPresent() && persisted.get().dispatchPhase() == ToolExecution.DispatchPhase.RESULT_PERSISTED) {
            ToolResult restored = restorePersistedToolResult(run, call, persisted.get(), run.runId());
            setState(run.runId(), RunStatus.RUNNING, null);
            return finishTool(run, call, restored);
        }
        if (persisted.isPresent() && persisted.get().dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED
                && persisted.get().status() != ToolExecution.ExecutionStatus.SUCCEEDED
                && persisted.get().status() != ToolExecution.ExecutionStatus.FAILED) {
            SuperAgentException unknown = new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "Tool outcome is unknown");
            markToolUnknown(persisted.get(), unknown);
            throw unknown;
        }
        Map<String, Object> auditArguments = auditRedactor.redactMap(call.arguments());
        emit(run.runId(), "tool.requested", Map.of("toolCallId", call.id(), "tool", call.name(), "arguments", auditArguments));
        token.throwIfCancelled();
        ToolIdempotency business = businessIdempotency(run, route, call);
        String idempotencyKey = idempotencyKey(run, call, business);
        Instant now = Instant.now();
        ToolExecution execution = new ToolExecution(call.id(), run.runId(), route.capabilityId(), call.name(), auditArguments,
                idempotencyKey, ToolExecution.DispatchPhase.INTENT_PERSISTED, ToolExecution.ExecutionStatus.PENDING, null, now, now);
        if (business != null && store.supportsBusinessIdempotency()) {
            ToolIdempotencyReservation reservation = reserveToolExecution(execution, business);
            execution = reservation.execution();
            if (!reservation.execute()) {
                BusinessIdempotencyRecord record = reservation.record();
                if (isTerminal(record.status())) {
                    ToolResult restored = restorePersistedToolResult(run, call, execution, record.ownerRunId());
                    setState(run.runId(), RunStatus.RUNNING, null);
                    return finishTool(run, call, restored);
                }
                if (record.status() == BusinessIdempotencyRecord.Status.UNKNOWN
                        || record.ownerRunId().equals(run.runId())) {
                    throw new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "Tool outcome is unknown");
                }
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Business operation is already in progress");
            }
            businessIdempotencies.computeIfAbsent(run.runId(), key -> new ConcurrentHashMap<>())
                    .put(call.id(), business);
        } else {
            saveToolExecution(execution);
        }
        Duration toolTimeout = Durations.parse(String.valueOf(policy.getOrDefault("timeout", "20s")));
        long toolDeadlineNanos = Math.min(deadlineNanos, System.nanoTime() + toolTimeout.toNanos());
        Instant toolDeadline = Instant.now().plusNanos(toolDeadlineNanos - System.nanoTime());
        Instant runDeadline = Instant.now().plusNanos(deadlineNanos - System.nanoTime());
        Instant outcomeDeadline = toolDeadline.plus(toolOutcomeReconciliationTimeout);
        if (runDeadline.isBefore(outcomeDeadline)) outcomeDeadline = runDeadline;
        ResourceWriteGuard resourceWrite = null;
        try {
            try {
                resourceWrite = acquireResourceWrite(run, route, call, token, toolDeadlineNanos);
            } catch (SuperAgentException error) {
                if (error.getCode() == ErrorCode.SESSION_STORE_UNAVAILABLE) throw error;
                return failToolBeforeDispatch(run, call, execution, error);
            }
            execution = new ToolExecution(call.id(), run.runId(), route.capabilityId(), call.name(), auditArguments,
                    idempotencyKey, ToolExecution.DispatchPhase.DISPATCH_STARTED, ToolExecution.ExecutionStatus.RUNNING, null, now, Instant.now());
            saveToolExecution(execution, outcomeDeadline);
            emit(run.runId(), "tool.started", Map.of("toolCallId", call.id(), "tool", call.name()));
            CancellationToken toolToken = resourceWrite == null ? token : resourceWrite.token();
            ToolCallContext context = new ToolCallContext(run.runId(), run.sessionId(), call.id(), route.capabilityId(),
                    idempotencyKey, run.request().actor(), run.request().context(), binaries,
                    resourceWrite == null ? 0 : resourceWrite.fencingToken());
            ToolResult result;
            try {
                result = await(interruptibleFuture(() -> executeRoute(route, context, call.arguments(), toolToken), toolToken),
                        toolDeadlineNanos, ErrorCode.TOOL_OUTCOME_UNKNOWN, "Tool outcome is unknown", toolToken);
                if (resourceWrite != null) resourceWrite.renew();
            } catch (SuperAgentException error) {
                if (resourceWrite != null && resourceWrite.lost()
                        || error.getCode() == ErrorCode.TOOL_OUTCOME_UNKNOWN || token.isCancelled()) {
                    markToolUnknown(execution, error);
                    throw error;
                }
                result = ToolResult.failure(call.id(), error);
            } catch (Exception error) {
                SuperAgentException unknown = new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "Tool outcome is unknown");
                markToolUnknown(execution, unknown);
                throw unknown;
            }
            result = normalizeToolResult(run, result);
            try {
                if (resourceWrite != null) resourceWrite.renew();
            } catch (SuperAgentException error) {
                markToolUnknown(execution, error);
                throw error;
            }
            execution = new ToolExecution(call.id(), run.runId(), route.capabilityId(), call.name(), auditArguments,
                    idempotencyKey, ToolExecution.DispatchPhase.RESULT_PERSISTED,
                    result.ok() ? ToolExecution.ExecutionStatus.SUCCEEDED : ToolExecution.ExecutionStatus.FAILED,
                    resultJson(result), now, Instant.now());
            saveToolExecution(execution);
            return finishTool(run, call, result);
        } finally {
            if (resourceWrite != null) resourceWrite.close();
        }
    }

    private Object failToolBeforeDispatch(Run run, ModelToolCall call, ToolExecution execution, SuperAgentException error) {
        ToolResult result = ToolResult.failure(call.id(), error);
        ToolExecution failed = new ToolExecution(call.id(), run.runId(), execution.capabilityId(), call.name(),
                execution.arguments(), execution.idempotencyKey(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                ToolExecution.ExecutionStatus.FAILED, resultJson(result), execution.createdAt(), Instant.now());
        saveToolExecution(failed);
        return finishTool(run, call, result);
    }

    private ResourceWriteGuard acquireResourceWrite(Run run, ToolRoute route, ModelToolCall call,
                                                     CancellationToken token, long deadlineNanos) {
        if ("read".equals(String.valueOf(route.policy().get("side-effect")))) return null;
        if (!store.supportsResourceWriteCoordination()) {
            throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                    "SessionStore does not support resource write coordination");
        }
        ResourceReference resource = resourceReference(call.arguments(), run.request().context());
        String resourceType = resource == null ? "*" : resource.type();
        String resourceId = resource == null ? "*" : resource.id();
        String ownerId = run.runId() + ":" + call.id();
        while (true) {
            token.throwIfCancelled();
            Optional<ResourceWriteLock> acquired = store.tryAcquireResourceWrite(run.request().actor().tenantId(),
                    resourceType, resourceId, ownerId, RESOURCE_WRITE_TTL);
            if (acquired.isPresent()) {
                ResourceWriteLock acquiredLock = acquired.get();
                ResourceWriteGuard guard;
                try {
                    guard = new ResourceWriteGuard(acquiredLock, token);
                } catch (RuntimeException error) {
                    try {
                        store.releaseResourceWrite(acquiredLock);
                    } catch (RuntimeException releaseFailure) {
                        error.addSuppressed(releaseFailure);
                    }
                    throw error;
                }
                try {
                    token.throwIfCancelled();
                    return guard;
                } catch (SuperAgentException error) {
                    guard.close();
                    throw error;
                }
            }
            long remaining = deadlineNanos - System.nanoTime();
            if (remaining <= 0) {
                throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                        "Timed out waiting for resource write ownership");
            }
            try {
                Thread.sleep(Math.min(25, Math.max(1, Duration.ofNanos(remaining).toMillis())));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "Resource write wait was interrupted");
            }
        }
    }

    private final class ResourceWriteGuard {
        private final ResourceWriteLock lock;
        private final CancellationToken token = new CancellationToken();
        private final Runnable unregister;
        private final ScheduledFuture<?> heartbeat;
        private volatile boolean lost;

        private ResourceWriteGuard(ResourceWriteLock lock, CancellationToken parent) {
            this.lock = lock;
            this.unregister = parent.onCancel(token::cancel);
            try {
                this.heartbeat = scheduler.scheduleWithFixedDelay(() -> {
                    try {
                        renew();
                    } catch (SuperAgentException ignored) {
                    }
                }, RESOURCE_WRITE_HEARTBEAT.toMillis(), RESOURCE_WRITE_HEARTBEAT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (RuntimeException error) {
                unregister.run();
                throw error;
            }
        }

        private CancellationToken token() { return token; }
        private long fencingToken() { return lock.fencingToken(); }
        private boolean lost() { return lost; }

        private void renew() {
            if (lost) throw new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "Resource write ownership was lost");
            try {
                if (!store.renewResourceWrite(lock, RESOURCE_WRITE_TTL)) lose();
            } catch (RuntimeException error) {
                lose();
            }
            if (lost) throw new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "Resource write ownership was lost");
        }

        private void lose() {
            if (!lost) {
                lost = true;
                token.cancel();
            }
        }

        private void close() {
            heartbeat.cancel(false);
            unregister.run();
            try {
                store.releaseResourceWrite(lock);
            } catch (RuntimeException ignored) {
                // The fenced lease expires if cleanup cannot reach storage.
            }
        }
    }

    private Object finishTool(Run run, ModelToolCall call, ToolResult result) {
        Map<String, Object> eventPayload = new HashMap<>();
        eventPayload.put("toolCallId", call.id());
        eventPayload.put("tool", call.name());
        eventPayload.put("status", result.ok() ? "succeeded" : "failed");
        eventPayload.put("summary", result.summary());
        eventPayload.put("output", result.data());
        eventPayload.values().removeIf(java.util.Objects::isNull);
        emit(run.runId(), result.ok() ? "tool.completed" : "tool.failed", eventPayload);
        emitArtifacts(run, result);
        if (!result.ok()) throw result.error();
        return result.data() == null
                ? Map.of("summary", result.summary() == null ? "" : result.summary()) : result.data();
    }

    private ToolResult normalizeToolResult(Run run, ToolResult result) {
        Map<String, ArtifactRef> artifacts = new LinkedHashMap<>();
        if (result.artifacts() != null) {
            List<?> requested = result.artifacts() instanceof ArtifactRef single
                    ? List.of(single)
                    : result.artifacts() instanceof Collection<?> values ? List.copyOf(values) : null;
            if (requested == null || binaries == null || requested.size() > 32) {
                throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED, "Tool returned invalid artifacts");
            }
            for (Object value : requested) {
                if (!(value instanceof ArtifactRef reference) || reference.id() == null) {
                    throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                            "Tool returned an invalid artifact reference");
                }
                ArtifactRef stored = binaries.artifact(reference.id()).orElseThrow(() ->
                        new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                                "Tool artifact not found or expired"));
                if (!reference.equals(stored)) {
                    throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED,
                            "Tool artifact reference does not match stored metadata");
                }
                if (!stored.tenantId().equals(run.request().actor().tenantId())
                        || !stored.sessionId().equals(run.sessionId())
                        || !stored.runId().equals(run.runId())) {
                    throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED,
                            "Tool artifact belongs to another run");
                }
                artifacts.put(stored.id(), stored);
            }
        }

        Object data = result.data();
        if (data != null) {
            byte[] serialized = json(data).getBytes(StandardCharsets.UTF_8);
            if (serialized.length > 64 * 1024) {
                String summary = result.summary() == null
                        ? "Tool result stored as an artifact" : result.summary();
                if (binaries != null) {
                    String safeRunId = run.runId().substring(0, Math.min(8, run.runId().length()));
                    ArtifactRef artifact = binaries.saveArtifact(
                            run.request().actor().tenantId(), run.sessionId(), run.runId(),
                            "tool-result-" + safeRunId + ".json", "application/json", serialized);
                    artifacts.put(artifact.id(), artifact);
                    data = Map.of("summary", summary, "artifactId", artifact.id(), "truncated", true);
                } else {
                    data = Map.of("summary", summary, "truncated", true);
                }
            }
        }

        return new ToolResult(result.toolCallId(), result.ok(), data,
                result.error(), result.summary(), List.copyOf(artifacts.values()), result.usage());
    }

    private void emitArtifacts(Run run, ToolResult result) {
        if (!(result.artifacts() instanceof List<?> values)) return;
        Set<String> recorded = store.eventsAfter(run.runId(), 0).stream()
                .filter(event -> "artifact.created".equals(event.type()))
                .map(event -> String.valueOf(event.payload().get("artifactId")))
                .collect(java.util.stream.Collectors.toSet());
        for (Object value : values) {
            if (!(value instanceof ArtifactRef artifact) || !recorded.add(artifact.id())) continue;
            emit(run.runId(), "artifact.created", Map.of(
                    "artifactId", artifact.id(),
                    "name", artifact.name(),
                    "mimeType", artifact.mimeType(),
                    "size", artifact.size(),
                    "sha256", artifact.sha256(),
                    "expiresAt", artifact.expiresAt().toString(),
                    "toolCallId", result.toolCallId(),
                    "artifact", mapper.convertValue(artifact, Map.class)));
        }
    }

    private ToolResult executeRoute(ToolRoute route, ToolCallContext context, Map<String, Object> arguments,
                                    CancellationToken token) {
        return switch (route.kind()) {
            case "power" -> powers.get(route.id()).execute(context, arguments);
            case "power-mcp" -> executeMcpTool(route, context, arguments, token);
            case "skill" -> {
                LoadedSkill skill = skills.load(route.id()).orElseThrow(() -> unknownTool("skill:" + route.id()));
                yield ToolResult.success(context.toolCallId(), Map.of(
                        "skill", skill.definition().name(), "body", skill.body(),
                        "availableReferences", skill.referencePaths(),
                        "contentHash", skill.definition().contentHash()), "Skill loaded");
            }
            case "skill-reference" -> executeSkillReference(route, context, arguments);
            case "mcp" -> executeMcpTool(route, context, arguments, token);
            default -> throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Unsupported tool route");
        };
    }

    private ToolResult executeSkillReference(ToolRoute route, ToolCallContext context, Map<String, Object> arguments) {
        String path = (String) arguments.get("path");
        Map<String, SkillReference> references = loadedSkillReferences.computeIfAbsent(context.runId(),
                key -> new ConcurrentHashMap<>());
        SkillReference reference = references.get(path);
        if (reference == null) {
            reference = skills.loadReference(route.id(), path).orElseThrow(() ->
                    new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Skill reference not found"));
            int size = reference.content().getBytes(StandardCharsets.UTF_8).length;
            long total = references.values().stream().mapToLong(item -> item.content().getBytes(StandardCharsets.UTF_8).length).sum();
            if (references.size() >= MAX_SKILL_REFERENCES || total + size > MAX_SKILL_REFERENCE_BYTES) {
                throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Skill references exceed the run limit");
            }
            references.put(path, reference);
        }
        return ToolResult.success(context.toolCallId(), Map.of(
                "path", reference.path(), "content", reference.content(), "contentHash", reference.contentHash()),
                "Skill reference loaded");
    }

    private ToolResult executeMcpTool(ToolRoute route, ToolCallContext context, Map<String, Object> arguments,
                                      CancellationToken token) {
        Map<String, Object> output = mcps.callTool(route.serverId(), route.toolName(), arguments, token);
        if (Boolean.TRUE.equals(output.get("isError"))) {
            return ToolResult.failure(context.toolCallId(), new SuperAgentException(
                    ErrorCode.TOOL_EXECUTION_FAILED, "MCP tool reported failure"));
        }
        return ToolResult.success(context.toolCallId(), output, "MCP tool completed");
    }

    private void awaitApproval(Run run, CompiledAgent agent, ModelToolCall call, CancellationToken token) {
        String actionHash = actionHash(run, agent, call);
        Approval approval = store.listApprovals(run.runId()).stream()
                .filter(item -> item.toolCallId().equals(call.id()))
                .reduce((first, second) -> second).orElse(null);
        if (approval == null) {
            setState(run.runId(), RunStatus.WAITING_APPROVAL, null);
            Duration timeout = Durations.parse(graph.security().getApproval().getTimeout());
            ResourceReference resource = resourceReference(call.arguments(), run.request().context());
            Map<String, Object> additionalPayload = Map.of("authorization", run.request().authorizationMode());
            ApprovalManager.PendingApproval pending = approvals.request(new ApprovalRequest(run.runId(), call.id(), call.name(),
                    call.arguments(), actionHash, Instant.now().plus(timeout), run.request().actor(), agent.id(),
                    resource == null ? null : resource.type(), resource == null ? null : resource.id()), timeout, additionalPayload,
                    auditRedactor);
            approval = pending.approval();
            if (!store.supportsAtomicApprovalLifecycle()) {
                EventDraft draft = ApprovalManager.requestDraft(approval, call.arguments(), additionalPayload, auditRedactor);
                emit(run.runId(), draft.type(), draft.payload());
            }
        } else if (!approval.actionHash().equals(actionHash)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval action hash mismatch");
        }
        if (store.supportsRunLeases()) {
            awaitDurableApproval(approval.approvalId(), actionHash, token);
        } else {
            ApprovalManager.PendingApproval pending = approvals.restore(approval);
            try {
                if (!pending.decision().get()) throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval rejected or expired");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval interrupted");
            } catch (java.util.concurrent.ExecutionException error) {
                throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval failed");
            }
        }
        token.throwIfCancelled();
        approvals.consume(approval.approvalId(), actionHash);
        requireApprovalDispatchState(run, token);
    }

    private void requireApprovalDispatchState(Run run, CancellationToken token) {
        token.throwIfCancelled();
        Run current = store.getRun(run.runId()).orElseThrow(() ->
                new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + run.runId()));
        if (current.status() != RunStatus.WAITING_APPROVAL && current.status() != RunStatus.RUNNING) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT,
                    "Run cannot dispatch an approved tool: " + current.status());
        }
    }

    private void awaitDurableApproval(String approvalId, String actionHash, CancellationToken token) {
        while (true) {
            token.throwIfCancelled();
            Approval current = store.getApproval(approvalId)
                    .orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found: " + approvalId));
            if (!current.actionHash().equals(actionHash)) {
                throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Approval action hash mismatch");
            }
            if (current.status() == Approval.ApprovalStatus.APPROVED || current.status() == Approval.ApprovalStatus.CONSUMED) {
                emitApprovalDecision(current);
                return;
            }
            if (current.status() != Approval.ApprovalStatus.PENDING || !Instant.now().isBefore(current.expiresAt())) {
                if (current.status() == Approval.ApprovalStatus.PENDING) {
                    approvals.cancelRun(current.runId(), "Approval expired", auditRedactor);
                    current = store.getApproval(approvalId).orElse(current);
                }
                emitApprovalDecision(current);
                throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval rejected or expired");
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new SuperAgentException(ErrorCode.APPROVAL_TIMEOUT, "Approval interrupted");
            }
        }
    }

    private void emitApprovalDecision(Approval approval) {
        EventDraft draft = ApprovalManager.decisionDraft(approval, auditRedactor);
        boolean recorded = store.eventsAfter(approval.runId(), 0).stream()
                .anyMatch(event -> draft.type().equals(event.type())
                        && approval.approvalId().equals(event.payload().get("approvalId")));
        if (!recorded) emit(approval.runId(), draft.type(), draft.payload());
        Run run = store.getRun(approval.runId()).orElse(null);
        if (run != null && run.status() == RunStatus.WAITING_APPROVAL
                && store.listApprovals(approval.runId()).stream().noneMatch(item -> item.status() == Approval.ApprovalStatus.PENDING)) {
            setState(approval.runId(), RunStatus.RUNNING, null);
        }
    }

    private String actionHash(Run run, CompiledAgent agent, ModelToolCall call) {
        Map<String, Object> action = new LinkedHashMap<>();
        action.put("runId", run.runId());
        action.put("actor", run.request().actor());
        action.put("agentId", agent.id());
        action.put("tool", call.name());
        action.put("arguments", call.arguments());
        action.put("authorization", run.request().authorizationMode());
        ResourceReference resource = resourceReference(call.arguments(), run.request().context());
        if (resource != null) {
            action.put("resourceType", resource.type());
            action.put("resourceId", resource.id());
        }
        action.put("configFingerprint", graph.configFingerprint());
        return hash(CanonicalJson.stringify(mapper, action));
    }

    private ResourceReference resourceReference(Map<String, Object> arguments, Map<String, Object> context) {
        String[] projectKeys = {"project-id", "projectId", "project_id"};
        String[] resourceKeys = {"resource-id", "resourceId", "resource_id", "id"};
        for (String key : projectKeys) {
            String value = stringValue(arguments.get(key));
            if (value == null) value = stringValue(context.get(key));
            if (value != null) return new ResourceReference("project", value);
        }
        for (String key : resourceKeys) {
            String value = stringValue(arguments.get(key));
            if (value != null) return new ResourceReference("resource", value);
        }
        return null;
    }

    private static String stringValue(Object value) {
        if (value == null) return null;
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }

    private record ResourceReference(String type, String id) { }

    private record ToolRoute(String kind, String id, String capabilityId, Map<String, Object> inputSchema,
                             Map<String, Object> policy) {
        String serverId() { return id.substring(0, id.indexOf('/')); }
        String toolName() { return id.substring(id.indexOf('/') + 1); }
    }

    private String resultJson(ToolResult result) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("ok", result.ok());
        value.put("data", result.data());
        value.put("summary", result.summary());
        value.put("artifacts", result.artifacts());
        value.put("usage", result.usage());
        if (result.error() != null) {
            value.put("error", Map.of("code", result.error().getCode().name(), "message", result.error().getMessage(),
                    "retryable", result.error().isRetryable(), "details", result.error().getDetails()));
        }
        return json(auditRedactor.redactMap(value));
    }

    private ToolResult restorePersistedToolResult(Run run, ModelToolCall call, ToolExecution execution,
                                                  String sourceRunId) {
        try {
            JsonNode stored = mapper.readTree(execution.resultJson());
            if (stored == null || !stored.isObject()) {
                throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Stored tool result is invalid");
            }
            ObjectNode value = (ObjectNode) stored;
            Object summary = value.get("summary");
            List<ArtifactRef> requestedArtifacts = value.get("artifacts") == null || value.get("artifacts").isNull()
                    ? List.of()
                    : mapper.convertValue(value.get("artifacts"), new com.fasterxml.jackson.core.type.TypeReference<List<ArtifactRef>>() { });
            if (requestedArtifacts.size() > 32) {
                throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Stored tool result has too many artifacts");
            }
            Run sourceRun = store.getRun(sourceRunId).orElseThrow(() ->
                    new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Stored tool result owner is missing"));
            List<ArtifactRef> artifacts = new ArrayList<>();
            Map<String, ArtifactRef> replacements = new LinkedHashMap<>();
            for (ArtifactRef reference : requestedArtifacts) {
                if (reference == null || reference.id() == null || binaries == null) {
                    throw new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                            "Stored tool artifact is unavailable");
                }
                ArtifactRef persisted = binaries.artifact(reference.id()).orElseThrow(() ->
                        new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                                "Stored tool artifact not found or expired: " + reference.id()));
                if (!reference.id().equals(persisted.id())
                        || !reference.tenantId().equals(persisted.tenantId())
                        || !reference.sessionId().equals(persisted.sessionId())
                        || !reference.runId().equals(persisted.runId())
                        || !reference.name().equals(persisted.name())
                        || !reference.mimeType().equals(persisted.mimeType())
                        || reference.size() != persisted.size()
                        || !reference.sha256().equals(persisted.sha256())) {
                    throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED,
                            "Stored tool artifact metadata does not match binary storage");
                }
                if (!persisted.tenantId().equals(run.request().actor().tenantId())
                        || !persisted.tenantId().equals(sourceRun.request().actor().tenantId())
                        || !persisted.sessionId().equals(sourceRun.sessionId())
                        || !persisted.runId().equals(sourceRunId)) {
                    throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED,
                            "Stored tool artifact ownership is invalid");
                }
                ArtifactRef rebound = persisted;
                if (!sourceRunId.equals(run.runId())) {
                    rebound = binaries.saveArtifact(run.request().actor().tenantId(), run.sessionId(), run.runId(),
                            persisted.name(), persisted.mimeType(), binaries.artifactContent(persisted.id()));
                    replacements.put(persisted.id(), rebound);
                }
                artifacts.add(rebound);
            }
            JsonNode rewritten = rewriteArtifactReferences(value, replacements);
            ((ObjectNode) rewritten).set("artifacts", mapper.valueToTree(artifacts));
            Map<String, Object> result = mapper.convertValue(rewritten,
                    new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            Map<String, Object> usage = result.get("usage") == null ? Map.of()
                    : mapper.convertValue(result.get("usage"), new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            ToolResult restored;
            if (!Boolean.TRUE.equals(result.get("ok"))) {
                Map<?, ?> error = result.get("error") instanceof Map<?, ?> fields ? fields : Map.of();
                Object message = error.get("message");
                SuperAgentException failure = new SuperAgentException(ErrorCode.valueOf(String.valueOf(error.get("code"))),
                        message == null ? "Stored tool failed" : String.valueOf(message),
                        Boolean.TRUE.equals(error.get("retryable")), error.get("details") instanceof Map<?, ?> fields
                                ? mapper.convertValue(fields, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { }) : Map.of());
                restored = new ToolResult(call.id(), false, result.get("data"), failure,
                        summary == null ? failure.getMessage() : String.valueOf(summary), artifacts, usage);
            } else {
                restored = new ToolResult(call.id(), true, result.get("data"), null,
                        summary == null ? "" : String.valueOf(summary), artifacts, usage);
            }
            if (!sourceRunId.equals(run.runId()) && !replacements.isEmpty()) {
                saveToolExecution(new ToolExecution(call.id(), run.runId(), execution.capabilityId(), execution.name(),
                        execution.arguments(), execution.idempotencyKey(), ToolExecution.DispatchPhase.RESULT_PERSISTED,
                        restored.ok() ? ToolExecution.ExecutionStatus.SUCCEEDED : ToolExecution.ExecutionStatus.FAILED,
                        resultJson(restored), execution.createdAt(), Instant.now()));
            }
            return restored;
        } catch (SuperAgentException error) {
            throw error;
        } catch (Exception error) {
            throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Stored tool result is invalid");
        }
    }

    private JsonNode rewriteArtifactReferences(JsonNode node, Map<String, ArtifactRef> replacements) {
        if (node.isObject()) {
            String id = node.path("id").asText(null);
            if (id != null && node.has("runId") && replacements.containsKey(id)) {
                return mapper.valueToTree(replacements.get(id));
            }
            ObjectNode object = (ObjectNode) node;
            Iterator<Map.Entry<String, JsonNode>> fields = object.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                object.set(field.getKey(), rewriteArtifactReferences(field.getValue(), replacements));
            }
            return object;
        }
        if (node.isArray()) {
            for (int index = 0; index < node.size(); index++) {
                ((com.fasterxml.jackson.databind.node.ArrayNode) node).set(
                        index, rewriteArtifactReferences(node.get(index), replacements));
            }
            return node;
        }
        return node.isTextual() && replacements.containsKey(node.textValue())
                ? mapper.valueToTree(replacements.get(node.textValue()).id()) : node;
    }

    public List<ToolDescriptor> tools(String agentId) {
        CompiledAgent agent = graph.agents().get(agentId);
        if (agent == null) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Agent not found: " + agentId);
        return descriptors(agent, Set.of());
    }

    private List<ToolDescriptor> descriptors(CompiledAgent agent, Set<String> selectedSkills) {
        List<ToolDescriptor> result = new ArrayList<>();
        for (String id : agent.powers()) {
            if (!visible(agent, "power:" + id, selectedSkills)) continue;
            SdkConfig.PowerConfig config = graph.powers().get(id);
            ToolRoute route;
            try {
                route = route(agent, "power:" + id, selectedSkills);
            } catch (SuperAgentException unavailable) {
                if (unavailable.getCode() == ErrorCode.MCP_CONNECTION_FAILED) continue;
                throw unavailable;
            }
            Map<String, Object> policy = route.policy();
            String sideEffect = String.valueOf(policy.get("side-effect"));
            result.add(new ToolDescriptor("power:" + id, config.getDescription(), config.getInputSchema(),
                    route.capabilityId(), sideEffect, Boolean.TRUE.equals(policy.get("idempotent"))));
        }
        for (String id : agent.subagents()) {
            if (visible(agent, "agent:" + id, selectedSkills)) {
                CompiledAgent child = graph.agents().get(id);
                result.add(new ToolDescriptor("agent:" + id, child.description(), DELEGATION_INPUT_SCHEMA,
                        "agent:" + id, "delegation", true));
            }
        }
        for (SkillDefinition definition : skills.listEnabled()) {
            if (agent.skills().contains(definition.name()) && visible(agent, "skill:" + definition.name(), selectedSkills)) {
                result.add(new ToolDescriptor("skill:" + definition.name(), definition.description(),
                        Map.of("type", "object", "additionalProperties", false), "skill:" + definition.name(), "read", true));
            }
        }
        for (String selected : selectedSkills) {
            String name = "skill-reference:" + selected;
            if (!agent.skills().contains(selected) || !visible(agent, name, selectedSkills)) continue;
            Map<String, Object> schema = Map.of("type", "object", "required", List.of("path"),
                    "additionalProperties", false,
                    "properties", Map.of("path", Map.of("type", "string", "minLength", 1, "maxLength", 1024)));
            result.add(new ToolDescriptor(name, "Read one declared text reference from Skill " + selected,
                    schema, name, "read", true));
        }
        if (mcps != null) {
            for (String serverId : agent.mcps()) {
                SdkConfig.McpConfig config = graph.mcps().get(serverId);
                if (config == null || !config.isEnabled()) continue;
                List<McpToolDefinition> discovered;
                try {
                    discovered = mcps.listTools(serverId);
                } catch (SuperAgentException unavailable) {
                    continue;
                }
                for (McpToolDefinition definition : discovered) {
                    String name = "mcp:" + serverId + "/" + definition.name();
                    if (!visible(agent, name, selectedSkills) || directMcpHidden(agent, serverId, definition, selectedSkills)) continue;
                    Map<String, Object> policy = mcpPolicy(config, definition);
                    result.add(new ToolDescriptor(name, definition.description(), definition.inputSchema(),
                            mcps.capabilityId(serverId, definition.name()),
                            String.valueOf(policy.get("side-effect")), Boolean.TRUE.equals(policy.get("idempotent"))));
                }
            }
        }
        return List.copyOf(result);
    }

    private String skillSummaries(CompiledAgent agent) {
        StringBuilder summary = new StringBuilder("\n\n可用 Skills（选择后调用 skill:<名称> 加载完整方法；"
                + "正文中的 references 仅在需要时通过 skill-reference:<名称> 按路径读取）：");
        for (SkillDefinition definition : skills.listEnabled()) {
            if (agent.skills().contains(definition.name()) && visible(agent, "skill:" + definition.name(), Set.of())) {
                summary.append("\n- ").append(definition.name()).append(": ").append(definition.description());
            }
        }
        return summary.toString();
    }

    private boolean visible(CompiledAgent agent, String name) {
        return visible(agent, name, Set.of());
    }

    private boolean visible(CompiledAgent agent, String name, Set<String> selectedSkills) {
        if (name.startsWith("skill-reference:")) {
            String skillName = "skill:" + name.substring("skill-reference:".length());
            boolean allowed = agent.allowedTools().isEmpty()
                    || agent.allowedTools().stream().anyMatch(pattern -> matches(pattern, name) || matches(pattern, skillName));
            boolean denied = agent.deniedTools().stream().anyMatch(pattern -> matches(pattern, name) || matches(pattern, skillName));
            return allowed && !denied;
        }
        boolean allowed = agent.allowedTools().isEmpty() || agent.allowedTools().stream().anyMatch(pattern -> matches(pattern, name));
        boolean denied = agent.deniedTools().stream().anyMatch(pattern -> matches(pattern, name));
        if (!allowed || denied) return false;
        if (name.startsWith("skill:")) return true;
        for (String selected : selectedSkills) {
            if (!agent.skills().contains(selected)) return false;
            List<String> restrictions = skills.listEnabled().stream().filter(item -> item.name().equals(selected))
                    .map(SkillDefinition::allowedTools).findFirst().orElse(List.of());
            if (!restrictions.isEmpty() && restrictions.stream().noneMatch(pattern -> matches(pattern, name))) return false;
        }
        return true;
    }

    private boolean matches(String pattern, String name) {
        if (pattern.endsWith(":*")) return name.startsWith(pattern.substring(0, pattern.length() - 1));
        if (pattern.endsWith("/*")) return name.startsWith(pattern.substring(0, pattern.length() - 1));
        return pattern.equals(name);
    }

    private void validateArguments(Map<String, Object> schema, Map<String, Object> arguments) {
        JsonSchemaValidator.validate(schema, arguments);
    }

    private String normalizeThinking(String requested, CompiledModel model) {
        String value = requested == null ? graph.defaultThinking() : requested;
        List<String> levels = model.capabilities().thinkingLevels();
        if (levels.contains(value)) return value;
        List<String> order = List.of("off", "low", "medium", "high");
        int index = order.indexOf(value);
        return order.stream().limit(index < 0 ? 0 : index + 1).filter(levels::contains).reduce((a, b) -> b)
                .orElse(levels.isEmpty() ? "off" : levels.get(0));
    }

    private String normalizeAuthorization(TaskRequest request, boolean requestPhase) {
        String requested = request.authorizationMode();
        String value = requested == null ? graph.defaultAuthorizationMode() : requested;
        if (requestPhase && !graph.allowAuthorizationOverride() && requested != null
                && !graph.defaultAuthorizationMode().equals(requested)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Authorization mode override is disabled");
        }
        if (!AUTHORIZATION_MODE_RANK.containsKey(value)
                || !graph.authorizationModes().isEmpty() && !graph.authorizationModes().containsKey(value)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Authorization mode not allowed: " + value);
        }
        String actorMaximum = accessPolicy.maximumAuthorizationMode(request.actor());
        if (!AUTHORIZATION_MODE_RANK.containsKey(actorMaximum)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Actor authorization policy returned an invalid mode");
        }
        String effective = authorizationPrivilege(value) <= authorizationPrivilege(actorMaximum) ? value : actorMaximum;
        if (!graph.authorizationModes().isEmpty() && !graph.authorizationModes().containsKey(effective)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Effective authorization mode is not configured: " + effective);
        }
        return effective;
    }

    private static int authorizationPrivilege(String mode) {
        return AUTHORIZATION_MODE_RANK.get(mode);
    }

    private static final Map<String, Integer> AUTHORIZATION_MODE_RANK = Map.of(
            "read-only", 0, "controlled", 1, "auto-approved", 2);

    private TaskRequest withAuthorization(TaskRequest request, String authorization) {
        return TaskRequest.builder().entryAgent(request.entryAgent()).sessionId(request.sessionId())
                .message(request.message()).context(request.context()).model(request.model()).thinking(request.thinking())
                .authorizationMode(authorization).attachmentIds(request.attachmentIds()).metadata(request.metadata())
                .idempotencyKey(request.idempotencyKey()).actor(request.actor()).build();
    }

    public void cancel(String runId) {
        cancelTree(runId, "client request");
    }

    public ToolExecution reconcileToolResult(String runId, String toolCallId, String capabilityId,
                                               ToolResult result, Actor actor) {
        if (closed.get()) throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Runtime is closed");
        if (!store.supportsToolOutcomeOutbox()) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Tool outcome reconciliation is not supported");
        }
        if (actor == null || actor.tenantId() == null || actor.tenantId().isBlank()) {
            throw new SuperAgentException(ErrorCode.AUTH_FAILED, "A tenant actor is required for tool reconciliation");
        }
        if (result == null || toolCallId == null || toolCallId.isBlank()
                || !toolCallId.equals(result.toolCallId())) {
            throw new SuperAgentException(ErrorCode.TOOL_ARGUMENT_INVALID, "Tool result identity is invalid");
        }
        Run run = store.getRun(runId).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found"));
        if (!actor.tenantId().equals(run.request().actor().tenantId())) {
            throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Run belongs to another tenant");
        }
        if (!accessPolicy.canEnterAgent(actor, run.request().entryAgent())) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Agent entry is not authorized");
        }
        ToolOutcomeRecord outcome = store.getToolOutcome(runId, toolCallId)
                .orElseThrow(() -> new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Tool outcome not found"));
        ToolExecution execution = store.getToolExecution(runId, toolCallId)
                .orElseThrow(() -> new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Tool execution not found"));
        if (capabilityId == null || !capabilityId.equals(outcome.capabilityId())
                || !capabilityId.equals(execution.capabilityId())) {
            throw new SuperAgentException(ErrorCode.TOOL_CAPABILITY_CONFLICT, "Tool capability does not match");
        }
        if (!Instant.now().isBefore(outcome.deadline())) {
            throw new SuperAgentException(ErrorCode.TOOL_OUTCOME_UNKNOWN, "Tool outcome deadline has expired");
        }
        String resultJson = resultJson(result.artifacts() == null ? result.withArtifacts(List.of()) : result);
        if (outcome.status() == ToolOutcomeRecord.Status.RESOLVED
                && execution.dispatchPhase() == ToolExecution.DispatchPhase.RESULT_PERSISTED) {
            if (!sameJson(execution.resultJson(), resultJson)) {
                throw new SuperAgentException(ErrorCode.IDEMPOTENCY_CONFLICT,
                        "Tool outcome was already reconciled with a different result");
            }
            return execution;
        }
        if (run.status() != RunStatus.OUTCOME_UNKNOWN || outcome.status() != ToolOutcomeRecord.Status.PENDING
                || execution.dispatchPhase() != ToolExecution.DispatchPhase.DISPATCH_STARTED) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is not awaiting tool reconciliation");
        }
        RunCheckpoint checkpoint = store.getCheckpoint(runId).orElseThrow(() ->
                new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run checkpoint is missing"));
        if (!graph.configFingerprint().equals(checkpoint.configFingerprint())
                || !Instant.now().isBefore(checkpoint.deadline())
                || checkpoint.nextToolIndex() < 0
                || checkpoint.nextToolIndex() >= checkpoint.pendingToolCalls().size()
                || !toolCallId.equals(checkpoint.pendingToolCalls().get(checkpoint.nextToolIndex()).id())) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run checkpoint does not match the tool callback");
        }
        ModelToolCall call = checkpoint.pendingToolCalls().get(checkpoint.nextToolIndex());
        CompiledAgent agent = graph.agents().get(checkpointAgentId(run, checkpoint));
        Set<String> selectedSkills = new LinkedHashSet<>(checkpoint.selectedSkills());
        if (agent == null || !visible(agent, call.name(), selectedSkills)
                || !route(agent, call.name(), selectedSkills).capabilityId().equals(capabilityId)
                || accessPolicy.resourceEffect(actor, agent.id(), call.name(), call.arguments(),
                        run.request().context()) == PermissionEffect.DENY) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Tool callback is not visible to the agent");
        }
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
        lock.lock();
        try {
            if (!tryClaimLease(runId)) {
                throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run is owned by another runtime");
            }
            pendingReconciliations.add(runId);
            try {
                ToolResult normalized = normalizeToolResult(run, result);
                Instant now = Instant.now();
                ToolExecution reconciled = new ToolExecution(execution.toolCallId(), execution.runId(),
                        execution.capabilityId(), execution.name(), execution.arguments(), execution.idempotencyKey(),
                        ToolExecution.DispatchPhase.RESULT_PERSISTED,
                        normalized.ok() ? ToolExecution.ExecutionStatus.SUCCEEDED : ToolExecution.ExecutionStatus.FAILED,
                        resultJson(normalized), execution.createdAt(), now);
                ToolExecution saved = store.reconcileToolExecution(reconciled,
                        toolOutcomeRequestHash(execution), leases.get(runId));
                setState(runId, RunStatus.RUNNING, null);
                emit(runId, "tool.reconciled", Map.of("toolCallId", toolCallId, "tool", execution.name(),
                        "status", normalized.ok() ? "succeeded" : "failed"));
                Run resumed = store.getRun(runId).orElseThrow(() ->
                        new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found"));
                executor.submit(() -> {
                    try {
                        executeRun(resumed, checkpointAgentId(resumed, checkpoint),
                                checkpoint.depth(), checkpoint, true);
                    } finally {
                        resumeAncestors(runId);
                    }
                });
                return saved;
            } catch (RuntimeException error) {
                pendingReconciliations.remove(runId);
                releaseLease(runId);
                throw error;
            }
        } finally {
            lock.unlock();
        }
    }

    private void resumeAncestors(String runId) {
        Run descendant = store.getRun(runId).orElse(null);
        while (descendant != null && descendant.parentRunId() != null) {
            String parentId = descendant.parentRunId();
            Run parent = store.getRun(parentId).orElse(null);
            if (parent == null) return;
            if (parent.status() == RunStatus.OUTCOME_UNKNOWN) {
                RunCheckpoint checkpoint = store.getCheckpoint(parentId).orElse(null);
                if (checkpoint == null || checkpoint.nextToolIndex() < 0
                        || checkpoint.nextToolIndex() >= checkpoint.pendingToolCalls().size()) return;
                ModelToolCall call = checkpoint.pendingToolCalls().get(checkpoint.nextToolIndex());
                if (!("agent:" + descendant.agentId()).equals(call.name()) || !resumingRuns.add(parentId)) return;
                if (!tryClaimLease(parentId)) {
                    resumingRuns.remove(parentId);
                    return;
                }
                try {
                    executor.submit(() -> {
                        try {
                            executeRun(parent, checkpointAgentId(parent, checkpoint), checkpoint.depth(), checkpoint, true);
                        } finally {
                            resumingRuns.remove(parentId);
                        }
                    });
                } catch (RuntimeException error) {
                    resumingRuns.remove(parentId);
                    releaseLease(parentId);
                    return;
                }
            }
            descendant = parent;
        }
    }

    private boolean sameJson(String left, String right) {
        try {
            return mapper.readTree(left).equals(mapper.readTree(right));
        } catch (JsonProcessingException error) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Stored tool result is invalid");
        }
    }

    private String toolOutcomeRequestHash(ToolExecution execution) {
        Map<String, Object> request = new LinkedHashMap<>();
        request.put("capabilityId", execution.capabilityId());
        request.put("name", execution.name());
        request.put("arguments", execution.arguments());
        request.put("idempotencyKey", execution.idempotencyKey());
        return McpJsonRpc.fingerprint(mapper, request);
    }

    private void cancelTree(String runId, String reason) {
        Run run = store.getRun(runId).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found: " + runId));
        if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN) return;
        if (leases.containsKey(runId)) {
            cancellationRequested.add(runId);
            cancellations.computeIfAbsent(runId, key -> new CancellationToken()).cancel();
        }
        if (store.supportsRunLeases()) {
            store.requestRunCancellation(runId, reason, auditRedactor);
        } else {
            cancellationRequested.add(runId);
            setState(runId, RunStatus.CANCEL_REQUESTED, null);
            emit(runId, "run.cancel_requested", Map.of("reason", reason));
        }
        approvals.cancelRun(runId, "Run cancelled", auditRedactor);
        for (Run child : store.listRuns(run.sessionId())) {
            if (runId.equals(child.parentRunId())) cancelTree(child.runId(), reason);
        }
    }

    private void markTimedOut(String runId) {
        Run run = store.getRun(runId).orElse(null);
        if (run == null || isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN) return;
        timedOutRuns.add(runId);
        SuperAgentException error = new SuperAgentException(ErrorCode.RUN_TIMEOUT, "Run timed out");
        cancellations.computeIfAbsent(runId, key -> new CancellationToken()).cancel();
        try {
            approvals.cancelRun(runId, "Run timed out", auditRedactor, leases.get(runId));
        } catch (RuntimeException approvalFailure) {
            error.addSuppressed(approvalFailure);
        }
        transitionWithEvents(runId, RunStatus.TIMED_OUT, error, List.of(new EventDraft("run.timed_out", runId,
                Map.of("code", error.getCode().name(), "message", error.getMessage()))));
        for (String child : childRuns.getOrDefault(runId, List.of())) markTimedOut(child);
    }

    private void markToolUnknown(ToolExecution execution, SuperAgentException error) {
        ToolExecution unknown = new ToolExecution(execution.toolCallId(), execution.runId(), execution.capabilityId(),
                execution.name(), execution.arguments(), execution.idempotencyKey(), execution.dispatchPhase(),
                ToolExecution.ExecutionStatus.UNKNOWN, json(auditRedactor.redactMap(Map.of(
                        "error", error.getCode().name(), "message", error.getMessage()))),
                execution.createdAt(), Instant.now());
        saveToolExecution(unknown);
        transitionWithEvents(execution.runId(), RunStatus.OUTCOME_UNKNOWN, error,
                List.of(new EventDraft("tool.outcome_unknown", execution.runId(),
                        Map.of("toolCallId", execution.toolCallId(), "tool", execution.name(),
                                "code", error.getCode().name(), "message", error.getMessage()))));
    }

    private void recoverInterruptedRunsSafely() {
        if (closed.get()) return;
        try {
            recoverInterruptedRuns();
        } catch (RuntimeException ignored) {
            // A failed sweep must not suppress future periodic recovery executions.
        }
    }

    public void recoverInterruptedRuns() {
        List<Run> candidates = store.listNonTerminalRuns();
        if (candidates.isEmpty()) {
            recoveryCursor.set(new int[] {0});
            return;
        }
        int[] cursor = recoveryCursor.getAndUpdate(current -> new int[] {
                candidates.size() <= RUN_RECOVERY_BATCH_SIZE ? 0 : (current[0] + RUN_RECOVERY_BATCH_SIZE) % candidates.size()
        });
        int offset = cursor[0] % candidates.size();
        List<Run> batch = new ArrayList<>(RUN_RECOVERY_BATCH_SIZE + 1);
        for (int index = 0; index < Math.min(RUN_RECOVERY_BATCH_SIZE, candidates.size()); index++) {
            batch.add(candidates.get((offset + index) % candidates.size()));
        }
        for (Run run : batch) {
            if (closed.get()) return;
            if (isTerminal(run.status()) || run.status() == RunStatus.OUTCOME_UNKNOWN
                    || leases.containsKey(run.runId()) || pendingReconciliations.contains(run.runId())
                    || resumingRuns.contains(run.runId()) || !tryClaimLease(run.runId())) continue;
            boolean submitted = false;
            try {
                List<ToolExecution> executions = store.listToolExecutions(run.runId());
                boolean uncertain = executions.stream()
                        .anyMatch(execution -> execution.dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED
                                && execution.status() != ToolExecution.ExecutionStatus.SUCCEEDED
                                && execution.status() != ToolExecution.ExecutionStatus.FAILED)
                        || (run.status() == RunStatus.DISPATCHING && executions.isEmpty());
                if (uncertain) {
                    SuperAgentException error = new SuperAgentException(
                            ErrorCode.TOOL_OUTCOME_UNKNOWN, "Interrupted tool dispatch requires reconciliation");
                    for (ToolExecution execution : executions) {
                        if (execution.dispatchPhase() == ToolExecution.DispatchPhase.DISPATCH_STARTED
                                && execution.status() != ToolExecution.ExecutionStatus.SUCCEEDED
                                && execution.status() != ToolExecution.ExecutionStatus.FAILED) {
                            saveToolExecution(new ToolExecution(execution.toolCallId(), execution.runId(),
                                    execution.capabilityId(), execution.name(), execution.arguments(),
                                    execution.idempotencyKey(), execution.dispatchPhase(),
                                    ToolExecution.ExecutionStatus.UNKNOWN, execution.resultJson(),
                                    execution.createdAt(), Instant.now()));
                        }
                    }
                    approvals.cancelRun(run.runId(), "Run cancelled", auditRedactor);
                    finishRun(run, RunStatus.OUTCOME_UNKNOWN, error, "tool.outcome_unknown",
                            Map.of("code", error.getCode().name(), "message", error.getMessage()), Map.of());
                    continue;
                }
                if (run.status() == RunStatus.CANCEL_REQUESTED) {
                    approvals.cancelRun(run.runId(), "Run cancelled", auditRedactor);
                    SuperAgentException error = new SuperAgentException(
                            ErrorCode.RUN_STATE_CONFLICT, "Run cancelled during restart");
                    finishRun(run, RunStatus.CANCELLED, error, "run.cancelled",
                            Map.of("code", error.getCode().name(), "message", error.getMessage()), Map.of());
                    continue;
                }
                RunCheckpoint checkpoint = store.getCheckpoint(run.runId()).orElse(null);
                if (checkpoint == null && run.parentRunId() != null && run.status() == RunStatus.QUEUED) {
                    try {
                        if (!(run.request().metadata().get("delegationDepth") instanceof Number depth)
                                || depth.intValue() < 0) {
                            throw new SuperAgentException(
                                    ErrorCode.CONFIG_SCHEMA_INVALID, "Delegation checkpoint depth is invalid");
                        }
                        checkpoint = initialCheckpoint(run, run.agentId(), depth.intValue());
                        saveCheckpoint(checkpoint);
                    } catch (SuperAgentException error) {
                        approvals.cancelRun(run.runId(), "Run cancelled", auditRedactor);
                        finishRun(run, RunStatus.FAILED, error, "run.failed",
                                Map.of("code", error.getCode().name(), "message", error.getMessage()), Map.of());
                        continue;
                    }
                }
                if (checkpoint == null) {
                    approvals.cancelRun(run.runId(), "Run cancelled", auditRedactor);
                    SuperAgentException error = new SuperAgentException(
                            ErrorCode.RUNTIME_RESTARTED, "Run interrupted without a recoverable checkpoint");
                    finishRun(run, RunStatus.FAILED, error, "run.failed",
                            Map.of("code", error.getCode().name(), "message", error.getMessage()), Map.of());
                    continue;
                }
                if (!graph.configFingerprint().equals(checkpoint.configFingerprint())) {
                    approvals.cancelRun(run.runId(), "Run cancelled", auditRedactor);
                    SuperAgentException error = new SuperAgentException(
                            ErrorCode.CONFIG_SCHEMA_INVALID, "Run checkpoint configuration does not match");
                    finishRun(run, RunStatus.FAILED, error, "run.failed",
                            Map.of("code", error.getCode().name(), "message", error.getMessage()), Map.of());
                    continue;
                }
                if (!Instant.now().isBefore(checkpoint.deadline())) {
                    approvals.cancelRun(run.runId(), "Run cancelled", auditRedactor);
                    SuperAgentException error = new SuperAgentException(
                            ErrorCode.RUN_TIMEOUT, "Run timed out during restart");
                    finishRun(run, RunStatus.TIMED_OUT, error, "run.timed_out",
                            Map.of("code", error.getCode().name(), "message", error.getMessage()), Map.of());
                    continue;
                }
                if (run.status() == RunStatus.WAITING_APPROVAL
                        && checkpoint.nextToolIndex() < checkpoint.pendingToolCalls().size()) {
                    ModelToolCall call = checkpoint.pendingToolCalls().get(checkpoint.nextToolIndex());
                    Approval approval = store.listApprovals(run.runId()).stream()
                            .filter(item -> item.toolCallId().equals(call.id()))
                            .reduce((first, second) -> second).orElse(null);
                    if (approval == null) {
                        approvals.cancelRun(run.runId(), "Run cancelled", auditRedactor);
                        SuperAgentException error = new SuperAgentException(
                                ErrorCode.RUNTIME_RESTARTED, "Approval checkpoint is missing");
                        finishRun(run, RunStatus.FAILED, error, "run.failed",
                                Map.of("code", error.getCode().name(), "message", error.getMessage()), Map.of());
                        continue;
                    }
                    approvals.restore(approval);
                }
                RunCheckpoint restored = checkpoint;
                executor.submit(() -> executeRun(run, checkpointAgentId(run, restored), restored.depth(), restored));
                submitted = true;
            } finally {
                if (!submitted) releaseLease(run.runId());
            }
        }
    }

    private String checkpointAgentId(Run run, RunCheckpoint checkpoint) {
        return checkpoint.agentId() == null ? run.agentId() : checkpoint.agentId();
    }

    private <T> CompletableFuture<T> interruptibleFuture(Supplier<T> action, CancellationToken token) {
        AtomicReference<Thread> worker = new AtomicReference<>();
        CompletableFuture<T> future = new CompletableFuture<>() {
            @Override
            public boolean cancel(boolean mayInterruptIfRunning) {
                if (mayInterruptIfRunning) {
                    Thread thread = worker.get();
                    if (thread != null) thread.interrupt();
                }
                return super.cancel(mayInterruptIfRunning);
            }
        };
        Runnable unregister = token.onCancel(() -> future.cancel(true));
        future.whenComplete((value, error) -> unregister.run());
        try {
            executor.execute(() -> {
                if (future.isDone()) return;
                worker.set(Thread.currentThread());
                if (future.isDone() || token.isCancelled()) {
                    future.cancel(true);
                    return;
                }
                try {
                    future.complete(action.get());
                } catch (Throwable error) {
                    future.completeExceptionally(error);
                } finally {
                    Thread.interrupted();
                }
            });
        } catch (RuntimeException error) {
            future.completeExceptionally(error);
        }
        return future;
    }

    private <T> T await(CompletableFuture<T> future, long deadlineNanos, ErrorCode timeoutCode, String message,
                        CancellationToken token) {
        long remaining = deadlineNanos - System.nanoTime();
        if (remaining <= 0) {
            future.cancel(true);
            throw new SuperAgentException(timeoutCode, message);
        }
        try {
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            throw new SuperAgentException(timeoutCode, message);
        } catch (CancellationException error) {
            if (token.isCancelled()) throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cancelled");
            throw new SuperAgentException(timeoutCode, message);
        } catch (ExecutionException error) {
            if (error.getCause() instanceof SuperAgentException agentError) throw agentError;
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, error.getCause() == null ? message : error.getCause().getMessage());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            future.cancel(true);
            throw new SuperAgentException(timeoutCode, message);
        }
    }

    public boolean isTerminal(RunStatus status) {
        return status == RunStatus.SUCCEEDED || status == RunStatus.FAILED || status == RunStatus.CANCELLED || status == RunStatus.TIMED_OUT;
    }

    private static boolean isTerminal(BusinessIdempotencyRecord.Status status) {
        return status == BusinessIdempotencyRecord.Status.SUCCEEDED
                || status == BusinessIdempotencyRecord.Status.FAILED;
    }

    private boolean tryClaimLease(String runId) {
        if (!store.supportsRunLeases()) return true;
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
        lock.lock();
        try {
            if (leases.containsKey(runId)) return true;
            Optional<RunLease> claimed = store.acquireRunLease(runId, ownerId, RUN_LEASE_TTL);
            claimed.ifPresent(lease -> leases.put(runId, lease));
            return claimed.isPresent();
        } finally {
            lock.unlock();
        }
    }

    private void releaseLease(String runId) {
        if (!store.supportsRunLeases()) return;
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
        lock.lock();
        try {
            RunLease lease = leases.remove(runId);
            if (lease != null) store.releaseRunLease(lease);
        } finally {
            lock.unlock();
        }
    }

    private void maintainLeases() {
        for (String runId : List.copyOf(leases.keySet())) {
            java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
            lock.lock();
            try {
                RunLease current = leases.get(runId);
                if (current == null) continue;
                Optional<RunLease> renewed = store.renewRunLease(current, RUN_LEASE_TTL);
                if (renewed.isEmpty()) {
                    loseLease(runId);
                    continue;
                }
                leases.put(runId, renewed.get());
                Run run = store.getRun(runId).orElse(null);
                if (run != null && run.status() == RunStatus.CANCEL_REQUESTED) {
                    cancellationRequested.add(runId);
                    cancellations.computeIfAbsent(runId, key -> new CancellationToken()).cancel();
                    approvals.cancelRun(runId, "Run cancelled", auditRedactor, renewed.get());
                }
            } catch (RuntimeException error) {
                loseLease(runId);
            } finally {
                lock.unlock();
            }
        }
    }

    private void loseLease(String runId) {
        RunLease lease = leases.get(runId);
        ScheduledFuture<?> timeout = timeouts.remove(runId);
        if (timeout != null) timeout.cancel(false);
        cancellations.computeIfAbsent(runId, key -> new CancellationToken()).cancel();
        try {
            if (lease != null || !store.supportsRunLeases()) {
                approvals.cancelRun(runId, "Run lease lost", auditRedactor, lease);
            }
        } finally {
            releaseLease(runId);
        }
    }

    private java.util.concurrent.locks.ReentrantLock leaseLock(String runId) {
        return leaseLocks[(runId.hashCode() & Integer.MAX_VALUE) % leaseLocks.length];
    }

    private Run updateRun(Run run) {
        if (!store.supportsRunLeases()) return store.updateRun(run);
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(run.runId());
        lock.lock();
        try {
            return store.updateRun(run, leases.get(run.runId()));
        } catch (SuperAgentException conflict) {
            if (isLeaseConflict(conflict)) releaseLease(run.runId());
            throw conflict;
        } finally {
            lock.unlock();
        }
    }

    private AgentEvent appendEvent(String runId, String type, String traceId, Map<String, Object> payload) {
        if (!store.supportsRunLeases()) return store.appendEvent(runId, type, traceId, payload);
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
        lock.lock();
        try {
            return store.appendEvent(runId, type, traceId, payload, leases.get(runId));
        } catch (SuperAgentException conflict) {
            if (isLeaseConflict(conflict)) releaseLease(runId);
            throw conflict;
        } finally {
            lock.unlock();
        }
    }

    private ToolIdempotencyReservation reserveToolExecution(ToolExecution execution, ToolIdempotency idempotency) {
        if (!store.supportsRunLeases()) return store.reserveToolExecution(execution, idempotency, null);
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(execution.runId());
        lock.lock();
        try {
            return store.reserveToolExecution(execution, idempotency, leases.get(execution.runId()));
        } catch (SuperAgentException conflict) {
            if (isLeaseConflict(conflict)) releaseLease(execution.runId());
            throw conflict;
        } finally {
            lock.unlock();
        }
    }

    private ToolExecution saveToolExecution(ToolExecution execution) {
        return saveToolExecution(execution, (Instant) null);
    }

    private ToolExecution saveToolExecution(ToolExecution execution, Instant deadline) {
        ToolIdempotency idempotency = businessIdempotencies.getOrDefault(execution.runId(), Map.of())
                .get(execution.toolCallId());
        if (idempotency == null && store.supportsBusinessIdempotency()
                && execution.idempotencyKey() != null && execution.idempotencyKey().contains(":sha256:")) {
            idempotency = store.getBusinessIdempotencyByOwner(execution.runId(), execution.toolCallId())
                    .map(record -> new ToolIdempotency(record.tenantId(), record.capabilityId(),
                            record.idempotencyScopeHash(), record.businessKey(), record.requestHash(),
                            idempotencyRetention)).orElse(null);
        }
        if (idempotency != null) return saveToolExecution(execution, idempotency, deadline);
        if (!store.supportsRunLeases()) return store.saveToolExecution(execution, (RunLease) null, deadline);
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(execution.runId());
        lock.lock();
        try {
            return store.saveToolExecution(execution, leases.get(execution.runId()), deadline);
        } catch (SuperAgentException conflict) {
            if (isLeaseConflict(conflict)) releaseLease(execution.runId());
            throw conflict;
        } catch (RuntimeException error) {
            SuperAgentException conflict = unwrapStoreException(error);
            if (conflict == null) throw error;
            if (isLeaseConflict(conflict)) releaseLease(execution.runId());
            throw conflict;
        } finally {
            lock.unlock();
        }
    }

    private ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency) {
        return saveToolExecution(execution, idempotency, null);
    }

    private ToolExecution saveToolExecution(ToolExecution execution, ToolIdempotency idempotency, Instant deadline) {
        if (!store.supportsRunLeases()) return store.saveToolExecution(execution, idempotency, null, deadline);
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(execution.runId());
        lock.lock();
        try {
            return store.saveToolExecution(execution, idempotency, leases.get(execution.runId()), deadline);
        } catch (SuperAgentException conflict) {
            if (isLeaseConflict(conflict)) releaseLease(execution.runId());
            throw conflict;
        } catch (RuntimeException error) {
            SuperAgentException conflict = unwrapStoreException(error);
            if (conflict == null) throw error;
            if (isLeaseConflict(conflict)) releaseLease(execution.runId());
            throw conflict;
        } finally {
            lock.unlock();
        }
    }

    private void saveCheckpoint(RunCheckpoint checkpoint) {
        if (!store.supportsRunLeases()) {
            store.saveCheckpoint(checkpoint);
            return;
        }
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(checkpoint.runId());
        lock.lock();
        try {
            store.saveCheckpoint(checkpoint, leases.get(checkpoint.runId()));
        } catch (SuperAgentException conflict) {
            if (isLeaseConflict(conflict)) releaseLease(checkpoint.runId());
            throw conflict;
        } finally {
            lock.unlock();
        }
    }

    private void deleteCheckpoint(String runId) {
        if (!store.supportsRunLeases()) {
            store.deleteCheckpoint(runId);
            return;
        }
        java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
        lock.lock();
        try {
            store.deleteCheckpoint(runId, leases.get(runId));
        } catch (SuperAgentException conflict) {
            if (isLeaseConflict(conflict)) releaseLease(runId);
            throw conflict;
        } finally {
            lock.unlock();
        }
    }

    private static boolean isLeaseConflict(SuperAgentException error) {
        String message = error.getMessage();
        return error.getCode() == ErrorCode.RUN_STATE_CONFLICT && message != null
                && (message.startsWith("Run lease is stale or lost")
                || message.startsWith("Run fencing token conflict")
                || message.startsWith("Run fencing token exhausted"));
    }

    private static SuperAgentException unwrapStoreException(RuntimeException error) {
        Throwable cause = error;
        while (cause instanceof UndeclaredThrowableException || cause instanceof InvocationTargetException) {
            cause = cause.getCause();
        }
        return cause instanceof SuperAgentException conflict ? conflict : null;
    }

    private static boolean isRetryableStateConflict(SuperAgentException error) {
        String message = error.getMessage();
        return error.getCode() == ErrorCode.RUN_STATE_CONFLICT && message != null
                && (message.startsWith("Run sequence conflict") || message.startsWith("Run state conflict"));
    }

    private void requireStorageHealthy() {
        if (!store.isHealthy()) {
            throw new SuperAgentException(ErrorCode.SESSION_STORE_UNAVAILABLE, "Session storage is degraded");
        }
    }

    private void finishRun(Run run, RunStatus status, SuperAgentException error, String eventType,
                           Map<String, Object> payload, Map<String, Object> usage) {
        List<EventDraft> drafts = new ArrayList<>();
        if (!usage.isEmpty()) drafts.add(new EventDraft("usage.recorded", run.runId(), Map.copyOf(usage)));
        drafts.add(new EventDraft(eventType, run.runId(), payload));
        transitionWithEvents(run.runId(), status, error, drafts);
        if (status != RunStatus.OUTCOME_UNKNOWN) deleteCheckpoint(run.runId());
    }

    private Run transitionWithEvents(String runId, RunStatus status, SuperAgentException error, List<EventDraft> drafts) {
        List<EventDraft> redacted = drafts.stream()
                .map(draft -> new EventDraft(draft.type(), draft.traceId(), auditRedactor.redactMap(draft.payload())))
                .toList();
        while (true) {
            Run current = store.getRun(runId).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found"));
            if (isTerminal(current.status()) || current.status() == RunStatus.OUTCOME_UNKNOWN && status != RunStatus.OUTCOME_UNKNOWN) return current;
            Run updated = new Run(current.runId(), current.sessionId(), current.parentRunId(), current.agentId(), status,
                    current.request(), current.configFingerprint(), current.sequence(), current.createdAt(), Instant.now(),
                    error == null ? null : auditRedactor.redactError(error));
            SessionStore.EventMirror mirror = eventMirror(current, redacted);
            try {
                if (!store.supportsAtomicRunEvents()) {
                    updateRun(updated);
                    for (EventDraft draft : redacted) emit(runId, draft.type(), draft.payload());
                    return updated;
                }
                java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
                lock.lock();
                try {
                    RunLease lease = store.supportsRunLeases() ? leases.get(runId) : null;
                    if (mirror != null && store.supportsAtomicEventMirroring()) {
                        requireMirrorLease(runId);
                        return store.saveRunAndEventsWithMirror(updated, redacted, mirror, lease,
                                store.supportsRunLeases() ? leases.get(mirror.runId()) : null);
                    }
                    Run saved = store.saveRunAndEvents(updated, redacted, lease);
                    if (mirror != null) {
                        for (EventDraft mirrored : mirror.drafts()) {
                            appendEvent(mirror.runId(), mirrored.type(), mirrored.traceId(), mirrored.payload());
                        }
                    }
                    return saved;
                } catch (SuperAgentException conflict) {
                    if (isLeaseConflict(conflict)) {
                        releaseLease(runId);
                        if (mirror != null && conflict.getMessage() != null
                                && conflict.getMessage().contains(mirror.runId())) releaseLease(mirror.runId());
                    }
                    throw conflict;
                } finally {
                    lock.unlock();
                }
            } catch (SuperAgentException conflict) {
                if (!isRetryableStateConflict(conflict)) throw conflict;
                if (store.supportsRunLeases() && !leases.containsKey(runId)) throw conflict;
            }
        }
    }

    private Run setState(String runId, RunStatus status, SuperAgentException error) {
        return setState(runId, status, error, false);
    }

    private Run setState(String runId, RunStatus status, SuperAgentException error, boolean resumeUnknown) {
        while (true) {
            Run current = store.getRun(runId).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found"));
            if (isTerminal(current.status()) || current.status() == RunStatus.OUTCOME_UNKNOWN && !resumeUnknown) return current;
            if (current.status() == RunStatus.CANCEL_REQUESTED && status != RunStatus.CANCEL_REQUESTED
                    && status != RunStatus.CANCELLED) return current;
            Run updated = new Run(current.runId(), current.sessionId(), current.parentRunId(), current.agentId(), status,
                    current.request(), current.configFingerprint(), current.sequence(), current.createdAt(), Instant.now(),
                    error == null ? null : auditRedactor.redactError(error));
            try {
                return updateRun(updated);
            } catch (SuperAgentException conflict) {
                if (!isRetryableStateConflict(conflict)) throw conflict;
                if (store.supportsRunLeases() && !leases.containsKey(runId)) throw conflict;
            }
        }
    }

    private void emit(String runId, String type, Map<String, Object> payload) {
        Map<String, Object> redacted = auditRedactor.redactMap(payload);
        Run run = store.getRun(runId).orElseThrow();
        EventDraft draft = new EventDraft(type, runId, redacted);
        SessionStore.EventMirror mirror = eventMirror(run, List.of(draft));
        if (mirror != null && store.supportsAtomicEventMirroring()) {
            if (!store.supportsRunLeases()) {
                store.appendEventWithMirror(runId, type, runId, redacted, mirror, null, null);
                return;
            }
            java.util.concurrent.locks.ReentrantLock lock = leaseLock(runId);
            lock.lock();
            try {
                requireMirrorLease(runId);
                store.appendEventWithMirror(runId, type, runId, redacted, mirror,
                        leases.get(runId), leases.get(mirror.runId()));
            } catch (SuperAgentException conflict) {
                releaseConflictingLeases(conflict, runId, mirror.runId());
                throw conflict;
            } finally {
                lock.unlock();
            }
            return;
        }
        appendEvent(runId, type, runId, redacted);
        if (mirror != null) {
            for (EventDraft mirrored : mirror.drafts()) {
                appendEvent(mirror.runId(), mirrored.type(), mirrored.traceId(), mirrored.payload());
            }
        }
    }

    private SessionStore.EventMirror eventMirror(Run run, List<EventDraft> drafts) {
        return SessionStore.toolEventMirror(run, drafts);
    }

    private void requireMirrorLease(String runId) {
        if (store.supportsRunLeases() && leases.get(runId) == null) {
            throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run lease is stale or lost: " + runId);
        }
    }

    private void releaseConflictingLeases(SuperAgentException conflict, String runId, String mirrorRunId) {
        if (!isLeaseConflict(conflict)) return;
        releaseLease(runId);
        if (conflict.getMessage() != null && conflict.getMessage().contains(mirrorRunId)) releaseLease(mirrorRunId);
    }

    private String hash(String value) {
        try {
            byte[] bytes = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder result = new StringBuilder("sha256:");
            for (byte item : bytes) result.append(String.format("%02x", item));
            return result.toString();
        } catch (Exception error) { throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Hash failed"); }
    }

    private void recordModelUsage(String runId, String agentId, String modelAlias, Map<String, Object> usage) {
        Map<String, Object> payload = new HashMap<>();
        if (usage != null) payload.putAll(usage);
        payload.put("agentId", agentId);
        payload.put("modelAlias", modelAlias);
        payload.put("configFingerprint", graph.configFingerprint());
        payload.put("usageStatus", usage != null && usage.keySet().stream()
                .anyMatch(key -> !"usageStatus".equals(key)) ? "known" : "unknown");
        emit(runId, "model.usage", payload);
    }

    private void mergeModelUsage(Map<String, Object> total, Map<String, Object> usage) {
        Map<String, Object> normalized = new LinkedHashMap<>();
        if (usage != null) {
            usage.forEach((key, value) -> {
                if (!"usageStatus".equals(key)) normalized.put(key, value);
            });
        }
        String status = (String) total.get("usageStatus");
        if (normalized.isEmpty()) {
            if (status == null) {
                total.put("usageStatus", total.keySet().stream()
                        .anyMatch(key -> !"usageStatus".equals(key)) ? "partial" : "unknown");
            }
            return;
        }
        if ("unknown".equals(status) || "partial".equals(status)) total.put("usageStatus", "partial");
        mergeUsage(total, normalized);
    }

    private void mergeUsage(Map<String, Object> total, Map<String, Object> usage) {
        usage.forEach((key, value) -> {
            Object current = total.get(key);
            if (current instanceof Integer left && value instanceof Integer right) {
                total.put(key, Math.addExact(left, right));
            } else if (current instanceof Long left && value instanceof Long right) {
                total.put(key, Math.addExact(left, right));
            } else if (current instanceof Number left && value instanceof Number right) {
                total.put(key, left.doubleValue() + right.doubleValue());
            } else if (current instanceof Map<?, ?> left && value instanceof Map<?, ?> right) {
                Map<String, Object> merged = new HashMap<>();
                left.forEach((nestedKey, nestedValue) -> merged.put(String.valueOf(nestedKey), nestedValue));
                mergeUsage(merged, castUsage(right));
                total.put(key, merged);
            } else {
                total.put(key, value);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> castUsage(Map<?, ?> value) {
        return (Map<String, Object>) value;
    }

    private String json(Object value) {
        try { return mapper.writeValueAsString(value); }
        catch (JsonProcessingException error) { throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Unable to serialize tool payload"); }
    }

    public Approval decideApproval(Actor approver, String approvalId, boolean approved, String actionHash, String reason) {
        Approval decided = approvals.decide(approver, approvalId, approved, actionHash, reason);
        if (!store.supportsRunLeases() || leases.containsKey(decided.runId())) {
            emitApprovalDecision(decided);
        }
        return decided;
    }

    public CompiledAgentGraph graph() { return graph; }
    public RuntimeAccessPolicy accessPolicy() { return accessPolicy; }
    public SessionStore store() { return store; }
    public BinaryStore binaries() { return binaries; }
    public ApprovalManager approvals() { return approvals; }
    public Map<String, String> mcpServerStatus() { return mcps == null ? Map.of() : mcps.serverStatus(); }

    public Map<String, String> skillLoadingStatus() { return skills.loadingStatus(); }

    public void close() {
        close(Duration.ofSeconds(10));
    }

    public void close(Duration timeout) {
        if (!closed.compareAndSet(false, true)) return;
        try {
            try {
                Iterable<Run> ownedRuns = store.supportsRunLeases()
                        ? leases.keySet().stream().map(id -> store.getRun(id).orElse(null)).filter(java.util.Objects::nonNull).toList()
                        : store.listNonTerminalRuns();
                for (Run run : ownedRuns) cancel(run.runId());
            } finally {
                executor.shutdown();
            }
            if (!executor.awaitTermination(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            executor.shutdownNow();
        } finally {
            periodicTasks.forEach(task -> task.cancel(false));
            scheduler.shutdownNow();
            approvals.close();
            skills.close();
            if (mcps != null) mcps.close();
        }
    }
}
