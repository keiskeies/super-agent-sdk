package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import javax.sql.DataSource;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest(properties = {
        "super-agent.storage.type=jdbc",
        "super-agent.storage.initialize-schema=true",
        "spring.datasource.url=jdbc:h2:mem:super-agent-jdbc-test;DB_CLOSE_DELAY=-1",
        "spring.datasource.username=sa",
        "spring.datasource.password="
})
class SuperAgentJdbcIntegrationTest {
    @Autowired private SuperAgentClient client;
    @Autowired private SessionStore store;
    @Autowired private DataSource dataSource;
    @Autowired private ObjectMapper mapper;

    @Test
    void jdbcStorePersistsRunsAndEventsAcrossStoreInstances() throws Exception {
        assertThat(store).isInstanceOf(JdbcSessionStore.class);
        RunHandle handle = client.start(TaskRequest.builder()
                .message("为项目 P100 创建登录 API 和 UI 测试")
                .context(Map.of("project_id", "P100"))
                .authorizationMode("auto-approved")
                .actor(new Actor("jdbc-test", "tester", java.util.Set.of(
                        DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*",
                        DefaultRuntimeAccessPolicy.AUTO_APPROVED_ROLE,
                        "demo:project:P100"), "test"))
                .build());
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline && client.getRun(handle.runId()).orElseThrow().status() != RunStatus.SUCCEEDED) Thread.sleep(20);

        JdbcSessionStore reopened = new JdbcSessionStore(dataSource, mapper);
        assertThat(reopened.getRun(handle.runId()).orElseThrow().status()).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(reopened.eventsAfter(handle.runId(), 0).stream().map(AgentEvent::type))
                .contains("agent.delegation.completed", "tool.completed", "run.completed");
        assertThat(reopened.listRuns(handle.sessionId())).hasSize(3);
    }
}
