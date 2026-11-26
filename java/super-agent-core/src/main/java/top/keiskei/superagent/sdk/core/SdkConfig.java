package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

public class SdkConfig {
    private String schemaVersion = "1.1";
    private boolean enabled = true;
    private String name = "super-agent";
    private String defaultEntryAgent = "supervisor";
    private Map<String, ModelConfig> models = Map.of();
    private ModelSelectionConfig modelSelection;
    private ThinkingConfig thinking;
    private FailoverConfig failover;
    private RetrievalConfig retrieval = new RetrievalConfig();
    private AuthorizationConfig authorization;
    private Map<String, AgentConfig> agents = Map.of();
    private Map<String, AgentConfig> subagents = Map.of();
    private Map<String, PowerConfig> powers = Map.of();
    private Map<String, SkillConfig> skills = Map.of();
    private Map<String, McpConfig> mcps = Map.of();
    private RuntimeConfig runtime = new RuntimeConfig();
    private StorageConfig storage = new StorageConfig();
    private SecurityConfig security = new SecurityConfig();
    private ObservabilityConfig observability = new ObservabilityConfig();
    private InitializationConfig initialization = new InitializationConfig();
    private DeploymentConfig deployment = new DeploymentConfig();
    private ApiConfig api = new ApiConfig();
    private IntegrationConfig integration = new IntegrationConfig();

    public String getSchemaVersion() { return schemaVersion; }
    public void setSchemaVersion(String value) { schemaVersion = value; }
    public boolean isEnabled() { return enabled; }
    public void setEnabled(boolean value) { enabled = value; }
    public String getName() { return name; }
    public void setName(String value) { name = value; }
    public String getDefaultEntryAgent() { return defaultEntryAgent; }
    public void setDefaultEntryAgent(String value) { defaultEntryAgent = value; }
    public Map<String, ModelConfig> getModels() { return models; }
    public void setModels(Map<String, ModelConfig> value) { models = value == null ? Map.of() : value; }
    public ModelSelectionConfig getModelSelection() { return modelSelection; }
    public void setModelSelection(ModelSelectionConfig value) { modelSelection = value; }
    public ThinkingConfig getThinking() { return thinking; }
    public void setThinking(ThinkingConfig value) { thinking = value; }
    public FailoverConfig getFailover() { return failover; }
    public void setFailover(FailoverConfig value) { failover = value; }
    public RetrievalConfig getRetrieval() { return retrieval; }
    public void setRetrieval(RetrievalConfig value) { retrieval = value; }
    public AuthorizationConfig getAuthorization() { return authorization; }
    public void setAuthorization(AuthorizationConfig value) { authorization = value; }
    public Map<String, AgentConfig> getAgents() { return agents; }
    public void setAgents(Map<String, AgentConfig> value) { agents = value == null ? Map.of() : value; }
    public Map<String, AgentConfig> getSubagents() { return subagents; }
    public void setSubagents(Map<String, AgentConfig> value) { subagents = value == null ? Map.of() : value; }
    public Map<String, PowerConfig> getPowers() { return powers; }
    public void setPowers(Map<String, PowerConfig> value) { powers = value == null ? Map.of() : value; }
    public Map<String, SkillConfig> getSkills() { return skills; }
    public void setSkills(Map<String, SkillConfig> value) { skills = value == null ? Map.of() : value; }
    public Map<String, McpConfig> getMcps() { return mcps; }
    public void setMcps(Map<String, McpConfig> value) { mcps = value == null ? Map.of() : value; }
    public RuntimeConfig getRuntime() { return runtime; }
    public void setRuntime(RuntimeConfig value) { runtime = value == null ? new RuntimeConfig() : value; }
    public StorageConfig getStorage() { return storage; }
    public void setStorage(StorageConfig value) { storage = value == null ? new StorageConfig() : value; }
    public SecurityConfig getSecurity() { return security; }
    public void setSecurity(SecurityConfig value) { security = value == null ? new SecurityConfig() : value; }
    public ObservabilityConfig getObservability() { return observability; }
    public void setObservability(ObservabilityConfig value) { observability = value == null ? new ObservabilityConfig() : value; }
    public InitializationConfig getInitialization() { return initialization; }
    public void setInitialization(InitializationConfig value) { initialization = value == null ? new InitializationConfig() : value; }
    public DeploymentConfig getDeployment() { return deployment; }
    public void setDeployment(DeploymentConfig value) { deployment = value == null ? new DeploymentConfig() : value; }
    public ApiConfig getApi() { return api; }
    public void setApi(ApiConfig value) { api = value == null ? new ApiConfig() : value; }
    public IntegrationConfig getIntegration() { return integration; }
    public void setIntegration(IntegrationConfig value) { integration = value == null ? new IntegrationConfig() : value; }

    public static final class ModelConfig {
        private String extend;
        private String provider;
        private String source;
        private String id;
        private String baseUrl;
        private SecretRef apiKey;
        private String connectTimeout;
        private String readTimeout;
        private Map<String, Object> sampling = Map.of();
        private Map<String, Object> capabilities = Map.of();
        private String providerBean;

