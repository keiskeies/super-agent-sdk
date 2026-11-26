package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class AgentRuntimePeriodicRecoveryTest {
    private static final String YAML = """
            super-agent:
              name: periodic-runtime-recovery-test
              default-entry-agent: worker
              models:
                default:
                  provider: mock
                  source: none
                  id: mock
              authorization:
                default: controlled
                modes:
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
                    approval: inherit
                    compensation: manual
                    retry: never
                    timeout: 20s
            """;
    private static final Duration SWEEP_INTERVAL = Duration.ofSeconds(30);
    private static final int SWEEP_BATCH_SIZE = 100;
    private static final Actor REQUESTER = new Actor("tenant-a", "alice",
            Set.of("super-agent:agent:worker", "super-agent:auto-approved"), null);
    private static final ModelToolCall WRITE_CALL = new ModelToolCall("write-call", "power:write",
            Map.of("project-id", "P100"));

    private final List<AgentRuntime> runtimes = new ArrayList<>();
    private final List<ExecutorService> executors = new ArrayList<>();
    private final List<ManualScheduler> schedulers = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (int index = runtimes.size() - 1; index >= 0; index--) runtimes.get(index).close();
        schedulers.forEach(ManualScheduler::shutdown);
        executors.forEach(ExecutorService::shutdownNow);
    }

    @Test
    void replacementSweepsUnexpiredRunAndRecoversItAfterLeaseExpiry() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CompiledAgentGraph graph = graph();
        Session session = store.createSession(REQUESTER, null);
        Run run = interruptedRun(session, graph, "delayed-recovery", RunStatus.RUNNING);
        store.createRun(run);
        store.saveCheckpoint(checkpoint(run, Instant.now().plus(Duration.ofMinutes(5))));
        RunLease abandoned = store.acquireRunLease(run.runId(), "abandoned-owner", Duration.ofMinutes(2)).orElseThrow();
        ManualScheduler scheduler = scheduler();
        AtomicInteger recoveryCalls = new AtomicInteger();
        ExecutorService executor = executor();
        AgentRuntime replacement = runtime(graph, store, provider(request -> {
            assertThat(request.messages().stream().anyMatch(message -> "tool".equals(message.role()))).isTrue();
            recoveryCalls.incrementAndGet();
            return ModelResponse.text("recovered");
        }), executor, scheduler);

        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
        assertThat(recoveryCalls).hasValue(0);
        assertThat(store.acquireRunLease(run.runId(), "other-instance", Duration.ofMinutes(2))).isEmpty();

        store.releaseRunLease(abandoned);
        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        awaitStatus(store, run.runId(), RunStatus.SUCCEEDED);
        assertThat(recoveryCalls).hasValue(1);
        assertThat(store.eventsAfter(run.runId(), 0).stream().map(AgentEvent::type))
                .containsOnlyOnce("run.resumed").containsOnlyOnce("run.completed");
    }

    @Test
    void sweepSkipsLocallyOwnedRunWithoutDuplicatingInFlightWork() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CompiledAgentGraph graph = graph();
        Session session = store.createSession(REQUESTER, null);
        CountDownLatch enteredModel = new CountDownLatch(1);
        CountDownLatch releaseModel = new CountDownLatch(1);
        AtomicInteger modelCalls = new AtomicInteger();
        ExecutorService executor = executor();
        ManualScheduler scheduler = scheduler();
        AgentRuntime owner = runtime(graph, store, provider(request -> {
            modelCalls.incrementAndGet();
            enteredModel.countDown();
            await(releaseModel);
            return ModelResponse.text("done");
        }), executor, scheduler);

        owner.start(TaskRequest.builder().sessionId(session.sessionId()).entryAgent("worker")
                .actor(REQUESTER).message("write").authorizationMode("auto-approved").build());
        assertThat(enteredModel.await(5, TimeUnit.SECONDS)).isTrue();
        Run owned = store.listNonTerminalRuns().get(0);
        store.saveCheckpoint(checkpoint(owned, Instant.now().plus(Duration.ofMinutes(5))));

        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        assertThat(modelCalls).hasValue(1);
        assertThat(store.eventsAfter(owned.runId(), 0).stream().map(AgentEvent::type))
                .doesNotContain("run.resumed", "run.failed", "tool.outcome_unknown");

        releaseModel.countDown();
        awaitStatus(store, owned.runId(), RunStatus.SUCCEEDED);
        assertThat(modelCalls).hasValue(1);
        assertThat(store.eventsAfter(owned.runId(), 0).stream().map(AgentEvent::type))
                .containsOnlyOnce("run.started").containsOnlyOnce("run.completed");
    }

    @Test
    void sweepFailureDoesNotSuppressLaterSweepsAndBoundsProcessedBatch() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CompiledAgentGraph graph = graph();
        Session session = store.createSession(REQUESTER, "batched-recovery");
        List<RunLease> abandonedLeases = new ArrayList<>();
        for (int index = 0; index < SWEEP_BATCH_SIZE; index++) {
            abandonedLeases.add(createLeasedRun(store, session, graph, "queued-" + index));
        }
        ExecutorService executor = executor();
        ManualScheduler scheduler = scheduler();
        AtomicBoolean failListing = new AtomicBoolean();
        AtomicInteger listingCalls = new AtomicInteger();
        SessionStore failingStore = (SessionStore) java.lang.reflect.Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[]{SessionStore.class}, (proxy, method, arguments) -> {
                    if ("listNonTerminalRuns".equals(method.getName())) {
                        listingCalls.incrementAndGet();
                        if (failListing.get()) throw new IllegalStateException("transient listing failure");
                    }
                    return method.invoke(store, arguments);
                });
        AgentRuntime runtime = runtime(graph, failingStore, provider(request -> ModelResponse.text("unexpected")),
                executor, scheduler);
        assertThat(store.listNonTerminalRuns()).hasSize(SWEEP_BATCH_SIZE);
        assertThat(listingCalls).as("startup lists candidates without stealing active leases").hasValue(1);

        // The 101st sorted candidate wraps the next 100-item window, leaving queued-99 for the following sweep.
        abandonedLeases.add(createLeasedRun(store, session, graph, "queued-" + SWEEP_BATCH_SIZE));
        ScheduledFuture<?> recoveryTask = scheduler.recoveryTask();
        assertThat(recoveryTask != null).isTrue();

        failListing.set(true);
        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        assertThat(store.listNonTerminalRuns()).hasSize(SWEEP_BATCH_SIZE + 1);
        assertThat(recoveryTask.isDone()).isFalse();
        assertThat(recoveryTask.isCancelled()).isFalse();

        failListing.set(false);
        abandonedLeases.forEach(store::releaseRunLease);
        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        assertThat(store.listNonTerminalRuns()).hasSize(1);
        assertThat(store.listNonTerminalRuns().get(0).runId()).isEqualTo("queued-99");
        assertThat(store.listRuns(session.sessionId())).filteredOn(item -> item.status() == RunStatus.FAILED)
                .hasSize(SWEEP_BATCH_SIZE)
                .allMatch(item -> item.error().getCode() == ErrorCode.RUNTIME_RESTARTED);

        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        assertThat(store.listNonTerminalRuns()).isEmpty();
        assertThat(store.listRuns(session.sessionId())).hasSize(SWEEP_BATCH_SIZE + 1)
                .allMatch(item -> item.status() == RunStatus.FAILED)
                .allMatch(item -> item.error().getCode() == ErrorCode.RUNTIME_RESTARTED);
        assertThat(listingCalls).hasValue(4);

        runtime.close();
        assertThat(scheduler.isShutdown()).isTrue();
        assertThat(recoveryTask.isCancelled()).isTrue();
        assertThat(executor.isShutdown()).isTrue();
    }

    @Test
    void periodicSweepNeverResumesUnknownOutcomeOrTouchesTerminalRuns() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        CompiledAgentGraph graph = graph();
        Session session = store.createSession(REQUESTER, null);
        Run unknown = interruptedRun(session, graph, "unknown", RunStatus.OUTCOME_UNKNOWN);
        store.createRun(unknown);
        store.saveCheckpoint(checkpoint(unknown, Instant.now().plus(Duration.ofMinutes(5))));
        Run terminal = new Run("terminal", session.sessionId(), null, "worker", RunStatus.SUCCEEDED,
                request(session), graph.configFingerprint(), 0, Instant.now(), Instant.now(), null);
        store.createRun(terminal);
        ManualScheduler scheduler = scheduler();
        AtomicInteger modelCalls = new AtomicInteger();
        SessionStore observedStore = (SessionStore) java.lang.reflect.Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[]{SessionStore.class}, (proxy, method, arguments) -> {
                    if ("listNonTerminalRuns".equals(method.getName())) {
                        return List.of(unknown, terminal);
                    }
                    return method.invoke(store, arguments);
                });
        runtime(graph, observedStore, provider(request -> {
            modelCalls.incrementAndGet();
            return ModelResponse.text("must not run");
        }), executor(), scheduler);

        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        scheduler.firePeriodicTask(SWEEP_INTERVAL);
        assertThat(store.getRun(unknown.runId()).orElseThrow().status()).isEqualTo(RunStatus.OUTCOME_UNKNOWN);
        assertThat(store.getRun(terminal.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(store.getCheckpoint(unknown.runId())).isPresent();
        assertThat(store.eventsAfter(unknown.runId(), 0)).noneMatch(event -> "run.resumed".equals(event.type()));
        assertThat(modelCalls).hasValue(0);
        assertThat(store.acquireRunLease(unknown.runId(), "reconciler", Duration.ofSeconds(5)).isPresent()).isTrue();
    }

    private AgentRuntime runtime(CompiledAgentGraph graph, SessionStore store, ModelProvider provider,
                                 ExecutorService executor, ManualScheduler scheduler) {
        ApprovalManager approvals = new ApprovalManager(store, scheduler);
        AgentRuntime runtime = new AgentRuntime(graph, Map.of("default", provider), new PowerRegistry(),
                store, approvals, new ObjectMapper(), executor, scheduler);
        runtimes.add(runtime);
        return runtime;
    }

    private ExecutorService executor() {
        ExecutorService executor = Executors.newCachedThreadPool(runnable -> {
            Thread thread = new Thread(runnable, "periodic-recovery-test");
            thread.setDaemon(true);
            return thread;
        });
        executors.add(executor);
        return executor;
    }

    private ManualScheduler scheduler() {
        ManualScheduler scheduler = new ManualScheduler();
        schedulers.add(scheduler);
        return scheduler;
    }

    private static CompiledAgentGraph graph() {
        return new ConfigCompiler().compile(new ConfigLoader().load(new ByteArrayInputStream(
                YAML.getBytes(StandardCharsets.UTF_8))));
    }

    private static RunLease createLeasedRun(InMemorySessionStore store, Session session, CompiledAgentGraph graph,
                                            String runId) {
        store.createRun(interruptedRun(session, graph, runId, RunStatus.QUEUED));
        return store.acquireRunLease(runId, "abandoned-owner", Duration.ofMinutes(2)).orElseThrow();
    }

    private static Run interruptedRun(Session session, CompiledAgentGraph graph, String runId, RunStatus status) {
        return new Run(runId, session.sessionId(), null, "worker", status, request(session),
                graph.configFingerprint(), 0, Instant.now(), Instant.now(), null);
    }

    private static TaskRequest request(Session session) {
        return TaskRequest.builder().sessionId(session.sessionId()).entryAgent("worker").actor(REQUESTER)
                .message("write").authorizationMode("auto-approved").build();
    }

    private static RunCheckpoint checkpoint(Run run, Instant deadline) {
        return new RunCheckpoint(run.runId(), run.configFingerprint(), "worker", 0, 0,
                List.of(ModelMessage.system("work"), ModelMessage.user(run.request().message()),
                        ModelMessage.assistant(null, List.of(WRITE_CALL)), ModelMessage.tool("written", WRITE_CALL.id(), WRITE_CALL.name())),
                List.of(), 0, Map.of(), deadline);
    }

    private static ModelProvider provider(Completer completer) {
        return new ModelProvider() {
            @Override
            public ModelCapabilities capabilities() {
                return new ModelCapabilities(true, false, false, false, 128000, 4096, List.of("off"));
            }

            @Override
            public ModelResponse complete(ModelRequest request) {
                return completer.complete(request);
            }

            @Override
            public java.util.stream.Stream<ModelEvent> completeStream(ModelRequest request) {
                throw new UnsupportedOperationException("Non-streaming test provider");
            }
        };
    }

    private static void awaitStatus(SessionStore store, String runId, RunStatus expected) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(5).toNanos();
        while (System.nanoTime() < deadline) {
            if (store.getRun(runId).orElseThrow().status() == expected) return;
            Thread.sleep(10);
        }
        throw new AssertionError("Run did not reach " + expected + ": " + runId + " error="
                + store.getRun(runId).orElseThrow().error() + " events=" + store.eventsAfter(runId, 0));
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(15, TimeUnit.SECONDS)) throw new IllegalStateException("Model call was not released");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(error);
        }
    }

    private interface Completer {
        ModelResponse complete(ModelRequest request);
    }

    private static final class ManualScheduler extends ScheduledThreadPoolExecutor {
        private final Map<Runnable, ScheduledFuture<?>> periodicTasks = new HashMap<>();
        private final Map<Runnable, Long> initialDelays = new HashMap<>();

        private ManualScheduler() {
            super(1, (ThreadFactory) runnable -> {
                Thread thread = new Thread(runnable, "manual-recovery-scheduler");
                thread.setDaemon(true);
                return thread;
            });
            setRemoveOnCancelPolicy(true);
        }

        @Override
        public ScheduledFuture<?> scheduleAtFixedRate(Runnable command, long initialDelay, long period, TimeUnit unit) {
            return periodic(command, unit.toMillis(initialDelay));
        }

        @Override
        public ScheduledFuture<?> scheduleWithFixedDelay(Runnable command, long initialDelay, long delay, TimeUnit unit) {
            return periodic(command, unit.toMillis(initialDelay));
        }

        private ScheduledFuture<?> periodic(Runnable command, long initialDelay) {
            // Tasks run only when explicitly fired by a test; the future models scheduler bookkeeping.
            ScheduledFuture<?> future = super.schedule(() -> { }, initialDelay, TimeUnit.MILLISECONDS);
            periodicTasks.put(command, future);
            initialDelays.put(command, initialDelay);
            return future;
        }

        private void firePeriodicTask(Duration interval) {
            List<Runnable> tasks = periodicTasks.entrySet().stream()
                    .filter(entry -> initialDelays.get(entry.getKey()) == interval.toMillis()
                            && !entry.getValue().isDone())
                    .map(Map.Entry::getKey).toList();
            assertThat(tasks).as("a matching periodic task must be registered").hasSize(1);
            tasks.forEach(Runnable::run);
        }

        private ScheduledFuture<?> recoveryTask() {
            return periodicTasks.entrySet().stream()
                    .filter(entry -> initialDelays.get(entry.getKey()) == SWEEP_INTERVAL.toMillis())
                    .map(Map.Entry::getValue).findFirst().orElse(null);
        }
    }
}
