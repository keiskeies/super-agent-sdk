package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.*;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

@RestController
@ConditionalOnProperty(prefix = "super-agent.api", name = "enabled", havingValue = "true", matchIfMissing = true)
@RequestMapping("${super-agent.api.base-path:/api/super-agent}/v1")
public class SuperAgentController {
    private final SuperAgentClient client;
    private final ActorResolver actorResolver;
    private final ObjectAccessPolicy accessPolicy;
    private final ObjectMapper mapper;
    private final AuditRedactor redactor;
    private final SuperAgentProperties properties;
    private final EmbedSessionService embedSessions;
    private final ArtifactDownloadService artifactDownloads;
    private final AnonymousRateLimiter anonymousLimiter;
    private final ExecutorService streamExecutor = Executors.newCachedThreadPool();

    public SuperAgentController(SuperAgentClient client, ActorResolver actorResolver,
                                ObjectAccessPolicy accessPolicy, ObjectMapper mapper, AuditRedactor redactor,
                                SuperAgentProperties properties, EmbedSessionService embedSessions,
                                ArtifactDownloadService artifactDownloads, AnonymousRateLimiter anonymousLimiter) {
        this.client = client;
        this.actorResolver = actorResolver;
        this.accessPolicy = accessPolicy;
        this.mapper = mapper;
        this.redactor = redactor;
        this.properties = properties;
        this.embedSessions = embedSessions;
        this.artifactDownloads = artifactDownloads;
        this.anonymousLimiter = anonymousLimiter;
    }

