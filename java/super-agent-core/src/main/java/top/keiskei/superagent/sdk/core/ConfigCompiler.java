package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

public final class ConfigCompiler {
    private static final Set<String> MODEL_SOURCES = Set.of("inline", "file", "environment", "database", "none");
    private static final Set<String> THINKING_LEVELS = Set.of("off", "low", "medium", "high");
    private static final Set<String> AUTHORIZATION_MODES = Set.of("read-only", "controlled", "auto-approved");
    private static final Set<String> PERMISSION_EFFECTS = Set.of("allow", "ask", "deny");
    private static final Set<String> SIDE_EFFECTS = Set.of("read", "write", "external");
    private static final Set<String> APPROVAL_POLICIES = Set.of("allow", "ask", "deny", "inherit");
    private static final Set<String> COMPENSATION_POLICIES = Set.of("supported", "manual", "unsupported", "required");
    private static final Set<String> RETRY_POLICIES = Set.of("never", "on-transient");
    private static final Set<String> POWER_POLICY_FIELDS = Set.of("side-effect", "idempotent", "approval",
            "compensation", "retry", "timeout", "idempotency-scope");
    private static final Set<String> SCHEMA_TYPES = Set.of("object", "array", "string", "number", "integer", "boolean", "null");
    private static final Set<String> SCHEMA_FIELDS = Set.of("$schema", "$id", "title", "description", "type", "required",
            "properties", "additionalProperties", "items", "enum", "const", "format", "default", "examples",
            "minLength", "maxLength", "pattern", "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum",
            "minItems", "maxItems", "uniqueItems", "minProperties", "maxProperties");
    private static final Set<String> HTTP_METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE", "HEAD", "OPTIONS");
    private static final Set<String> AUTH_TYPES = Set.of("none", "bearer", "basic", "service", "oauth2-client-credentials");
    private static final Set<String> MCP_AUTH_TYPES = Set.of("none", "bearer", "basic", "oauth2-client-credentials", "custom");
    private static final Set<String> MCP_TRANSPORTS = Set.of("stdio", "streamable-http", "http", "in-process");
    private static final Set<String> MCP_TRUST = Set.of("trusted-preinstalled", "remote-service", "untrusted");
    private static final Set<String> WEB_FEATURES = Set.of("chat", "tools", "approvals", "artifacts", "attachments");
    private static final Pattern HOSTNAME = Pattern.compile("^(?:\\*\\.)?[A-Za-z0-9](?:[A-Za-z0-9.-]*[A-Za-z0-9])?$");
    private static final Pattern IP_LITERAL = Pattern.compile("(?:[0-9A-Fa-f:.]*:[0-9A-Fa-f:.]+|[0-9.]+)");

    private final ObjectMapper mapper = new ObjectMapper().findAndRegisterModules();

    public CompiledAgentGraph compile(SdkConfig config) {
        if (config == null || !config.isEnabled()) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Super Agent is disabled");
        }
        validateRoot(config);
        Map<String, SdkConfig.ModelConfig> modelSources = config.getModels();
        if (modelSources.isEmpty()) throw invalid("At least one model is required");
        Map<String, CompiledModel> models = new LinkedHashMap<>();
        for (String alias : modelSources.keySet()) models.put(alias, resolveModel(alias, modelSources, new HashSet<>()));

        Map<String, SdkConfig.AgentConfig> agentSources = new LinkedHashMap<>();
        config.getAgents().forEach((id, agent) -> {
            if (agentSources.containsKey(id)) throw invalid("Duplicate agent id: " + id);
            agentSources.put(id, agent);
        });
        config.getSubagents().forEach((id, agent) -> {
            if (agentSources.containsKey(id)) throw invalid("Duplicate agent id: " + id);
            agentSources.put(id, agent);
        });
        if (agentSources.isEmpty()) throw invalid("At least one agent is required");

        String entry = config.getDefaultEntryAgent();
        SdkConfig.AgentConfig entryConfig = agentSources.get(entry);
        if (entryConfig == null) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Entry agent not found: " + entry);
        if (!entryConfig.isEnabled()) throw invalid("Entry agent is disabled: " + entry);
        agentSources.forEach((id, agent) -> {
            if (agent.isEntry() && !id.equals(entry)) {
                throw invalid("Only default-entry-agent may set is-entry: " + id);
            }
        });
        validateGraph(entry, agentSources, new HashSet<>(), new HashSet<>());

        String defaultModel = config.getModelSelection() == null ? "default" : config.getModelSelection().getDefaultModel();
        if (!models.containsKey(defaultModel)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Default model not found: " + defaultModel);
        String defaultThinking = config.getThinking() == null ? "medium" : config.getThinking().getDefaultLevel();
        validateThinking(defaultThinking, "thinking.default");
        if (!models.get(defaultModel).capabilities().thinkingLevels().contains(defaultThinking)) {
            throw invalid("Default thinking level is not supported by model " + defaultModel + ": " + defaultThinking);
        }
        validateSelection(config.getModelSelection(), models.keySet(), defaultModel, "model-selection");
        validateSelection(config.getThinking(), THINKING_LEVELS, defaultThinking, "thinking");
        validateFailover(config.getFailover(), models.keySet());

        Map<String, String> agentModels = new LinkedHashMap<>();
        resolveAgentModels(entry, defaultModel, agentSources, new HashSet<>(), agentModels);
        Map<String, CompiledAgent> agents = new LinkedHashMap<>();
        agentSources.forEach((id, source) -> {
            if (source.isEnabled()) agents.put(id, compileAgent(id, source, id.equals(entry), agentSources, config, models,
                    agentModels.getOrDefault(id, defaultModel)));
        });

        validatePowers(config.getPowers());
        validateSkills(config.getSkills());
        validateMcps(config.getMcps());
        validatePowerMcpBindings(config.getPowers(), config.getMcps());
        validateRuntime(config.getRuntime());
        validateStorage(config.getStorage());
        validateSecurity(config.getSecurity());
        validateInitialization(config.getInitialization());
        validateApi(config.getApi());
        validateDeployment(config.getDeployment());
        validateRetrieval(config.getRetrieval());

        String defaultAuthorization = config.getAuthorization() == null ? "controlled" : config.getAuthorization().getDefaultMode();
        Map<String, SdkConfig.AuthorizationMode> modes = config.getAuthorization() == null ? Map.of() : config.getAuthorization().getModes();
        if (!AUTHORIZATION_MODES.contains(defaultAuthorization)) {
            throw invalid("Unsupported authorization mode: " + defaultAuthorization);
        }
        for (String mode : modes.keySet()) {
            if (!AUTHORIZATION_MODES.contains(mode)) throw invalid("Unsupported authorization mode: " + mode);
        }
        if (!modes.isEmpty() && !modes.containsKey(defaultAuthorization)) {
            throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Default authorization mode not configured: " + defaultAuthorization);
        }
        if (config.getAuthorization() != null) {
            validateSelection(config.getAuthorization(), modes.keySet(), defaultAuthorization, "authorization");
        }

        return new CompiledAgentGraph(config.getName(), entry, fingerprint(config), Map.copyOf(agents), Map.copyOf(models),
                Map.copyOf(config.getPowers()), modes, defaultModel, defaultThinking, defaultAuthorization,
                config.getAuthorization() == null || config.getAuthorization().isAllowRequestOverride(),
                config.getRuntime(), config.getSecurity(), config.getSkills(), config.getMcps(), config.getFailover());
    }

