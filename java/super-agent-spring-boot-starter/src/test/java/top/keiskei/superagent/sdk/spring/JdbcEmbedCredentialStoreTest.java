package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.Statement;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class JdbcEmbedCredentialStoreTest {
    private static final Actor ACTOR = new Actor("tenant-a", "alice", Set.of("reader"), null);

    @Test
    void persistsCredentialsAcrossStoreInstances() {
        JdbcDataSource dataSource = dataSource();
        JdbcEmbedCredentialStore first = new JdbcEmbedCredentialStore(dataSource, new ObjectMapper(), true);
        JdbcEmbedCredentialStore second = new JdbcEmbedCredentialStore(dataSource, new ObjectMapper(), false);
        EmbedCredentialStore.EmbedCredential credential = credential("access", EmbedCredentialStore.EmbedCredential.Kind.ACCESS,
                Instant.now().plusSeconds(60));

        first.save(credential);

        assertThat(second.findAccessToken(credential.tokenHash())).contains(credential);
        second.deleteExpired();
        assertThat(second.findAccessToken(credential.tokenHash())).contains(credential);
    }

    @Test
    void onlyOneConcurrentConsumerCanExchangeTheCredential() throws Exception {
        JdbcDataSource dataSource = dataSource();
        JdbcEmbedCredentialStore store = new JdbcEmbedCredentialStore(dataSource, new ObjectMapper(), true);
        EmbedCredentialStore.EmbedCredential credential = credential("exchange", EmbedCredentialStore.EmbedCredential.Kind.EXCHANGE,
                Instant.now().plusSeconds(60));
        store.save(credential);
        int workers = 16;
        ExecutorService executor = Executors.newFixedThreadPool(workers);
        CountDownLatch ready = new CountDownLatch(workers);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> results = new ArrayList<>();
        try {
            for (int index = 0; index < workers; index++) {
                results.add(executor.submit(() -> {
                    ready.countDown();
                    start.await();
                    return store.consumeExchangeToken(credential.tokenHash()).isPresent();
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            int consumed = 0;
            for (Future<Boolean> result : results) {
                assertThat(result.get(10, TimeUnit.SECONDS)).isIn(true, false);
                if (result.get()) consumed++;
            }
            assertThat(consumed).isEqualTo(1);
            assertThat(store.consumeExchangeToken(credential.tokenHash())).isEmpty();
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void expiredCredentialsAreNotReturned() {
        JdbcEmbedCredentialStore store = new JdbcEmbedCredentialStore(dataSource(), new ObjectMapper(), true);
        EmbedCredentialStore.EmbedCredential expired = credential("expired", EmbedCredentialStore.EmbedCredential.Kind.ACCESS,
                Instant.now().minusSeconds(1));
        store.save(expired);

        assertThat(store.findAccessToken(expired.tokenHash())).isEmpty();
        assertThat(store.findAccessToken(expired.tokenHash())).isEmpty();
    }

    @Test
    void legacyCredentialsAreInvalidatedWhenBindingsAreAdded() throws Exception {
        JdbcDataSource dataSource = dataSource();
        String legacyHash = "a".repeat(64);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE sa_web_credentials (
                        token_hash CHAR(64) PRIMARY KEY,
                        kind VARCHAR(16) NOT NULL,
                        actor_json CLOB NOT NULL,
                        parent_origin VARCHAR(1024) NOT NULL,
                        session_id VARCHAR(255),
                        expires_at VARCHAR(64) NOT NULL
                    )
                    """);
            statement.execute("INSERT INTO sa_web_credentials VALUES ('" + legacyHash
                    + "', 'ACCESS', '{}', 'https://app.example', 'session-1', '"
                    + Instant.now().plusSeconds(60) + "')");
        }

        JdbcEmbedCredentialStore store = new JdbcEmbedCredentialStore(dataSource, new ObjectMapper(), true);
        assertThat(store.findAccessToken(legacyHash)).isEmpty();
        EmbedCredentialStore.EmbedCredential credential = credential("new", EmbedCredentialStore.EmbedCredential.Kind.ACCESS,
                Instant.now().plusSeconds(60));
        store.save(credential);
        assertThat(store.findAccessToken(credential.tokenHash())).contains(credential);
    }

    private static EmbedCredentialStore.EmbedCredential credential(String hash, EmbedCredentialStore.EmbedCredential.Kind kind,
                                                                   Instant expiresAt) {
        return new EmbedCredentialStore.EmbedCredential(hash.repeat(64).substring(0, 64), kind, ACTOR,
                "https://app.example", "supervisor", Map.of("project", Map.of("id", "P100")),
                "session-1", expiresAt);
    }

    private static JdbcDataSource dataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:web-credentials-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        return dataSource;
    }
}
