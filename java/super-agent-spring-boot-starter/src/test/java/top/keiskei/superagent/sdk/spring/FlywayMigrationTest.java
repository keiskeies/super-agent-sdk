package top.keiskei.superagent.sdk.spring;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.MigrationInfo;
import org.flywaydb.core.api.MigrationState;
import org.flywaydb.core.api.output.MigrateResult;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

class FlywayMigrationTest {
    @Test
    void migratesEmptyH2AndKeepsHistoryChecksumsStable() throws Exception {
        JdbcDataSource dataSource = dataSource();
        try {
            Flyway flyway = Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .load();

            MigrateResult first = flyway.migrate();
            assertThat(first.migrationsExecuted).isEqualTo(5);
            MigrationInfo[] applied = flyway.info().applied();
            assertThat(applied).extracting(info -> info.getVersion().getVersion())
                    .containsExactly("1", "2", "3", "4", "5");
            assertThat(applied).allSatisfy(info -> {
                assertThat(info.getState()).isEqualTo(MigrationState.SUCCESS);
                assertThat(info.getChecksum()).isNotNull();
            });
            List<Integer> checksums = historyChecksums(dataSource);

            MigrateResult second = flyway.migrate();
            assertThat(second.migrationsExecuted).isZero();
            flyway.validate();
            assertThat(historyChecksums(dataSource)).containsExactlyElementsOf(checksums);
        } finally {
            shutdown(dataSource);
        }
    }

    @Test
    void bootAutoConfigurationDiscoversMigrationsFromTheCoreJar() {
        JdbcDataSource dataSource = dataSource();
        try {
            new ApplicationContextRunner()
                    .withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class))
                    .withBean(DataSource.class, () -> dataSource)
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context).hasSingleBean(Flyway.class);
                        Flyway flyway = context.getBean(Flyway.class);
                        assertThat(flyway.info().applied()).hasSize(5);
                        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("5");
                    });
        } finally {
            shutdown(dataSource);
        }
    }

    private static List<Integer> historyChecksums(DataSource dataSource) throws SQLException {
        List<Integer> checksums = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("""
                     SELECT "checksum" FROM "flyway_schema_history"
                     WHERE "success" = TRUE AND "version" IS NOT NULL
                     ORDER BY "installed_rank"
                     """)) {
            while (rows.next()) {
                int checksum = rows.getInt("checksum");
                assertThat(rows.wasNull()).isFalse();
                checksums.add(checksum);
            }
        }
        return checksums;
    }

    private static JdbcDataSource dataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:flyway-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        return dataSource;
    }

    private static void shutdown(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        } catch (SQLException ignored) {
            // The context or a failed migration may already have closed the database.
        }
    }
}
