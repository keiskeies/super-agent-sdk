package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.AgentRuntime;
import top.keiskei.superagent.sdk.core.CompiledAgentGraph;
import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.ToolDescriptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RestController
@ConditionalOnProperty(prefix = "super-agent.api", name = "diagnostics-enabled", havingValue = "true")
@RequestMapping("${super-agent.api.base-path:/api/super-agent}/v1/diagnostics")
public class SuperAgentDiagnosticsController {
    private final AgentRuntime runtime;
    private final ActorResolver actorResolver;
    private final ObjectAccessPolicy accessPolicy;
    private final SuperAgentProperties properties;

    public SuperAgentDiagnosticsController(AgentRuntime runtime, ActorResolver actorResolver,
                                           ObjectAccessPolicy accessPolicy, SuperAgentProperties properties) {
        this.runtime = runtime;
        this.actorResolver = actorResolver;
        this.accessPolicy = accessPolicy;
        this.properties = properties;
    }

    @GetMapping
    public Map<String, Object> diagnostics(HttpServletRequest request) {
        Actor actor = actorResolver.resolve(request);
        if (!accessPolicy.canAccessDiagnostics(actor)) {
            throw new SuperAgentException(ErrorCode.TOOL_PERMISSION_DENIED, "Diagnostics access denied");
        }
        CompiledAgentGraph graph = runtime.graph();
        SdkConfig config = properties.effectiveConfig();
        Map<String, Object> agents = new LinkedHashMap<>();
        graph.agents().forEach((id, agent) -> {
            Map<String, Object> value = new LinkedHashMap<>();
            value.put("model", agent.model());
            value.put("entry", agent.entry());
            value.put("tools", runtime.tools(id).stream().map(ToolDescriptor::name).toList());
            value.put("powers", agent.powers());
            value.put("subagents", agent.subagents());
            value.put("skills", agent.skills());
            value.put("mcps", agent.mcps());
            agents.put(id, value);
        });
        Map<String, Object> models = new LinkedHashMap<>();
        graph.models().forEach((alias, model) -> models.put(alias, modelDiagnostics(model)));
        List<String> warnings = new ArrayList<>();
        if (runtime.store().getClass().equals(top.keiskei.superagent.sdk.core.InMemorySessionStore.class)) {
            warnings.add("In-memory storage is not suitable for production or multi-instance deployment");
        }
        Map<String, String> skillStatus = runtime.skillLoadingStatus();
        skillStatus.forEach((skill, status) -> {
            if (status.startsWith("failed:")) warnings.add("Skill " + skill + " is " + status);
        });
        runtime.mcpServerStatus().forEach((server, status) -> {
            if (!"connected".equals(status) && !"disabled".equals(status)) {
                warnings.add("MCP server " + server + " is " + status);
            }
        });
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("name", graph.name());
        response.put("configFingerprint", graph.configFingerprint());
        response.put("entryAgent", graph.entryAgent());
        response.put("agents", agents);
        response.put("models", models);
        response.put("powers", graph.powers().keySet());
        response.put("storage", Map.of("type", runtime.store().getClass().getSimpleName(), "healthy", runtime.store().isHealthy()));
        response.put("mcpServers", runtime.mcpServerStatus());
        response.put("skills", skillStatus);
        response.put("activeRuns", runtime.store().listNonTerminalRuns().size());
        integrationDiagnostics(config, response, warnings);
        response.put("warnings", warnings);
        return response;
    }

    private void integrationDiagnostics(SdkConfig config, Map<String, Object> response, List<String> warnings) {
        SdkConfig.IntegrationConfig integration = config.getIntegration();
        if (integration == null || !integration.isEnabled()) {
            response.put("integration", Map.of("enabled", false));
            return;
        }
        SdkConfig.ClientConfig client = integration.getClient();
        SdkConfig.ServerConfig server = integration.getServer();
        List<String> userFields = new ArrayList<>();
        if (client.getUser().getId() != null) userFields.add("id");
        if (client.getUser().getName() != null) userFields.add("name");
        if (client.getUser().getAvatar() != null) userFields.add("avatar");
        if (client.getUser().getTenantId() != null) userFields.add("tenantId");
        if (client.getUser().getRoles() != null) userFields.add("roles");
        boolean tokenConfigured = client.getAuth().getToken().getRead() != null
                || client.getAuth().getToken().getSourceType() != null;
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("enabled", true);
        value.put("schemaVersion", integration.getSchemaVersion());
        value.put("authMode", client.getAuth().getMode());
        value.put("tokenConfigured", tokenConfigured);
        value.put("refreshStrategy", client.getAuth().getRefresh().getStrategy());
        value.put("userFields", userFields);
        value.put("themeConfigured", client.getTheme().getRead() != null
                || client.getTheme().getSourceType() != null);
        value.put("anonymousEnabled", server.getAnonymous().isEnabled());
        value.put("serverVerify", server.getAuth().getVerify().getType());
        value.put("clientConfigEnabled", server.getClientConfig().isEnabled());
        response.put("integration", value);
        if ("query".equalsIgnoreCase(server.getAuth().getToken().getIn())) {
            warnings.add("integration.server.auth.token.in=query is high risk; prefer headers or HttpOnly cookies");
        }
        if (server.getClientConfig().isEnabled() && server.getClientConfig().getAllowOrigins().isEmpty()) {
            warnings.add("integration.server.client-config.allow-origins is empty; only same-origin requests are accepted");
        }
        if (server.getAnonymous().isEnabled()) {
            warnings.add("Anonymous mode is enabled; write tools are forced to read-only and rate limits apply");
        }
    }

    private Map<String, Object> modelDiagnostics(CompiledModel model) {
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("provider", model.provider());
        value.put("source", model.source());
        value.put("id", model.id());
        value.put("providerBean", model.providerBean());
        value.put("toolCalling", model.capabilities().toolCalling());
        value.put("streaming", model.capabilities().streaming());
        value.put("thinkingLevels", model.capabilities().thinkingLevels());
        if (model.apiKey() != null) {
            Map<String, Object> secretRef = new LinkedHashMap<>();
            if (model.apiKey().getProvider() != null) secretRef.put("provider", model.apiKey().getProvider());
            if (model.apiKey().getKey() != null) secretRef.put("key", model.apiKey().getKey());
            if (model.apiKey().getVersion() != null) secretRef.put("version", model.apiKey().getVersion());
            value.put("secretRef", secretRef);
        }
        return value;
    }
}
