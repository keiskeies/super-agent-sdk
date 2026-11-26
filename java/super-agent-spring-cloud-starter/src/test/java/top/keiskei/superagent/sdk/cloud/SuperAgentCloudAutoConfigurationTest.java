package top.keiskei.superagent.sdk.cloud;

import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.ModelCapabilities;
import top.keiskei.superagent.sdk.core.ModelEndpointResolver;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

class SuperAgentCloudAutoConfigurationTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SuperAgentCloudAutoConfiguration.class));

    @Test
    void registersResolverWhenLoadBalancerClientIsAvailable() {
        runner.withBean(LoadBalancerClient.class, () -> mock(LoadBalancerClient.class))
                .run(context -> assertThat(context).hasSingleBean(ModelEndpointResolver.class));
    }

    @Test
    void keepsStaticEndpointsUsableWithoutLoadBalancerClient() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(ModelEndpointResolver.class);
            CompiledModel model = new CompiledModel("default", "openai-compatible", "remote", "model",
                    "https://model.example/v1", null, null, java.util.Map.of(), ModelCapabilities.defaults());
            assertThat(context.getBean(ModelEndpointResolver.class).resolve(model))
                    .isEqualTo(java.net.URI.create("https://model.example/v1"));
            CompiledModel balanced = new CompiledModel("default", "openai-compatible", "remote", "model",
                    "lb://model-service/v1", null, null, java.util.Map.of(), ModelCapabilities.defaults());
            assertThatThrownBy(() -> context.getBean(ModelEndpointResolver.class).resolve(balanced))
                    .isInstanceOf(SuperAgentException.class).hasMessageContaining("LoadBalancerClient");
        });
    }

    @Test
    void canBeDisabledWithoutAffectingCoreStarter() {
        runner.withBean(LoadBalancerClient.class, () -> mock(LoadBalancerClient.class))
                .withPropertyValues("super-agent.cloud.load-balancer.enabled=false")
                .run(context -> assertThat(context).doesNotHaveBean(ModelEndpointResolver.class));
    }
}
