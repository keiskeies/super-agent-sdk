package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.*;
import top.keiskei.superagent.sdk.model.openai.OpenAiCompatibleModelProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.BeanNotOfRequiredTypeException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.boot.autoconfigure.AutoConfigureAfter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.flyway.FlywayMigrationInitializer;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.ApplicationContext;
import org.springframework.context.EnvironmentAware;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.EnumerablePropertySource;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.PropertySource;

import javax.sql.DataSource;

import java.net.URI;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

@Configuration(proxyBeanMethods = false)
@AutoConfigureAfter(FlywayAutoConfiguration.class)
@Import({SuperAgentController.class, SuperAgentDiagnosticsController.class, SuperAgentErrorHandler.class,
        SuperAgentWebConfiguration.class})
@EnableConfigurationProperties(SuperAgentProperties.class)
@ConditionalOnProperty(prefix = "super-agent", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SuperAgentAutoConfiguration {

    @Bean
    static BeanFactoryPostProcessor superAgentSecureProfileConfigurationProcessor() {
        return new EventDeliverySecureProfileConfigurationProcessor();
    }

    @Bean
    @ConditionalOnMissingBean
    public ObjectMapper superAgentObjectMapper() {
        return new ObjectMapper().findAndRegisterModules();
    }

    @Bean
    @ConditionalOnMissingBean
    public SecretProvider superAgentSecretProvider() {
        return new EnvironmentSecretProvider();
    }

    @Bean
    @ConditionalOnMissingBean
    public ActorResolver superAgentActorResolver(SuperAgentProperties properties,
                                                 EmbedSessionService embedSessions,
                                                 AnonymousVisitorService visitors,
                                                 ApplicationContext context,
                                                 ObjectMapper mapper,
                                                 ObjectProvider<OutboundHttpClient> http,
                                                 SecretProvider secrets) {
        return new ConfigurableActorResolver(properties, embedSessions, visitors, context, mapper, http, secrets);
    }

    @Bean
    @ConditionalOnMissingBean
    public AnonymousVisitorService superAgentAnonymousVisitorService(SuperAgentProperties properties,
                                                                     SecretProvider secrets) {
        return new AnonymousVisitorService(properties, secrets);
    }

    @Bean
    @ConditionalOnMissingBean
    public AnonymousRateLimiter superAgentAnonymousRateLimiter(SuperAgentProperties properties) {
        return new AnonymousRateLimiter(properties);
    }

    @Bean
    FilterRegistrationBean<AnonymousVisitorFilter> superAgentAnonymousVisitorFilter(
            SuperAgentProperties properties, AnonymousVisitorService visitors) {
        FilterRegistrationBean<AnonymousVisitorFilter> registration = new FilterRegistrationBean<>(
                new AnonymousVisitorFilter(properties, visitors));
        registration.setOrder(Ordered.HIGHEST_PRECEDENCE + 20);
        registration.addUrlPatterns(properties.effectiveConfig().getApi().getBasePath().replaceAll("/+$", "") + "/*");
        return registration;
    }

    @Bean
    @ConditionalOnMissingBean
    public EmbedCredentialStore superAgentEmbedCredentialStore(SuperAgentProperties properties, ObjectMapper mapper,
                                                               ObjectProvider<DataSource> dataSource,
                                                               ObjectProvider<FlywayMigrationInitializer> flywayInitializer) {
        SdkConfig config = properties.effectiveConfig();
        boolean jdbc = "jdbc".equalsIgnoreCase(config.getStorage().getType());
        DataSource source = jdbc ? dataSource.getIfAvailable() : null;
        if (jdbc && source == null) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "storage.type=jdbc requires a DataSource");
        }
        EmbedCredentialStore store = jdbc
                ? new JdbcEmbedCredentialStore(source, mapper, initializeJdbcSchema(config, flywayInitializer))
                : new InMemoryEmbedCredentialStore();
        return store;
    }

    @Bean
    @ConditionalOnMissingBean
    public EmbedSessionService superAgentEmbedSessionService(SuperAgentProperties properties,
                                                             EmbedCredentialStore credentials,
                                                             ScheduledExecutorService scheduler) {
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                credentials.deleteExpired();
            } catch (RuntimeException ignored) {
            }
        }, 1, 1, TimeUnit.HOURS);
        return new EmbedSessionService(properties, credentials);
    }

    @Bean
    @ConditionalOnMissingBean
    public ArtifactDownloadService superAgentArtifactDownloadService(SuperAgentProperties properties,
                                                                      SecretProvider secrets) {
        return new ArtifactDownloadService(properties.effectiveConfig(), secrets);
    }

    @Bean
    FilterRegistrationBean<SuperAgentWebSecurityFilter> superAgentWebSecurityFilter(SuperAgentProperties properties,
                                                                                    ObjectMapper mapper) {
        FilterRegistrationBean<SuperAgentWebSecurityFilter> registration = new FilterRegistrationBean<>(
                new SuperAgentWebSecurityFilter(properties, mapper));
        registration.setOrder(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 10);
        return registration;
    }

    @Bean
    @ConditionalOnMissingBean
    public ObjectAccessPolicy superAgentObjectAccessPolicy(RuntimeAccessPolicy runtimeAccessPolicy) {
        return new DefaultObjectAccessPolicy(runtimeAccessPolicy);
    }

    @Bean
    @ConditionalOnMissingBean
    public RuntimeAccessPolicy superAgentRuntimeAccessPolicy() {
        return new DefaultRuntimeAccessPolicy();
    }

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnMissingBean
    public ScheduledExecutorService superAgentScheduler() {
        return Executors.newSingleThreadScheduledExecutor();
    }

    @Bean
    @ConditionalOnMissingBean
    public CompiledAgentGraph superAgentGraph(SuperAgentProperties properties, Environment environment,
                                               ObjectProvider<ContentScanner> scanners,
                                               ObjectProvider<McpProcessSandbox> processSandboxes,
                                               ObjectProvider<ActorResolver> actorResolvers) {
        SdkConfig config = properties.effectiveConfig();
        HostIntegrationSupport.validate(config);
        CompiledAgentGraph graph = new ConfigCompiler().compile(config);
        ProductionConfigurationValidator.validate(graph, config, environment, scanners, processSandboxes, actorResolvers);
        return graph;
    }

    @Bean
    @ConditionalOnMissingBean
    public AuditRedactor superAgentAuditRedactor(CompiledAgentGraph graph) {
        return new AuditRedactor(graph.security().getDataPolicy());
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboundNetworkPolicy superAgentOutboundNetworkPolicy(CompiledAgentGraph graph) {
        return new OutboundNetworkPolicy(graph.security().getNetwork());
    }

    @Bean
    @ConditionalOnMissingBean
    public OutboundHttpClient superAgentOutboundHttpClient(OutboundNetworkPolicy networkPolicy) {
        return new OutboundHttpClient(networkPolicy);
    }

    @Bean
    @ConditionalOnMissingBean
    public PowerRegistry superAgentPowerRegistry(CompiledAgentGraph graph, SecretProvider secrets,
                                                  ObjectMapper mapper, ApplicationContext context,
                                                  OutboundNetworkPolicy networkPolicy) {
        PowerRegistry registry = new PowerRegistry();
        graph.powers().forEach((id, config) -> {
            PowerHandler handler = switch (config.getHandler().getType()) {
                case "bean" -> beanPower(context, id, config.getHandler().getBean());
                case "http" -> new HttpPowerHandler(id, config.getHandler(), secrets, mapper, networkPolicy);
                default -> throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                        "Unsupported power handler: " + config.getHandler().getType());
            };
            registry.register(id, handler);
        });
        return registry;
    }

    private PowerHandler beanPower(ApplicationContext context, String powerId, String beanName) {
        if (beanName == null || beanName.isBlank() || !context.containsBean(beanName)) {
            throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND,
                    "Power bean not found: " + powerId + " -> " + beanName);
        }
        try {
            return context.getBean(beanName, PowerHandler.class);
        } catch (BeanNotOfRequiredTypeException error) {
            throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND,
                    "Power bean is not a PowerHandler: " + powerId + " -> " + beanName);
        }
    }

    @Bean
    @ConditionalOnMissingBean
    public Map<String, ModelProvider> superAgentModelProviders(CompiledAgentGraph graph, SecretProvider secrets,
                                                                ObjectMapper mapper, ApplicationContext context,
                                                                ObjectProvider<ModelEndpointResolver> endpointResolvers,
                                                                OutboundNetworkPolicy networkPolicy) {
        Map<String, ModelProvider> providers = new LinkedHashMap<>();
        graph.models().forEach((alias, model) -> {
            ModelProvider provider = switch (model.provider()) {
                case "mock" -> new MockModelProvider();
                case "openai-compatible" -> new OpenAiCompatibleModelProvider(model,
                        model.apiKey() == null ? null : secrets.resolve(model.apiKey()), mapper, resolvedModel -> {
                            ModelEndpointResolver resolver = endpointResolvers.getIfAvailable();
                            return resolver == null ? URI.create(resolvedModel.baseUrl()) : resolver.resolve(resolvedModel);
                        }, model.connectTimeout(), model.readTimeout(), networkPolicy);
                case "custom" -> model.providerBean() == null ? null : context.getBean(model.providerBean(), ModelProvider.class);
                default -> throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Unsupported model provider: " + model.provider());
            };
            if (provider == null) throw new SuperAgentException(ErrorCode.MODEL_AUTH_FAILED, "Model provider unavailable: " + alias);
            providers.put(alias, provider);
        });
        return Map.copyOf(providers);
    }

    @Bean
    @ConditionalOnMissingBean
    public BinaryStore superAgentBinaryStore(SuperAgentProperties properties, ObjectProvider<DataSource> dataSource,
                                             ObjectProvider<ContentScanner> scanners,
                                             ScheduledExecutorService scheduler,
                                             ObjectProvider<FlywayMigrationInitializer> flywayInitializer) {
        SdkConfig config = properties.effectiveConfig();
        long maxAttachmentSize = org.springframework.util.unit.DataSize.parse(config.getApi().getWeb().getUploadMaxSize()).toBytes();
        if (maxAttachmentSize <= 0) throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "api.web.upload-max-size must be positive");
        ContentScanner scanner = scanners.getIfAvailable();
        BinaryStore store;
        if ("jdbc".equalsIgnoreCase(config.getStorage().getType())) {
            DataSource source = dataSource.getIfAvailable();
            if (source == null) throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "storage.type=jdbc requires a DataSource");
            boolean initializeSchema = initializeJdbcSchema(config, flywayInitializer);
            store = scanner == null ? new JdbcBinaryStore(source, initializeSchema, maxAttachmentSize,
                    50L * 1024 * 1024, java.time.Duration.ofHours(24), java.time.Duration.ofDays(30))
                    : new JdbcBinaryStore(source, initializeSchema,
                    maxAttachmentSize, 50L * 1024 * 1024, java.time.Duration.ofHours(24),
                    java.time.Duration.ofDays(30), scanner, java.time.Clock.systemUTC());
        } else {
            store = scanner == null ? new InMemoryBinaryStore(maxAttachmentSize, 50L * 1024 * 1024,
                    java.time.Duration.ofHours(24), java.time.Duration.ofDays(30))
                    : new InMemoryBinaryStore(maxAttachmentSize, 50L * 1024 * 1024,
                    java.time.Duration.ofHours(24), java.time.Duration.ofDays(30), scanner, java.time.Clock.systemUTC());
        }
        scheduler.scheduleWithFixedDelay(() -> {
            try {
                store.deleteExpired();
            } catch (RuntimeException ignored) {
            }
        }, 1, 1, TimeUnit.HOURS);
        return store;
    }

    @Bean
    @ConditionalOnMissingBean
    public SessionStore superAgentSessionStore(SuperAgentProperties properties, ObjectMapper mapper,
                                               ObjectProvider<DataSource> dataSource, ApplicationContext context,
                                               ObjectProvider<FlywayMigrationInitializer> flywayInitializer) {
        SdkConfig config = properties.effectiveConfig();
        if ("jdbc".equalsIgnoreCase(config.getStorage().getType())) {
            DataSource source = dataSource.getIfAvailable();
            if (source == null) throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "storage.type=jdbc requires a DataSource");
            return new JdbcSessionStore(source, mapper, initializeJdbcSchema(config, flywayInitializer));
        }
        if ("bean".equalsIgnoreCase(properties.getStorage().getType())) {
            String beanName = config.getStorage().getBean();
            if (!context.containsBean(beanName)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Storage bean not found: " + beanName);
            try {
                return context.getBean(beanName, SessionStore.class);
            } catch (BeanNotOfRequiredTypeException error) {
                throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Storage bean is not a SessionStore: " + beanName);
            }
        }
        return new InMemorySessionStore();
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(SessionRetentionJob.class)
    @ConditionalOnProperty(prefix = "super-agent.storage.retention", name = "enabled", havingValue = "true",
            matchIfMissing = true)
    public AutoCloseable superAgentSessionRetention(SuperAgentProperties properties, SessionStore store,
                                                   ScheduledExecutorService scheduler) {
        SdkConfig.RetentionConfig config = properties.effectiveConfig().getStorage().getRetention();
        if (!config.isEnabled() || !store.supportsRetention()) return null;
        return new SessionRetentionJob(store, scheduler, config);
    }

    // The broad return type prevents an absent optional worker from being advertised as a JdbcEventDeliveryWorker bean.
    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean(JdbcEventDeliveryWorker.class)
    @ConditionalOnProperty(prefix = "super-agent.event-delivery", name = "enabled", havingValue = "true", matchIfMissing = true)
    public AutoCloseable superAgentEventDeliveryWorker(SuperAgentProperties properties, SessionStore store,
                                                       ObjectProvider<DataSource> dataSource, ObjectMapper mapper,
                                                       ObjectProvider<EventConsumer> consumers) {
        SuperAgentProperties.EventDeliveryConfig config = properties.getEventDelivery();
        if (!config.isEnabled() || !(store instanceof JdbcSessionStore)) return null;
        List<EventConsumer> eventConsumers = consumers.orderedStream().toList();
        DataSource source = dataSource.getIfAvailable();
        if (eventConsumers.isEmpty() || source == null) return null;
        return new JdbcEventDeliveryWorker(new JdbcEventDeliveryStore(source, mapper), eventConsumers,
                config.getPollInterval(), config.getBatchSize(), config.getLeaseDuration());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public ApprovalManager superAgentApprovalManager(SessionStore store, ScheduledExecutorService scheduler,
                                                     CompiledAgentGraph graph, RuntimeAccessPolicy accessPolicy) {
        return new ApprovalManager(store, scheduler, accessPolicy, graph.security().getApproval(),
                new AuditRedactor(graph.security().getDataPolicy()));
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public SkillProvider superAgentSkillProvider(CompiledAgentGraph graph) {
        return new SkillProvider(graph.getClass().getClassLoader(), graph.skills());
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public McpClientRegistry superAgentMcpClientRegistry(CompiledAgentGraph graph, ObjectMapper mapper,
                                                         OutboundHttpClient httpClient, SecretProvider secrets,
                                                         ApplicationContext context) {
        Map<String, SdkConfig.McpConfig> referenced = new LinkedHashMap<>();
        graph.agents().values().forEach(agent -> agent.mcps().forEach(server -> {
            SdkConfig.McpConfig config = graph.mcps().get(server);
            if (config != null) referenced.put(server, config);
        }));
        McpClientRegistry registry = new McpClientRegistry(mapper, referenced, httpClient, secrets,
                context.getBeansOfType(McpTransport.class), context.getBeansOfType(McpAuthenticator.class),
                context.getBeanProvider(McpProcessSandbox.class).getIfAvailable(), graph.security().getNetwork());
        registry.start();
        return registry;
    }

    @Bean(destroyMethod = "close")
    @ConditionalOnMissingBean
    public AgentRuntime superAgentRuntime(CompiledAgentGraph graph, Map<String, ModelProvider> providers,
                                          PowerRegistry powers, SessionStore store, ApprovalManager approvals,
                                          ObjectMapper mapper, ScheduledExecutorService scheduler, RuntimeAccessPolicy accessPolicy,
                                          SkillProvider skills, McpClientRegistry mcps, BinaryStore binaries) {
        return new AgentRuntime(graph, providers, powers, store, approvals, mapper, Executors.newCachedThreadPool(),
                scheduler, accessPolicy, skills, mcps, binaries);
    }

    @Bean
    @ConditionalOnMissingBean
    public SuperAgentClient superAgentClient(AgentRuntime runtime) {
        return new SuperAgentClient(runtime);
    }

    @Bean
    @ConditionalOnMissingBean(name = "superAgentHealthIndicator")
    public HealthIndicator superAgentHealthIndicator(AgentRuntime runtime, SessionStore store, CompiledAgentGraph graph) {
        return new SuperAgentHealthIndicator(runtime, store, graph);
    }

    private static boolean initializeJdbcSchema(SdkConfig config,
                                                ObjectProvider<FlywayMigrationInitializer> flywayInitializer) {
        return config.getStorage().isInitializeSchema() && flywayInitializer.getIfAvailable() == null;
    }

    private static final class EventDeliverySecureProfileConfigurationProcessor
            implements BeanFactoryPostProcessor, EnvironmentAware, Ordered {
        private static final String EVENT_DELIVERY_PREFIX = "super-agent.event-delivery";
        private final SecureProfileConfigurationProcessor delegate = new SecureProfileConfigurationProcessor();
        private ConfigurableEnvironment environment;

        @Override
        public void setEnvironment(Environment environment) {
            this.environment = (ConfigurableEnvironment) environment;
            delegate.setEnvironment(environment);
        }

        @Override
        public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) {
            Map<String, Object> deliveryProperties = deliveryProperties();
            if (deliveryProperties.isEmpty()) {
                delegate.postProcessBeanFactory(beanFactory);
                return;
            }
            MutablePropertySources sources = environment.getPropertySources();
            List<PropertySource<?>> originals = new ArrayList<>();
            sources.forEach(originals::add);
            boolean completed = false;
            try {
                for (PropertySource<?> original : originals) {
                    PropertySource<?> core = withoutEventDelivery(original);
                    if (core != original) {
                        sources.replace(original.getName(), core);
                    }
                }
                delegate.postProcessBeanFactory(beanFactory);
                completed = true;
            } finally {
                if (!completed) {
                    restore(sources, originals);
                }
            }
            sources.addFirst(new MapPropertySource("super-agent-event-delivery", deliveryProperties));
        }

        // Event delivery is Spring-only and must be excluded from the core SdkConfig schema validation.
        private Map<String, Object> deliveryProperties() {
            Map<String, Object> result = new LinkedHashMap<>();
            for (PropertySource<?> source : environment.getPropertySources()) {
                if (!applies(source)) continue;
                for (String name : propertyNames(source)) {
                    if (!isEventDelivery(name)) continue;
                    Object value = source.getProperty(name);
                    if (value != null) result.putIfAbsent(name, value);
                }
            }
            return result;
        }

        private static PropertySource<?> withoutEventDelivery(PropertySource<?> source) {
            String[] names = propertyNames(source);
            if (Arrays.stream(names).noneMatch(EventDeliverySecureProfileConfigurationProcessor::isEventDelivery)) {
                return source;
            }
            PropertySource<?> original = source;
            return new EnumerablePropertySource<Object>(source.getName(), source) {
                @Override
                public String[] getPropertyNames() {
                    return Arrays.stream(names)
                            .filter(name -> !EventDeliverySecureProfileConfigurationProcessor.isEventDelivery(name))
                            .toArray(String[]::new);
                }

                @Override
                public Object getProperty(String name) {
                    return EventDeliverySecureProfileConfigurationProcessor.isEventDelivery(name) ? null : original.getProperty(name);
                }
            };
        }

        private static String[] propertyNames(PropertySource<?> source) {
            if (source instanceof EnumerablePropertySource<?> enumerable) return enumerable.getPropertyNames();
            if (source.getSource() instanceof Map<?, ?> map) return map.keySet().stream().map(String::valueOf).toArray(String[]::new);
            return new String[0];
        }

        private boolean applies(PropertySource<?> source) {
            String name = source.getName();
            if (!name.startsWith("Config resource")) return true;
            for (String profile : environment.getActiveProfiles()) {
                if (name.contains("application-" + profile + ".")
                        || name.contains("application-" + profile + "]")) return true;
            }
            return name.contains("application.") || name.contains("application]");
        }

        private static boolean isEventDelivery(String name) {
            return name.equals(EVENT_DELIVERY_PREFIX) || name.startsWith(EVENT_DELIVERY_PREFIX + ".");
        }

        private static void restore(MutablePropertySources sources, List<PropertySource<?>> originals) {
            List<PropertySource<?>> current = new ArrayList<>();
            sources.forEach(current::add);
            for (PropertySource<?> source : current) sources.remove(source.getName());
            originals.forEach(sources::addLast);
        }

        @Override
        public int getOrder() { return Ordered.HIGHEST_PRECEDENCE; }
    }
}
