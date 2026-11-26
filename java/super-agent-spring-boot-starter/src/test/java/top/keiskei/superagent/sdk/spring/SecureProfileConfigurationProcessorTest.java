package top.keiskei.superagent.sdk.spring;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecureProfileConfigurationProcessorTest {
    @Test
    void activeProfilesCannotRelaxBaseSecurity() {
        StandardEnvironment environment = environment();
        Map<String, Object> base = properties(
                "super-agent.security.permissions.default", "allow",
                "super-agent.security.network.allow-hosts[0]", "api.example.test",
                "super-agent.security.network.allow-hosts[1]", "other.example.test",
                "super-agent.security.network.deny-private-networks", "false",
                "super-agent.security.network.allow-http", "true",
                "super-agent.security.network.redirects", "follow",
                "super-agent.runtime.max-steps", "20");
        Map<String, Object> profile = properties(
                "super-agent.security.permissions.default", "deny",
                "super-agent.security.network.allow-hosts[0]", "api.example.test",
                "super-agent.security.network.deny-private-networks", "true",
                "super-agent.security.network.allow-http", "false",
                "super-agent.security.network.redirects", "same-origin",
                "super-agent.runtime.max-steps", "10");
        environment.getPropertySources().addLast(new MapPropertySource("base", base));
        environment.getPropertySources().addFirst(new MapPropertySource(
                "Config resource 'class path resource [application-prod.yml]' via location 'optional:classpath:/'", profile));

        process(environment);

        assertThat(environment.getProperty("super-agent.security.permissions.default")).isEqualTo("deny");
        assertThat(environment.getProperty("super-agent.security.network.allow-hosts[0]"))
                .isEqualTo("api.example.test");
        assertThat(environment.getProperty("super-agent.security.network.allow-hosts[1]")).isNull();
        assertThat(environment.getProperty("super-agent.security.network.deny-private-networks", Boolean.class)).isTrue();
        assertThat(environment.getProperty("super-agent.security.network.allow-http", Boolean.class)).isFalse();
        assertThat(environment.getProperty("super-agent.security.network.redirects")).isEqualTo("same-origin");
        assertThat(environment.getProperty("super-agent.runtime.max-steps", Integer.class)).isEqualTo(10);
    }

    @Test
    void rejectsExpansionAndUnknownFieldsInActiveProfiles() {
        StandardEnvironment expanded = environment();
        expanded.getPropertySources().addLast(new MapPropertySource("base", properties(
                "super-agent.security.network.allow-hosts[0]", "api.example.test")));
        expanded.getPropertySources().addFirst(new MapPropertySource(
                "Config resource 'class path resource [application-prod.yml]'", properties(
                        "super-agent.security.network.allow-hosts[0]", "api.example.test",
                        "super-agent.security.network.allow-hosts[1]", "other.example.test")));
        assertThatThrownBy(() -> process(expanded)).hasMessageContaining("cannot be expanded");
    }

    @Test
    void ignoresInactiveProfileAndRetainsUnknownFieldValidation() {
        StandardEnvironment environment = environment();
        environment.getPropertySources().addLast(new MapPropertySource("base", properties(
                "super-agent.runtime.max-steps", "8")));
        environment.getPropertySources().addFirst(new MapPropertySource(
                "Config resource 'class path resource [application-dev.yml]'", properties(
                        "super-agent.runtime.max-stepps", "1")));
        process(environment);
        assertThat(environment.getProperty("super-agent.runtime.max-steps", Integer.class)).isEqualTo(8);

        environment.getPropertySources().addFirst(new MapPropertySource("host", properties(
                "super-agent.runtime.max-stepps", "1")));
        assertThatThrownBy(() -> process(environment)).hasMessageContaining("max-stepps");
    }

    @Test
    void profileSpecificResourceCannotCreateMissingStricterDefaults() {
        StandardEnvironment environment = environment();
        environment.getPropertySources().addLast(new MapPropertySource("base", properties(
                "super-agent.security.approval.timeout", "60s",
                "super-agent.runtime.timeout", "180s",
                "super-agent.agents.supervisor.limits.timeout", "120s")));
        environment.getPropertySources().addFirst(new MapPropertySource(
                "Config resource 'file [C:/tmp/application-prod.yml]' via location 'optional:file:/C:/tmp/'", properties(
                        "super-agent.security.approval.timeout", "10m",
                        "super-agent.runtime.timeout", "10m",
                        "super-agent.agents.supervisor.limits.timeout", "10m")));

        process(environment);
        SuperAgentProperties properties = new Binder(ConfigurationPropertySources.from(environment.getPropertySources()))
                .bind("super-agent", Bindable.of(SuperAgentProperties.class))
                .orElseGet(SuperAgentProperties::new);

        assertThat(properties.effectiveConfig().getSecurity().getApproval().getTimeout()).isEqualTo("60s");
        assertThat(properties.effectiveConfig().getRuntime().getTimeout()).isEqualTo("180s");
        assertThat(properties.effectiveConfig().getAgents().get("supervisor").getLimits().getTimeout()).isEqualTo("120s");
    }

    @Test
    void profileSpecificResourceCanTightenOnlyItsOwnConfiguredLimits() {
        StandardEnvironment environment = environment();
        environment.getPropertySources().addLast(new MapPropertySource("base", properties(
                "super-agent.security.approval.timeout", "90s",
                "super-agent.runtime.timeout", "240s")));
        environment.getPropertySources().addFirst(new MapPropertySource(
                "Config resource 'file [C:/tmp/application-prod.yml]' via location 'optional:file:/C:/tmp/'", properties(
                        "super-agent.security.approval.timeout", "60s",
                        "super-agent.runtime.timeout", "180s")));

        process(environment);
        SuperAgentProperties properties = new Binder(ConfigurationPropertySources.from(environment.getPropertySources()))
                .bind("super-agent", Bindable.of(SuperAgentProperties.class))
                .orElseGet(SuperAgentProperties::new);

        assertThat(properties.effectiveConfig().getSecurity().getApproval().getTimeout()).isEqualTo("60s");
        assertThat(properties.effectiveConfig().getRuntime().getTimeout()).isEqualTo("180s");
    }

    @Test
    void commandLineTimeoutsCannotRelaxConfigurationSources() {
        StandardEnvironment environment = environment();
        environment.getPropertySources().addLast(new MapPropertySource("application", properties(
                "super-agent.security.approval.timeout", "60s",
                "super-agent.runtime.timeout", "180s")));
        environment.getPropertySources().addFirst(new MapPropertySource("commandLineArgs", properties(
                "super-agent.security.approval.timeout", "10m",
                "super-agent.runtime.timeout", "10m")));

        process(environment);
        SuperAgentProperties properties = new Binder(ConfigurationPropertySources.from(environment.getPropertySources()))
                .bind("super-agent", Bindable.of(SuperAgentProperties.class))
                .orElseGet(SuperAgentProperties::new);

        assertThat(properties.effectiveConfig().getSecurity().getApproval().getTimeout()).isEqualTo("60s");
        assertThat(properties.effectiveConfig().getRuntime().getTimeout()).isEqualTo("180s");
    }

    @Test
    void commandLineTimeoutsCanTightenConfigurationSources() {
        StandardEnvironment environment = environment();
        environment.getPropertySources().addLast(new MapPropertySource("application", properties(
                "super-agent.security.approval.timeout", "60s",
                "super-agent.runtime.timeout", "180s")));
        environment.getPropertySources().addFirst(new MapPropertySource("commandLineArgs", properties(
                "super-agent.security.approval.timeout", "30s",
                "super-agent.runtime.timeout", "90s")));

        process(environment);
        SuperAgentProperties properties = new Binder(ConfigurationPropertySources.from(environment.getPropertySources()))
                .bind("super-agent", Bindable.of(SuperAgentProperties.class))
                .orElseGet(SuperAgentProperties::new);

        assertThat(properties.effectiveConfig().getSecurity().getApproval().getTimeout()).isEqualTo("30s");
        assertThat(properties.effectiveConfig().getRuntime().getTimeout()).isEqualTo("90s");
    }

    private StandardEnvironment environment() {
        StandardEnvironment environment = new StandardEnvironment();
        environment.setActiveProfiles("prod");
        return environment;
    }

    private void process(StandardEnvironment environment) {
        SecureProfileConfigurationProcessor processor = new SecureProfileConfigurationProcessor();
        processor.setEnvironment(environment);
        processor.postProcessBeanFactory(null);
    }

    private Map<String, Object> properties(Object... entries) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int index = 0; index < entries.length; index += 2) result.put(String.valueOf(entries[index]), entries[index + 1]);
        return result;
    }
}
