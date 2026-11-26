package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.DefaultRuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.PermissionEffect;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.core.ToolCallContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DemoResourceAuthorizationTest {
    private final DemoResourceAccessPolicy policy = new DemoResourceAccessPolicy();

    @Test
    void projectWritesRequireProjectScopedAuthorization() {
        Actor denied = actor(Set.of(DefaultRuntimeAccessPolicy.AUTO_APPROVED_ROLE));
        Actor owner = actor(Set.of("demo:project:P100"));
        Actor wildcard = actor(Set.of("demo:project:*"));
        Actor admin = actor(Set.of(DefaultRuntimeAccessPolicy.ADMIN_ROLE));
        Actor approver = actor(Set.of(DefaultRuntimeAccessPolicy.RESOURCE_APPROVER_PREFIX + "project:P100"));

        assertThat(policy.resourceEffect(denied, "api-agent", "power:api-create",
                Map.of("project-id", "P100"), Map.of())).isEqualTo(PermissionEffect.DENY);
        assertThat(policy.resourceEffect(denied, "api-agent", "power:api-create",
                Map.of(), Map.of("project_id", "P200"))).isEqualTo(PermissionEffect.DENY);
        assertThat(policy.resourceEffect(owner, "api-agent", "power:api-create",
                Map.of("projectId", "P100"), Map.of())).isEqualTo(PermissionEffect.ALLOW);
        assertThat(policy.resourceEffect(wildcard, "ui-agent", "power:ui-create",
                Map.of("project-id", "P200"), Map.of())).isEqualTo(PermissionEffect.ALLOW);
        assertThat(policy.resourceEffect(admin, "api-agent", "power:case-list-create",
                Map.of("project-id", "P100"), Map.of())).isEqualTo(PermissionEffect.ALLOW);
        assertThat(policy.resourceEffect(approver, "api-agent", "power:api-create",
                Map.of("project-id", "P100"), Map.of())).isEqualTo(PermissionEffect.DENY);
        assertThat(policy.resourceEffect(admin, "api-agent", "power:api-create",
                Map.of(), Map.of())).isEqualTo(PermissionEffect.DENY);
        assertThat(policy.resourceEffect(owner, "api-agent", "read:project",
                Map.of("project-id", "P200"), Map.of())).isEqualTo(PermissionEffect.ALLOW);
    }

    @Test
    void staleAndMissingFencingTokensCannotMutateProjectData() {
        DemoPowerStore store = new DemoPowerStore();
        store.createApi("P100", "accepted", 7);

        assertThatThrownBy(() -> store.createApi("P100", "stale", 6))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        assertThatThrownBy(() -> store.createUi("P100", "missing", 0))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        assertThatThrownBy(() -> store.createFlow("P100", 1))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.RUN_STATE_CONFLICT);
        assertThat(store.flows()).isEmpty();
        assertThat(store.createUi("P100", "current", 8)).containsEntry("name", "current");
        assertThat(store.createFlow("P100", 8)).containsKey("id");
    }

    @Test
    void powerHandlersPassTheResourceFencingTokenToTheStore() {
        DemoPowerStore store = new DemoPowerStore();
        ApiCreatePowerHandler api = new ApiCreatePowerHandler(store);
        UiCreatePowerHandler ui = new UiCreatePowerHandler(store);

        assertThatThrownBy(() -> api.execute(context(0), Map.of("project-id", "P100", "name", "api")))
                .isInstanceOf(SuperAgentException.class);
        assertThatThrownBy(() -> ui.execute(context(0), Map.of("project-id", "P100", "name", "ui")))
                .isInstanceOf(SuperAgentException.class);
        assertThat(api.execute(context(3), Map.of("project-id", "P100", "name", "api")).ok()).isTrue();
        assertThat(ui.execute(context(4), Map.of("project-id", "P100", "name", "ui")).ok()).isTrue();
        assertThatThrownBy(() -> ui.execute(context(3), Map.of("project-id", "P100", "name", "stale")))
                .isInstanceOf(SuperAgentException.class);
        assertThatThrownBy(() -> new CaseListCreatePowerHandler(store, new ObjectMapper())
                .execute(context(2), Map.of("project-id", "P100")))
                .isInstanceOf(SuperAgentException.class);
    }

    private static Actor actor(Set<String> roles) {
        return new Actor("tenant-a", "alice", roles, "test");
    }

    private static ToolCallContext context(long fencingToken) {
        return new ToolCallContext("run-1", "session-1", "call-1", "power:api-create",
                "idempotency-1", actor(Set.of()), Map.of(), null, fencingToken);
    }
}
