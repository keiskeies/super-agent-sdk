package top.keiskei.superagent.sdk.cloud;

import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.ModelCapabilities;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import org.junit.jupiter.api.Test;
import org.springframework.cloud.client.DefaultServiceInstance;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.loadbalancer.LoadBalancerClient;

import java.net.URI;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class LoadBalancerModelEndpointResolverTest {
    private final LoadBalancerClient loadBalancer = mock(LoadBalancerClient.class);
    private final LoadBalancerModelEndpointResolver resolver = new LoadBalancerModelEndpointResolver(loadBalancer);

    @Test
    void leavesStaticHttpEndpointsUnchanged() {
        CompiledModel model = model("https://models.example.com/v1");

        assertThat(resolver.resolve(model)).isEqualTo(URI.create("https://models.example.com/v1"));
        verifyNoInteractions(loadBalancer);
    }

    @Test
    void resolvesLoadBalancedServiceForEveryRequest() {
        CompiledModel model = model("lb://model-service/v1");
        ServiceInstance first = instance("model-1", "10.0.0.11", 8081);
        ServiceInstance second = instance("model-2", "10.0.0.12", 8082);
        when(loadBalancer.choose("model-service")).thenReturn(first, second);
        when(loadBalancer.reconstructURI(first, URI.create("lb://model-service/v1")))
                .thenReturn(URI.create("http://10.0.0.11:8081/v1"));
        when(loadBalancer.reconstructURI(second, URI.create("lb://model-service/v1")))
                .thenReturn(URI.create("lb://10.0.0.12:8082/v1"));

        assertThat(resolver.resolve(model)).isEqualTo(URI.create("http://10.0.0.11:8081/v1"));
        assertThat(resolver.resolve(model)).isEqualTo(URI.create("http://10.0.0.12:8082/v1"));
        verify(loadBalancer, org.mockito.Mockito.times(2)).choose("model-service");
    }

    @Test
    void failsClearlyWhenNoServiceInstanceIsAvailable() {
        CompiledModel model = model("lb://model-service/v1");
        when(loadBalancer.choose("model-service")).thenReturn(null);

        SuperAgentException error = catchThrowableOfType(() -> resolver.resolve(model), SuperAgentException.class);

        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.TRANSPORT_ERROR);
        assertThat(error.isRetryable()).isTrue();
    }

    @Test
    void rejectsLoadBalancedUrlWithoutServiceId() {
        SuperAgentException error = catchThrowableOfType(
                () -> resolver.resolve(model("lb:///v1")), SuperAgentException.class);

        assertThat(error).isNotNull();
        assertThat(error.getCode()).isEqualTo(ErrorCode.PROTOCOL_VALIDATION_FAILED);
        verifyNoInteractions(loadBalancer);
    }

    private static CompiledModel model(String baseUrl) {
        return new CompiledModel("default", "openai-compatible", "remote", "model-id", baseUrl,
                null, null, Map.of(), ModelCapabilities.defaults());
    }

    private static ServiceInstance instance(String id, String host, int port) {
        return new DefaultServiceInstance(id, "model-service", host, port, false);
    }
}
