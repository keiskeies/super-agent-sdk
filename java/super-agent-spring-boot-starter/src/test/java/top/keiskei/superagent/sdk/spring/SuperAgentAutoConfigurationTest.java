package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.BinaryStore;
import top.keiskei.superagent.sdk.core.CompiledAgentGraph;
import top.keiskei.superagent.sdk.core.ContentScanner;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.PowerHandler;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SecretProvider;
import top.keiskei.superagent.sdk.core.SessionStore;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ToolCallContext;
import top.keiskei.superagent.sdk.core.ToolResult;
import org.junit.jupiter.api.Test;
import org.flywaydb.core.Flyway;
import org.h2.jdbcx.JdbcDataSource;
import org.springframework.boot.actuate.health.Status;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.mock.web.MockHttpServletRequest;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SuperAgentAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SuperAgentAutoConfiguration.class))
            .withPropertyValues(
                    "super-agent.models.default.provider=mock",
                    "super-agent.models.default.source=none",
                    "super-agent.models.default.id=mock",
                    "super-agent.agents.supervisor.prompt.content=test",
                    "super-agent.agents.supervisor.powers=write",
                    "super-agent.powers.write.handler.type=bean",
                    "super-agent.powers.write.handler.bean=writePower",
                    "super-agent.powers.write.input-schema.type=object",
                    "super-agent.powers.write.policy.side-effect=write",
                    "super-agent.powers.write.policy.idempotent=true",
                    "super-agent.powers.write.policy.approval=ask",
                    "super-agent.powers.write.policy.compensation=manual",
                    "super-agent.powers.write.policy.retry=never",
                    "super-agent.powers.write.policy.timeout=20s");

    @Test
    void failsClosedWithoutATrustedActorResolverAndExposesHealth() {
        runner.withUserConfiguration(PowerConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context.getBean(SuperAgentHealthIndicator.class).health().getStatus()).isEqualTo(Status.UP);
            ActorResolver resolver = context.getBean(ActorResolver.class);
            MockHttpServletRequest request = new MockHttpServletRequest();
            request.addHeader("X-Tenant-Id", "tenant-a");
            request.addHeader("X-User-Id", "alice");
            assertThatThrownBy(() -> resolver.resolve(request))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.AUTH_FAILED);
        });
    }

    @Test
    void redactsExceptionMessagesAndDetailsAtTheApiBoundary() {
        runner.withUserConfiguration(PowerConfiguration.class).run(context -> {
            SuperAgentException error = new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                    "authorization=Bearer raw-secret", true, Map.of("apiKey", "raw-key"));
            var response = context.getBean(SuperAgentErrorHandler.class).handle(error);

            assertThat(response.getBody().toString()).doesNotContain("raw-secret", "raw-key");
            assertThat(response.getBody().toString()).contains("[REDACTED]");
        });
    }

    @Test
    void rejectsConfiguredPowerWhenTheReferencedBeanIsMissing() {
        runner.withPropertyValues("super-agent.powers.write.handler.bean=missingPower").run(context -> {
            assertThat(context).hasFailed();
            assertThat(context.getStartupFailure()).hasMessageContaining("Power bean not found: write -> missingPower");
        });
    }

    @Test
    void retentionIsEnabledByDefaultAndCanBeDisabledOrSkippedForUnsupportedStores() {
        runner.withUserConfiguration(PowerConfiguration.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(SessionRetentionJob.class);
            SdkConfig.RetentionConfig retention = context.getBean(SuperAgentProperties.class)
                    .effectiveConfig().getStorage().getRetention();
            assertThat(retention.getArchiveAfter()).isEqualTo("30d");
            assertThat(retention.getBatchSize()).isEqualTo(500);
        });
        runner.withUserConfiguration(PowerConfiguration.class)
                .withPropertyValues("super-agent.storage.retention.enabled=false")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(SessionRetentionJob.class);
                });
        runner.withUserConfiguration(PowerConfiguration.class)
                .withPropertyValues("super-agent.storage.type=bean", "super-agent.storage.bean=retentionStore")
                .withBean("retentionStore", SessionStore.class, () -> new top.keiskei.superagent.sdk.core.InMemorySessionStore() {
                    @Override
                    public boolean supportsRetention() { return false; }
                })
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context).doesNotHaveBean(SessionRetentionJob.class);
                });
    }

    @Test
    void invalidRetentionConfigurationFailsStartup() {
        runner.withUserConfiguration(PowerConfiguration.class)
                .withPropertyValues("super-agent.storage.retention.archive-after=0s")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("storage.retention.archive-after");
                });
        runner.withUserConfiguration(PowerConfiguration.class)
                .withPropertyValues("super-agent.storage.retention.cleanup-interval=8d")
                .run(context -> {
                    assertThat(context).hasFailed();
                    assertThat(context.getStartupFailure()).hasMessageContaining("must not exceed archive-after or purge-after");
                });
    }

    @Test
    void bindsKebabCaseEntryFlagsAndStructuredSecretReferences() {
        runner.withUserConfiguration(PowerConfiguration.class)
                .withPropertyValues(
                        "super-agent.agents.supervisor.is-entry=true",
                        "super-agent.models.default.base-url=https://models.example.test/v1",
                        "super-agent.models.default.api-key.secret-ref.provider=env",
                        "super-agent.models.default.api-key.secret-ref.key=MODEL_API_KEY")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    SuperAgentProperties properties = context.getBean(SuperAgentProperties.class);
                    CompiledAgentGraph graph = context.getBean(CompiledAgentGraph.class);
                    assertThat(properties.getAgents().get("supervisor").isEntry()).isTrue();
                    assertThat(properties.getModels().get("default").getBaseUrl()).isEqualTo("https://models.example.test/v1");
                    assertThat(properties.getModels().get("default").getApiKey().getProvider()).isEqualTo("env");
                    assertThat(properties.getModels().get("default").getApiKey().getKey()).isEqualTo("MODEL_API_KEY");
                    assertThat(graph.entryAgent()).isEqualTo("supervisor");
                });
    }

    @Test
    void bootstrapOnlyOffersAuthorizationModesAllowedForTheActor() {
        runner.withUserConfiguration(PowerConfiguration.class)
                .withBean(ActorResolver.class, () -> request -> new Actor("tenant-a", "reader",
                        Set.of("super-agent:read-only", "super-agent:agent:*"), null))
                .withPropertyValues(
                        "super-agent.authorization.modes.read-only.description=read",
                        "super-agent.authorization.modes.controlled.description=controlled",
                        "super-agent.authorization.modes.auto-approved.description=automatic")
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    Map<String, Object> bootstrap = context.getBean(SuperAgentController.class)
                            .bootstrap(new MockHttpServletRequest());
                    @SuppressWarnings("unchecked")
                    List<Map<String, String>> modes = (List<Map<String, String>>) bootstrap.get("authorizationModes");
                    assertThat(modes).extracting(mode -> mode.get("id")).containsExactly("read-only");
                    assertThat(bootstrap.get("defaultAuthorizationMode")).isEqualTo("read-only");
                });
    }

    @Test
    void programmaticOverlaysAreMergedBeforeCompilation() {
        runner.withUserConfiguration(PowerConfiguration.class)
                .withInitializer(context -> context.getBeanFactory().registerSingleton("hostOverlay", new org.springframework.beans.factory.config.BeanPostProcessor() {
                    @Override
                    public Object postProcessBeforeInitialization(Object bean, String beanName) {
                        if (bean instanceof SuperAgentProperties properties) {
                            properties.applyOverlay(Map.of("security", Map.of("permissions", Map.of("default", "deny"))));
                        }
                        return bean;
                    }
                }))
                .run(context -> {
                    assertThat(context).hasNotFailed();
                    assertThat(context.getBean(SuperAgentProperties.class).effectiveConfig()
                            .getSecurity().getPermissions().getDefaultEffect()).isEqualTo("deny");
                    assertThat(context.getBean(CompiledAgentGraph.class).security().getPermissions().getDefaultEffect()).isEqualTo("deny");
                });
    }

    @Test
    void rejectsUnknownConfigurationPropertiesAtStartup() {
        runner.withPropertyValues("super-agent.runtime.max-stepps=10").run(context -> {
            assertThat(context).hasFailed();
            Throwable failure = context.getStartupFailure();
            while (failure.getCause() != null) failure = failure.getCause();
            assertThat(failure).hasMessageContaining("max-stepps");
        });
    }

    @Test
    void letsFlywayMigrateBeforeJdbcStoresInitializeTheirLegacySchema() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:super-agent-flyway-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        try {
            runner.withConfiguration(AutoConfigurations.of(FlywayAutoConfiguration.class))
                    .withBean(DataSource.class, () -> dataSource)
                    .withUserConfiguration(PowerConfiguration.class)
                    .withPropertyValues(
                            "super-agent.storage.type=jdbc",
                            "super-agent.storage.initialize-schema=true")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        Flyway flyway = context.getBean(Flyway.class);
                        assertThat(flyway.info().applied()).hasSize(5);
                        assertThat(flyway.info().current().getVersion().getVersion()).isEqualTo("5");
                        assertThat(context.getBean(SessionStore.class)).isInstanceOf(top.keiskei.superagent.sdk.core.JdbcSessionStore.class);
                    });
        } finally {
            shutdown(dataSource);
        }
    }

    @Test
    void productionContextStartsWithDurableStorageExternalSecretsScannerAndTrustedIdentity() {
        JdbcDataSource dataSource = productionDataSource();
        try {
            productionRunner(dataSource)
                    .withBean(ActorResolver.class, () -> request -> new Actor("tenant-a", "alice", Set.of(), "trusted-test"))
                    .withBean(ContentScanner.class, () -> (content, mimeType) -> { })
                    .withBean(SecretProvider.class, () -> ref -> "test-only-artifact-key-with-32-bytes")
                    .run(context -> {
                        assertThat(context).hasNotFailed();
                        assertThat(context.getBean(SessionStore.class)).isInstanceOf(top.keiskei.superagent.sdk.core.JdbcSessionStore.class);
                        assertThat(context.getBean(BinaryStore.class)).isInstanceOf(top.keiskei.superagent.sdk.core.JdbcBinaryStore.class);
                        assertThat(context.getBean(CompiledAgentGraph.class).models().get("default").provider())
                                .isEqualTo("openai-compatible");
                        assertThat(context.getBean(Flyway.class).info().applied()).hasSize(5);
                        assertThat(context.getBean(ActorResolver.class).resolve(new MockHttpServletRequest()).userId())
                                .isEqualTo("alice");
                    });
        } finally {
            shutdown(dataSource);
        }
    }

    @Test
    void productionContextFailsClosedWithoutScannerOrWithHeaderIdentity() {
        JdbcDataSource dataSource = productionDataSource();
        try {
            productionRunner(dataSource).run(context -> {
                assertThat(context).hasFailed();
                assertThat(context.getStartupFailure()).hasMessageContaining("ContentScanner");
            });
            productionRunner(dataSource)
                    .withBean(ContentScanner.class, () -> (content, mimeType) -> { })
                    .withBean(SecretProvider.class, () -> ref -> "test-only-artifact-key-with-32-bytes")
                    .withBean(ActorResolver.class, HeaderActorResolver::new)
                    .run(context -> {
                        assertThat(context).hasFailed();
                        assertThat(context.getStartupFailure()).hasMessageContaining("trusted ActorResolver");
                    });
        } finally {
            shutdown(dataSource);
        }
    }

    private static JdbcDataSource productionDataSource() {
        JdbcDataSource dataSource = new JdbcDataSource();
        dataSource.setURL("jdbc:h2:mem:super-agent-production-" + UUID.randomUUID()
                + ";DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=10000");
        dataSource.setUser("sa");
        return dataSource;
    }

    private static ApplicationContextRunner productionRunner(JdbcDataSource dataSource) {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(SuperAgentAutoConfiguration.class, FlywayAutoConfiguration.class))
                .withPropertyValues("spring.profiles.active=production", "spring.flyway.enabled=true")
                .withBean(DataSource.class, () -> dataSource)
                .withPropertyValues(
                        "super-agent.models.default.provider=openai-compatible",
                        "super-agent.models.default.source=environment",
                        "super-agent.models.default.id=production-model",
                        "super-agent.models.default.base-url=https://models.example.test/v1",
                        "super-agent.models.default.api-key.provider=env",
                        "super-agent.models.default.api-key.key=MODEL_API_KEY",
                        "super-agent.agents.supervisor.prompt.content=test",
                        "super-agent.agents.supervisor.powers=write",
                        "super-agent.powers.write.handler.type=bean",
                        "super-agent.powers.write.handler.bean=writePower",
                        "super-agent.powers.write.input-schema.type=object",
                        "super-agent.powers.write.policy.side-effect=write",
                        "super-agent.powers.write.policy.idempotent=true",
                        "super-agent.powers.write.policy.approval=ask",
                        "super-agent.powers.write.policy.compensation=manual",
                        "super-agent.powers.write.policy.retry=never",
                        "super-agent.powers.write.policy.timeout=20s",
                        "super-agent.model-selection.allow-request-override=false",
                        "super-agent.thinking.allow-request-override=false",
                        "super-agent.authorization.default=controlled",
                        "super-agent.authorization.allow-request-override=false",
                        "super-agent.security.permissions.default=deny",
                        "super-agent.security.network.allow-hosts=models.example.test",
                        "super-agent.security.network.allowed-ports=443",
                        "super-agent.security.network.deny-private-networks=true",
                        "super-agent.security.network.allow-http=false",
                        "super-agent.security.network.redirects=deny",
                        "super-agent.storage.type=jdbc",
                        "super-agent.storage.initialize-schema=false",
                        "super-agent.api.public-base-url=https://app.example.test",
                        "super-agent.api.diagnostics-enabled=false",
                        "super-agent.api.web.strict-csp=true",
                        "super-agent.api.web.allowed-origins=https://host.example.test,https://other.example.test",
                        "super-agent.api.web.artifact-signing-key.provider=env",
                        "super-agent.api.web.artifact-signing-key.key=SUPER_AGENT_ARTIFACT_SIGNING_KEY")
                .withUserConfiguration(PowerConfiguration.class);
    }

    private static void shutdown(DataSource dataSource) {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("SHUTDOWN");
        } catch (SQLException ignored) {
        }
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    static class PowerConfiguration {
        @org.springframework.context.annotation.Bean
        PowerHandler writePower() {
            return new PowerHandler() {
                @Override
                public String name() { return "write"; }

                @Override
                public ToolResult execute(ToolCallContext context, Map<String, Object> input) {
                    return ToolResult.success(context.toolCallId(), Map.of(), "ok");
                }
            };
        }
    }
}
