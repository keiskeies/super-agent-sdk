package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.DefaultRuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.RunHandle;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.SuperAgentClient;
import top.keiskei.superagent.sdk.core.TaskRequest;
import top.keiskei.superagent.sdk.spring.DefaultObjectAccessPolicy;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest
@AutoConfigureMockMvc
class SuperAgentApiTest {
    @Autowired private MockMvc mvc;
    @Autowired private ObjectMapper mapper;
    @Autowired private SuperAgentClient client;

    @Test
    void bootstrapSessionAndRunApisWork() throws Exception {
        mvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
        mvc.perform(get("/api/super-agent/v1/bootstrap"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.agentCount").value(3))
                .andExpect(jsonPath("$.models.length()").value(3));

        String sessionResponse = mvc.perform(post("/api/super-agent/v1/sessions")
                        .header("X-Super-Agent-Request", "1"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        String sessionId = mapper.readTree(sessionResponse).get("id").asText();

        mvc.perform(get("/api/super-agent/v1/sessions/{id}/messages", sessionId))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON));

        String runResponse = mvc.perform(post("/api/super-agent/v1/runs")
                        .header("X-Roles", DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*," + DefaultRuntimeAccessPolicy.AUTO_APPROVED_ROLE + ",demo:project:P100")
                        .header("X-Super-Agent-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"message":"创建登录 API 和 UI 测试","context":{"project_id":"P100"},"authorizationMode":"auto-approved","attachmentIds":[]}
                                """))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.status").value("QUEUED"))
                .andReturn().getResponse().getContentAsString();
        String runId = mapper.readTree(runResponse).get("runId").asText();

        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && client.getRun(runId).orElseThrow().status() != RunStatus.SUCCEEDED) Thread.sleep(20);
        mvc.perform(get("/api/super-agent/v1/runs/{id}", runId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCEEDED"));
        mvc.perform(get("/api/super-agent/v1/runs/{id}/events", runId).accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$[?(@.type == 'run.completed')]").exists());
        mvc.perform(get("/api/super-agent/v1/diagnostics"))
                .andExpect(status().isNotFound());
    }

    @Test
    void objectAccessIsLimitedToTheOwnerOrSameTenantAdministrator() throws Exception {
        Actor alice = new Actor("tenant-a", "alice", Set.of(
                DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*",
                DefaultRuntimeAccessPolicy.AUTO_APPROVED_ROLE,
                "demo:project:P100"), "test");
        String sessionId = client.createSession(alice, "alice-session").sessionId();
        RunHandle handle = client.start(TaskRequest.builder().sessionId(sessionId).entryAgent("api-agent")
                .message("创建 API 测试").context(Map.of("project_id", "P100"))
                .authorizationMode("auto-approved").actor(alice).build());
        awaitStatus(handle.runId(), RunStatus.SUCCEEDED);

        mvc.perform(get("/api/super-agent/v1/runs/{id}", handle.runId())
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/super-agent/v1/runs/{id}/events", handle.runId())
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/super-agent/v1/runs/{id}/cancel", handle.runId())
                        .header("X-Super-Agent-Request", "1")
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob"))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/super-agent/v1/sessions/{id}/messages", sessionId)
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/super-agent/v1/runs")
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob")
                        .header("X-Super-Agent-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(Map.of("sessionId", sessionId, "message", "resume"))))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/super-agent/v1/sessions")
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob"))
                .andExpect(status().isOk()).andExpect(jsonPath("$").isEmpty());
        mvc.perform(get("/api/super-agent/v1/runs/{id}", handle.runId())
                        .header("X-Tenant-Id", "tenant-b").header("X-User-Id", "alice")
                        .header("X-Roles", DefaultObjectAccessPolicy.ADMIN_ROLE))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/super-agent/v1/runs/{id}", handle.runId())
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "carol")
                        .header("X-Roles", DefaultObjectAccessPolicy.ADMIN_ROLE))
                .andExpect(status().isOk());
    }

    @Test
    void approvalDecisionsRequireObjectAccessAndAllowSameTenantApprovers() throws Exception {
        Actor alice = new Actor("tenant-a", "alice", Set.of(
                DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*",
                DefaultRuntimeAccessPolicy.AUTO_APPROVED_ROLE,
                "demo:project:P100"), "test");
        RunHandle automatic = client.start(TaskRequest.builder().entryAgent("api-agent")
                .message("创建 API 测试").context(Map.of("project_id", "P100"))
                .authorizationMode("auto-approved").actor(alice).build());
        awaitStatus(automatic.runId(), RunStatus.SUCCEEDED);
        RunHandle handle = client.start(TaskRequest.builder().entryAgent("api-agent")
                .message("创建 API 测试").context(Map.of("project_id", "P100"))
                .authorizationMode("controlled").actor(alice).build());
        top.keiskei.superagent.sdk.core.AgentEvent requested = null;
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            requested = client.eventsAfter(handle.runId(), 0).stream()
                    .filter(event -> "tool.approval.requested".equals(event.type())).findFirst().orElse(null);
            if (requested != null) break;
            Thread.sleep(20);
        }
        assertThat(requested).isNotNull();
        String approvalId = String.valueOf(requested.payload().get("approvalId"));
        String actionHash = String.valueOf(requested.payload().get("actionHash"));

        mvc.perform(get("/api/super-agent/v1/approvals/{id}", approvalId)
                        .header("X-Roles", DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*")
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob"))
                .andExpect(status().isNotFound());
        mvc.perform(post("/api/super-agent/v1/approvals/{id}/decision", approvalId)
                        .header("X-Roles", DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*")
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "bob")
                        .header("X-Super-Agent-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(Map.of("decision", "approve", "actionHash", actionHash))))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/super-agent/v1/approvals/{id}", approvalId)
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "dave")
                        .header("X-Roles", DefaultObjectAccessPolicy.APPROVER_ROLE + ","
                                + DefaultRuntimeAccessPolicy.RESOURCE_APPROVER_PREFIX + "project:P100"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/super-agent/v1/approvals/{id}/decision", approvalId)
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "dave")
                        .header("X-Roles", DefaultObjectAccessPolicy.APPROVER_ROLE + ","
                                + DefaultRuntimeAccessPolicy.RESOURCE_APPROVER_PREFIX + "project:P100")
                        .header("X-Super-Agent-Request", "1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(mapper.writeValueAsBytes(Map.of("decision", "approve", "actionHash", actionHash))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("APPROVED"));
        awaitStatus(handle.runId(), RunStatus.SUCCEEDED);
    }

    @Test
    void cancelledRunHistoryUsesAuthoritativeApprovalStatus() throws Exception {
        Actor alice = new Actor("tenant-a", "alice", Set.of(
                DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*",
                "demo:project:P100"), "test");
        String sessionId = client.createSession(alice, "cancelled-history-session").sessionId();
        RunHandle handle = client.start(TaskRequest.builder().sessionId(sessionId).entryAgent("api-agent")
                .message("创建 API 测试").context(Map.of("project_id", "P100"))
                .authorizationMode("controlled").actor(alice).build());
        top.keiskei.superagent.sdk.core.AgentEvent requested = null;
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            requested = client.eventsAfter(handle.runId(), 0).stream()
                    .filter(event -> "tool.approval.requested".equals(event.type())).findFirst().orElse(null);
            if (requested != null) break;
            Thread.sleep(20);
        }
        assertThat(requested).isNotNull();
        client.cancel(handle.runId());
        awaitStatus(handle.runId(), RunStatus.CANCELLED);

        String response = mvc.perform(get("/api/super-agent/v1/sessions/{id}/messages", sessionId)
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "alice"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        JsonNode assistant = null;
        for (JsonNode message : mapper.readTree(response)) {
            if ("assistant".equals(message.path("role").asText())) {
                assistant = message;
                break;
            }
        }
        assertThat(assistant).isNotNull();
        assertThat(assistant.path("runId").asText()).isEqualTo(handle.runId());
        assertThat(assistant.path("status").asText()).isEqualTo("CANCELLED");
        assertThat(assistant.path("approvals").get(0).path("status").asText()).isEqualTo("expired");
    }

    private void awaitStatus(String runId, RunStatus expected) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && client.getRun(runId).orElseThrow().status() != expected) {
            Thread.sleep(20);
        }
        assertThat(client.getRun(runId).orElseThrow().status()).isEqualTo(expected);
    }
}
