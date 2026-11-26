package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Approval;
import top.keiskei.superagent.sdk.core.Run;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.Session;
import top.keiskei.superagent.sdk.core.TaskRequest;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultObjectAccessPolicyTest {
    private final DefaultObjectAccessPolicy policy = new DefaultObjectAccessPolicy();
    private final Actor owner = actor("tenant-a", "alice", Set.of());
    private final Session session = new Session("session-1", owner, Instant.now(), null);
    private final Run run = new Run("run-1", session.sessionId(), null, "supervisor", RunStatus.RUNNING,
            TaskRequest.builder().message("hello").actor(owner).build(), "sha256:config", 0,
            Instant.now(), Instant.now(), null);
    private final Approval approval = new Approval("approval-1", run.runId(), "call-1", "power:write",
            "sha256:action", Approval.ApprovalStatus.PENDING, Instant.now().plusSeconds(30), "required",
            owner, "supervisor", "project", "P100", null, null);

    @Test
    void allowsOnlyTheOwnerOrSameTenantAdministratorToAccessObjects() {
        Actor otherUser = actor("tenant-a", "bob", Set.of());
        Actor administrator = actor("tenant-a", "carol", Set.of(DefaultObjectAccessPolicy.ADMIN_ROLE));
        Actor crossTenantAdmin = actor("tenant-b", "carol", Set.of(DefaultObjectAccessPolicy.ADMIN_ROLE));
        Actor sharedService = new Actor("tenant-a", null, Set.of(), "test");

        assertThat(policy.canAccess(owner, session)).isTrue();
        assertThat(policy.canAccess(owner, run)).isTrue();
        assertThat(policy.canAccess(owner, approval, run)).isTrue();
        assertThat(policy.canAccess(otherUser, session)).isFalse();
        assertThat(policy.canAccess(otherUser, run)).isFalse();
        assertThat(policy.canAccess(administrator, run)).isTrue();
        assertThat(policy.canAccess(crossTenantAdmin, run)).isFalse();
        assertThat(policy.canAccess(sharedService, run)).isFalse();
    }

    @Test
    void separatesApprovalAndDiagnosticsPermissionsFromReadAccess() {
        Actor approver = actor("tenant-a", "dave", Set.of(DefaultObjectAccessPolicy.APPROVER_ROLE));
        Actor crossTenantApprover = actor("tenant-b", "dave", Set.of(DefaultObjectAccessPolicy.APPROVER_ROLE));
        Actor administrator = actor("tenant-a", "carol", Set.of(DefaultObjectAccessPolicy.ADMIN_ROLE));

        assertThat(policy.canAccess(approver, run)).isFalse();
        assertThat(policy.canAccess(approver, approval, run)).isTrue();
        assertThat(policy.canDecide(approver, approval, run)).isFalse();
        assertThat(policy.canDecide(crossTenantApprover, approval, run)).isFalse();
        Actor resourceApprover = actor("tenant-a", "eve", Set.of("super-agent:approver:power:write",
                "super-agent:resource-approver:project:P100"));
        assertThat(policy.canDecide(resourceApprover, approval, run)).isTrue();
        assertThat(policy.canDecide(actor("tenant-a", "eve", Set.of("super-agent:approver:power:write")), approval, run)).isFalse();
        assertThat(policy.canAccessDiagnostics(approver)).isFalse();
        assertThat(policy.canAccessDiagnostics(administrator)).isTrue();
        assertThat(policy.canAccessDiagnostics(actor("tenant-a", "carol", Set.of("admin")))).isFalse();
    }

    private static Actor actor(String tenantId, String userId, Set<String> roles) {
        return new Actor(tenantId, userId, roles, null);
    }
}