    private CompiledModel resolveModel(String alias, Map<String, SdkConfig.ModelConfig> sources, Set<String> stack) {
        if (!stack.add(alias)) throw new SuperAgentException(ErrorCode.AGENT_GRAPH_CYCLE, "Model inheritance cycle at " + alias);
        SdkConfig.ModelConfig source = sources.get(alias);
        if (source == null) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Model not found: " + alias);
        SdkConfig.ModelConfig effective = source;
        if (source.getExtend() != null) {
            CompiledModel parent = resolveModel(source.getExtend(), sources, stack);
            effective = merge(source, parent);
        }
        stack.remove(alias);
        if (effective.getSource() == null) effective.setSource("inline");
        if (effective.getConnectTimeout() == null) effective.setConnectTimeout("10s");
        if (effective.getReadTimeout() == null) effective.setReadTimeout("120s");
        effective.setSampling(normalizeSampling(effective.getSampling()));
        effective.setCapabilities(normalizeCapabilities(effective.getCapabilities()));
        validateModel(alias, effective);
        Map<String, Object> capabilities = effective.getCapabilities();
        List<String> thinking = capabilities.get("thinking-levels") instanceof List<?> list
                ? list.stream().map(String::valueOf).toList() : asList(capabilities.get("thinking-levels")).stream().map(String::valueOf).toList();
        if (thinking.isEmpty()) thinking = List.of("off", "low", "medium", "high");
        ModelCapabilities modelCapabilities = new ModelCapabilities(
                bool(capabilities, "tool-calling", true), bool(capabilities, "streaming", true),
                bool(capabilities, "structured-output", false), bool(capabilities, "images", false),
                number(capabilities, "context-window", 128000), number(capabilities, "max-output-tokens", 4096), thinking);
        return new CompiledModel(alias, effective.getProvider(), effective.getSource(), effective.getId(), effective.getBaseUrl(),
                effective.getApiKey(), effective.getProviderBean(), Map.copyOf(effective.getSampling()), modelCapabilities,
                duration(effective.getConnectTimeout(), "models." + alias + ".connect-timeout"),
                duration(effective.getReadTimeout(), "models." + alias + ".read-timeout"));
    }

    private SdkConfig.ModelConfig merge(SdkConfig.ModelConfig child, CompiledModel parent) {
        SdkConfig.ModelConfig result = new SdkConfig.ModelConfig();
        result.setProvider(child.getProvider() == null ? parent.provider() : child.getProvider());
        result.setSource(child.getSource() == null ? parent.source() : child.getSource());
        result.setId(child.getId() == null ? parent.id() : child.getId());
        result.setBaseUrl(child.getBaseUrl() == null ? parent.baseUrl() : child.getBaseUrl());
        result.setApiKey(child.getApiKey() == null ? parent.apiKey() : child.getApiKey());
        result.setProviderBean(child.getProviderBean() == null ? parent.providerBean() : child.getProviderBean());
        Map<String, Object> sampling = new HashMap<>(parent.sampling());
        sampling.putAll(child.getSampling());
        result.setSampling(sampling);
        Map<String, Object> capabilities = new HashMap<>();
        capabilities.put("tool-calling", parent.capabilities().toolCalling());
        capabilities.put("streaming", parent.capabilities().streaming());
        capabilities.put("structured-output", parent.capabilities().structuredOutput());
        capabilities.put("images", parent.capabilities().images());
        capabilities.put("context-window", parent.capabilities().contextWindow());
        capabilities.put("max-output-tokens", parent.capabilities().maxOutputTokens());
        capabilities.put("thinking-levels", parent.capabilities().thinkingLevels());
        capabilities.putAll(child.getCapabilities());
        result.setCapabilities(capabilities);
        result.setConnectTimeout(child.getConnectTimeout() == null ? parent.connectTimeout().toString() : child.getConnectTimeout());
        result.setReadTimeout(child.getReadTimeout() == null ? parent.readTimeout().toString() : child.getReadTimeout());
        return result;
    }

    private void validateModel(String alias, SdkConfig.ModelConfig model) {
        String path = "models." + alias;
        requireText(model.getProvider(), path + ".provider");
        if (!MODEL_SOURCES.contains(model.getSource())) throw invalid(path + ".source is invalid");
        if ("custom".equals(model.getProvider())) requireText(model.getProviderBean(), path + ".provider-bean");
        boolean hostInjected = "none".equals(model.getSource()) && model.getProviderBean() != null;
        if (!hostInjected && (!"none".equals(model.getSource()) || !"mock".equals(model.getProvider()))) {
            requireText(model.getId(), path + ".id");
        }
        if ("openai-compatible".equals(model.getProvider())) validateModelUrl(model.getBaseUrl(), path + ".base-url");
        if (model.getApiKey() != null) validateSecretRef(model.getApiKey(), path + ".api-key");
        validateSampling(model.getSampling(), path + ".sampling");
        validateCapabilities(model.getCapabilities(), path + ".capabilities");
    }

