package top.keiskei.superagent.sdk.core;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

public class HttpPowerHandler implements PowerHandler {
    private final String id;
    private final SdkConfig.HandlerConfig config;
    private final SecretProvider secrets;
    private final OutboundHttpClient outbound;
    private final ObjectMapper mapper;

    public HttpPowerHandler(String id, SdkConfig.HandlerConfig config, SecretProvider secrets, ObjectMapper mapper) {
        this(id, config, secrets, mapper, new OutboundNetworkPolicy(new SdkConfig.NetworkConfig()));
    }

    public HttpPowerHandler(String id, SdkConfig.HandlerConfig config, SecretProvider secrets, ObjectMapper mapper,
                            OutboundNetworkPolicy networkPolicy) {
        this.id = id;
        this.config = config;
        this.secrets = secrets;
        this.mapper = mapper;
        this.outbound = new OutboundHttpClient(networkPolicy);
    }

    @Override
    public String name() { return id; }

    @Override
    public ToolResult execute(ToolCallContext context, Map<String, Object> input) {
        try {
            Map<String, Object> body = Map.of(
                    "actor", Map.of("tenantId", context.actor().tenantId(), "userId", context.actor().userId(), "roles", context.actor().roles()),
                    "runId", context.runId(), "toolCallId", context.toolCallId(),
                    "idempotencyKey", context.idempotencyKey(), "input", input);
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Content-Type", "application/json");
            if (config.getAuth() != null && config.getAuth().getCredential() != null) {
                headers.put("Authorization", "Bearer " + secrets.resolve(config.getAuth().getCredential()));
            }
            OutboundHttpClient.OutboundRequest request = new OutboundHttpClient.OutboundRequest(URI.create(config.getUrl()),
                    config.getMethod(), headers, mapper.writeValueAsBytes(body), Duration.ofSeconds(20));
            OutboundHttpClient.OutboundResponse response = outbound.send(request);
            Map<?, ?> result;
            try (var responseBody = response.body()) {
                result = mapper.readValue(responseBody.readAllBytes(), Map.class);
            }
            boolean ok = response.statusCode() >= 200 && response.statusCode() < 300 && Boolean.TRUE.equals(result.get("ok"));
            if (!ok) {
                Map<?, ?> error = result.get("error") instanceof Map<?, ?> map ? map : Map.of("message", "HTTP power failed");
                return ToolResult.failure(context.toolCallId(), new SuperAgentException(ErrorCode.TOOL_EXECUTION_FAILED,
                        String.valueOf(error.get("message")), false, Map.of("status", response.statusCode())));
            }
            return ToolResult.success(context.toolCallId(), result.get("data"),
                    String.valueOf(result.get("summary") == null ? "Power completed" : result.get("summary")));
        } catch (IOException error) {
            return ToolResult.failure(context.toolCallId(), new SuperAgentException(ErrorCode.TRANSPORT_ERROR,
                    "HTTP power transport failed", true));
        }
    }
}
