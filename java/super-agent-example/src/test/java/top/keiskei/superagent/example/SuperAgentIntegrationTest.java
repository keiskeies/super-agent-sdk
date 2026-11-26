package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.DefaultRuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.SuperAgentClient;
import top.keiskei.superagent.sdk.core.TaskRequest;
import top.keiskei.superagent.sdk.spring.SuperAgentProperties;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.List;
import java.util.Set;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class SuperAgentIntegrationTest {
    @Autowired private SuperAgentClient client;
    @Autowired private SuperAgentProperties properties;
    @Autowired private DemoPowerStore store;

    @Test
    void springBootStarterRunsFullAgentGraph() throws Exception {
        assertThat(properties.getModels().get("fast").getCapabilities()).containsKey("thinking-levels");
        assertThat(client.graph().models().get("fast").id()).isEqualTo("mock-fast");
        assertThat(client.graph().models().get("fast").capabilities().thinkingLevels()).containsExactly("off", "low");
        var handle = client.start(TaskRequest.builder()
                .message("为项目 P100 创建登录 API 和 UI 测试")
                .context(Map.of("project_id", "P100"))
                .authorizationMode("auto-approved")
                .actor(new Actor("test", "tester", Set.of(
                        DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*",
                        DefaultRuntimeAccessPolicy.AUTO_APPROVED_ROLE,
                        "demo:project:P100"), "test"))
                .build());

        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            var run = client.getRun(handle.runId()).orElseThrow();
            if (List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(run.status())) {
                assertThat(run.status()).as(run.error() == null ? "ok" : run.error().getMessage()).isEqualTo(RunStatus.SUCCEEDED);
                break;
            }
            Thread.sleep(25);
        }

        assertThat(client.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(client.runs(handle.sessionId())).hasSize(3);
        assertThat(store.flows()).containsKey("flow-P100-1");
        assertThat(client.eventsAfter(handle.runId(), 0).stream().map(event -> event.type()))
                .contains("agent.delegation.completed", "tool.completed", "run.completed");
    }
}
