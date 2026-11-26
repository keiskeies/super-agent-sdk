package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OutboundNetworkPolicyTest {
    @Test
    void defaultsDenyEveryOutboundHostAndPlainHttp() {
        OutboundNetworkPolicy policy = new OutboundNetworkPolicy(new SdkConfig.NetworkConfig());

        assertThatThrownBy(() -> policy.authorize(URI.create("https://example.com")))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.NETWORK_POLICY_DENIED);
        assertThatThrownBy(() -> policy.authorize(URI.create("http://127.0.0.1")))
                .isInstanceOf(SuperAgentException.class)
                .hasMessageContaining("HTTP is disabled");
    }

    @Test
    void validatesHostPortSchemeCredentialsAndFragments() {
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setAllowHosts(List.of("127.0.0.1"));
        config.setAllowedPorts(List.of(8443));
        config.setDenyPrivateNetworks(false);
        OutboundNetworkPolicy policy = new OutboundNetworkPolicy(config);

        assertThat(policy.resolve(URI.create("https://127.0.0.1:8443/api")).getPort()).isEqualTo(8443);
        assertThatThrownBy(() -> policy.resolve(URI.create("https://127.0.0.1:9443/api")))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("port");
        assertThatThrownBy(() -> policy.resolve(URI.create("http://127.0.0.1:8443/api")))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("HTTPS");
        assertThatThrownBy(() -> policy.resolve(URI.create("https://user@127.0.0.1:8443/api")))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("credentials");
        assertThatThrownBy(() -> policy.resolve(URI.create("https://127.0.0.1:8443/api#fragment")))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("fragments");
    }

    @Test
    void deniesPrivateLoopbackAndLocalhostDnsAnswersByDefault() {
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setAllowHosts(List.of("127.0.0.1", "localhost"));
        OutboundNetworkPolicy policy = new OutboundNetworkPolicy(config);

        assertThatThrownBy(() -> policy.resolveAddresses("127.0.0.1"))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("private or loopback");
        assertThatThrownBy(() -> policy.resolveAddresses("localhost"))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("private or loopback");
    }

    @Test
    void allowsOnlyResolvedAddressesInsideConfiguredCidr() {
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setAllowCidrs(List.of("127.0.0.0/8"));
        config.setDenyPrivateNetworks(false);
        OutboundNetworkPolicy policy = new OutboundNetworkPolicy(config);

        assertThat(policy.resolveAddresses("127.0.0.1")).isNotEmpty();
        assertThatThrownBy(() -> policy.resolveAddresses("192.0.2.1"))
                .isInstanceOf(SuperAgentException.class).hasMessageContaining("not allowed");
    }

    @Test
    void rejectsInvalidCidrsAndRedirectModesAtConstruction() {
        for (String cidr : List.of("example.com/24", "127.0.0.1/nope", "127.0.0.1/33", "::1/129")) {
            SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
            config.setAllowCidrs(List.of(cidr));
            assertThatThrownBy(() -> new OutboundNetworkPolicy(config))
                    .isInstanceOf(SuperAgentException.class)
                    .extracting(error -> ((SuperAgentException) error).getCode())
                    .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
        }
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setRedirects("everywhere");
        assertThatThrownBy(() -> new OutboundNetworkPolicy(config))
                .isInstanceOf(SuperAgentException.class)
                .extracting(error -> ((SuperAgentException) error).getCode())
                .isEqualTo(ErrorCode.CONFIG_SCHEMA_INVALID);
    }

    @Test
    void enforcesRedirectPolicyAndOriginDefinition() {
        SdkConfig.NetworkConfig config = new SdkConfig.NetworkConfig();
        config.setAllowHosts(List.of("localhost", "127.0.0.1"));
        config.setDenyPrivateNetworks(false);
        OutboundNetworkPolicy policy = new OutboundNetworkPolicy(config);
        URI source = URI.create("https://localhost/start");
        assertThatThrownBy(() -> policy.authorizeRedirect(source, URI.create("https://localhost/next")))
                .hasMessageContaining("redirects are disabled");

        config.setRedirects("same-origin");
        OutboundNetworkPolicy sameOrigin = new OutboundNetworkPolicy(config);
        assertThat(OutboundNetworkPolicy.isSameOrigin(source, URI.create("https://LOCALHOST:443/next"))).isTrue();
        assertThat(OutboundNetworkPolicy.isSameOrigin(source, URI.create("http://localhost:443/next"))).isFalse();
        assertThatThrownBy(() -> sameOrigin.authorizeRedirect(source, URI.create("https://127.0.0.1/next")))
                .hasMessageContaining("Cross-origin");

        config.setAllowHttp(true);
        config.setRedirects("follow");
        OutboundNetworkPolicy follow = new OutboundNetworkPolicy(config);
        assertThatThrownBy(() -> follow.authorizeRedirect(source, URI.create("http://localhost:443/next")))
                .hasMessageContaining("downgrade");
    }
}
