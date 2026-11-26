package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;

import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;

class JdbcBusinessIdempotencyTest extends BusinessIdempotencyContractTest {
    private JdbcDataSource dataSource;
    private ObjectMapper mapper;

    @Override
    protected SessionStore newStore() {
        dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:business-idempotency-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        mapper = new ObjectMapper().findAndRegisterModules();
        return new JdbcSessionStore(dataSource, mapper);
    }

    @Override
    protected SessionStore secondStore() {
        return new JdbcSessionStore(dataSource, mapper, false);
    }

    @org.junit.jupiter.api.AfterEach
    void shutDown() throws Exception {
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }
}