        public String getExtend() { return extend; }
        public void setExtend(String value) { extend = value; }
        public String getProvider() { return provider; }
        public void setProvider(String value) { provider = value; }
        public String getSource() { return source; }
        public void setSource(String value) { source = value; }
        public String getId() { return id; }
        public void setId(String value) { id = value; }
        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String value) { baseUrl = value; }
        public SecretRef getApiKey() { return apiKey; }
        public void setApiKey(SecretRef value) { apiKey = value; }
        public String getConnectTimeout() { return connectTimeout; }
        public void setConnectTimeout(String value) { connectTimeout = value; }
        public String getReadTimeout() { return readTimeout; }
        public void setReadTimeout(String value) { readTimeout = value; }
        public Map<String, Object> getSampling() { return sampling; }
        public void setSampling(Map<String, Object> value) { sampling = value == null ? Map.of() : value; }
        public Map<String, Object> getCapabilities() { return capabilities; }
        public void setCapabilities(Map<String, Object> value) { capabilities = value == null ? Map.of() : value; }
        public String getProviderBean() { return providerBean; }
        public void setProviderBean(String value) { providerBean = value; }
    }

    public static class SecretReference {
        private String provider;
        private String key;
        private String version;
        public String getProvider() { return provider; }
        public void setProvider(String value) { provider = value; }
        public String getKey() { return key; }
        public void setKey(String value) { key = value; }
        public String getVersion() { return version; }
        public void setVersion(String value) { version = value; }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static final class SecretRef extends SecretReference {
        private SecretReference secretRef;
        public SecretReference getSecretRef() { return secretRef; }
        public void setSecretRef(SecretReference value) {
            if (value == null || value == this) return;
            if (getProvider() != null || getKey() != null || getVersion() != null) {
                throw new IllegalArgumentException("secret-ref cannot be combined with direct fields");
            }
            setProvider(value.getProvider());
            setKey(value.getKey());
            setVersion(value.getVersion());
        }
    }

    public static final class ModelSelectionConfig {
        private String defaultModel = "default";
        private boolean allowRequestOverride = true;
        private List<String> options = List.of();
        public String getDefaultModel() { return defaultModel; }
        public void setDefaultModel(String value) { defaultModel = value; }
        public String getDefault() { return defaultModel; }
        public void setDefault(String value) { defaultModel = value; }
        public boolean isAllowRequestOverride() { return allowRequestOverride; }
        public void setAllowRequestOverride(boolean value) { allowRequestOverride = value; }
        public List<String> getOptions() { return options; }
        public void setOptions(List<String> value) { options = value == null ? List.of() : value; }
    }

    public static final class ThinkingConfig {
        private String defaultLevel = "medium";
        private boolean allowRequestOverride = true;
        private List<String> options = List.of("off", "low", "medium", "high");
        public String getDefaultLevel() { return defaultLevel; }
        public void setDefaultLevel(String value) { defaultLevel = value; }
        public String getDefault() { return defaultLevel; }
        public void setDefault(String value) { defaultLevel = value; }
        public boolean isAllowRequestOverride() { return allowRequestOverride; }
        public void setAllowRequestOverride(boolean value) { allowRequestOverride = value; }
        public List<String> getOptions() { return options; }
        public void setOptions(List<String> value) { options = value == null ? List.of() : value; }
    }

    public static final class FailoverConfig {
        private boolean enabled;
        private Map<String, List<String>> routes = Map.of();
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public Map<String, List<String>> getRoutes() { return routes; }
        public void setRoutes(Map<String, List<String>> value) { routes = value == null ? Map.of() : value; }
    }

    public static final class RetrievalConfig {
        private boolean enabled;
        private int topK = 5;
        private double similarityThreshold = 0.3;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public int getTopK() { return topK; }
        public void setTopK(int value) { topK = value; }
        public double getSimilarityThreshold() { return similarityThreshold; }
        public void setSimilarityThreshold(double value) { similarityThreshold = value; }
    }

    public static final class ObservabilityConfig {
        private boolean tracing;
        private boolean exposeInternalEvents;
        public boolean isTracing() { return tracing; }
        public void setTracing(boolean value) { tracing = value; }
        public boolean isExposeInternalEvents() { return exposeInternalEvents; }
        public void setExposeInternalEvents(boolean value) { exposeInternalEvents = value; }
    }

    public static final class AuthorizationConfig {
        private String defaultMode = "controlled";
        private boolean allowRequestOverride = true;
        private Map<String, AuthorizationMode> modes = Map.of();
        public String getDefaultMode() { return defaultMode; }
        public void setDefaultMode(String value) { defaultMode = value; }
        public String getDefault() { return defaultMode; }
        public void setDefault(String value) { defaultMode = value; }
        public boolean isAllowRequestOverride() { return allowRequestOverride; }
        public void setAllowRequestOverride(boolean value) { allowRequestOverride = value; }
        public Map<String, AuthorizationMode> getModes() { return modes; }
        public void setModes(Map<String, AuthorizationMode> value) { modes = value == null ? Map.of() : value; }
    }

    public static final class AuthorizationMode {
        private String description;
        public String getDescription() { return description; }
        public void setDescription(String value) { description = value; }
    }

    public static final class AgentConfig {
        private String description;
        @JsonProperty("is-entry")
        private boolean entry;
        private boolean enabled = true;
        private PromptConfig prompt = new PromptConfig();
        private List<String> subagents = List.of();
        private List<String> powers = List.of();
        private List<String> skills = List.of();
        private List<String> mcps = List.of();
        private ToolSelection tools = new ToolSelection();
        private Limits limits = new Limits();
        private ContextPolicy context = new ContextPolicy();
        private Map<String, Object> outputSchema = Map.of();
        private String model = "inherit";
        public String getDescription() { return description; }
        public void setDescription(String value) { description = value; }
        public boolean isEntry() { return entry; }
        public void setEntry(boolean value) { entry = value; }
        @JsonIgnore
        public boolean getIsEntry() { return entry; }
        @JsonIgnore
        public void setIsEntry(boolean value) { entry = value; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public PromptConfig getPrompt() { return prompt; }
        public void setPrompt(PromptConfig value) { prompt = value == null ? new PromptConfig() : value; }
        public List<String> getSubagents() { return subagents; }
        public void setSubagents(List<String> value) { subagents = value == null ? List.of() : value; }
        public List<String> getPowers() { return powers; }
        public void setPowers(List<String> value) { powers = value == null ? List.of() : value; }
        public List<String> getSkills() { return skills; }
        public void setSkills(List<String> value) { skills = value == null ? List.of() : value; }
        public List<String> getMcps() { return mcps; }
        public void setMcps(List<String> value) { mcps = value == null ? List.of() : value; }
        public ToolSelection getTools() { return tools; }
        public void setTools(ToolSelection value) { tools = value == null ? new ToolSelection() : value; }
        public Limits getLimits() { return limits; }
        public void setLimits(Limits value) { limits = value == null ? new Limits() : value; }
        public ContextPolicy getContext() { return context; }
        public void setContext(ContextPolicy value) { context = value == null ? new ContextPolicy() : value; }
        public Map<String, Object> getOutputSchema() { return outputSchema; }
        public void setOutputSchema(Map<String, Object> value) { outputSchema = value == null ? Map.of() : value; }
        public String getModel() { return model; }
        public void setModel(String value) { model = value; }
    }

    public static final class PromptConfig {
        private String mode = "extend";
        private String content = "";
        private List<String> files = List.of();
        public String getMode() { return mode; }
        public void setMode(String value) { mode = value; }
        public String getContent() { return content; }
        public void setContent(String value) { content = value; }
        public List<String> getFiles() { return files; }
        public void setFiles(List<String> value) { files = value == null ? List.of() : value; }
    }

    public static final class ToolSelection {
        private List<String> allow = List.of();
        private List<String> deny = List.of();
        public List<String> getAllow() { return allow; }
        public void setAllow(List<String> value) { allow = value == null ? List.of() : value; }
        public List<String> getDeny() { return deny; }
        public void setDeny(List<String> value) { deny = value == null ? List.of() : value; }
    }

    public static final class Limits {
        private int maxSteps = 16;
        private String timeout = "90s";
        private int maxOutputTokens = 4096;
        public int getMaxSteps() { return maxSteps; }
        public void setMaxSteps(int value) { maxSteps = value; }
        public String getTimeout() { return timeout; }
        public void setTimeout(String value) { timeout = value; }
        public int getMaxOutputTokens() { return maxOutputTokens; }
        public void setMaxOutputTokens(int value) { maxOutputTokens = value; }
    }

    public static final class ContextPolicy {
        private String mode = "isolated";
        private List<String> memoryScope = List.of("project");
        public String getMode() { return mode; }
        public void setMode(String value) { mode = value; }
        public List<String> getMemoryScope() { return memoryScope; }
        public void setMemoryScope(List<String> value) { memoryScope = value == null ? List.of() : value; }
    }

    public static final class HandlerConfig {
        private String type;
        private String method = "POST";
        private String url;
        private HandlerAuth auth;
        private String bean;
        private String server;
        private String tool;
        public String getType() { return type; }
        public void setType(String value) { type = value; }
        public String getMethod() { return method; }
        public void setMethod(String value) { method = value; }
        public String getUrl() { return url; }
        public void setUrl(String value) { url = value; }
        public HandlerAuth getAuth() { return auth; }
        public void setAuth(HandlerAuth value) { auth = value; }
        public String getBean() { return bean; }
        public void setBean(String value) { bean = value; }
        public String getServer() { return server; }
        public void setServer(String value) { server = value; }
        public String getTool() { return tool; }
        public void setTool(String value) { tool = value; }
    }

    public static final class HandlerAuth {
        private String type;
        private SecretRef credential;
        private String tokenUrl;
        private SecretRef clientId;
        private SecretRef clientSecret;
        private List<String> scopes = List.of();
        private String audience;
        private String authenticator;
        public String getType() { return type; }
        public void setType(String value) { type = value; }
        public SecretRef getCredential() { return credential; }
        public void setCredential(SecretRef value) { credential = value; }
        public String getTokenUrl() { return tokenUrl; }
        public void setTokenUrl(String value) { tokenUrl = value; }
        public SecretRef getClientId() { return clientId; }
        public void setClientId(SecretRef value) { clientId = value; }
        public SecretRef getClientSecret() { return clientSecret; }
        public void setClientSecret(SecretRef value) { clientSecret = value; }
        public List<String> getScopes() { return scopes; }
        public void setScopes(List<String> value) { scopes = value == null ? List.of() : value; }
        public String getAudience() { return audience; }
        public void setAudience(String value) { audience = value; }
        public String getAuthenticator() { return authenticator; }
        public void setAuthenticator(String value) { authenticator = value; }
    }

    public static final class PowerConfig {
        private String description;
        private Map<String, Object> inputSchema = Map.of();
        private HandlerConfig handler = new HandlerConfig();
        private Map<String, Object> policy = Map.of();
        public String getDescription() { return description; }
        public void setDescription(String value) { description = value; }
        public Map<String, Object> getInputSchema() { return inputSchema; }
        public void setInputSchema(Map<String, Object> value) { inputSchema = value == null ? Map.of() : value; }
        public HandlerConfig getHandler() { return handler; }
        public void setHandler(HandlerConfig value) { handler = value == null ? new HandlerConfig() : value; }
        public Map<String, Object> getPolicy() { return policy; }
        public void setPolicy(Map<String, Object> value) { policy = value == null ? Map.of() : value; }
    }

    public static final class RuntimeConfig {
        private int maxSteps = 32;
        private String timeout = "180s";
        private int maxParallelToolCalls = 3;
        private int maxDelegationDepth = 2;
        private String idempotencyRetention = "24h";
        private String toolOutcomeReconciliationTimeout = "5m";
        private RuntimeContext context = new RuntimeContext();
        public int getMaxSteps() { return maxSteps; }
        public void setMaxSteps(int value) { maxSteps = value; }
        public String getTimeout() { return timeout; }
        public void setTimeout(String value) { timeout = value; }
        public int getMaxParallelToolCalls() { return maxParallelToolCalls; }
        public void setMaxParallelToolCalls(int value) { maxParallelToolCalls = value; }
        public int getMaxDelegationDepth() { return maxDelegationDepth; }
        public void setMaxDelegationDepth(int value) { maxDelegationDepth = value; }
        public String getIdempotencyRetention() { return idempotencyRetention; }
        public void setIdempotencyRetention(String value) { idempotencyRetention = value; }
        public String getToolOutcomeReconciliationTimeout() { return toolOutcomeReconciliationTimeout; }
        public void setToolOutcomeReconciliationTimeout(String value) { toolOutcomeReconciliationTimeout = value; }
        public RuntimeContext getContext() { return context; }
        public void setContext(RuntimeContext value) { context = value == null ? new RuntimeContext() : value; }
    }

    public static final class RuntimeContext {
        private int maxInputTokens = 128000;
        private double compactionThreshold = 0.8;
        private String historyPolicy = "bounded";
        public int getMaxInputTokens() { return maxInputTokens; }
        public void setMaxInputTokens(int value) { maxInputTokens = value; }
        public double getCompactionThreshold() { return compactionThreshold; }
        public void setCompactionThreshold(double value) { compactionThreshold = value; }
        public String getHistoryPolicy() { return historyPolicy; }
        public void setHistoryPolicy(String value) { historyPolicy = value; }
    }

    public static final class StorageConfig {
        private String type = "memory";
        private String bean;
        private String namespace = "super_agent";
        private boolean initializeSchema = true;
        private RetentionConfig retention = new RetentionConfig();
        public String getType() { return type; }
        public void setType(String value) { type = value; }
        public String getBean() { return bean; }
        public void setBean(String value) { bean = value; }
        public String getNamespace() { return namespace; }
        public void setNamespace(String value) { namespace = value; }
        public boolean isInitializeSchema() { return initializeSchema; }
        public void setInitializeSchema(boolean value) { initializeSchema = value; }
        public RetentionConfig getRetention() { return retention; }
        public void setRetention(RetentionConfig value) { retention = value == null ? new RetentionConfig() : value; }
    }

    /** Session archival and retention windows; durations use the SDK's compact duration syntax. */
    public static final class RetentionConfig {
        private boolean enabled = true;
        private String archiveAfter = "30d";
        private String purgeAfter = "7d";
        private String outboxRetention = "30d";
        private String deliveredRetention = "7d";
        private String deadLetterRetention = "30d";
        private String inboxRetention = "7d";
        private String resolvedToolOutcomeRetention = "7d";
        private String cleanupInterval = "1h";
        private int batchSize = 500;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String getArchiveAfter() { return archiveAfter; }
        public void setArchiveAfter(String value) { archiveAfter = value; }
        public String getPurgeAfter() { return purgeAfter; }
        public void setPurgeAfter(String value) { purgeAfter = value; }
        public String getOutboxRetention() { return outboxRetention; }
        public void setOutboxRetention(String value) { outboxRetention = value; }
        public String getDeliveredRetention() { return deliveredRetention; }
        public void setDeliveredRetention(String value) { deliveredRetention = value; }
        public String getDeadLetterRetention() { return deadLetterRetention; }
        public void setDeadLetterRetention(String value) { deadLetterRetention = value; }
        public String getInboxRetention() { return inboxRetention; }
        public void setInboxRetention(String value) { inboxRetention = value; }
        public String getResolvedToolOutcomeRetention() { return resolvedToolOutcomeRetention; }
        public void setResolvedToolOutcomeRetention(String value) { resolvedToolOutcomeRetention = value; }
        public String getCleanupInterval() { return cleanupInterval; }
        public void setCleanupInterval(String value) { cleanupInterval = value; }
        public int getBatchSize() { return batchSize; }
        public void setBatchSize(int value) { batchSize = value; }
    }

    public static final class SecurityConfig {
        private Permissions permissions = new Permissions();
        private ApprovalConfig approval = new ApprovalConfig();
        private NetworkConfig network = new NetworkConfig();
        private DataPolicyConfig dataPolicy = new DataPolicyConfig();
        public Permissions getPermissions() { return permissions; }
        public void setPermissions(Permissions value) { permissions = value == null ? new Permissions() : value; }
        public ApprovalConfig getApproval() { return approval; }
        public void setApproval(ApprovalConfig value) { approval = value == null ? new ApprovalConfig() : value; }
        public NetworkConfig getNetwork() { return network; }
        public void setNetwork(NetworkConfig value) { network = value == null ? new NetworkConfig() : value; }
        public DataPolicyConfig getDataPolicy() { return dataPolicy; }
        public void setDataPolicy(DataPolicyConfig value) { dataPolicy = value == null ? new DataPolicyConfig() : value; }
    }

    public static final class DataPolicyConfig {
        private List<String> deny = List.of();
        public List<String> getDeny() { return deny; }
        public void setDeny(List<String> value) { deny = value == null ? List.of() : value; }
    }

    public static final class Permissions {
        private String defaultEffect = "ask";
        private List<PermissionRule> rules = List.of();
        public String getDefaultEffect() { return defaultEffect; }
        public void setDefaultEffect(String value) { defaultEffect = value; }
        public String getDefault() { return defaultEffect; }
        public void setDefault(String value) { defaultEffect = value; }
        public List<PermissionRule> getRules() { return rules; }
        public void setRules(List<PermissionRule> value) { rules = value == null ? List.of() : value; }
    }

    public static final class PermissionRule {
        private Match match = new Match();
        private String effect;
        public Match getMatch() { return match; }
        public void setMatch(Match value) { match = value == null ? new Match() : value; }
        public String getEffect() { return effect; }
        public void setEffect(String value) { effect = value; }
    }

    public static final class Match {
        private List<String> tools = List.of();
        public List<String> getTools() { return tools; }
        public void setTools(List<String> value) { tools = value == null ? List.of() : value; }
    }

    public static final class ApprovalConfig {
        private String timeout = "60s";
        private String onTimeout = "deny";
        private boolean forbidSelfApproval = true;
        private boolean requireSeparationOfDuties = true;
        public String getTimeout() { return timeout; }
        public void setTimeout(String value) { timeout = value; }
        public String getOnTimeout() { return onTimeout; }
        public void setOnTimeout(String value) { onTimeout = value; }
        public boolean isForbidSelfApproval() { return forbidSelfApproval; }
        public void setForbidSelfApproval(boolean value) { forbidSelfApproval = value; }
        public boolean isRequireSeparationOfDuties() { return requireSeparationOfDuties; }
        public void setRequireSeparationOfDuties(boolean value) { requireSeparationOfDuties = value; }
    }

    public static final class NetworkConfig {
        private List<String> allowHosts = List.of();
        private List<String> allowCidrs = List.of();
        private List<Integer> allowedPorts = List.of();
        private boolean denyPrivateNetworks = true;
        private boolean allowHttp;
        private String redirects = "deny";
        public List<String> getAllowHosts() { return allowHosts; }
        public void setAllowHosts(List<String> value) { allowHosts = value == null ? List.of() : value; }
        public List<String> getAllowCidrs() { return allowCidrs; }
        public void setAllowCidrs(List<String> value) { allowCidrs = value == null ? List.of() : value; }
        public List<Integer> getAllowedPorts() { return allowedPorts; }
        public void setAllowedPorts(List<Integer> value) { allowedPorts = value == null ? List.of() : value; }
        public boolean isDenyPrivateNetworks() { return denyPrivateNetworks; }
        public void setDenyPrivateNetworks(boolean value) { denyPrivateNetworks = value; }
        public boolean isAllowHttp() { return allowHttp; }
        public void setAllowHttp(boolean value) { allowHttp = value; }
        public String getRedirects() { return redirects; }
        public void setRedirects(String value) { redirects = value; }
    }

    public static final class SkillConfig {
        private String path;
        private boolean enabled = true;
        private List<String> allowedTools = List.of();
        public String getPath() { return path; }
        public void setPath(String value) { path = value; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public List<String> getAllowedTools() { return allowedTools; }
        public void setAllowedTools(List<String> value) { allowedTools = value == null ? List.of() : value; }
    }

    public static final class McpConfig {
        private boolean enabled = true;
        private String trust;
        private String transport;
        private String command;
        private String source;
        private String executableSha256;
        private String workingDirectory;
        private String url;
        private List<String> args = List.of();
        private Map<String, String> env = Map.of();
        private String packageName;
        private String packageVersion;
        private String packageDigest;
        private String packagePath;
        private List<String> readablePaths = List.of();
        private List<String> writablePaths = List.of();
        private HandlerAuth auth;
        private List<String> allowedTools = List.of();
        private Map<String, Map<String, Object>> toolPolicies = Map.of();
        private String startupTimeout = "20s";
        private String requestTimeout = "60s";
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String getTrust() { return trust; }
        public void setTrust(String value) { trust = value; }
        public String getTransport() { return transport; }
        public void setTransport(String value) { transport = value; }
        public String getCommand() { return command; }
        public void setCommand(String value) { command = value; }
        public String getSource() { return source; }
        public void setSource(String value) { source = value; }
        public String getExecutableSha256() { return executableSha256; }
        public void setExecutableSha256(String value) { executableSha256 = value; }
        public String getWorkingDirectory() { return workingDirectory; }
        public void setWorkingDirectory(String value) { workingDirectory = value; }
        public String getUrl() { return url; }
        public void setUrl(String value) { url = value; }
        public List<String> getArgs() { return args; }
        public void setArgs(List<String> value) { args = value == null ? List.of() : value; }
        public Map<String, String> getEnv() { return env; }
        public void setEnv(Map<String, String> value) { env = value == null ? Map.of() : value; }
        public String getPackageName() { return packageName; }
        public void setPackageName(String value) { packageName = value; }
        public String getPackageVersion() { return packageVersion; }
        public void setPackageVersion(String value) { packageVersion = value; }
        public String getPackageDigest() { return packageDigest; }
        public void setPackageDigest(String value) { packageDigest = value; }
        public String getPackagePath() { return packagePath; }
        public void setPackagePath(String value) { packagePath = value; }
        public List<String> getReadablePaths() { return readablePaths; }
        public void setReadablePaths(List<String> value) { readablePaths = value == null ? List.of() : value; }
        public List<String> getWritablePaths() { return writablePaths; }
        public void setWritablePaths(List<String> value) { writablePaths = value == null ? List.of() : value; }
        public HandlerAuth getAuth() { return auth; }
        public void setAuth(HandlerAuth value) { auth = value; }
        public List<String> getAllowedTools() { return allowedTools; }
        public void setAllowedTools(List<String> value) { allowedTools = value == null ? List.of() : value; }
        public Map<String, Map<String, Object>> getToolPolicies() { return toolPolicies; }
        public void setToolPolicies(Map<String, Map<String, Object>> value) { toolPolicies = value == null ? Map.of() : value; }
        public String getStartupTimeout() { return startupTimeout; }
        public void setStartupTimeout(String value) { startupTimeout = value; }
        public String getRequestTimeout() { return requestTimeout; }
        public void setRequestTimeout(String value) { requestTimeout = value; }
    }

    public static final class InitializationConfig {
        private List<String> precedence = List.of("defaults", "config", "local-storage", "query", "parent");
        private List<ContextField> context = List.of();
        private Map<String, Preference> preferences = Map.of();
        private QueryConfig query = new QueryConfig();
        public List<String> getPrecedence() { return precedence; }
        public void setPrecedence(List<String> value) { precedence = value == null ? List.of() : value; }
        public List<ContextField> getContext() { return context; }
        public void setContext(List<ContextField> value) { context = value == null ? List.of() : value; }
        public Map<String, Preference> getPreferences() { return preferences; }
        public void setPreferences(Map<String, Preference> value) { preferences = value == null ? Map.of() : value; }
        public QueryConfig getQuery() { return query; }
        public void setQuery(QueryConfig value) { query = value == null ? new QueryConfig() : value; }
    }

    public static final class ContextField {
        private String id;
        private String label;
        private String type = "string";
        private String payloadKey;
        private String storageKey;
        private Object defaultValue;
        public String getId() { return id; }
        public void setId(String value) { id = value; }
        public String getLabel() { return label; }
        public void setLabel(String value) { label = value; }
        public String getType() { return type; }
        public void setType(String value) { type = value; }
        public String getPayloadKey() { return payloadKey; }
        public void setPayloadKey(String value) { payloadKey = value; }
        public String getStorageKey() { return storageKey; }
        public void setStorageKey(String value) { storageKey = value; }
        public Object getDefaultValue() { return defaultValue; }
        public void setDefaultValue(Object value) { defaultValue = value; }
        public Object getDefault() { return defaultValue; }
        public void setDefault(Object value) { defaultValue = value; }
    }

    public static final class Preference {
        private String storageKey;
        private Object defaultValue;
        public String getStorageKey() { return storageKey; }
        public void setStorageKey(String value) { storageKey = value; }
        public Object getDefaultValue() { return defaultValue; }
        public void setDefaultValue(Object value) { defaultValue = value; }
        public Object getDefault() { return defaultValue; }
        public void setDefault(Object value) { defaultValue = value; }
    }

    public static final class QueryConfig {
        private Map<String, String> context = Map.of();
        private Map<String, String> preferences = Map.of();
        public Map<String, String> getContext() { return context; }
        public void setContext(Map<String, String> value) { context = value == null ? Map.of() : value; }
        public Map<String, String> getPreferences() { return preferences; }
        public void setPreferences(Map<String, String> value) { preferences = value == null ? Map.of() : value; }
    }

    public static final class DeploymentConfig {
        private String mode = "native";
        private String transport = "in-process";
        private String endpoint;
        private CallbackConfig callback = new CallbackConfig();
        public String getMode() { return mode; }
        public void setMode(String value) { mode = value; }
        public String getTransport() { return transport; }
        public void setTransport(String value) { transport = value; }
        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String value) { endpoint = value; }
        public CallbackConfig getCallback() { return callback; }
        public void setCallback(CallbackConfig value) { callback = value == null ? new CallbackConfig() : value; }
    }

    public static final class CallbackConfig {
        private String mode = "in-process";
        private String url;
        private HandlerAuth auth;
        public String getMode() { return mode; }
        public void setMode(String value) { mode = value; }
        public String getUrl() { return url; }
        public void setUrl(String value) { url = value; }
        public HandlerAuth getAuth() { return auth; }
        public void setAuth(HandlerAuth value) { auth = value; }
    }

    public static final class ApiConfig {
        private boolean enabled = true;
        private String basePath = "/api/super-agent";
        private String publicBaseUrl;
        private String stream = "sse";
        private boolean diagnosticsEnabled;
        private CorsConfig cors = new CorsConfig();
        private WebConfig web = new WebConfig();
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String getBasePath() { return basePath; }
        public void setBasePath(String value) { basePath = value; }
        public String getPublicBaseUrl() { return publicBaseUrl; }
        public void setPublicBaseUrl(String value) { publicBaseUrl = value; }
        public String getStream() { return stream; }
        public void setStream(String value) { stream = value; }
        public boolean isDiagnosticsEnabled() { return diagnosticsEnabled; }
        public void setDiagnosticsEnabled(boolean value) { diagnosticsEnabled = value; }
        public CorsConfig getCors() { return cors; }
        public void setCors(CorsConfig value) { cors = value == null ? new CorsConfig() : value; }
        public WebConfig getWeb() { return web; }
        public void setWeb(WebConfig value) { web = value == null ? new WebConfig() : value; }
    }

    public static final class CorsConfig {
        private List<String> allowedOrigins = List.of();
        private List<String> allowedMethods = List.of("GET", "POST", "OPTIONS");
        private List<String> allowedHeaders = List.of("Authorization", "Content-Type", "Idempotency-Key",
                "X-Super-Agent-Request", "X-User-Id", "X-Tenant-Id", "X-Roles");
        private boolean allowCredentials = true;
        private long maxAge = 1800;
        public List<String> getAllowedOrigins() { return allowedOrigins; }
        public void setAllowedOrigins(List<String> value) { allowedOrigins = value == null ? List.of() : value; }
        public List<String> getAllowedMethods() { return allowedMethods; }
        public void setAllowedMethods(List<String> value) { allowedMethods = value == null ? List.of() : List.copyOf(value); }
        public List<String> getAllowedHeaders() { return allowedHeaders; }
        public void setAllowedHeaders(List<String> value) { allowedHeaders = value == null ? List.of() : List.copyOf(value); }
        public boolean isAllowCredentials() { return allowCredentials; }
        public void setAllowCredentials(boolean value) { allowCredentials = value; }
        public long getMaxAge() { return maxAge; }
        public void setMaxAge(long value) { maxAge = value; }
    }

    public static final class WebConfig {
        private boolean enabled = true;
        private String path = "/super-agent/ui";
        private List<String> allowedOrigins = List.of();
        private String embedTokenTtl = "2m";
        private String accessTokenTtl = "30m";
        private String uploadMaxSize = "10MB";
        private String artifactUrlTtl = "5m";
        private boolean strictCsp;
        private SecretRef artifactSigningKey;
        private List<String> features = List.of("chat", "tools", "approvals", "artifacts", "attachments");
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String getPath() { return path; }
        public void setPath(String value) { path = value; }
        public List<String> getAllowedOrigins() { return allowedOrigins; }
        public void setAllowedOrigins(List<String> value) { allowedOrigins = value == null ? List.of() : value; }
        public String getEmbedTokenTtl() { return embedTokenTtl; }
        public void setEmbedTokenTtl(String value) { embedTokenTtl = value; }
        public String getAccessTokenTtl() { return accessTokenTtl; }
        public void setAccessTokenTtl(String value) { accessTokenTtl = value; }
        public String getUploadMaxSize() { return uploadMaxSize; }
        public void setUploadMaxSize(String value) { uploadMaxSize = value; }
        public String getArtifactUrlTtl() { return artifactUrlTtl; }
        public void setArtifactUrlTtl(String value) { artifactUrlTtl = value; }
        public boolean isStrictCsp() { return strictCsp; }
        public void setStrictCsp(boolean value) { strictCsp = value; }
        public SecretRef getArtifactSigningKey() { return artifactSigningKey; }
        public void setArtifactSigningKey(SecretRef value) { artifactSigningKey = value; }
        public List<String> getFeatures() { return features; }
        public void setFeatures(List<String> value) { features = value == null ? List.of() : value; }
    }

    public static final class IntegrationConfig {
        private String schemaVersion = "1";
        private boolean enabled;
        private ClientConfig client = new ClientConfig();
        private ServerConfig server = new ServerConfig();
        public String getSchemaVersion() { return schemaVersion; }
        public void setSchemaVersion(String value) { schemaVersion = value; }
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public ClientConfig getClient() { return client; }
        public void setClient(ClientConfig value) { client = value == null ? new ClientConfig() : value; }
        public ServerConfig getServer() { return server; }
        public void setServer(ServerConfig value) { server = value == null ? new ServerConfig() : value; }
    }

    public static final class ClientConfig {
        private String apiBase;
        private RequestConfig request = new RequestConfig();
        private AuthConfig auth = new AuthConfig();
        private UserConfig user = new UserConfig();
        private ThemeConfig theme = new ThemeConfig();
        private Map<String, ValueBinding> preferences = new LinkedHashMap<>();
        private List<ContextBinding> context = new ArrayList<>();
        private Object headers = new ArrayList<>();
        public String getApiBase() { return apiBase; }
        public void setApiBase(String value) { apiBase = value; }
        public RequestConfig getRequest() { return request; }
        public void setRequest(RequestConfig value) { request = value == null ? new RequestConfig() : value; }
        public AuthConfig getAuth() { return auth; }
        public void setAuth(AuthConfig value) { auth = value == null ? new AuthConfig() : value; }
        public UserConfig getUser() { return user; }
        public void setUser(UserConfig value) { user = value == null ? new UserConfig() : value; }
        public ThemeConfig getTheme() { return theme; }
        public void setTheme(ThemeConfig value) { theme = value == null ? new ThemeConfig() : value; }
        public Map<String, ValueBinding> getPreferences() { return preferences; }
        public void setPreferences(Map<String, ValueBinding> value) { preferences = value == null ? new LinkedHashMap<>() : value; }
        public List<ContextBinding> getContext() { return context; }
        public void setContext(List<ContextBinding> value) { context = value == null ? new ArrayList<>() : value; }
        public Object getHeaders() { return headers; }
        public void setHeaders(Object value) { headers = value; }
    }

    public static class ValueBinding {
        private String read;
        private String sourceType;
        private String key;
        private String path;
        private String format = "auto";
        private Object defaultValue;
        private String write;
        private boolean secret;
        private boolean required;
        private String missingPolicy = "wait";
        public String getRead() { return read; }
        public void setRead(String value) { read = value; }
        public String getSourceType() { return sourceType; }
        public void setSourceType(String value) { sourceType = value; }
        public String getKey() { return key; }
        public void setKey(String value) { key = value; }
        public String getPath() { return path; }
        public void setPath(String value) { path = value; }
        public String getFormat() { return format; }
        public void setFormat(String value) { format = value; }
        @JsonProperty("default")
        public Object getDefault() { return defaultValue; }
        public void setDefault(Object value) { defaultValue = value; }
        @JsonIgnore
        public Object getDefaultValue() { return defaultValue; }
        public void setDefaultValue(Object value) { defaultValue = value; }
        public String getWrite() { return write; }
        public void setWrite(String value) { write = value; }
        public boolean isSecret() { return secret; }
        public void setSecret(boolean value) { secret = value; }
        public boolean isRequired() { return required; }
        public void setRequired(boolean value) { required = value; }
        public String getMissingPolicy() { return missingPolicy; }
        public void setMissingPolicy(String value) { missingPolicy = value; }
    }

    public static final class TokenBinding extends ValueBinding {
        private boolean required = true;
        private String missingPolicy = "wait";
        private String waitTimeout = "30s";
        private String pollInterval = "2s";
        private String persistence = "host";
        private SendBinding send = new SendBinding();
        public TokenBinding() { setRequired(true); setMissingPolicy("wait"); }
        @Override public boolean isRequired() { return required; }
        @Override public void setRequired(boolean value) { required = value; }
        @Override public String getMissingPolicy() { return missingPolicy; }
        @Override public void setMissingPolicy(String value) { missingPolicy = value; }
        public String getWaitTimeout() { return waitTimeout; }
        public void setWaitTimeout(String value) { waitTimeout = value; }
        public String getPollInterval() { return pollInterval; }
        public void setPollInterval(String value) { pollInterval = value; }
        public String getPersistence() { return persistence; }
        public void setPersistence(String value) { persistence = value; }
        public SendBinding getSend() { return send; }
        public void setSend(SendBinding value) { send = value == null ? new SendBinding() : value; }
    }

    public static final class SendBinding {
        private String in = "header";
        private String name;
        private String field;
        private String template = "{value}";
        private String scope = "all";
        private String when = "present";
        private boolean encode = true;
        public String getIn() { return in; }
        public void setIn(String value) { in = value; }
        public String getName() { return name; }
        public void setName(String value) { name = value; }
        public String getField() { return field; }
        public void setField(String value) { field = value; }
        public String getTemplate() { return template; }
        public void setTemplate(String value) { template = value; }
        public String getScope() { return scope; }
        public void setScope(String value) { scope = value; }
        public String getWhen() { return when; }
        public void setWhen(String value) { when = value; }
        public boolean isEncode() { return encode; }
        public void setEncode(boolean value) { encode = value; }
    }

    public static final class AuthConfig {
        private String mode = "none";
        private TokenBinding token = new TokenBinding();
        private ValueBinding expiresAt = new ValueBinding();
        private RefreshConfig refresh = new RefreshConfig();
        private EmbedConfig embed = new EmbedConfig();
        private String onUnauthorized = "refresh";
        public String getMode() { return mode; }
        public void setMode(String value) { mode = value; }
        public TokenBinding getToken() { return token; }
        public void setToken(TokenBinding value) { token = value == null ? new TokenBinding() : value; }
        public ValueBinding getExpiresAt() { return expiresAt; }
        public void setExpiresAt(ValueBinding value) { expiresAt = value == null ? new ValueBinding() : value; }
        public RefreshConfig getRefresh() { return refresh; }
        public void setRefresh(RefreshConfig value) { refresh = value == null ? new RefreshConfig() : value; }
        public EmbedConfig getEmbed() { return embed; }
        public void setEmbed(EmbedConfig value) { embed = value == null ? new EmbedConfig() : value; }
        public String getOnUnauthorized() { return onUnauthorized; }
        public void setOnUnauthorized(String value) { onUnauthorized = value; }
    }

    public static final class RefreshConfig {
        private String strategy = "none";
        private String read;
        private String sourceType;
        private String key;
        private String path;
        private String format = "auto";
        private String endpoint;
        private String method = "POST";
        private String timeout = "10s";
        private String waitTimeout = "30s";
        private int retry = 1;
        private String refreshBefore = "60s";
        private SendBinding send = new SendBinding();
        private Map<String, String> headers = new LinkedHashMap<>();
        private Map<String, Object> body = new LinkedHashMap<>();
        private ResponseMapping response = new ResponseMapping();
        private WriteMapping write = new WriteMapping();
        private String onFailure = "reauth";
        private List<String> allowOrigins = new ArrayList<>();
        public String getStrategy() { return strategy; }
        public void setStrategy(String value) { strategy = value; }
        public String getRead() { return read; }
        public void setRead(String value) { read = value; }
        public String getSourceType() { return sourceType; }
        public void setSourceType(String value) { sourceType = value; }
        public String getKey() { return key; }
        public void setKey(String value) { key = value; }
        public String getPath() { return path; }
        public void setPath(String value) { path = value; }
        public String getFormat() { return format; }
        public void setFormat(String value) { format = value; }
        public String getEndpoint() { return endpoint; }
        public void setEndpoint(String value) { endpoint = value; }
        public String getMethod() { return method; }
        public void setMethod(String value) { method = value; }
        public String getTimeout() { return timeout; }
        public void setTimeout(String value) { timeout = value; }
        public String getWaitTimeout() { return waitTimeout; }
        public void setWaitTimeout(String value) { waitTimeout = value; }
        public int getRetry() { return retry; }
        public void setRetry(int value) { retry = value; }
        public String getRefreshBefore() { return refreshBefore; }
        public void setRefreshBefore(String value) { refreshBefore = value; }
        public SendBinding getSend() { return send; }
        public void setSend(SendBinding value) { send = value == null ? new SendBinding() : value; }
        public Map<String, String> getHeaders() { return headers; }
        public void setHeaders(Map<String, String> value) { headers = value == null ? new LinkedHashMap<>() : value; }
        public Map<String, Object> getBody() { return body; }
        public void setBody(Map<String, Object> value) { body = value == null ? new LinkedHashMap<>() : value; }
        public ResponseMapping getResponse() { return response; }
        public void setResponse(ResponseMapping value) { response = value == null ? new ResponseMapping() : value; }
        public WriteMapping getWrite() { return write; }
        public void setWrite(WriteMapping value) { write = value == null ? new WriteMapping() : value; }
        public String getOnFailure() { return onFailure; }
        public void setOnFailure(String value) { onFailure = value; }
        public List<String> getAllowOrigins() { return allowOrigins; }
        public void setAllowOrigins(List<String> value) { allowOrigins = value == null ? new ArrayList<>() : value; }
    }

    public static final class ResponseMapping {
        private String token;
        private String refreshToken;
        private String expiresIn;
        public String getToken() { return token; }
        public void setToken(String value) { token = value; }
        public String getRefreshToken() { return refreshToken; }
        public void setRefreshToken(String value) { refreshToken = value; }
        public String getExpiresIn() { return expiresIn; }
        public void setExpiresIn(String value) { expiresIn = value; }
    }

    public static final class WriteMapping {
        private String token;
        private String refreshToken;
        public String getToken() { return token; }
        public void setToken(String value) { token = value; }
        public String getRefreshToken() { return refreshToken; }
        public void setRefreshToken(String value) { refreshToken = value; }
    }

    public static final class EmbedConfig {
        private String tokenFragment = "token";
        private String exchangePath = "/embed-sessions/exchange";
        private String accessTokenHeader = "Authorization";
        private String accessTokenTemplate = "Bearer {value}";
        public String getTokenFragment() { return tokenFragment; }
        public void setTokenFragment(String value) { tokenFragment = value; }
        public String getExchangePath() { return exchangePath; }
        public void setExchangePath(String value) { exchangePath = value; }
        public String getAccessTokenHeader() { return accessTokenHeader; }
        public void setAccessTokenHeader(String value) { accessTokenHeader = value; }
        public String getAccessTokenTemplate() { return accessTokenTemplate; }
        public void setAccessTokenTemplate(String value) { accessTokenTemplate = value; }
    }

    public static final class RequestConfig {
        private String credentials = "include";
        private String timeout = "60s";
        private CsrfConfig csrf = new CsrfConfig();
        public String getCredentials() { return credentials; }
        public void setCredentials(String value) { credentials = value; }
        public String getTimeout() { return timeout; }
        public void setTimeout(String value) { timeout = value; }
        public CsrfConfig getCsrf() { return csrf; }
        public void setCsrf(CsrfConfig value) { csrf = value == null ? new CsrfConfig() : value; }
    }

    public static final class CsrfConfig {
        private boolean enabled = true;
        private String cookie = "XSRF-TOKEN";
        private String header = "X-XSRF-TOKEN";
        private boolean sameOriginOnly = true;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String getCookie() { return cookie; }
        public void setCookie(String value) { cookie = value; }
        public String getHeader() { return header; }
        public void setHeader(String value) { header = value; }
        public boolean isSameOriginOnly() { return sameOriginOnly; }
        public void setSameOriginOnly(boolean value) { sameOriginOnly = value; }
    }

    public static final class UserConfig {
        private String displaySource = "host";
        private ValueBinding id;
        private ValueBinding name;
        private ValueBinding avatar;
        private ValueBinding tenantId;
        private ValueBinding roles;
        private boolean refreshOnAuthChange = true;
        public String getDisplaySource() { return displaySource; }
        public void setDisplaySource(String value) { displaySource = value; }
        public ValueBinding getId() { return id; }
        public void setId(ValueBinding value) { id = value; }
        public ValueBinding getName() { return name; }
        public void setName(ValueBinding value) { name = value; }
        public ValueBinding getAvatar() { return avatar; }
        public void setAvatar(ValueBinding value) { avatar = value; }
        public ValueBinding getTenantId() { return tenantId; }
        public void setTenantId(ValueBinding value) { tenantId = value; }
        public ValueBinding getRoles() { return roles; }
        public void setRoles(ValueBinding value) { roles = value; }
        public boolean isRefreshOnAuthChange() { return refreshOnAuthChange; }
        public void setRefreshOnAuthChange(boolean value) { refreshOnAuthChange = value; }
    }

    public static final class ThemeConfig {
        private String read;
        private String sourceType;
        private String key;
        private String path;
        private String format = "auto";
        private String write;
        private String defaultTheme = "dark";
        private String mode = "light-dark";
        private Map<String, List<String>> values = new LinkedHashMap<>();
        private Map<String, String> writeValues = new LinkedHashMap<>();
        private boolean listen = true;
        private boolean persist = true;
        public String getRead() { return read; }
        public void setRead(String value) { read = value; }
        public String getSourceType() { return sourceType; }
        public void setSourceType(String value) { sourceType = value; }
        public String getKey() { return key; }
        public void setKey(String value) { key = value; }
        public String getPath() { return path; }
        public void setPath(String value) { path = value; }
        public String getFormat() { return format; }
        public void setFormat(String value) { format = value; }
        public String getWrite() { return write; }
        public void setWrite(String value) { write = value; }
        @JsonProperty("default")
        public String getDefault() { return defaultTheme; }
        public void setDefault(String value) { defaultTheme = value; }
        @JsonIgnore
        public String getDefaultTheme() { return defaultTheme; }
        public void setDefaultTheme(String value) { defaultTheme = value; }
        public String getMode() { return mode; }
        public void setMode(String value) { mode = value; }
        public Map<String, List<String>> getValues() { return values; }
        public void setValues(Map<String, List<String>> value) { values = value == null ? new LinkedHashMap<>() : value; }
        public Map<String, String> getWriteValues() { return writeValues; }
        public void setWriteValues(Map<String, String> value) { writeValues = value == null ? new LinkedHashMap<>() : value; }
        public boolean isListen() { return listen; }
        public void setListen(boolean value) { listen = value; }
        public boolean isPersist() { return persist; }
        public void setPersist(boolean value) { persist = value; }
    }

    public static final class ContextBinding {
        private String id;
        private String label;
        private String type = "string";
        private String payloadKey;
        private String read;
        private String sourceType;
        private String key;
        private String path;
        private String format = "auto";
        private Object defaultValue;
        private boolean required;
        private String pattern;
        private List<String> options = new ArrayList<>();
        private String send = "run-context";
        private boolean sensitive;
        public String getId() { return id; }
        public void setId(String value) { id = value; }
        public String getLabel() { return label; }
        public void setLabel(String value) { label = value; }
        public String getType() { return type; }
        public void setType(String value) { type = value; }
        public String getPayloadKey() { return payloadKey; }
        public void setPayloadKey(String value) { payloadKey = value; }
        public String getRead() { return read; }
        public void setRead(String value) { read = value; }
        public String getSourceType() { return sourceType; }
        public void setSourceType(String value) { sourceType = value; }
        public String getKey() { return key; }
        public void setKey(String value) { key = value; }
        public String getPath() { return path; }
        public void setPath(String value) { path = value; }
        public String getFormat() { return format; }
        public void setFormat(String value) { format = value; }
        @JsonProperty("default")
        public Object getDefault() { return defaultValue; }
        public void setDefault(Object value) { defaultValue = value; }
        @JsonIgnore
        public Object getDefaultValue() { return defaultValue; }
        public void setDefaultValue(Object value) { defaultValue = value; }
        public boolean isRequired() { return required; }
        public void setRequired(boolean value) { required = value; }
        public String getPattern() { return pattern; }
        public void setPattern(String value) { pattern = value; }
        public List<String> getOptions() { return options; }
        public void setOptions(List<String> value) { options = value == null ? new ArrayList<>() : value; }
        public String getSend() { return send; }
        public void setSend(String value) { send = value; }
        public boolean isSensitive() { return sensitive; }
        public void setSensitive(boolean value) { sensitive = value; }
    }

    public static final class HeaderBinding extends ValueBinding {
        private String name;
        private String when = "present";
        private String scope = "all";
        public String getName() { return name; }
        public void setName(String value) { name = value; }
        public String getWhen() { return when; }
        public void setWhen(String value) { when = value; }
        public String getScope() { return scope; }
        public void setScope(String value) { scope = value; }
    }

    public static final class ServerConfig {
        private ServerAuthConfig auth = new ServerAuthConfig();
        private AnonymousConfig anonymous = new AnonymousConfig();
        private ClientConfigEndpoint clientConfig = new ClientConfigEndpoint();
        public ServerAuthConfig getAuth() { return auth; }
        public void setAuth(ServerAuthConfig value) { auth = value == null ? new ServerAuthConfig() : value; }
        public AnonymousConfig getAnonymous() { return anonymous; }
        public void setAnonymous(AnonymousConfig value) { anonymous = value == null ? new AnonymousConfig() : value; }
        public ClientConfigEndpoint getClientConfig() { return clientConfig; }
        public void setClientConfig(ClientConfigEndpoint value) { clientConfig = value == null ? new ClientConfigEndpoint() : value; }
    }

    public static final class ServerAuthConfig {
        private TokenExtraction token = new TokenExtraction();
        private VerifyConfig verify = new VerifyConfig();
        private ClaimsMapping claims = new ClaimsMapping();
        private SessionConfig session = new SessionConfig();
        private List<String> defaultRoles = new ArrayList<>(List.of("super-agent:agent:*", "super-agent:controlled"));
        public TokenExtraction getToken() { return token; }
        public void setToken(TokenExtraction value) { token = value == null ? new TokenExtraction() : value; }
        public VerifyConfig getVerify() { return verify; }
        public void setVerify(VerifyConfig value) { verify = value == null ? new VerifyConfig() : value; }
        public ClaimsMapping getClaims() { return claims; }
        public void setClaims(ClaimsMapping value) { claims = value == null ? new ClaimsMapping() : value; }
        public SessionConfig getSession() { return session; }
        public void setSession(SessionConfig value) { session = value == null ? new SessionConfig() : value; }
        public List<String> getDefaultRoles() { return defaultRoles; }
        public void setDefaultRoles(List<String> value) { defaultRoles = value == null ? new ArrayList<>() : value; }
    }

    public static final class SessionConfig {
        private String tenantId = "default";
        private boolean useAuthorities = true;
        public String getTenantId() { return tenantId; }
        public void setTenantId(String value) { tenantId = value; }
        public boolean isUseAuthorities() { return useAuthorities; }
        public void setUseAuthorities(boolean value) { useAuthorities = value; }
    }

    public static final class TokenExtraction {
        private String in = "header";
        private String name = "Authorization";
        private String prefix = "Bearer ";
        public String getIn() { return in; }
        public void setIn(String value) { in = value; }
        public String getName() { return name; }
        public void setName(String value) { name = value; }
        public String getPrefix() { return prefix; }
        public void setPrefix(String value) { prefix = value; }
    }

    public static final class VerifyConfig {
        private String type = "none";
        private String jwkSetUri;
        private String issuer;
        private String audience;
        private List<String> algorithms = new ArrayList<>(List.of("RS256"));
        private String clockSkew = "30s";
        private String jwksCacheTtl = "10m";
        private String introspectionUri;
        private String introspectionCacheTtl = "60s";
        private SecretRef introspectionClientId;
        private SecretRef introspectionClientSecret;
        private String bean;
        private boolean allowInsecure;
        public String getType() { return type; }
        public void setType(String value) { type = value; }
        public String getJwkSetUri() { return jwkSetUri; }
        public void setJwkSetUri(String value) { jwkSetUri = value; }
        public String getIssuer() { return issuer; }
        public void setIssuer(String value) { issuer = value; }
        public String getAudience() { return audience; }
        public void setAudience(String value) { audience = value; }
        public List<String> getAlgorithms() { return algorithms; }
        public void setAlgorithms(List<String> value) { algorithms = value == null ? new ArrayList<>() : value; }
        public String getClockSkew() { return clockSkew; }
        public void setClockSkew(String value) { clockSkew = value; }
        public String getJwksCacheTtl() { return jwksCacheTtl; }
        public void setJwksCacheTtl(String value) { jwksCacheTtl = value; }
        public String getIntrospectionUri() { return introspectionUri; }
        public void setIntrospectionUri(String value) { introspectionUri = value; }
        public String getIntrospectionCacheTtl() { return introspectionCacheTtl; }
        public void setIntrospectionCacheTtl(String value) { introspectionCacheTtl = value; }
        public SecretRef getIntrospectionClientId() { return introspectionClientId; }
        public void setIntrospectionClientId(SecretRef value) { introspectionClientId = value; }
        public SecretRef getIntrospectionClientSecret() { return introspectionClientSecret; }
        public void setIntrospectionClientSecret(SecretRef value) { introspectionClientSecret = value; }
        public String getBean() { return bean; }
        public void setBean(String value) { bean = value; }
        public boolean isAllowInsecure() { return allowInsecure; }
        public void setAllowInsecure(boolean value) { allowInsecure = value; }
    }

    public static final class ClaimsMapping {
        private String userId = "sub";
        private String tenantId = "tenant_id";
        private String roles = "roles";
        private String name = "name";
        public String getUserId() { return userId; }
        public void setUserId(String value) { userId = value; }
        public String getTenantId() { return tenantId; }
        public void setTenantId(String value) { tenantId = value; }
        public String getRoles() { return roles; }
        public void setRoles(String value) { roles = value; }
        public String getName() { return name; }
        public void setName(String value) { name = value; }
    }

    public static final class AnonymousConfig {
        private boolean enabled;
        private String tenant = "public";
        private String user = "anonymous";
        private String visitorCookie = "SA_VISITOR";
        private String visitorCookieTtl = "30d";
        private boolean allowSessions;
        private boolean allowAttachments;
        private boolean allowArtifacts;
        private String authorizationMode = "read-only";
        private String rateLimit = "20/m";
        private SecretRef visitorSecret;
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String getTenant() { return tenant; }
        public void setTenant(String value) { tenant = value; }
        public String getUser() { return user; }
        public void setUser(String value) { user = value; }
        public String getVisitorCookie() { return visitorCookie; }
        public void setVisitorCookie(String value) { visitorCookie = value; }
        public String getVisitorCookieTtl() { return visitorCookieTtl; }
        public void setVisitorCookieTtl(String value) { visitorCookieTtl = value; }
        public boolean isAllowSessions() { return allowSessions; }
        public void setAllowSessions(boolean value) { allowSessions = value; }
        public boolean isAllowAttachments() { return allowAttachments; }
        public void setAllowAttachments(boolean value) { allowAttachments = value; }
        public boolean isAllowArtifacts() { return allowArtifacts; }
        public void setAllowArtifacts(boolean value) { allowArtifacts = value; }
        public String getAuthorizationMode() { return authorizationMode; }
        public void setAuthorizationMode(String value) { authorizationMode = value; }
        public String getRateLimit() { return rateLimit; }
        public void setRateLimit(String value) { rateLimit = value; }
        public SecretRef getVisitorSecret() { return visitorSecret; }
        public void setVisitorSecret(SecretRef value) { visitorSecret = value; }
    }

    public static final class ClientConfigEndpoint {
        private boolean enabled = true;
        private String path = "/client-config";
        private List<String> allowOrigins = new ArrayList<>();
        public boolean isEnabled() { return enabled; }
        public void setEnabled(boolean value) { enabled = value; }
        public String getPath() { return path; }
        public void setPath(String value) { path = value; }
        public List<String> getAllowOrigins() { return allowOrigins; }
        public void setAllowOrigins(List<String> value) { allowOrigins = value == null ? new ArrayList<>() : value; }
    }
}