    @GetMapping("/bootstrap")
    public Map<String, Object> bootstrap(HttpServletRequest request) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.IntegrationConfig integration = config.getIntegration();
        SdkConfig.AnonymousConfig anonymous = integration.getServer().getAnonymous();
        boolean anonymousActor = HostIntegrationSupport.isAnonymous(actor);
        CompiledAgentGraph graph = client.graph();
        String maximumAuthorization = client.accessPolicy().maximumAuthorizationMode(actor);
        List<Map<String, String>> authorizationModes = (graph.authorizationModes().isEmpty()
                        ? java.util.Set.of(graph.defaultAuthorizationMode()) : graph.authorizationModes().keySet()).stream()
                .filter(mode -> authorizationRank(mode) <= authorizationRank(maximumAuthorization))
                .map(mode -> Map.of("id", mode, "label", mode)).toList();
        String candidateDefaultAuthorization = authorizationRank(graph.defaultAuthorizationMode()) <= authorizationRank(maximumAuthorization)
                ? graph.defaultAuthorizationMode() : maximumAuthorization;
        String selectedDefaultAuthorization = authorizationModes.stream()
                .noneMatch(mode -> mode.get("id").equals(candidateDefaultAuthorization))
                ? authorizationModes.isEmpty() ? "" : authorizationModes.get(0).get("id")
                : candidateDefaultAuthorization;
        if (anonymousActor) {
            authorizationModes = List.of(Map.of("id", "read-only", "label", "read-only"));
            selectedDefaultAuthorization = "read-only";
        }
        Map<String, Object> bootstrap = new java.util.LinkedHashMap<>();
        SdkConfig.WebConfig web = config.getApi().getWeb();
        boolean sessionsEnabled = !anonymousActor || anonymous.isAllowSessions();
        List<String> features = new java.util.ArrayList<>(web.getFeatures());
        if (anonymousActor && !anonymous.isAllowAttachments()) features.remove("attachments");
        if (anonymousActor && !anonymous.isAllowArtifacts()) features.remove("artifacts");
        bootstrap.put("defaultEntryAgent", graph.entryAgent());
        bootstrap.put("entryAgents", graph.agents().values().stream()
                .filter(CompiledAgent::entry)
                .filter(agent -> client.accessPolicy().canEnterAgent(actor, agent.id()))
                .map(agent -> Map.of("id", agent.id(), "label", agent.id(),
                        "description", agent.description() == null ? "" : agent.description())).toList());
        bootstrap.put("models", graph.models().values().stream().map(model -> Map.of(
                "id", model.alias(), "label", model.alias(), "thinkingLevels", model.capabilities().thinkingLevels(),
                "images", model.capabilities().images())).toList());
        bootstrap.put("defaultModel", graph.defaultModel());
        bootstrap.put("defaultThinking", graph.defaultThinking());
        bootstrap.put("authorizationModes", authorizationModes);
        bootstrap.put("defaultAuthorizationMode", selectedDefaultAuthorization);
        bootstrap.put("agentCount", graph.agents().size());
        bootstrap.put("apiBase", apiBase(request));
        bootstrap.put("webPath", web.getPath());
        bootstrap.put("features", features);
        bootstrap.put("allowedParentOrigins", web.getAllowedOrigins().stream()
                .map(EmbedSessionService::normalizeOrigin).toList());
        bootstrap.put("initialization", initializationPayload(config.getInitialization()));
        bootstrap.put("context", defaultContext(config.getInitialization()));
        bootstrap.put("preferences", defaultPreferences(config.getInitialization()));
        bootstrap.put("user", anonymousActor
                ? Map.of("authenticated", false, "id", actor.userId(), "tenantId", actor.tenantId(), "name", "游客")
                : Map.of("authenticated", true, "id", actor.userId(), "tenantId", actor.tenantId()));
        Map<String, Object> capabilities = new java.util.LinkedHashMap<>();
        capabilities.put("chat", features.contains("chat"));
        capabilities.put("tools", features.contains("tools"));
        capabilities.put("approvals", features.contains("approvals"));
        capabilities.put("attachments", client.binaries() != null && features.contains("attachments"));
        capabilities.put("artifacts", client.binaries() != null && features.contains("artifacts"));
        capabilities.put("artifactDownloadUrls", client.binaries() != null && features.contains("artifacts"));
        capabilities.put("sse", true);
        capabilities.put("embed", web.isEnabled());
        capabilities.put("sessions", sessionsEnabled);
        capabilities.put("history", sessionsEnabled);
        bootstrap.put("capabilities", capabilities);
        Map<String, Object> integrationInfo = new java.util.LinkedHashMap<>();
        integrationInfo.put("schemaVersion", integration.getSchemaVersion());
        integrationInfo.put("authMode", integration.getClient().getAuth().getMode());
        integrationInfo.put("anonymous", anonymous.isEnabled());
        bootstrap.put("integration", integrationInfo);
        bootstrap.put("uploadMaxSize", org.springframework.util.unit.DataSize.parse(web.getUploadMaxSize()).toBytes());
        bootstrap.put("embedTokenTtlSeconds", top.keiskei.superagent.sdk.core.Durations.parse(web.getEmbedTokenTtl()).toSeconds());
        bootstrap.put("accessTokenTtlSeconds", top.keiskei.superagent.sdk.core.Durations.parse(web.getAccessTokenTtl()).toSeconds());
        bootstrap.put("artifactUrlTtlSeconds", top.keiskei.superagent.sdk.core.Durations.parse(web.getArtifactUrlTtl()).toSeconds());
        bootstrap.put("sessions", sessionsEnabled ? client.sessions(actor).stream()
                .filter(session -> accessPolicy.canAccess(actor, session))
                .filter(session -> sessionBindingMatches(embedded, session.sessionId()))
                .map(session -> Map.of("id", session.sessionId(), "title", session.sessionId())).toList()
                : List.of());
        bootstrap.put("activeSessionId", embedded == null ? null : embedded.sessionId());
        return bootstrap;
    }

    @GetMapping("${super-agent.integration.server.client-config.path:/client-config}")
    public ResponseEntity<Map<String, Object>> clientConfig(HttpServletRequest request) {
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.IntegrationConfig integration = config.getIntegration();
        SdkConfig.ClientConfigEndpoint endpoint = integration.getServer().getClientConfig();
        if (!integration.isEnabled() || !endpoint.isEnabled()) {
            return ResponseEntity.status(404).body(Map.of("error", Map.of(
                    "code", "UNSUPPORTED_CAPABILITY",
                    "message", "Client configuration endpoint is disabled",
                    "retryable", false)));
        }
        if (!HostIntegrationSupport.originAllowed(request, endpoint.getAllowOrigins())) {
            return ResponseEntity.status(403).body(Map.of("error", Map.of(
                    "code", "CLIENT_CONFIG_ORIGIN_DENIED",
                    "message", "Origin is not allowed",
                    "retryable", false)));
        }
        Map<String, Object> payload = HostIntegrationSupport.clientPayload(config, mapper, apiBase(request));
        return ResponseEntity.ok()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .header("Vary", "Origin")
                .body(payload);
    }

    @PostMapping(value = "/runs", consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<?> start(@RequestBody RunRequest request, HttpServletRequest http,
                                   @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey) {
        EmbedSessionService.Authentication embedded = authentication(http);
        Actor actor = resolveActor(http, embedded);
        SdkConfig.AnonymousConfig anonymous = properties.effectiveConfig().getIntegration().getServer().getAnonymous();
        boolean anonymousActor = HostIntegrationSupport.isAnonymous(actor);
        String effectiveAuthorization = request.authorizationMode();
        if (anonymousActor) {
            if (!anonymousLimiter.allow(actor)) {
                throw new SuperAgentException(ErrorCode.TENANT_QUOTA_EXCEEDED, "Anonymous rate limit exceeded");
            }
            if (!request.attachmentIds().isEmpty() && !anonymous.isAllowAttachments()) {
                throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                        "Attachments are disabled for anonymous access");
            }
            if (request.sessionId() != null && !anonymous.isAllowSessions()) {
                throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                        "Sessions are disabled for anonymous access");
            }
            effectiveAuthorization = "read-only";
        }
        String entryAgent = request.entryAgent() == null
                ? embedded == null ? client.graph().entryAgent() : embedded.entryAgent()
                : request.entryAgent();
        Map<String, Object> context = request.context();
        String sessionId = request.sessionId();
        if (embedded != null) {
            if (!embedded.entryAgent().equals(entryAgent)) {
                throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Entry agent is not bound to this embed session");
            }
            JsonNode supplied = mapper.valueToTree(context);
            for (Map.Entry<String, Object> binding : embedded.context().entrySet()) {
                if (!matchesContext(supplied.get(binding.getKey()), mapper.valueToTree(binding.getValue()))) {
                    throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Context is not bound to this embed session");
                }
            }
            if (embedded.sessionId() != null) {
                if (sessionId != null && !sessionId.equals(embedded.sessionId())) {
                    throw new SuperAgentException(
                        ErrorCode.SESSION_NOT_FOUND,
                        "Session is not bound to this embed session"
                    );
                }
                sessionId = embedded.sessionId();
            }
        }
        if (sessionId != null) requireSession(actor, sessionId);
        if (!request.attachmentIds().isEmpty()) requireFeature("attachments");
        TaskRequest task = TaskRequest.builder()
                .entryAgent(entryAgent).sessionId(sessionId).message(request.message())
                .context(context).model(request.model()).thinking(request.thinking())
                .authorizationMode(effectiveAuthorization).attachmentIds(request.attachmentIds()).metadata(request.metadata())
                .idempotencyKey(idempotencyKey == null ? request.idempotencyKey() : idempotencyKey)
                .actor(actor).build();
        RunHandle handle = client.start(task);
        if (http.getHeader("Accept") != null && http.getHeader("Accept").contains("text/event-stream")) {
            return ResponseEntity.accepted().body(stream(handle.runId(), 0));
        }
        return ResponseEntity.accepted().body(handle);
    }

    @GetMapping("/runs/{runId}")
    public Map<String, Object> run(@PathVariable String runId, HttpServletRequest request) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Run run = requireRun(resolveActor(request, embedded), runId);
        requireRunBinding(embedded, run);
        return redactedRun(run);
    }

    @GetMapping("/runs/{runId}/events")
    public Object events(@PathVariable String runId, @RequestParam(defaultValue = "0") long after,
                         @RequestParam(defaultValue = "false") boolean stream, HttpServletRequest request) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Run run = requireRun(resolveActor(request, embedded), runId);
        requireRunBinding(embedded, run);
        if (stream || (request.getHeader("Accept") != null && request.getHeader("Accept").contains("text/event-stream"))) {
            return stream(runId, after);
        }
        return client.eventsAfter(runId, after).stream()
                .filter(this::eventExposed).map(this::redactedEvent).toList();
    }

    @PostMapping("/runs/{runId}/cancel")
    public Map<String, Object> cancel(@PathVariable String runId, HttpServletRequest request) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Run run = requireRun(resolveActor(request, embedded), runId);
        requireRunBinding(embedded, run);
        client.cancel(runId);
        return redactedRun(client.getRun(runId).orElseThrow());
    }

    @GetMapping("/approvals/{approvalId}")
    public Approval approval(@PathVariable String approvalId, HttpServletRequest request) {
        requireFeature("approvals");
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        Approval approval = client.approval(approvalId).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found"));
        Run run = client.getRun(approval.runId()).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found"));
        requireRunBinding(embedded, run);
        if (!accessPolicy.canAccess(actor, approval, run)) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found");
        return approval;
    }

    @PostMapping("/approvals/{approvalId}/decision")
    public Approval decide(@PathVariable String approvalId, @RequestBody DecisionRequest decision, HttpServletRequest request) {
        requireFeature("approvals");
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        Approval approval = client.approval(approvalId).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found"));
        Run run = client.getRun(approval.runId()).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found"));
        requireRunBinding(embedded, run);
        if (!accessPolicy.canDecide(actor, approval, run)) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Approval not found");
        if (!"approve".equals(decision.decision()) && !"reject".equals(decision.decision())) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Decision must be approve or reject");
        }
        return "approve".equals(decision.decision())
                ? client.approve(actor, approvalId, decision.actionHash(), decision.reason())
                : client.reject(actor, approvalId, decision.actionHash(), decision.reason());
    }

    @GetMapping("/sessions")
    public List<Session> sessions(HttpServletRequest request) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        if (HostIntegrationSupport.isAnonymous(actor)
                && !properties.effectiveConfig().getIntegration().getServer().getAnonymous().isAllowSessions()) {
            return List.of();
        }
        return client.sessions(actor).stream()
                .filter(session -> accessPolicy.canAccess(actor, session))
                .filter(session -> sessionBindingMatches(embedded, session.sessionId())).toList();
    }

    @PostMapping(value = "/attachments", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public AttachmentRef upload(@RequestParam("sessionId") String sessionId,
                                @RequestPart("file") MultipartFile file, HttpServletRequest request) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        requireAnonymousCapability(actor, "attachments");
        Session session = requireSession(actor, sessionId);
        requireSessionBinding(embedded, session);
        requireFeature("attachments");
        if (file.isEmpty()) throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Attachment content must not be empty");
        if (file.getSize() > org.springframework.util.unit.DataSize.parse(
                properties.effectiveConfig().getApi().getWeb().getUploadMaxSize()).toBytes()) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Attachment exceeds the configured upload size");
        }
        try {
            return binaries().saveAttachment(session.actor().tenantId(), session.sessionId(),
                    file.getOriginalFilename(), file.getContentType(), file.getBytes());
        } catch (java.io.IOException error) {
            throw new SuperAgentException(ErrorCode.TRANSPORT_ERROR, "Unable to read uploaded attachment");
        }
    }

    @GetMapping("/artifacts/{artifactId}")
    public ArtifactRef artifact(@PathVariable String artifactId, HttpServletRequest request) {
        requireFeature("artifacts");
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        requireAnonymousCapability(actor, "artifacts");
        return requireArtifact(actor, artifactId, embedded);
    }

    @GetMapping("/artifacts/{artifactId}/download-url")
    public ArtifactDownloadService.DownloadGrant artifactDownloadUrl(@PathVariable String artifactId,
                                                                      HttpServletRequest request) {
        requireFeature("artifacts");
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        requireAnonymousCapability(actor, "artifacts");
        requireArtifact(actor, artifactId, embedded);
        return artifactDownloads.issue(artifactId);
    }

    @GetMapping("/artifacts/{artifactId}/download")
    public ResponseEntity<byte[]> artifactDownload(@PathVariable String artifactId,
                                                    @RequestParam long expires,
                                                    @RequestParam String signature) {
        requireFeature("artifacts");
        artifactDownloads.verify(artifactId, expires, signature);
        ArtifactRef artifact = binaries().artifact(artifactId).orElseThrow(() ->
                new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Artifact not found or expired"));
        return artifactContent(artifact);
    }

    @GetMapping("/artifacts/{artifactId}/content")
    public ResponseEntity<byte[]> artifactContent(@PathVariable String artifactId, HttpServletRequest request) {
        requireFeature("artifacts");
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        requireAnonymousCapability(actor, "artifacts");
        return artifactContent(requireArtifact(actor, artifactId, embedded));
    }

    @PostMapping("/embed-sessions")
    public EmbedSessionService.EmbedSession issueEmbedSession(@RequestBody EmbedSessionRequest request,
                                                              HttpServletRequest http) {
        EmbedSessionService.Authentication embedded = authentication(http);
        if (embedded != null) {
            throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Embed access credentials cannot issue embed sessions");
        }
        Actor actor = resolveActor(http, embedded);
        String entryAgent = request.entryAgent() == null ? client.graph().entryAgent() : request.entryAgent();
        CompiledAgent agent = client.graph().agents().get(entryAgent);
        if (agent == null || !agent.entry() || !client.accessPolicy().canEnterAgent(actor, entryAgent)) {
            throw new SuperAgentException(ErrorCode.TENANT_FORBIDDEN, "Entry agent is not available");
        }
        Map<String, Object> boundContext = normalizeContext(request.context());
        try {
            if (mapper.writeValueAsBytes(boundContext).length > 65_536) {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context exceeds 64 KiB");
            }
        } catch (com.fasterxml.jackson.core.JsonProcessingException error) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Embed context must be JSON serializable");
        }
        if (request.sessionId() != null) requireSession(actor, request.sessionId());
        return embedSessions.issue(actor, request.allowedOrigin(), entryAgent, boundContext, request.sessionId(), chatUrl(http));
    }

    @PostMapping("/embed-sessions/exchange")
    public EmbedSessionService.EmbedAccess exchangeEmbedSession(@RequestBody EmbedExchangeRequest request,
                                                                HttpServletRequest http) {
        return embedSessions.exchange(request.token(), http);
    }

    @PostMapping("/sessions")
    public Map<String, Object> createSession(HttpServletRequest request, @RequestHeader(value = "Idempotency-Key", required = false) String key) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        requireAnonymousCapability(actor, "sessions");
        if (embedded != null && embedded.sessionId() != null) {
            Session session = requireSession(actor, embedded.sessionId());
            return Map.of("id", session.sessionId(), "title", session.sessionId());
        }
        Session session = client.createSession(actor, key == null ? java.util.UUID.randomUUID().toString() : key);
        return Map.of("id", session.sessionId(), "title", session.sessionId());
    }

    @GetMapping("/sessions/{sessionId}/messages")
    public List<Map<String, Object>> messages(@PathVariable String sessionId, HttpServletRequest request) {
        EmbedSessionService.Authentication embedded = authentication(request);
        Actor actor = resolveActor(request, embedded);
        requireAnonymousCapability(actor, "sessions");
        Session session = requireSession(actor, sessionId);
        requireSessionBinding(embedded, session);
        boolean attachmentsEnabled = featureEnabled("attachments");
        List<Map<String, Object>> result = new java.util.ArrayList<>();
        for (Run run : client.runs(sessionId).stream()
                .filter(item -> item.parentRunId() == null && accessPolicy.canAccess(actor, item)).toList()) {
            Map<String, Object> user = new java.util.LinkedHashMap<>();
            user.put("id", "user-" + run.runId());
            user.put("role", "user");
            user.put("content", redactor.redactText(run.request().message()));
            user.put("attachments", !attachmentsEnabled || run.request().attachmentIds().isEmpty() || client.binaries() == null
                    ? List.of()
                    : binaries().attachments(run.request().actor().tenantId(), sessionId).stream()
                    .filter(item -> run.request().attachmentIds().contains(item.id())).toList());
            user.put("createdAt", run.createdAt().toString());
            result.add(user);
            StringBuilder content = new StringBuilder();
            Map<String, Map<String, Object>> tools = new java.util.LinkedHashMap<>();
            Map<String, Map<String, Object>> approvals = new java.util.LinkedHashMap<>();
            List<Map<String, Object>> artifacts = new java.util.ArrayList<>();
            for (AgentEvent stored : client.eventsAfter(run.runId(), 0)) {
                if (!eventExposed(stored)) continue;
                AgentEvent event = redactedEvent(stored);
                Map<String, Object> payload = event.payload();
                if ("message.delta".equals(event.type())) content.append(String.valueOf(payload.getOrDefault("delta", "")));
                if ("tool.requested".equals(event.type())) {
                    String toolCallId = String.valueOf(payload.get("toolCallId"));
                    tools.computeIfAbsent(toolCallId, ignored -> {
                        Map<String, Object> tool = new java.util.LinkedHashMap<>();
                        tool.put("id", toolCallId); tool.put("name", payload.get("tool"));
                        tool.put("summary", "等待执行"); tool.put("status", "requested"); tool.put("input", payload.get("arguments"));
                        return tool;
                    });
                }
                if ("tool.started".equals(event.type())) {
                    Map<String, Object> tool = tools.get(String.valueOf(payload.get("toolCallId")));
                    if (tool != null && !terminalTool(tool)) { tool.put("status", "running"); tool.put("summary", "执行中"); }
                }
                if ("tool.completed".equals(event.type()) || "tool.failed".equals(event.type())) {
                    Map<String, Object> tool = tools.get(String.valueOf(payload.get("toolCallId")));
                    if (tool != null && !terminalTool(tool)) {
                        tool.put("status", "tool.completed".equals(event.type()) ? "succeeded" : "failed");
                        tool.put("summary", payload.get("summary")); tool.put("output", payload.get("output"));
                    }
                }
                if ("artifact.created".equals(event.type()) && payload.get("artifact") instanceof Map<?, ?> artifact) {
                    Map<String, Object> value = redactor.redactMap(mapper.convertValue(artifact,
                            new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { }));
                    if (value.get("id") instanceof String id) value.put("downloadUrl", artifactDownloads.issue(id).url());
                    artifacts.add(value);
                }
                if ("tool.approval.requested".equals(event.type())) {
                    String approvalId = String.valueOf(payload.get("approvalId"));
                    approvals.computeIfAbsent(approvalId, ignored -> {
                        Map<String, Object> value = new java.util.LinkedHashMap<>();
                        value.put("id", approvalId); value.put("tool", payload.get("tool"));
                        value.put("status", "pending"); value.put("reason", "写操作需要审批"); value.put("actionHash", payload.get("actionHash"));
                        return value;
                    });
                }
                if ("tool.approval.decided".equals(event.type())) {
                    Map<String, Object> value = approvals.get(String.valueOf(payload.get("approvalId")));
                    if (value != null) {
                        value.put("status", payload.get("decision"));
                        value.put("reason", payload.get("reason"));
                    }
                }
            }
            approvals.values().forEach(value -> client.approval(String.valueOf(value.get("id")))
                    .ifPresent(current -> value.put("status", current.status().name().toLowerCase(java.util.Locale.ROOT))));
            Map<String, Object> approval = approvals.values().stream().reduce((first, second) -> second).orElse(null);
            if (content.length() > 0 || !tools.isEmpty() || !artifacts.isEmpty() || approval != null) {
                Map<String, Object> assistant = new java.util.LinkedHashMap<>();
                assistant.put("id", "assistant-" + run.runId()); assistant.put("role", "assistant");
                assistant.put("runId", run.runId()); assistant.put("status", run.status().name());
                assistant.put("sequence", run.sequence());
                Map<String, Object> runSettings = new java.util.LinkedHashMap<>();
                runSettings.put("model", run.request().model());
                runSettings.put("thinking", run.request().thinking());
                runSettings.put("authorizationMode", run.request().authorizationMode());
                runSettings.put("context", run.request().context());
                assistant.put("runSettings", redactor.redactMap(runSettings));
                assistant.put("content", content.toString()); assistant.put("createdAt", run.updatedAt().toString());
                assistant.put("tools", List.copyOf(tools.values())); assistant.put("approvals", List.copyOf(approvals.values()));
                assistant.put("approval", approval); assistant.put("artifacts", artifacts);
                result.add(assistant);
            }
        }
        result.sort(java.util.Comparator.comparing(item -> String.valueOf(item.get("createdAt"))));
        return result;
    }

    @GetMapping("/health")
    public Map<String, String> health() { return Map.of("status", "UP", "runtime", client.graph().name()); }

    private Map<String, Object> initializationPayload(SdkConfig.InitializationConfig initialization) {
        List<Map<String, Object>> context = initialization.getContext().stream().map(field -> {
            Map<String, Object> value = new java.util.LinkedHashMap<>();
            value.put("id", field.getId());
            value.put("label", field.getLabel());
            value.put("type", field.getType());
            value.put("payloadKey", field.getPayloadKey());
            value.put("storageKey", field.getStorageKey());
            if (field.getDefaultValue() != null) value.put("default", field.getDefaultValue());
            return value;
        }).toList();
        Map<String, Object> preferences = new java.util.LinkedHashMap<>();
        initialization.getPreferences().forEach((name, preference) -> {
            Map<String, Object> value = new java.util.LinkedHashMap<>();
            value.put("storageKey", preference.getStorageKey());
            if (preference.getDefaultValue() != null) value.put("default", preference.getDefaultValue());
            preferences.put(name, value);
        });
        return Map.of("precedence", initialization.getPrecedence(), "context", context,
                "preferences", preferences,
                "query", Map.of("context", initialization.getQuery().getContext(),
                        "preferences", initialization.getQuery().getPreferences()));
    }

    private Map<String, Object> defaultContext(SdkConfig.InitializationConfig initialization) {
        Map<String, Object> values = new java.util.LinkedHashMap<>();
        initialization.getContext().forEach(field -> {
            if (field.getDefaultValue() != null) writeContextPath(values, field.getPayloadKey(), field.getDefaultValue());
        });
        return values;
    }

    private Map<String, Object> defaultPreferences(SdkConfig.InitializationConfig initialization) {
        Map<String, Object> values = new java.util.LinkedHashMap<>();
        initialization.getPreferences().forEach((name, preference) -> {
            if (preference.getDefaultValue() != null) values.put(name, preference.getDefaultValue());
        });
        return values;
    }

    private String apiBase(HttpServletRequest request) {
        return requestBaseUrl(request)
                + properties.effectiveConfig().getApi().getBasePath().replaceAll("/+$", "") + "/v1";
    }

    private String chatUrl(HttpServletRequest request) {
        return requestBaseUrl(request)
                + properties.effectiveConfig().getApi().getWeb().getPath().replaceAll("/+$", "") + "/chat.html";
    }

    private String requestBaseUrl(HttpServletRequest request) {
        String publicBaseUrl = properties.effectiveConfig().getApi().getPublicBaseUrl();
        if (publicBaseUrl != null) return publicBaseUrl.replaceAll("/+$", "");
        String scheme = request.getScheme();
        String host = request.getServerName();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        return scheme + "://" + host + (defaultPort ? "" : ":" + port) + request.getContextPath();
    }

    private EmbedSessionService.Authentication authentication(HttpServletRequest request) {
        String authorization = request.getHeader("Authorization");
        if (authorization == null || authorization.length() <= 7
                || !authorization.regionMatches(true, 0, "Bearer ", 0, 7)
                || !authorization.substring(7).startsWith("saa_")) {
            return null;
        }
        EmbedSessionService.Authentication authentication = embedSessions.authenticate(authorization.substring(7));
        if (authentication == null) throw new SuperAgentException(ErrorCode.AUTH_FAILED, "Invalid access token");
        return authentication;
    }

    private Actor resolveActor(HttpServletRequest request, EmbedSessionService.Authentication authentication) {
        return authentication == null ? actorResolver.resolve(request) : authentication.actor();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> redactedRun(Run run) {
        Map<String, Object> value = new java.util.LinkedHashMap<>();
        value.put("runId", run.runId());
        value.put("parentRunId", run.parentRunId());
        value.put("agentId", run.agentId());
        value.put("status", run.status());
        Map<String, Object> request = mapper.convertValue(run.request(), Map.class);
        if (!featureEnabled("attachments")) request.remove("attachmentIds");
        value.put("request", request);
        value.put("configFingerprint", run.configFingerprint());
        value.put("sequence", run.sequence());
        value.put("createdAt", run.createdAt().toString());
        value.put("updatedAt", run.updatedAt().toString());
        if (run.error() != null) {
            Map<String, Object> error = new java.util.LinkedHashMap<>();
            error.put("code", run.error().getCode());
            error.put("message", run.error().getMessage());
            error.put("retryable", run.error().isRetryable());
            error.put("details", run.error().getDetails());
            value.put("error", error);
        } else {
            value.put("error", null);
        }
        return redactor.redactMap(value);
    }

    private AgentEvent redactedEvent(AgentEvent event) {
        Map<String, Object> payload = new java.util.LinkedHashMap<>(redactor.redactMap(event.payload()));
        if ("artifact.created".equals(event.type()) && featureEnabled("artifacts")
                && payload.get("artifactId") instanceof String artifactId) {
            payload.put("downloadUrl", artifactDownloads.issue(artifactId).url());
        }
        return new AgentEvent(event.schemaVersion(), event.eventId(), event.runId(), event.sequence(),
                event.type(), event.timestamp(), event.traceId(), payload, event.sessionId(), event.agentId(),
                event.parentRunId(), event.childRunId(), event.parentToolCallId(), event.payloadHash());
    }

    private boolean eventExposed(AgentEvent event) {
        if (event.type().startsWith("tool.")) {
            return featureEnabled("tools")
                    && (!event.type().startsWith("tool.approval.") || featureEnabled("approvals"));
        }
        return !"artifact.created".equals(event.type()) || featureEnabled("artifacts");
    }

    private boolean terminalTool(Map<String, Object> tool) {
        return List.of("succeeded", "failed", "cancelled", "timed_out", "outcome_unknown")
                .contains(tool.get("status"));
    }

    private ResponseEntity<byte[]> artifactContent(ArtifactRef artifact) {
        byte[] content = binaries().artifactContent(artifact.id());
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.parseMediaType(artifact.mimeType()));
        headers.setContentDisposition(org.springframework.http.ContentDisposition.attachment()
                .filename(artifact.name(), StandardCharsets.UTF_8).build());
        headers.setCacheControl("no-store, private");
        headers.setPragma("no-cache");
        headers.set("X-Content-Type-Options", "nosniff");
        headers.set("Content-Security-Policy", "default-src 'none'; sandbox");
        return ResponseEntity.ok().headers(headers).body(content);
    }

    private BinaryStore binaries() {
        BinaryStore store = client.binaries();
        if (store == null) throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Binary storage is not configured");
        return store;
    }

    private ArtifactRef requireArtifact(Actor actor, String artifactId,
                                        EmbedSessionService.Authentication embedded) {
        ArtifactRef artifact = binaries().artifact(artifactId).orElseThrow(() ->
                new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Artifact not found or expired: " + artifactId));
        Run run = requireRun(actor, artifact.runId());
        requireRunBinding(embedded, run);
        if (!artifact.tenantId().equals(run.request().actor().tenantId())
                || !artifact.sessionId().equals(run.sessionId())) {
            throw new SuperAgentException(ErrorCode.TOOL_NOT_FOUND, "Artifact not found");
        }
        return artifact;
    }

    private boolean sessionBindingMatches(EmbedSessionService.Authentication embedded, String sessionId) {
        return embedded == null || embedded.sessionId() == null || embedded.sessionId().equals(sessionId);
    }

    private void requireSessionBinding(EmbedSessionService.Authentication embedded, Session session) {
        if (!sessionBindingMatches(embedded, session.sessionId())) {
            throw new SuperAgentException(ErrorCode.SESSION_NOT_FOUND, "Session not found");
        }
    }

    private void requireRunBinding(EmbedSessionService.Authentication embedded, Run run) {
        if (embedded != null && embedded.sessionId() != null && !embedded.sessionId().equals(run.sessionId())) {
            throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found");
        }
    }

    private boolean featureEnabled(String feature) {
        return properties.effectiveConfig().getApi().getWeb().getFeatures().contains(feature);
    }

    private void requireFeature(String feature) {
        if (!featureEnabled(feature)) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY, "Web feature is disabled: " + feature);
        }
    }

    private void requireAnonymousCapability(Actor actor, String capability) {
        if (!HostIntegrationSupport.isAnonymous(actor)) return;
        SdkConfig.AnonymousConfig anonymous = properties.effectiveConfig().getIntegration().getServer().getAnonymous();
        boolean allowed = switch (capability) {
            case "sessions" -> anonymous.isAllowSessions();
            case "attachments" -> anonymous.isAllowAttachments();
            case "artifacts" -> anonymous.isAllowArtifacts();
            default -> false;
        };
        if (!allowed) {
            throw new SuperAgentException(ErrorCode.UNSUPPORTED_CAPABILITY,
                    "Anonymous access does not allow " + capability);
        }
    }

    private Map<String, Object> normalizeContext(Map<String, Object> context) {
        Map<String, Object> supplied = context == null ? Map.of() : context;
        Map<String, Object> normalized = mapper.convertValue(supplied,
                new com.fasterxml.jackson.core.type.TypeReference<java.util.LinkedHashMap<String, Object>>() { });
        for (SdkConfig.ContextField field : properties.effectiveConfig().getInitialization().getContext()) {
            String payloadKey = field.getPayloadKey() == null || field.getPayloadKey().isBlank()
                    ? field.getId() : field.getPayloadKey();
            Object selected = null;
            boolean found = false;
            if (supplied.containsKey(field.getId())) {
                selected = supplied.get(field.getId());
                found = true;
            }
            if (supplied.containsKey(payloadKey)) {
                Object payloadValue = supplied.get(payloadKey);
                if (found && !matchesContext(mapper.valueToTree(selected), mapper.valueToTree(payloadValue))) {
                    throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Conflicting embed context values");
                }
                selected = payloadValue;
                found = true;
            }
            Object nested = readContextPath(supplied, payloadKey);
            if (nested != null || containsContextPath(supplied, payloadKey)) {
                if (found && !matchesContext(mapper.valueToTree(selected), mapper.valueToTree(nested))) {
                    throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Conflicting embed context values");
                }
                selected = nested;
                found = true;
            }
            normalized.remove(field.getId());
            normalized.remove(payloadKey);
            if (found) writeContextPath(normalized, payloadKey, selected);
        }
        return java.util.Collections.unmodifiableMap(normalized);
    }

    private boolean containsContextPath(Map<String, Object> context, String path) {
        Object current = context;
        for (String segment : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map) || !map.containsKey(segment)) return false;
            current = map.get(segment);
        }
        return true;
    }

    private Object readContextPath(Map<String, Object> context, String path) {
        Object current = context;
        for (String segment : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map) || !map.containsKey(segment)) return null;
            current = map.get(segment);
        }
        return current;
    }

    @SuppressWarnings("unchecked")
    private void writeContextPath(Map<String, Object> context, String path, Object value) {
        String[] segments = path.split("\\.");
        Map<String, Object> current = context;
        for (int index = 0; index < segments.length - 1; index++) {
            Object existing = current.get(segments[index]);
            if (existing == null) {
                Map<String, Object> child = new java.util.LinkedHashMap<>();
                current.put(segments[index], child);
                current = child;
            } else if (existing instanceof Map<?, ?> map) {
                current = (Map<String, Object>) map;
            } else {
                throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED, "Conflicting embed context paths");
            }
        }
        current.put(segments[segments.length - 1], value);
    }

    private boolean matchesContext(JsonNode actual, JsonNode expected) {
        if (expected == null) return actual == null;
        if (expected.isObject()) {
            if (actual == null || !actual.isObject()) return false;
            java.util.Iterator<Map.Entry<String, JsonNode>> fields = expected.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                if (!matchesContext(actual.get(field.getKey()), field.getValue())) return false;
            }
            return true;
        }
        if (expected.isArray()) {
            if (actual == null || !actual.isArray() || actual.size() != expected.size()) return false;
            for (int index = 0; index < expected.size(); index++) {
                if (!matchesContext(actual.get(index), expected.get(index))) return false;
            }
            return true;
        }
        if (expected.isNumber() && actual != null && actual.isNumber()) {
            return actual.decimalValue().compareTo(expected.decimalValue()) == 0;
        }
        return actual != null && actual.equals(expected);
    }

    private Session requireSession(Actor actor, String sessionId) {
        Session session = client.getSession(sessionId).orElseThrow(() -> new SuperAgentException(ErrorCode.SESSION_NOT_FOUND, "Session not found"));
        if (!accessPolicy.canAccess(actor, session)) throw new SuperAgentException(ErrorCode.SESSION_NOT_FOUND, "Session not found");
        return session;
    }

    private Run requireRun(Actor actor, String runId) {
        Run run = client.getRun(runId).orElseThrow(() -> new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found"));
        if (!accessPolicy.canAccess(actor, run)) throw new SuperAgentException(ErrorCode.RUN_NOT_FOUND, "Run not found");
        return run;
    }

    private int authorizationRank(String mode) {
        return switch (mode == null ? "" : mode) {
            case "read-only" -> 0;
            case "controlled" -> 1;
            case "auto-approved" -> 2;
            default -> throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Unsupported authorization mode: " + mode);
        };
    }

    private SseEmitter stream(String runId, long after) {
        SseEmitter emitter = new SseEmitter(600_000L);
        java.util.concurrent.atomic.AtomicBoolean closed = new java.util.concurrent.atomic.AtomicBoolean();
        emitter.onTimeout(() -> closed.set(true));
        emitter.onError(error -> closed.set(true));
        streamExecutor.submit(() -> {
            long cursor = after;
            long lastHeartbeat = System.nanoTime();
            try {
                while (!closed.get()) {
                    List<AgentEvent> events = client.eventsAfter(runId, cursor);
                    int sent = 0;
                    for (AgentEvent event : events) {
                        if (closed.get() || sent >= 128) break;
                        cursor = event.sequence();
                        if (!eventExposed(event)) continue;
                        emitter.send(SseEmitter.event().id(String.valueOf(event.sequence())).name(event.type())
                                .data(redactedEvent(event), MediaType.APPLICATION_JSON));
                        sent += 1;
                        if (List.of("run.completed", "run.failed", "run.cancelled", "run.timed_out").contains(event.type())) {
                            if (!closed.get()) emitter.complete();
                            return;
                        }
                    }
                    if (sent >= 128) continue;
                    if (client.getRun(runId).map(run -> List.of(RunStatus.SUCCEEDED, RunStatus.FAILED,
                            RunStatus.CANCELLED, RunStatus.TIMED_OUT, RunStatus.OUTCOME_UNKNOWN).contains(run.status())).orElse(false)) {
                        if (!closed.get()) emitter.complete();
                        return;
                    }
                    if (System.nanoTime() - lastHeartbeat >= 15_000_000_000L) {
                        emitter.send(SseEmitter.event().comment("heartbeat"));
                        lastHeartbeat = System.nanoTime();
                    }
                    Thread.sleep(100);
                }
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                if (!closed.get()) emitter.completeWithError(error);
            } catch (Exception error) {
                if (!closed.get()) emitter.completeWithError(error);
            }
        });
        return emitter;
    }

    @PreDestroy
    public void close() { streamExecutor.shutdownNow(); }

    public record RunRequest(String entryAgent, String sessionId, String message, Map<String, Object> context,
                             String model, String thinking, String authorizationMode, String idempotencyKey,
                             List<String> attachmentIds, Map<String, Object> metadata) {
        public RunRequest {
            context = context == null ? Map.of() : Map.copyOf(context);
            model = model == null ? "default" : model;
            thinking = thinking == null ? "medium" : thinking;
            attachmentIds = attachmentIds == null ? List.of() : List.copyOf(attachmentIds);
            metadata = metadata == null ? Map.of() : Map.copyOf(metadata);
        }

        public RunRequest(String entryAgent, String sessionId, String message, Map<String, Object> context,
                          String model, String thinking, String authorizationMode, String idempotencyKey,
                          List<String> attachmentIds) {
            this(entryAgent, sessionId, message, context, model, thinking, authorizationMode, idempotencyKey,
                    attachmentIds, Map.of());
        }
    }

    public record DecisionRequest(String decision, String actionHash, String reason) { }

    public record EmbedSessionRequest(String entryAgent, Map<String, Object> context,
                                      String allowedOrigin, String sessionId) { }

    public record EmbedExchangeRequest(String token) { }
}
