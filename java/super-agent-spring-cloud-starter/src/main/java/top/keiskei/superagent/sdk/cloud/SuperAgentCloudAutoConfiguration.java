package top.keiskei.superagent.sdk.cloud;

import top.keiskei.superagent.sdk.core.ModelEndpointResolver;
import top.keiskei.superagent.sdk.spring.SuperAgentAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;
import org.springframework.context.annotation.Bean;

@AutoConfiguration(before = SuperAgentAutoConfiguration.class)
@ConditionalOnClass(LoadBalancerClient.class)
@ConditionalOnProperty(prefix = "super-agent.cloud.load-balancer", name = "enabled", havingValue = "true", matchIfMissing = true)
public class SuperAgentCloudAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(ModelEndpointResolver.class)
    public ModelEndpointResolver superAgentModelEndpointResolver(ObjectProvider<LoadBalancerClient> loadBalancers) {
        return new LoadBalancerModelEndpointResolver(loadBalancers);
    }
}
