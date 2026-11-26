package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.Optional;

public class SuperAgentClient {
    private final AgentRuntime runtime;

    public SuperAgentClient(AgentRuntime runtime) { this.runtime = runtime; }

    public RunHandle start(TaskRequest request) { return runtime.start(request); }
    public Optional<Run> getRun(String runId) { return runtime.store().getRun(runId); }
    public Optional<Session> getSession(String sessionId) { return runtime.store().getSession(sessionId); }
    public List<AgentEvent> eventsAfter(String runId, long after) { return runtime.store().eventsAfter(runId, after); }
    public List<Session> sessions(Actor actor) { return runtime.store().listSessions(actor); }
    public Session createSession(Actor actor, String idempotencyKey) { return runtime.store().createSession(actor, idempotencyKey); }
    public List<Run> runs(String sessionId) { return runtime.store().listRuns(sessionId); }
    public void cancel(String runId) { runtime.cancel(runId); }
    public ToolExecution reconcileToolResult(String runId, String toolCallId, String capabilityId,
                                             ToolResult result, Actor actor) {
        return runtime.reconcileToolResult(runId, toolCallId, capabilityId, result, actor);
    }
    public Approval approve(Actor approver, String approvalId, String actionHash, String reason) {
        return runtime.decideApproval(approver, approvalId, true, actionHash, reason);
    }

    public Approval reject(Actor approver, String approvalId, String actionHash, String reason) {
        return runtime.decideApproval(approver, approvalId, false, actionHash, reason);
    }
    public Optional<Approval> approval(String approvalId) { return runtime.store().getApproval(approvalId); }
    public CompiledAgentGraph graph() { return runtime.graph(); }
    public RuntimeAccessPolicy accessPolicy() { return runtime.accessPolicy(); }
    public BinaryStore binaries() { return runtime.binaries(); }
    public void close() { runtime.close(); }
}
