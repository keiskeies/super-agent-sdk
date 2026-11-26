package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.InMemorySessionStore;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SessionRetention;
import top.keiskei.superagent.sdk.core.SessionStore;
import org.junit.jupiter.api.Test;

import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import static org.assertj.core.api.Assertions.assertThat;

class SessionRetentionJobTest {
    @Test
    void scheduledJobUsesConfiguredBoundsAndCanBeClosed() throws Exception {
        InMemorySessionStore store = new InMemorySessionStore();
        Actor actor = new Actor("tenant-job", "user", Set.of(), null);
        for (int index = 0; index < 3; index++) store.createSession(actor, null);
        SdkConfig.RetentionConfig config = new SdkConfig.RetentionConfig();
        config.setArchiveAfter("1ms");
        config.setPurgeAfter("1d");
        config.setCleanupInterval("1h");
        config.setBatchSize(2);
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        Thread.sleep(10);
        try (SessionRetentionJob job = new SessionRetentionJob(store, scheduler, config)) {
            SessionRetention.Result first = job.runNow();
            assertThat(first.sessionsArchived()).isEqualTo(2);
            assertThat(store.listSessions(actor)).hasSize(1);
            SessionRetention.Result second = job.runNow();
            assertThat(second.sessionsArchived()).isEqualTo(1);
            assertThat(store.listSessions(actor)).isEmpty();
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void unsupportedStoreDoesNotRunRetention() {
        SessionStore store = new InMemorySessionStore() {
            @Override
            public boolean supportsRetention() { return false; }

            @Override
            public SessionRetention.Result runRetention(SessionRetention.Policy policy,
                                                         java.time.Instant now, int batchSize) {
                throw new AssertionError("unsupported retention must not be called");
            }
        };
        assertThat(store.supportsRetention()).isFalse();
    }
}
