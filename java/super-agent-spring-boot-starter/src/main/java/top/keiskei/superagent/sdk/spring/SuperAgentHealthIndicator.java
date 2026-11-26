package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.AgentRuntime;
import top.keiskei.superagent.sdk.core.CompiledAgentGraph;
import top.keiskei.superagent.sdk.core.SessionStore;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

public final class SuperAgentHealthIndicator implements HealthIndicator {
    private final AgentRuntime runtime;
    private final SessionStore store;
    private final CompiledAgentGraph graph;

    public SuperAgentHealthIndicator(AgentRuntime runtime, SessionStore store, CompiledAgentGraph graph) {
        this.runtime = runtime;
        this.store = store;
        this.graph = graph;
    }

    @Override
    public Health health() {
        Health.Builder builder = Health.up()
                .withDetail("runtime", graph.name())
                .withDetail("configFingerprint", graph.configFingerprint())
                .withDetail("storage", store.getClass().getSimpleName());
        try {
            int activeRuns = runtime.store().listNonTerminalRuns().size();
            builder.withDetail("activeRuns", activeRuns);
            if (!store.isHealthy()) {
                return Health.down().withDetail("runtime", graph.name())
                        .withDetail("storage", store.getClass().getSimpleName())
                        .withDetail("activeRuns", activeRuns).build();
            }
        } catch (RuntimeException error) {
            return Health.down(error).withDetail("runtime", graph.name()).build();
        }
        return builder.build();
    }
}