    private void validateModelUrl(String value, String path) {
        requireText(value, path);
        try {
            URI uri = URI.create(value);
            if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null
                    || !Set.of("http", "https", "lb").contains(uri.getScheme().toLowerCase())) {
                throw new IllegalArgumentException();
            }
            if (uri.getPort() > 65535) throw new IllegalArgumentException();
        } catch (IllegalArgumentException error) {
            throw invalid(path + " must be an absolute HTTP(S) or lb:// URL");
        }
    }

    private Map<String, Object> normalizeSampling(Map<String, Object> sampling) {
        Map<String, Object> result = new LinkedHashMap<>(sampling);
        for (String key : List.of("temperature", "top-p", "max-output-tokens", "top-k")) {
            Number number = numberValue(result.get(key));
            if (number != null) result.put(key, number);
        }
        return result;
    }

    private Map<String, Object> normalizeCapabilities(Map<String, Object> capabilities) {
        Map<String, Object> result = new LinkedHashMap<>(capabilities);
        for (String key : List.of("tool-calling", "streaming", "structured-output", "images")) {
            Boolean value = booleanValue(result.get(key));
            if (value != null) result.put(key, value);
        }
        for (String key : List.of("context-window", "max-output-tokens")) {
            Number number = numberValue(result.get(key));
            if (number != null) result.put(key, number);
        }
        if (result.containsKey("thinking-levels")) {
            result.put("thinking-levels", listValue(result.get("thinking-levels")));
        }
        return result;
    }

    private void validateSampling(Map<String, Object> sampling, String path) {
        range(sampling.get("temperature"), 0, 2, path + ".temperature");
        range(sampling.get("top-p"), 0, 1, path + ".top-p");
        positiveInt(sampling.get("max-output-tokens"), path + ".max-output-tokens");
        positiveInt(sampling.get("top-k"), path + ".top-k");
    }

    private void validateCapabilities(Map<String, Object> capabilities, String path) {
        for (String key : List.of("tool-calling", "streaming", "structured-output", "images")) {
            if (capabilities.get(key) != null && !(capabilities.get(key) instanceof Boolean)) {
                throw invalid(path + "." + key + " must be boolean");
            }
        }
        positiveInt(capabilities.get("context-window"), path + ".context-window");
        positiveInt(capabilities.get("max-output-tokens"), path + ".max-output-tokens");
        Object levels = capabilities.get("thinking-levels");
        if (levels != null) {
            if (!(levels instanceof List<?> list)) throw invalid(path + ".thinking-levels must be a list");
            Set<String> unique = new LinkedHashSet<>();
            for (Object level : list) {
                if (!(level instanceof String text) || !THINKING_LEVELS.contains(text) || !unique.add(text)) {
                    throw invalid(path + ".thinking-levels contains an invalid or duplicate level");
                }
            }
        }
    }

    private void resolveAgentModels(String id, String inheritedModel, Map<String, SdkConfig.AgentConfig> sources,
                                    Set<String> visited, Map<String, String> resolved) {
        if (!visited.add(id)) return;
        SdkConfig.AgentConfig source = sources.get(id);
        String model = source.getModel() == null || "inherit".equals(source.getModel()) ? inheritedModel : source.getModel();
        resolved.put(id, model);
        for (String child : source.getSubagents()) resolveAgentModels(child, model, sources, visited, resolved);
    }

    private CompiledAgent compileAgent(String id, SdkConfig.AgentConfig source, boolean entry,
                                       Map<String, SdkConfig.AgentConfig> sources, SdkConfig config,
                                       Map<String, CompiledModel> models, String inheritedModel) {
        String path = "agents." + id;
        for (String sub : source.getSubagents()) {
            if (!sources.containsKey(sub)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Subagent not found: " + sub);
            if (!sources.get(sub).isEnabled()) throw invalid(path + " references disabled subagent: " + sub);
        }
        for (String power : source.getPowers()) if (!config.getPowers().containsKey(power)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Power not found: " + power);
        for (String skill : source.getSkills()) {
            if (!config.getSkills().containsKey(skill)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Skill not found: " + skill);
            if (!config.getSkills().get(skill).isEnabled()) throw invalid(path + " references disabled skill: " + skill);
        }
        for (String mcp : source.getMcps()) {
            if (!config.getMcps().containsKey(mcp)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "MCP not found: " + mcp);
            if (!config.getMcps().get(mcp).isEnabled()) throw invalid(path + " references disabled MCP: " + mcp);
        }
        requireText(source.getPrompt().getContent(), path + ".prompt.content");
        if (!Set.of("extend", "replace").contains(source.getPrompt().getMode())) throw invalid(path + ".prompt.mode is invalid");
        String model = "inherit".equals(source.getModel()) || source.getModel() == null ? inheritedModel : source.getModel();
        if (!config.getModels().containsKey(model)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Agent model not found: " + id + " -> " + model);
        if (!models.get(model).capabilities().toolCalling()) throw invalid(path + ".model does not support tool calling");
        validateLimits(source.getLimits(), path + ".limits");
        if (!Set.of("isolated", "shared").contains(source.getContext().getMode())) throw invalid(path + ".context.mode is invalid");
        validateStringList(source.getContext().getMemoryScope(), path + ".context.memory-scope", false);
        validateStringList(source.getSubagents(), path + ".subagents", true);
        validateStringList(source.getPowers(), path + ".powers", true);
        validateStringList(source.getSkills(), path + ".skills", true);
        validateStringList(source.getMcps(), path + ".mcps", true);
        validateStringList(source.getTools().getAllow(), path + ".tools.allow", true);
        validateStringList(source.getTools().getDeny(), path + ".tools.deny", true);
        if (!source.getOutputSchema().isEmpty()) {
            source.setOutputSchema(validateSchema(source.getOutputSchema(), path + ".output-schema", 0));
        }
        return new CompiledAgent(id, source.getDescription(), source.getPrompt().getContent(), source.getModel(),
                List.copyOf(source.getSubagents()), List.copyOf(source.getPowers()), List.copyOf(source.getSkills()),
                List.copyOf(source.getMcps()), List.copyOf(source.getTools().getAllow()), List.copyOf(source.getTools().getDeny()),
                source.getLimits().getMaxSteps(), source.getLimits().getMaxOutputTokens(), Durations.parse(source.getLimits().getTimeout()), Map.copyOf(source.getOutputSchema()), entry);
    }

    private void validateGraph(String id, Map<String, SdkConfig.AgentConfig> sources, Set<String> stack, Set<String> visited) {
        if (!stack.add(id)) throw new SuperAgentException(ErrorCode.AGENT_GRAPH_CYCLE, "Agent cycle at " + id);
        for (String child : sources.get(id).getSubagents()) {
            if (!sources.containsKey(child)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Subagent not found: " + child);
            if (!visited.contains(child)) validateGraph(child, sources, stack, visited);
        }
        stack.remove(id);
        visited.add(id);
    }

    private void validatePowers(Map<String, SdkConfig.PowerConfig> powers) {
        Set<String> required = Set.of("side-effect", "idempotent", "approval", "compensation", "retry", "timeout");
        powers.forEach((name, power) -> {
            String path = "powers." + name;
            Map<String, Object> policy = new LinkedHashMap<>(power.getPolicy());
            if (!policy.keySet().containsAll(required)) throw invalid("Power policy missing fields: " + name);
            if (!policy.keySet().stream().allMatch(POWER_POLICY_FIELDS::contains)) {
                throw invalid("Unknown power policy field: " + name);
            }
            enumValue(policy.get("side-effect"), SIDE_EFFECTS, path + ".policy.side-effect");
            Boolean idempotent = booleanValue(policy.get("idempotent"));
            if (idempotent == null) throw invalid(path + ".policy.idempotent must be boolean");
            policy.put("idempotent", idempotent);
            enumValue(policy.get("approval"), APPROVAL_POLICIES, path + ".policy.approval");
            enumValue(policy.get("compensation"), COMPENSATION_POLICIES, path + ".policy.compensation");
            enumValue(policy.get("retry"), RETRY_POLICIES, path + ".policy.retry");
            duration(String.valueOf(policy.get("timeout")), path + ".policy.timeout");
            if ("on-transient".equals(policy.get("retry")) && !idempotent
                    && !"read".equals(policy.get("side-effect"))) {
                throw invalid(path + ".policy.retry requires an idempotent or read-only power");
            }
            if (policy.get("idempotency-scope") != null) {
                policy.put("idempotency-scope", listValue(policy.get("idempotency-scope")));
                validateStringList(policy.get("idempotency-scope"), path + ".policy.idempotency-scope", true);
            }
            power.setPolicy(policy);
            power.setInputSchema(validateSchema(power.getInputSchema(), path + ".input-schema", 0));
            if (!"object".equals(power.getInputSchema().get("type"))) throw invalid(path + ".input-schema.type must be object");
            if (policy.get("idempotency-scope") instanceof List<?> scope) {
                List<?> requiredFields = power.getInputSchema().get("required") instanceof List<?> values ? values : List.of();
                for (Object field : scope) {
                    if (!requiredFields.contains(field)) {
                        throw invalid(path + ".policy.idempotency-scope fields must be required input properties");
                    }
                }
            }
            validateHandler(power.getHandler(), path + ".handler");
        });
    }

    private void validateHandler(SdkConfig.HandlerConfig handler, String path) {
        if (handler == null) throw invalid(path + " is required");
        enumValue(handler.getType(), Set.of("bean", "http", "mcp"), path + ".type");
        if ("bean".equals(handler.getType())) requireText(handler.getBean(), path + ".bean");
        if ("http".equals(handler.getType())) {
            validateModelUrl(handler.getUrl(), path + ".url");
            enumValue(handler.getMethod(), HTTP_METHODS, path + ".method");
        }
        if ("mcp".equals(handler.getType())) {
            requireText(handler.getServer(), path + ".server");
            requireText(handler.getTool(), path + ".tool");
            if (handler.getAuth() != null || handler.getBean() != null || handler.getUrl() != null
                    || !"POST".equals(handler.getMethod())) {
                throw invalid(path + " MCP handlers cannot define HTTP or Bean options");
            }
        }
        if (handler.getAuth() != null) {
            enumValue(handler.getAuth().getType(), AUTH_TYPES, path + ".auth.type");
            if (handler.getAuth().getCredential() != null) {
                validateSecretRef(handler.getAuth().getCredential(), path + ".auth.credential");
            } else if (!"none".equals(handler.getAuth().getType())) {
                throw invalid(path + ".auth.credential is required");
            }
        }
    }

    private void validatePowerMcpBindings(Map<String, SdkConfig.PowerConfig> powers,
                                          Map<String, SdkConfig.McpConfig> mcps) {
        powers.forEach((name, power) -> {
            SdkConfig.HandlerConfig handler = power.getHandler();
            if (!"mcp".equals(handler.getType())) return;
            String path = "powers." + name + ".handler";
            SdkConfig.McpConfig server = mcps.get(handler.getServer());
            if (server == null) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND,
                    "MCP server not found: " + handler.getServer());
            if (!server.isEnabled()) throw invalid(path + " references a disabled MCP server");
            if (!server.getAllowedTools().isEmpty() && !server.getAllowedTools().contains(handler.getTool())) {
                throw invalid(path + ".tool is not allowed by the MCP server");
            }
        });
    }

    private Map<String, Object> validateSchema(Map<String, Object> schema, String path, int depth) {
        if (depth > 32) throw invalid("Schema nesting exceeds 32 at " + path);
        if (schema == null || !schema.keySet().stream().allMatch(SCHEMA_FIELDS::contains)) {
            throw invalid("Unknown or invalid schema field at " + path);
        }
        Map<String, Object> values = new LinkedHashMap<>(schema);
        if (values.get("type") instanceof String text && text.contains(",")) values.put("type", listValue(text));
        for (String key : List.of("required", "enum", "examples")) {
            if (values.get(key) != null) values.put(key, listValue(values.get(key)));
        }
        for (String key : List.of("additionalProperties", "uniqueItems")) {
            Boolean bool = booleanValue(values.get(key));
            if (bool != null) values.put(key, bool);
        }
        for (String key : List.of("minLength", "maxLength", "minItems", "maxItems", "minProperties", "maxProperties",
                "minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum")) {
            Number number = numberValue(values.get(key));
            if (number != null) values.put(key, number);
        }
        Object type = values.get("type");
        if (type != null) {
            boolean scalar = type instanceof String text && SCHEMA_TYPES.contains(text);
            boolean union = type instanceof List<?> list && !list.isEmpty()
                    && list.stream().allMatch(item -> item instanceof String text && SCHEMA_TYPES.contains(text));
            if (!scalar && !union) {
                throw invalid(path + ".type is invalid");
            }
            if (union && new LinkedHashSet<>((List<?>) type).size() != ((List<?>) type).size()) {
                throw invalid(path + ".type contains duplicates");
            }
        }
        for (String key : List.of("$schema", "$id", "title", "description", "format")) {
            if (values.get(key) != null && !(values.get(key) instanceof String)) {
                throw invalid(path + "." + key + " must be a string");
            }
        }
        if (values.get("required") != null) {
            validateStringList(values.get("required"), path + ".required", true);
        }
        if (values.get("properties") != null) {
            if (!(values.get("properties") instanceof Map<?, ?> properties)) throw invalid(path + ".properties must be an object");
            Map<String, Object> normalized = new LinkedHashMap<>();
            properties.forEach((key, value) -> {
                if (!(value instanceof Map<?, ?> child)) throw invalid(path + ".properties." + key + " must be a schema");
                normalized.put(String.valueOf(key), validateSchema(stringMap(child), path + ".properties." + key, depth + 1));
            });
            values.put("properties", normalized);
        }
        if (values.get("additionalProperties") != null && !(values.get("additionalProperties") instanceof Boolean)
                && !(values.get("additionalProperties") instanceof Map<?, ?>)) {
            throw invalid(path + ".additionalProperties is invalid");
        }
        if (values.get("additionalProperties") instanceof Map<?, ?> child) {
            values.put("additionalProperties", validateSchema(stringMap(child), path + ".additionalProperties", depth + 1));
        }
        if (values.get("items") != null) {
            if (!(values.get("items") instanceof Map<?, ?> child)) throw invalid(path + ".items must be a schema");
            values.put("items", validateSchema(stringMap(child), path + ".items", depth + 1));
        }
        if (values.get("enum") != null && (!(values.get("enum") instanceof List<?> valuesList) || valuesList.isEmpty())) {
            throw invalid(path + ".enum must be a non-empty list");
        }
        if (values.get("examples") != null && !(values.get("examples") instanceof List<?>)) {
            throw invalid(path + ".examples must be a list");
        }
        if (values.get("uniqueItems") != null && !(values.get("uniqueItems") instanceof Boolean)) {
            throw invalid(path + ".uniqueItems must be boolean");
        }
        for (String key : List.of("minLength", "maxLength", "minItems", "maxItems", "minProperties", "maxProperties")) {
            nonNegativeInt(values.get(key), path + "." + key);
        }
        validateSchemaBound(values, "minLength", "maxLength", path);
        validateSchemaBound(values, "minItems", "maxItems", path);
        validateSchemaBound(values, "minProperties", "maxProperties", path);
        for (String key : List.of("minimum", "maximum", "exclusiveMinimum", "exclusiveMaximum")) {
            if (values.get(key) != null && (!(values.get(key) instanceof Number number) || !Double.isFinite(number.doubleValue()))) {
                throw invalid(path + "." + key + " must be numeric");
            }
        }
        if (values.get("minimum") instanceof Number minimum && values.get("maximum") instanceof Number maximum
                && minimum.doubleValue() > maximum.doubleValue()) throw invalid(path + " has an inverted numeric range");
        if (values.get("pattern") != null) {
            if (!(values.get("pattern") instanceof String)) throw invalid(path + ".pattern must be a string");
            try {
                Pattern.compile((String) values.get("pattern"));
            } catch (PatternSyntaxException error) {
                throw invalid(path + ".pattern is invalid");
            }
        }
        return values;
    }

    private void validateSchemaBound(Map<String, Object> schema, String minimumKey, String maximumKey, String path) {
        if (schema.get(minimumKey) instanceof Number minimum && schema.get(maximumKey) instanceof Number maximum
                && minimum.doubleValue() > maximum.doubleValue()) {
            throw invalid(path + " has an inverted " + minimumKey + "/" + maximumKey + " range");
        }
    }

    private void validateSkills(Map<String, SdkConfig.SkillConfig> skills) {
        skills.forEach((name, skill) -> {
            String path = "skills." + name;
            if (!name.matches("[A-Za-z0-9_.-]+")) throw invalid("Invalid skill id: " + name);
            requireText(skill.getPath(), path + ".path");
            if (!skill.getPath().startsWith("classpath:") && !skill.getPath().startsWith("file:")) {
                throw invalid(path + ".path must use classpath: or file:");
            }
            validateStringList(skill.getAllowedTools(), path + ".allowed-tools", true);
            skill.getAllowedTools().forEach(tool -> validateToolPattern(tool, path + ".allowed-tools"));
        });
    }

    private void validateMcps(Map<String, SdkConfig.McpConfig> mcps) {
        mcps.forEach((name, mcp) -> {
            String path = "mcps." + name;
            if (!name.matches("[A-Za-z0-9_.-]+")) throw invalid("Invalid MCP id: " + name);
            enumValue(mcp.getTransport(), MCP_TRANSPORTS, path + ".transport");
            enumValue(mcp.getTrust(), MCP_TRUST, path + ".trust");
            if ("stdio".equals(mcp.getTransport())) {
                requireText(mcp.getCommand(), path + ".command");
                if (mcp.getCommand().contains("\n") || mcp.getCommand().contains("\r")) {
                    throw invalid(path + ".command is invalid");
                }
                requireText(mcp.getSource(), path + ".source");
                requireText(mcp.getExecutableSha256(), path + ".executable-sha256");
                requireText(mcp.getWorkingDirectory(), path + ".working-directory");
                validateStringList(mcp.getReadablePaths(), path + ".readable-paths", true);
                validateStringList(mcp.getWritablePaths(), path + ".writable-paths", true);
            } else if ("in-process".equals(mcp.getTransport())) {
                if (!"trusted-preinstalled".equals(mcp.getTrust())) throw invalid(path + " requires trusted-preinstalled trust");
            } else {
                validateModelUrl(mcp.getUrl(), path + ".url");
                if (!Set.of("https", "http").contains(URI.create(mcp.getUrl()).getScheme().toLowerCase(java.util.Locale.ROOT))) {
                    throw invalid(path + ".url must use HTTP(S); service discovery is resolved by the host");
                }
            }
            validateStringList(mcp.getArgs(), path + ".args", false);
            validateStringList(mcp.getAllowedTools(), path + ".allowed-tools", true);
            mcp.getAllowedTools().forEach(tool -> {
                if (tool.contains("/") || tool.contains(":") || tool.contains("*")) throw invalid(path + ".allowed-tools must contain MCP tool names");
            });
            mcp.getToolPolicies().forEach((tool, policy) -> {
                if (tool.isBlank() || tool.contains("*")) throw invalid(path + ".tool-policies contains an invalid tool name");
                if (!POWER_POLICY_FIELDS.containsAll(policy.keySet())) throw invalid(path + ".tool-policies." + tool + " contains unknown fields");
                validatePowerPolicy(policy, path + ".tool-policies." + tool);
            });
            duration(mcp.getStartupTimeout(), path + ".startup-timeout");
            duration(mcp.getRequestTimeout(), path + ".request-timeout");
            if (mcp.getAuth() != null) validateMcpAuth(mcp, path);
            mcp.getEnv().forEach((key, value) -> {
                if (key.isBlank() || value == null || key.contains("=") || key.contains("\0")) throw invalid(path + ".env is invalid");
            });
        });
    }

    private void validateMcpAuth(SdkConfig.McpConfig mcp, String path) {
        SdkConfig.HandlerAuth auth = mcp.getAuth();
        enumValue(auth.getType(), MCP_AUTH_TYPES, path + ".auth.type");
        if ("stdio".equals(mcp.getTransport()) || "in-process".equals(mcp.getTransport())) {
            if (!"none".equals(auth.getType())) throw invalid(path + ".auth.type must be none for local transports");
            return;
        }
        switch (auth.getType()) {
            case "none" -> { }
            case "bearer", "basic" -> {
                if (auth.getCredential() == null) throw invalid(path + ".auth.credential is required");
                validateSecretRef(auth.getCredential(), path + ".auth.credential");
            }
            case "oauth2-client-credentials" -> {
                validateModelUrl(auth.getTokenUrl(), path + ".auth.token-url");
                if (auth.getClientId() == null || auth.getClientSecret() == null) {
                    throw invalid(path + ".auth client-id and client-secret are required");
                }
                validateSecretRef(auth.getClientId(), path + ".auth.client-id");
                validateSecretRef(auth.getClientSecret(), path + ".auth.client-secret");
                validateStringList(auth.getScopes(), path + ".auth.scopes", true);
                if (auth.getAudience() != null) requireText(auth.getAudience(), path + ".auth.audience");
            }
            case "custom" -> {
                requireText(auth.getAuthenticator(), path + ".auth.authenticator");
                if (!auth.getAuthenticator().matches("[A-Za-z0-9_.-]+")) {
                    throw invalid(path + ".auth.authenticator is invalid");
                }
                if (auth.getCredential() != null) throw invalid(path + ".auth.credential requires a built-in authentication type");
            }
            default -> throw invalid(path + ".auth.type is not supported");
        }
    }

    private void validatePowerPolicy(Map<String, Object> policy, String path) {
        Map<String, Object> normalized = new LinkedHashMap<>(policy);
        if (normalized.get("side-effect") != null) enumValue(normalized.get("side-effect"), SIDE_EFFECTS, path + ".side-effect");
        if (normalized.get("idempotent") != null) {
            Boolean value = booleanValue(normalized.get("idempotent"));
            if (value == null) throw invalid(path + ".idempotent must be boolean");
            normalized.put("idempotent", value);
        }
        if (normalized.get("approval") != null) enumValue(normalized.get("approval"), APPROVAL_POLICIES, path + ".approval");
        if (normalized.get("compensation") != null) enumValue(normalized.get("compensation"), COMPENSATION_POLICIES, path + ".compensation");
        if (normalized.get("retry") != null) enumValue(normalized.get("retry"), RETRY_POLICIES, path + ".retry");
        if (normalized.get("timeout") != null) duration(String.valueOf(normalized.get("timeout")), path + ".timeout");
        if (normalized.get("idempotency-scope") != null) {
            normalized.put("idempotency-scope", listValue(normalized.get("idempotency-scope")));
            validateStringList(normalized.get("idempotency-scope"), path + ".idempotency-scope", true);
        }
        policy.clear();
        policy.putAll(normalized);
    }

    private void validateToolPattern(String pattern, String path) {
        if (pattern.isBlank() || !pattern.matches("[A-Za-z0-9_.:*/-]+")) throw invalid(path + " contains an invalid tool pattern");
    }

    private void validateRuntime(SdkConfig.RuntimeConfig runtime) {
        positiveInt(runtime.getMaxSteps(), "runtime.max-steps");
        positiveInt(runtime.getMaxParallelToolCalls(), "runtime.max-parallel-tool-calls");
        nonNegativeInt(runtime.getMaxDelegationDepth(), "runtime.max-delegation-depth");
        duration(runtime.getTimeout(), "runtime.timeout");
        duration(runtime.getIdempotencyRetention(), "runtime.idempotency-retention");
        duration(runtime.getToolOutcomeReconciliationTimeout(), "runtime.tool-outcome-reconciliation-timeout");
        positiveInt(runtime.getContext().getMaxInputTokens(), "runtime.context.max-input-tokens");
        range(runtime.getContext().getCompactionThreshold(), 0.01, 1, "runtime.context.compaction-threshold");
        if (!Set.of("bounded", "full", "none").contains(runtime.getContext().getHistoryPolicy())) {
            throw invalid("runtime.context.history-policy is invalid");
        }
    }

    private void validateStorage(SdkConfig.StorageConfig storage) {
        if (!Set.of("memory", "jdbc", "bean").contains(storage.getType())) throw invalid("storage.type is invalid");
        if ("bean".equals(storage.getType())) requireText(storage.getBean(), "storage.bean");
        requireText(storage.getNamespace(), "storage.namespace");
        if (!storage.getNamespace().matches("[A-Za-z0-9_.-]+")) throw invalid("storage.namespace is invalid");
        validateRetention(storage.getRetention());
    }

    private void validateRetention(SdkConfig.RetentionConfig retention) {
        String path = "storage.retention.";
        Duration archiveAfter = retentionDuration(retention.getArchiveAfter(), path + "archive-after");
        Duration purgeAfter = retentionDuration(retention.getPurgeAfter(), path + "purge-after");
        retentionDuration(retention.getOutboxRetention(), path + "outbox-retention");
        retentionDuration(retention.getDeliveredRetention(), path + "delivered-retention");
        retentionDuration(retention.getDeadLetterRetention(), path + "dead-letter-retention");
        retentionDuration(retention.getInboxRetention(), path + "inbox-retention");
        retentionDuration(retention.getResolvedToolOutcomeRetention(), path + "resolved-tool-outcome-retention");
        Duration interval = retentionDuration(retention.getCleanupInterval(), path + "cleanup-interval");
        if (interval.compareTo(Duration.ofMillis(1)) < 0) {
            throw invalid(path + "cleanup-interval must be at least 1ms");
        }
        if (interval.compareTo(archiveAfter) > 0 || interval.compareTo(purgeAfter) > 0) {
            throw invalid(path + "cleanup-interval must not exceed archive-after or purge-after");
        }
        if (retention.getBatchSize() <= 0 || retention.getBatchSize() > SessionRetention.MAX_BATCH_SIZE) {
            throw invalid(path + "batch-size must be between 1 and " + SessionRetention.MAX_BATCH_SIZE);
        }
    }

    private Duration retentionDuration(String value, String path) {
        requireText(value, path);
        Duration result = duration(value, path);
        if (result.compareTo(Duration.ofDays(36_500)) > 0) throw invalid(path + " must be at most 100 years");
        return result;
    }

    private void validateSecurity(SdkConfig.SecurityConfig security) {
        validateNetwork(security.getNetwork());
        enumValue(security.getPermissions().getDefaultEffect(), PERMISSION_EFFECTS, "security.permissions.default");
        security.getPermissions().getRules().forEach(rule -> {
            validateStringList(rule.getMatch().getTools(), "security.permissions.rules.match.tools", true);
            enumValue(rule.getEffect(), PERMISSION_EFFECTS, "security.permissions.rules.effect");
        });
        duration(security.getApproval().getTimeout(), "security.approval.timeout");
        if (!"deny".equals(security.getApproval().getOnTimeout())) throw invalid("security.approval.on-timeout must be deny");
        validateStringList(security.getDataPolicy().getDeny(), "security.data-policy.deny", true);
    }

    private void validateNetwork(SdkConfig.NetworkConfig network) {
        network.getAllowHosts().forEach(host -> validateHost(host, "security.network.allow-hosts"));
        network.getAllowCidrs().forEach(cidr -> validateCidr(cidr, "security.network.allow-cidrs"));
        Set<Integer> ports = new LinkedHashSet<>();
        for (Integer port : network.getAllowedPorts()) {
            if (port == null || port < 1 || port > 65535 || !ports.add(port)) {
                throw invalid("security.network.allowed-ports contains an invalid or duplicate port");
            }
        }
        if (!Set.of("deny", "same-origin", "follow").contains(network.getRedirects())) {
            throw invalid("security.network.redirects is invalid");
        }
    }

    private void validateHost(String host, String path) {
        if (host == null || host.isBlank() || "*".equals(host) || host.contains("/") || host.contains(":")) {
            if (host == null || !IP_LITERAL.matcher(host).matches()) throw invalid(path + " contains an invalid host");
            try {
                InetAddress.getByName(host);
                return;
            } catch (Exception error) {
                throw invalid(path + " contains an invalid host");
            }
        }
        String candidate = host.startsWith("*.") ? host.substring(2) : host;
        if (!HOSTNAME.matcher(candidate).matches() || candidate.contains("..")) {
            throw invalid(path + " contains an invalid host");
        }
        for (String label : candidate.split("\\.")) {
            if (label.startsWith("-") || label.endsWith("-")) throw invalid(path + " contains an invalid host");
        }
    }

    private void validateCidr(String cidr, String path) {
        try {
            int slash = cidr.lastIndexOf('/');
            if (slash <= 0 || slash == cidr.length() - 1) throw new IllegalArgumentException();
            String literal = cidr.substring(0, slash);
            if (!IP_LITERAL.matcher(literal).matches()) throw new IllegalArgumentException();
            byte[] address = InetAddress.getByName(literal).getAddress();
            int prefix = Integer.parseInt(cidr.substring(slash + 1));
            if (prefix < 0 || prefix > address.length * 8) throw new IllegalArgumentException();
        } catch (Exception error) {
            throw invalid(path + " contains an invalid CIDR");
        }
    }

    private void validateInitialization(SdkConfig.InitializationConfig initialization) {
        List<String> allowed = List.of("defaults", "config", "local-storage", "query", "parent");
        if (!initialization.getPrecedence().isEmpty()
                && (initialization.getPrecedence().size() != allowed.size()
                || !new LinkedHashSet<>(initialization.getPrecedence()).containsAll(allowed))) {
            throw invalid("initialization.precedence is invalid");
        }
        Set<String> ids = new LinkedHashSet<>();
        initialization.getContext().forEach(field -> {
            requireText(field.getId(), "initialization.context.id");
            if (!ids.add(field.getId())) throw invalid("Duplicate initialization context id: " + field.getId());
            if (!Set.of("string", "number", "boolean", "json").contains(field.getType())) throw invalid("initialization.context.type is invalid");
            requireText(field.getPayloadKey(), "initialization.context.payload-key");
        });
        initialization.getPreferences().forEach((name, preference) -> requireText(preference.getStorageKey(), "initialization.preferences." + name + ".storage-key"));
    }

    private void validateApi(SdkConfig.ApiConfig api) {
        if (!"sse".equals(api.getStream())) throw invalid("api.stream must be sse");
        if (!api.getBasePath().startsWith("/")) throw invalid("api.base-path must start with /");
        validatePublicBaseUrl(api.getPublicBaseUrl());
        validateOrigins(api.getCors().getAllowedOrigins(), "api.cors.allowed-origins");
        if (api.getCors().getMaxAge() < 0) throw invalid("api.cors.max-age must not be negative");
        if (!HTTP_METHODS.containsAll(api.getCors().getAllowedMethods()) || api.getCors().getAllowedMethods().isEmpty()) {
            throw invalid("api.cors.allowed-methods contains an unsupported method");
        }
        if (api.getCors().getAllowedHeaders().stream().anyMatch(value -> value == null || value.isBlank() || value.contains("*"))) {
            throw invalid("api.cors.allowed-headers is invalid");
        }
        if (api.getWeb().isEnabled()) {
            if (!api.getWeb().getPath().startsWith("/")) throw invalid("api.web.path must start with /");
            validateOrigins(api.getWeb().getAllowedOrigins(), "api.web.allowed-origins");
            Duration embedTtl = duration(api.getWeb().getEmbedTokenTtl(), "api.web.embed-token-ttl");
            Duration accessTtl = duration(api.getWeb().getAccessTokenTtl(), "api.web.access-token-ttl");
            Duration artifactTtl = duration(api.getWeb().getArtifactUrlTtl(), "api.web.artifact-url-ttl");
            if (embedTtl.compareTo(Duration.ofSeconds(30)) < 0 || embedTtl.compareTo(Duration.ofMinutes(15)) > 0) {
                throw invalid("api.web.embed-token-ttl must be between 30s and 15m");
            }
            if (accessTtl.compareTo(Duration.ofMinutes(1)) < 0 || accessTtl.compareTo(Duration.ofHours(24)) > 0) {
                throw invalid("api.web.access-token-ttl must be between 1m and 24h");
            }
            if (artifactTtl.compareTo(Duration.ofSeconds(30)) < 0 || artifactTtl.compareTo(Duration.ofHours(1)) > 0) {
                throw invalid("api.web.artifact-url-ttl must be between 30s and 1h");
            }
            if (api.getWeb().getArtifactSigningKey() != null) {
                validateSecretRef(api.getWeb().getArtifactSigningKey(), "api.web.artifact-signing-key");
            }
            positiveBytes(api.getWeb().getUploadMaxSize(), "api.web.upload-max-size");
            if (!WEB_FEATURES.containsAll(api.getWeb().getFeatures())) throw invalid("api.web.features contains an unsupported feature");
        }
    }

    private void validatePublicBaseUrl(String value) {
        if (value == null) return;
        try {
            URI uri = URI.create(value);
            int port = uri.getPort();
            if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                    || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                    || port > 65_535 || uri.getRawPath().contains("//")) {
                throw new IllegalArgumentException();
            }
        } catch (Exception error) {
            throw invalid("api.public-base-url must be an absolute HTTP(S) URL without credentials, query, or fragment");
        }
    }

    private void validateOrigins(List<String> origins, String path) {
        for (String value : origins) {
            try {
                URI uri = URI.create(value);
                if (!Set.of("http", "https").contains(uri.getScheme()) || uri.getHost() == null
                        || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null
                        || !(uri.getPath().isEmpty() || "/".equals(uri.getPath()))) {
                    throw new IllegalArgumentException();
                }
            } catch (Exception error) {
                throw invalid(path + " must contain exact HTTP(S) origins without paths or wildcards");
            }
        }
    }

    private void validateDeployment(SdkConfig.DeploymentConfig deployment) {
        if (!Set.of("native", "worker", "sidecar", "remote").contains(deployment.getMode())) throw invalid("deployment.mode is invalid");
        if (!Set.of("in-process", "http-sse", "http", "grpc").contains(deployment.getTransport())) throw invalid("deployment.transport is invalid");
        if (!"native".equals(deployment.getMode()) || !"in-process".equals(deployment.getTransport())) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Only native in-process deployment is supported");
        }
        if (!Set.of("in-process", "http").contains(deployment.getCallback().getMode())) throw invalid("deployment.callback.mode is invalid");
        if ("http".equals(deployment.getCallback().getMode())) validateModelUrl(deployment.getCallback().getUrl(), "deployment.callback.url");
    }

    private void validateRetrieval(SdkConfig.RetrievalConfig retrieval) {
        positiveInt(retrieval.getTopK(), "retrieval.top-k");
        range(retrieval.getSimilarityThreshold(), 0, 1, "retrieval.similarity-threshold");
        if (retrieval.isEnabled()) throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Retrieval runtime is not configured");
    }

    private void validateRoot(SdkConfig config) {
        if (!"1.1".equals(config.getSchemaVersion())) throw invalid("Unsupported schema-version: " + config.getSchemaVersion());
        requireText(config.getName(), "name");
        requireText(config.getDefaultEntryAgent(), "default-entry-agent");
    }

    private void validateFailover(SdkConfig.FailoverConfig failover, Set<String> models) {
        if (failover == null) return;
        failover.getRoutes().forEach((from, targets) -> {
            if (!models.contains(from)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Failover model not found: " + from);
            validateStringList(targets, "failover.routes." + from, true);
            for (String target : targets) if (!models.contains(target)) throw new SuperAgentException(ErrorCode.CONFIG_REFERENCE_NOT_FOUND, "Failover target not found: " + target);
        });
    }

    private void validateSelection(Object config, Set<String> allowed, String defaultName, String path) {
        if (config == null) return;
        List<String> options;
        if (config instanceof SdkConfig.ModelSelectionConfig value) {
            options = value.getOptions();
        } else if (config instanceof SdkConfig.ThinkingConfig value) {
            options = value.getOptions();
        } else if (config instanceof SdkConfig.AuthorizationConfig value) {
            options = new ArrayList<>(value.getModes().keySet());
        } else {
            return;
        }
        validateStringList(options, path + ".options", true);
        for (String option : options) if (!allowed.contains(option)) throw invalid(path + ".options contains an unknown option: " + option);
        if (!options.isEmpty() && !options.contains(defaultName)) throw invalid(path + ".default is not in options");
    }

    private void validateSecretRef(SdkConfig.SecretRef ref, String path) {
        requireText(ref.getProvider(), path + ".provider");
        requireText(ref.getKey(), path + ".key");
        if (ref.getVersion() != null && ref.getVersion().isBlank()) throw invalid(path + ".version must not be blank");
        if (ref.getSecretRef() != null) throw invalid(path + ".secret-ref must not be nested");
    }

    private void validateLimits(SdkConfig.Limits limits, String path) {
        positiveInt(limits.getMaxSteps(), path + ".max-steps");
        positiveInt(limits.getMaxOutputTokens(), path + ".max-output-tokens");
        duration(limits.getTimeout(), path + ".timeout");
    }

    private void validateStringList(Object values, String path, boolean nonBlank) {
        if (!(values instanceof List<?> list)) throw invalid(path + " must be a list");
        Set<Object> seen = new LinkedHashSet<>();
        for (Object value : list) {
            if (!(value instanceof String text) || nonBlank && text.isBlank() || nonBlank && !seen.add(value)) {
                throw invalid(path + " contains an invalid or duplicate value");
            }
        }
    }

    private void validateThinking(String value, String path) {
        if (!THINKING_LEVELS.contains(value)) throw invalid(path + " is invalid");
    }

    private void enumValue(Object value, Set<String> allowed, String path) {
        if (!(value instanceof String text) || !allowed.contains(text)) throw invalid(path + " is invalid");
    }

    private void requireText(Object value, String path) {
        if (!(value instanceof String text) || text.isBlank()) throw invalid(path + " is required");
    }

    private void positiveInt(Object value, String path) {
        if (value == null) return;
        if (!(value instanceof Number number) || number.doubleValue() < 1 || number.doubleValue() != Math.rint(number.doubleValue())) {
            throw invalid(path + " must be a positive integer");
        }
    }

    private void nonNegativeInt(Object value, String path) {
        if (value != null && (!(value instanceof Number number) || number.doubleValue() < 0 || number.doubleValue() != Math.rint(number.doubleValue()))) {
            throw invalid(path + " must be a non-negative integer");
        }
    }

    private void range(Object value, double minimum, double maximum, String path) {
        if (value != null && (!(value instanceof Number number) || !Double.isFinite(number.doubleValue())
                || number.doubleValue() < minimum || number.doubleValue() > maximum)) {
            throw invalid(path + " is outside the allowed range");
        }
    }

    private void positiveBytes(String value, String path) {
        if (value == null || !value.matches("(?i)[1-9][0-9]*(?:B|KB|MB|GB)?")) throw invalid(path + " must be a positive size");
    }

    private Duration duration(String value, String path) {
        try {
            Duration duration = Durations.parse(value);
            if (duration.isZero() || duration.isNegative()) throw invalid(path + " must be positive");
            return duration;
        } catch (RuntimeException error) {
            if (error instanceof SuperAgentException) throw error;
            throw invalid(path + " is invalid");
        }
    }

    private String fingerprint(SdkConfig config) {
        try {
            byte[] bytes = CanonicalJson.stringify(mapper, config).getBytes(StandardCharsets.UTF_8);
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder result = new StringBuilder("sha256:");
            for (byte value : hash) result.append(String.format("%02x", value));
            return result.toString();
        } catch (NoSuchAlgorithmException error) {
            throw new SuperAgentException(ErrorCode.INTERNAL_ERROR, "Unable to fingerprint config");
        }
    }

    private static List<?> asList(Object value) {
        if (value instanceof List<?> list) return list;
        if (value instanceof Map<?, ?> map) {
            return map.entrySet().stream()
                    .sorted(java.util.Comparator.comparingInt(entry -> Integer.parseInt(String.valueOf(entry.getKey()))))
                    .map(Map.Entry::getValue).toList();
        }
        return List.of();
    }

    private static Number numberValue(Object value) {
        if (value instanceof Number number) return number;
        if (value instanceof String text) {
            try {
                return new BigDecimal(text);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Object listValue(Object value) {
        if (value instanceof List<?> list) return list;
        if (value instanceof String text) {
            return java.util.Arrays.stream(text.split(",")).map(String::trim).toList();
        }
        if (value != null && value.getClass().isArray()) {
            int length = java.lang.reflect.Array.getLength(value);
            List<Object> values = new ArrayList<>(length);
            for (int index = 0; index < length; index++) values.add(java.lang.reflect.Array.get(value, index));
            return values;
        }
        if (value instanceof Map<?, ?> map && !map.isEmpty()) {
            try {
                List<Map.Entry<?, ?>> entries = new ArrayList<>(map.entrySet());
                entries.sort(java.util.Comparator.comparingInt(entry -> Integer.parseInt(String.valueOf(entry.getKey()))));
                int first = Integer.parseInt(String.valueOf(entries.get(0).getKey()));
                int last = Integer.parseInt(String.valueOf(entries.get(entries.size() - 1).getKey()));
                if (first >= 0 && last == entries.size() - 1) {
                    return entries.stream().map(Map.Entry::getValue).toList();
                }
            } catch (NumberFormatException ignored) {
                return value;
            }
        }
        return value;
    }

    private static Boolean booleanValue(Object value) {
        if (value instanceof Boolean bool) return bool;
        if ("true".equals(value)) return true;
        if ("false".equals(value)) return false;
        return null;
    }

    private static boolean bool(Map<String, Object> map, String key, boolean fallback) {
        Object value = map.get(key);
        return value instanceof Boolean bool ? bool : fallback;
    }

    private static int number(Map<String, Object> map, String key, int fallback) {
        Object value = map.get(key);
        return value instanceof Number number ? number.intValue() : fallback;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> stringMap(Map<?, ?> map) {
        return (Map<String, Object>) map;
    }

    private static SuperAgentException invalid(String message) {
        return new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, message);
    }
}
