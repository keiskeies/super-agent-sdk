package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.spring.DefaultObjectAccessPolicy;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = "super-agent.api.diagnostics-enabled=true")
@AutoConfigureMockMvc
class SuperAgentDiagnosticsTest {
    @Autowired private MockMvc mvc;

    @Test
    void diagnosticsRequireAdministratorPermissions() throws Exception {
        mvc.perform(get("/api/super-agent/v1/diagnostics")
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "alice"))
                .andExpect(status().isForbidden());
        mvc.perform(get("/api/super-agent/v1/diagnostics")
                        .header("X-Tenant-Id", "tenant-a").header("X-User-Id", "carol")
                        .header("X-Roles", DefaultObjectAccessPolicy.ADMIN_ROLE))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.configFingerprint").value(org.hamcrest.Matchers.startsWith("sha256:")))
                .andExpect(jsonPath("$.agents.supervisor.tools").isArray())
                .andExpect(jsonPath("$.models.default.provider").value("mock"))
                .andExpect(jsonPath("$.storage.healthy").value(true))
                .andExpect(jsonPath("$.warnings").isArray());
    }
}
