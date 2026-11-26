package top.keiskei.superagent.cloudexample;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.CompiledModel;
import top.keiskei.superagent.sdk.core.DefaultRuntimeAccessPolicy;
import top.keiskei.superagent.sdk.core.ModelEndpointResolver;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SecretProvider;
import top.keiskei.superagent.sdk.core.RunStatus;
import top.keiskei.superagent.sdk.core.SuperAgentClient;
import top.keiskei.superagent.sdk.core.TaskRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.client.ServiceInstance;
import org.springframework.cloud.client.discovery.DiscoveryClient;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@Import(SuperAgentCloudExampleIntegrationTest.TestSecrets.class)
class SuperAgentCloudExampleIntegrationTest {
    private static final AtomicInteger modelRequests = new AtomicInteger();
    private static HttpServer modelServer;
    private static String previousModelPort;

    @Autowired private SuperAgentClient client;
    @Autowired private ApplicationContext context;
    @Autowired private DiscoveryClient discoveryClient;

    @DynamicPropertySource
    static void modelService(DynamicPropertyRegistry registry) throws IOException {
        modelServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        modelServer.createContext("/v1/chat/completions", exchange -> {
            try {
                exchange.getRequestBody().readAllBytes();
                modelRequests.incrementAndGet();
                byte[] response = """
                        data: {"choices":[{"delta":{"content":"Hello from Spring Cloud"}}]}

                        data: [DONE]

                        """.getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            } finally {
                exchange.close();
            }
        });
        modelServer.start();
        previousModelPort = System.getProperty("MODEL_PORT");
        System.setProperty("MODEL_PORT", Integer.toString(modelServer.getAddress().getPort()));
        registry.add("spring.cloud.discovery.client.simple.instances.model-service[0].uri",
                () -> "http://127.0.0.1:" + modelServer.getAddress().getPort());
        registry.add("super-agent.security.network.allow-hosts[0]", () -> "127.0.0.1");
        registry.add("super-agent.security.network.allow-http", () -> true);
        registry.add("super-agent.security.network.deny-private-networks", () -> false);
    }

    @AfterAll
    static void stopModelServer() {
        if (modelServer != null) {
            modelServer.stop(0);
        }
        if (previousModelPort == null) System.clearProperty("MODEL_PORT");
        else System.setProperty("MODEL_PORT", previousModelPort);
    }

    @Test
    void resolvesLoadBalancedModelAndCompletesRun() throws Exception {
        assertThat(context.getBeanNamesForType(ModelEndpointResolver.class)).hasSize(1);
        assertThat(context.getBean(ModelEndpointResolver.class).resolve(client.graph().models().get("default")))
                .hasScheme("http").hasHost("127.0.0.1");
        assertThat(client.graph().models().get("default").baseUrl()).isEqualTo("lb://model-service/v1");
        List<ServiceInstance> instances = discoveryClient.getInstances("model-service");
        assertThat(instances).hasSize(1);

        var handle = client.start(TaskRequest.builder()
                .message("hello")
                .actor(new Actor("cloud-user", "Cloud User",
                        Set.of(DefaultRuntimeAccessPolicy.AGENT_ROLE_PREFIX + "*"), "tenant-1"))
                .build());

        long deadline = System.currentTimeMillis() + 5_000;
        RunStatus status = null;
        while (System.currentTimeMillis() < deadline) {
            var run = client.getRun(handle.runId()).orElseThrow();
            status = run.status();
            if (List.of(RunStatus.SUCCEEDED, RunStatus.FAILED, RunStatus.CANCELLED, RunStatus.TIMED_OUT).contains(status)) {
                assertThat(status).as(run.error() == null ? "ok" : run.error().getMessage()).isEqualTo(RunStatus.SUCCEEDED);
                assertThat(client.eventsAfter(handle.runId(), 0)).anyMatch(event ->
                        "run.completed".equals(event.type())
                                && "Hello from Spring Cloud".equals(event.payload().get("content")));
                break;
            }
            Thread.sleep(25);
        }
        assertThat(status).isEqualTo(RunStatus.SUCCEEDED);
        assertThat(modelRequests).hasValue(1);

        CompiledModel model = client.graph().models().get("default");
        assertThat(model.provider()).isEqualTo("openai-compatible");
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestSecrets {
        @Bean
        SecretProvider secretProvider() {
            return (SdkConfig.SecretRef ref) -> "test-key";
        }
    }
}
