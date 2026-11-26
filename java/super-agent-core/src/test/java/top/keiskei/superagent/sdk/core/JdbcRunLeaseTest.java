package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

class JdbcRunLeaseTest extends RunLeaseContractTest {
    private JdbcDataSource dataSource;
    private ObjectMapper mapper;

    @Override
    protected SessionStore newStore() throws SQLException {
        if (dataSource == null) {
            dataSource = new JdbcDataSource();
            dataSource.setURL("jdbc:h2:mem:run-leases-" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
            dataSource.setUser("sa");
            mapper = new ObjectMapper().findAndRegisterModules();
        }
        return new JdbcSessionStore(dataSource, mapper);
    }

    @Override
    protected SessionStore secondStore() throws SQLException {
        newStore();
        return new JdbcSessionStore(dataSource, mapper, false);
    }

    @AfterEach
    void shutDownDatabase() throws SQLException {
        if (dataSource != null) {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("SHUTDOWN");
            }
        }
    }

    @Test
    void cancellationRollsBackStatusAndEventTogether() throws Exception {
        Run run = createRun(RunStatus.RUNNING);
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("ALTER TABLE sa_runs ADD CONSTRAINT ck_test_no_cancel_sequence CHECK (sequence < 1)");
        }
        try {
            SuperAgentException failure = catchThrowableOfType(
                    () -> store.requestRunCancellation(run.runId(), "cancel"), SuperAgentException.class);
            assertThat(failure).isNotNull();
            assertThat(failure.getCode()).isEqualTo(ErrorCode.SESSION_STORE_UNAVAILABLE);
            assertThat(failure.getCause()).isInstanceOf(SQLException.class);
            assertThat(store.getRun(run.runId()).orElseThrow().status()).isEqualTo(RunStatus.RUNNING);
            assertThat(store.getRun(run.runId()).orElseThrow().sequence()).isZero();
            assertThat(store.eventsAfter(run.runId(), 0)).isEmpty();
        } finally {
            try (Connection connection = dataSource.getConnection();
                 Statement statement = connection.createStatement()) {
                statement.execute("ALTER TABLE sa_runs DROP CONSTRAINT ck_test_no_cancel_sequence");
            }
        }
        assertThat(store.requestRunCancellation(run.runId(), "cancel").status())
                .isEqualTo(RunStatus.CANCEL_REQUESTED);
    }

    @Test
    void migratesExistingRunsAndCreatesPortableLeaseIndexes() throws Exception {
        Run run = createRun(RunStatus.RUNNING);
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("DROP TABLE sa_run_leases");
            statement.execute("ALTER TABLE sa_runs DROP CONSTRAINT ck_sa_runs_fencing_token");
            statement.execute("ALTER TABLE sa_runs DROP COLUMN last_fencing_token");
        }

        JdbcSessionStore reopened = new JdbcSessionStore(dataSource, mapper);
        RunLease first = reopened.acquireRunLease(run.runId(), "owner-a", Duration.ofMinutes(1)).orElseThrow();
        assertThat(first.fencingToken()).isEqualTo(1);
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT expires_at FROM sa_run_leases WHERE run_id = '" + run.runId() + "'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getString("expires_at")).isEqualTo(first.expiresAt().toString());
        }

        List<String> indexes = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             ResultSet rows = connection.getMetaData().getIndexInfo(null, null, "SA_RUN_LEASES", false, false)) {
            while (rows.next()) {
                String name = rows.getString("INDEX_NAME");
                if (name != null) indexes.add(name);
            }
        }
        assertThat(indexes).contains("IDX_SA_RUN_LEASES_OWNER_ID", "IDX_SA_RUN_LEASES_EXPIRES_AT");

        reopened.releaseRunLease(first);
        RunLease second = reopened.acquireRunLease(run.runId(), "owner-b", Duration.ofMinutes(1)).orElseThrow();
        assertThat(second.fencingToken()).isEqualTo(2);
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery(
                     "SELECT last_fencing_token FROM sa_runs WHERE run_id = '" + run.runId() + "'")) {
            assertThat(rows.next()).isTrue();
            assertThat(rows.getLong("last_fencing_token")).isEqualTo(2);
        }
    }
}
