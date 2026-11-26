package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.SdkConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SuperAgentWebSecurityFilterTest {
    private final SuperAgentWebSecurityFilter filter = new SuperAgentWebSecurityFilter(properties(), new ObjectMapper());

    @Test
    void addsEmbeddingHeadersAndAnExactFrameAncestorPolicy() throws Exception {
        MockHttpServletRequest request = request("GET", "/super-agent/chat.html");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(request, response, chain);

        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getHeader("Referrer-Policy")).isEqualTo("no-referrer");
        assertThat(response.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(response.getHeader("X-Frame-Options")).isNull();
        assertThat(response.getHeader("Content-Security-Policy"))
                .contains("frame-ancestors https://app.example")
                .contains("connect-src 'self' https://api.example")
                .doesNotContain("frame-ancestors *");
    }

    @Test
    void strictCspHashesPackagedInlineAssetsWithoutUnsafeInline() throws Exception {
        SuperAgentProperties strict = properties();
        strict.getApi().getWeb().setStrictCsp(true);
        SuperAgentWebSecurityFilter strictFilter = new SuperAgentWebSecurityFilter(strict, new ObjectMapper());
        MockHttpServletResponse response = new MockHttpServletResponse();

        strictFilter.doFilter(request("GET", "/super-agent/chat.html"), response, new MockFilterChain());

        assertThat(response.getHeader("Content-Security-Policy"))
                .contains("script-src 'self' 'sha256-")
                .contains("style-src 'self' 'sha256-")
                .doesNotContain("unsafe-inline");
    }

    @Test
    void rejectsCrossOriginMutationsButAllowsConfiguredOriginsAndNonBrowserRequests() throws Exception {
        MockHttpServletRequest denied = request("POST", "/api/super-agent/v1/sessions");
        denied.addHeader("Origin", "https://evil.example");
        MockHttpServletResponse deniedResponse = new MockHttpServletResponse();
        MockFilterChain deniedChain = new MockFilterChain();
        filter.doFilter(denied, deniedResponse, deniedChain);
        assertThat(deniedResponse.getStatus()).isEqualTo(403);
        assertThat(deniedResponse.getContentAsString()).contains("Cross-origin request denied").doesNotContain("evil.example");
        assertThat(deniedChain.getRequest()).isNull();
        assertThat(deniedResponse.getHeader("Cache-Control")).isEqualTo("no-store");

        MockHttpServletRequest allowed = request("POST", "/api/super-agent/v1/sessions");
        allowed.addHeader("Origin", "https://app.example");
        MockFilterChain allowedChain = new MockFilterChain();
        filter.doFilter(allowed, new MockHttpServletResponse(), allowedChain);
        assertThat(allowedChain.getRequest()).isSameAs(allowed);

        MockHttpServletRequest nonBrowser = request("POST", "/api/super-agent/v1/sessions");
        nonBrowser.addHeader("X-Super-Agent-Request", "1");
        MockFilterChain nonBrowserChain = new MockFilterChain();
        filter.doFilter(nonBrowser, new MockHttpServletResponse(), nonBrowserChain);
        assertThat(nonBrowserChain.getRequest()).isSameAs(nonBrowser);
    }

    @Test
    void leavesUnrelatedApplicationRoutesUntouched() throws Exception {
        MockHttpServletRequest request = request("GET", "/application/page");
        MockHttpServletResponse response = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();
        filter.doFilter(request, response, chain);
        assertThat(chain.getRequest()).isSameAs(request);
        assertThat(response.getHeader("Referrer-Policy")).isNull();
        assertThat(response.getHeader("Content-Security-Policy")).isNull();
    }

    private static SuperAgentProperties properties() {
        SuperAgentProperties properties = new SuperAgentProperties();
        SdkConfig.ApiConfig api = properties.getApi();
        api.setBasePath("/api/super-agent");
        api.getCors().setAllowedOrigins(List.of("https://api.example"));
        api.getWeb().setPath("/super-agent");
        api.getWeb().setAllowedOrigins(List.of("https://app.example"));
        return properties;
    }

    private static MockHttpServletRequest request(String method, String uri) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, uri);
        request.setScheme("https");
        request.setServerName("agent.example");
        request.setServerPort(443);
        return request;
    }
}
