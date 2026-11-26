package top.keiskei.superagent.example;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.DefaultRuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import top.keiskei.superagent.sdk.spring.HeaderActorResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.Set;

@Component
public class DemoActorResolver extends HeaderActorResolver implements EnvironmentAware, InitializingBean {
    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public void afterPropertiesSet() {
        if (environment != null && environment.acceptsProfiles(org.springframework.core.env.Profiles.of("production"))) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID,
                    "DemoActorResolver is not allowed in production; configure a trusted ActorResolver");
        }
    }

    @Override
    public Actor resolve(HttpServletRequest request) {
        Actor actor = super.resolve(request);
        Set<String> roles = new HashSet<>(actor.roles());
        if (request.getHeader("X-Roles") == null) {
            roles.add(DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*");
            roles.add(DefaultRuntimeAccessPolicy.AUTO_APPROVED_ROLE);
            roles.add("demo:project:*");
            roles.add("super-agent:approver:*");
            roles.add("super-agent:resource-approver:*");
        }
        return new Actor(actor.tenantId(), actor.userId(), roles, actor.serviceId());
    }
}
