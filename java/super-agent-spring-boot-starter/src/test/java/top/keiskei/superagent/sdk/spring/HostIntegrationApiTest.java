package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.ConfigLoader;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.OutboundHttpClient;
import top.keiskei.superagent.sdk.core.OutboundNetworkPolicy;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.io.ByteArrayInputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Instant;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HostIntegrationApiTest {
    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withConfiguration(AutoConfigurations.of(SuperAgentAutoConfiguration.class))
            .withPropertyValues(
                    "super-agent.models.default.provider=mock",
                    "super-agent.models.default.source=none",
                    "super-agent.models.default.id=mock",
                    "super-agent.agents.supervisor.is-entry=true",
                    "super-agent.agents.supervisor.prompt.content=test",
                    "super-agent.api.web.allowed-origins[0]=https://app.example");

    @Test
    void anonymousBootstrapIsReadOnlyAndDisablesUnsafeCapabilities() {
        runner.withPropertyValues(
                        "super-agent.integration.enabled=true",
                        "super-agent.integration.server.auth.verify.type=none",
                        "super-agent.integration.server.anonymous.enabled=true",
                        "super-agent.integration.server.anonymous.allow-sessions=false",
                        "super-agent.integration.server.anonymous.allow-attachments=false",
                        "super-agent.integration.server.anonymous.allow-artifacts=false")
                .run(context -> {
                    SuperAgentController controller = context.getBean(SuperAgentController.class);
                    MockHttpServletRequest request = new MockHttpServletRequest();

                    Map<String, Object> bootstrap = controller.bootstrap(request);
                    assertThat(bootstrap.get("user")).asInstanceOf(org.assertj.core.api.InstanceOfAssertFactories.MAP)
                            .containsEntry("authenticated", false)
                            .containsEntry("tenantId", "public");
                    assertThat(bootstrap.get("features")).asList().doesNotContain("attachments", "artifacts");
                    Map<String, Object> capabilities = map(bootstrap.get("capabilities"));
                    assertThat(capabilities).containsEntry("sessions", false).containsEntry("history", false);
                    assertThat(bootstrap.get("sessions")).asList().isEmpty();
                    @SuppressWarnings("unchecked")
                    List<Map<String, Object>> modes = (List<Map<String, Object>>) bootstrap.get("authorizationModes");
                    assertThat(modes).extracting(item -> item.get("id")).containsExactly("read-only");

                    assertThatThrownBy(() -> controller.createSession(request, null))
                            .isInstanceOf(SuperAgentException.class)
                            .extracting(error -> ((SuperAgentException) error).getCode())
                            .isEqualTo(ErrorCode.UNSUPPORTED_CAPABILITY);
                    assertThat(controller.sessions(request)).isEmpty();
                    assertThatThrownBy(() -> controller.messages("missing", request))
                            .isInstanceOf(SuperAgentException.class)
                            .extracting(error -> ((SuperAgentException) error).getCode())
                            .isEqualTo(ErrorCode.UNSUPPORTED_CAPABILITY);
                    assertThatThrownBy(() -> controller.start(new SuperAgentController.RunRequest(
                                    "supervisor", null, "Hello", Map.of(), "default", "medium", "auto-approved",
                                    "anonymous-attachment", List.of("att-1"), Map.of()),
                            request, null))
                            .isInstanceOf(SuperAgentException.class)
                            .extracting(error -> ((SuperAgentException) error).getCode())
                            .isEqualTo(ErrorCode.UNSUPPORTED_CAPABILITY);
                });
    }

    @Test
    void clientConfigIsPublicButOriginRestrictedAndNeverLeaksServerConfig() {
        runner.withPropertyValues(
                        "super-agent.integration.enabled=true",
                        "super-agent.integration.client.auth.mode=token",
                        "super-agent.integration.client.auth.token.read=localStorage:access_token",
                        "super-agent.integration.client.auth.token.send.in=header",
                        "super-agent.integration.client.auth.token.send.name=ACCESS_TOKEN",
                        "super-agent.integration.server.client-config.allow-origins[0]=https://app.example")
                .run(context -> {
                    SuperAgentController controller = context.getBean(SuperAgentController.class);
                    MockHttpServletRequest allowed = new MockHttpServletRequest();
                    allowed.addHeader("Origin", "https://app.example");
                    ResponseEntity<Map<String, Object>> response = controller.clientConfig(allowed);
                    assertThat(response.getStatusCode().value()).isEqualTo(200);
                    assertThat(response.getHeaders().getCacheControl()).isEqualTo("no-store");
                    assertThat(response.getBody()).containsEntry("schemaVersion", "1");
                    assertThat(response.getBody()).containsEntry("apiBase", "http://localhost/api/super-agent/v1");
                    Map<String, Object> auth = map(map(response.getBody().get("auth")));
                    assertThat(auth).containsEntry("mode", "token");
                    assertThat(response.getBody()).doesNotContainKeys("server", "anonymous", "visitorSecret");

                    MockHttpServletRequest denied = new MockHttpServletRequest();
                    denied.addHeader("Origin", "https://evil.example");
                    assertThat(controller.clientConfig(denied).getStatusCode().value()).isEqualTo(403);
                });
    }

    @Test
    void sessionVerificationBuildsActorFromPrincipalAndConfiguredTenant() {
        runner.withPropertyValues(
                        "super-agent.integration.enabled=true",
                        "super-agent.integration.server.auth.verify.type=session",
                        "super-agent.integration.server.auth.session.tenant-id=tenant-s",
                        "super-agent.integration.server.auth.default-roles[0]=super-agent:agent:*")
                .run(context -> {
                    ActorResolver resolver = context.getBean(ActorResolver.class);
                    MockHttpServletRequest request = new MockHttpServletRequest();
                    request.setUserPrincipal(new TestPrincipal("alice", List.of("ROLE_USER", "ROLE_ADMIN")));
                    Actor actor = resolver.resolve(request);
                    assertThat(actor.tenantId()).isEqualTo("tenant-s");
                    assertThat(actor.userId()).isEqualTo("alice");
                    assertThat(actor.roles()).contains("ROLE_USER", "ROLE_ADMIN", "super-agent:agent:*");
                });
    }

    @Test
    void jwtVerifierValidatesSignatureIssuerAudienceAndExpiry() throws Exception {
        RSAKey key = new RSAKeyGenerator(2048).keyID("k1").generate();
        JWKSet jwks = new JWKSet(key.toPublicJWK());
        SdkConfig.VerifyConfig config = new SdkConfig.VerifyConfig();
        config.setType("jwt");
        config.setJwkSetUri("https://id.example/.well-known/jwks.json");
        config.setIssuer("https://id.example");
        config.setAudience("super-agent");
        config.setAlgorithms(new java.util.ArrayList<>(List.of("RS256")));
        SdkConfig.ClaimsMapping mapping = new SdkConfig.ClaimsMapping();
        JwtVerifier verifier = new JwtVerifier(config, mapping, List.of("super-agent:agent:*"), uri -> jwks);

        String valid = token(key, "u-1", "t-1", Instant.now().plusSeconds(60), "https://id.example", "super-agent");
        Actor actor = verifier.verify(valid);
        assertThat(actor.tenantId()).isEqualTo("t-1");
        assertThat(actor.userId()).isEqualTo("u-1");
        assertThat(actor.roles()).contains("super-agent:agent:*", "super-agent:admin");

        String expired = token(key, "u-1", "t-1", Instant.now().minusSeconds(60), "https://id.example", "super-agent");
        assertThatThrownBy(() -> verifier.verify(expired))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);

        String wrongIssuer = token(key, "u-1", "t-1", Instant.now().plusSeconds(60), "https://evil.example", "super-agent");
        assertThatThrownBy(() -> verifier.verify(wrongIssuer))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);

        String wrongAudience = token(key, "u-1", "t-1", Instant.now().plusSeconds(60), "https://id.example", "other");
        assertThatThrownBy(() -> verifier.verify(wrongAudience))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.AUTH_FAILED);
    }

    @Test
    void loadsIntegrationHeadersInMapAndListForms() {
        String mapYaml = """
                super-agent:
                  integration:
                    enabled: true
                    client:
                      headers:
                        X-Tenant-Id: localStorage:user_info#tenant_id
                        X-Trace-Id: global:__TRACE_ID__
                """;
        SdkConfig mapConfig = new ConfigLoader().load(new ByteArrayInputStream(
                mapYaml.getBytes(StandardCharsets.UTF_8)));
        HostIntegrationSupport.validate(mapConfig);
        List<SdkConfig.HeaderBinding> mapHeaders = HostIntegrationSupport.headerBindings(
                mapConfig.getIntegration().getClient(), new ObjectMapper());
        assertThat(mapHeaders).extracting(SdkConfig.HeaderBinding::getName)
                .containsExactly("X-Tenant-Id", "X-Trace-Id");
        assertThat(mapHeaders.get(0).getRead()).isEqualTo("localStorage:user_info#tenant_id");

        String listYaml = """
                super-agent:
                  integration:
                    enabled: true
                    client:
                      headers:
                        - name: X-Tenant-Id
                          read: localStorage:user_info#tenant_id
                          when: present
                """;
        SdkConfig listConfig = new ConfigLoader().load(new ByteArrayInputStream(
                listYaml.getBytes(StandardCharsets.UTF_8)));
        HostIntegrationSupport.validate(listConfig);
        assertThat(HostIntegrationSupport.headerBindings(listConfig.getIntegration().getClient(),
                new ObjectMapper())).extracting(SdkConfig.HeaderBinding::getName).containsExactly("X-Tenant-Id");
    }

    @Test
    void introspectionVerifierMapsActiveTokensAndCachesTheResult() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/introspect", exchange -> {
            byte[] body = "{\"active\":true,\"sub\":\"u-1\",\"tenant_id\":\"t-1\",\"roles\":[\"super-agent:admin\"]}"
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            SdkConfig.VerifyConfig config = new SdkConfig.VerifyConfig();
            config.setType("introspection");
            config.setIntrospectionUri("http://127.0.0.1:" + port + "/introspect");
            config.setIntrospectionCacheTtl("60s");
            SdkConfig.NetworkConfig network = new SdkConfig.NetworkConfig();
            network.setAllowHosts(List.of("127.0.0.1"));
            network.setAllowedPorts(List.of(port));
            network.setAllowHttp(true);
            network.setDenyPrivateNetworks(false);
            OutboundHttpClient http = new OutboundHttpClient(new OutboundNetworkPolicy(network), 2000);
            IntrospectionVerifier verifier = new IntrospectionVerifier(config, new SdkConfig.ClaimsMapping(),
                    List.of("super-agent:agent:*"), new ObjectMapper(), http, ref -> "unused");
            Actor actor = verifier.verify("opaque-token");
            assertThat(actor.tenantId()).isEqualTo("t-1");
            assertThat(actor.userId()).isEqualTo("u-1");
            assertThat(actor.roles()).contains("super-agent:agent:*", "super-agent:admin");
            server.stop(0);
            assertThat(verifier.verify("opaque-token")).isEqualTo(actor);
        } finally {
            server.stop(0);
        }
    }

    private static String token(RSAKey key, String subject, String tenant, Instant expiresAt, String issuer,
                                String audience) throws Exception {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .subject(subject)
                .claim("tenant_id", tenant)
                .claim("roles", List.of("super-agent:admin"))
                .issuer(issuer)
                .audience(audience)
                .issueTime(Date.from(Instant.now()))
                .expirationTime(Date.from(expiresAt))
                .build();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID(key.getKeyID()).build(), claims);
        jwt.sign(new RSASSASigner(key));
        return jwt.serialize();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return (Map<String, Object>) value;
    }

    private record TestPrincipal(String name, Collection<String> authorities) implements Principal {
        @Override
        public String getName() {
            return name;
        }

        public Collection<TestAuthority> getAuthorities() {
            return authorities.stream().map(TestAuthority::new).toList();
        }
    }

    private record TestAuthority(String authority) {
        public String getAuthority() {
            return authority;
        }
    }
}