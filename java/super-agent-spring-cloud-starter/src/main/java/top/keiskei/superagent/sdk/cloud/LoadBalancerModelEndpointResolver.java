package top.keiskei.superagent.sdk.cloud;

import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.ModelEndpointResolver;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Objects;
import java.util.function.Supplier;

public final class LoadBalancerModelEndpointResolver implements ModelEndpointResolver {
    private final Supplier<LoadBalancerClient> loadBalancers;

    public LoadBalancerModelEndpointResolver(LoadBalancerClient loadBalancer) {
        this(() -> Objects.requireNonNull(loadBalancer, "loadBalancer"));
    }

    public LoadBalancerModelEndpointResolver(ObjectProvider<LoadBalancerClient> loadBalancers) {
        this.loadBalancers = () -> Objects.requireNonNull(loadBalancers, "loadBalancers").getIfAvailable();
    }

    private LoadBalancerModelEndpointResolver(Supplier<LoadBalancerClient> loadBalancers) {
        this.loadBalancers = loadBalancers;
    }

    @Override
    public URI resolve(CompiledModel model) {
        URI configured = URI.create(Objects.requireNonNull(model.baseUrl(), "model.baseUrl"));
        if (!"lb".equalsIgnoreCase(configured.getScheme())) {
            return configured;
        }
        String serviceId = configured.getHost();
        if (serviceId == null || serviceId.isBlank()) {
            throw new SuperAgentException(ErrorCode.PROTOCOL_VALIDATION_FAILED,
                    "Load-balanced model baseUrl must include a service id");
        }
        LoadBalancerClient loadBalancer = loadBalancers.get();
        if (loadBalancer == null) {
            throw new SuperAgentException(ErrorCode.TRANSPORT_ERROR,
                    "Spring Cloud LoadBalancerClient is not available", true);
        }
        ServiceInstance instance = loadBalancer.choose(serviceId);
        if (instance == null) {
            throw new SuperAgentException(ErrorCode.TRANSPORT_ERROR,
                    "No model service instance available: " + serviceId, true);
        }
        try {
            URI resolved = loadBalancer.reconstructURI(instance, configured);
            String scheme = instance.getUri().getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                throw new SuperAgentException(ErrorCode.TRANSPORT_ERROR,
                        "Model service instance must use HTTP(S): " + serviceId, true);
            }
            if ("lb".equalsIgnoreCase(resolved.getScheme())) {
                try {
                    return new URI(scheme, resolved.getRawUserInfo(), resolved.getHost(), resolved.getPort(),
                            resolved.getRawPath(), resolved.getRawQuery(), resolved.getRawFragment());
                } catch (URISyntaxException error) {
                    throw new SuperAgentException(ErrorCode.TRANSPORT_ERROR,
                            "Unable to reconstruct model service URI: " + serviceId, true);
                }
            }
            return resolved;
        } catch (RuntimeException error) {
            throw new SuperAgentException(ErrorCode.TRANSPORT_ERROR,
                    "Unable to resolve model service instance: " + serviceId, true);
        }
    }
}
