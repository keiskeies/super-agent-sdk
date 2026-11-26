package top.keiskei.superagent.sdk.core;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class CancellationToken {
    private volatile boolean cancelled;
    private final List<Runnable> callbacks = new CopyOnWriteArrayList<>();

    public synchronized void cancel() {
        if (cancelled) return;
        cancelled = true;
        callbacks.forEach(Runnable::run);
    }

    public synchronized Runnable onCancel(Runnable callback) {
        callbacks.add(callback);
        if (cancelled) callback.run();
        return () -> callbacks.remove(callback);
    }

    public boolean isCancelled() { return cancelled; }

    public void throwIfCancelled() {
        if (cancelled) throw new SuperAgentException(ErrorCode.RUN_STATE_CONFLICT, "Run cancelled");
    }
}
