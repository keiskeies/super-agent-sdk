package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.SdkConfig;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * Ensures anonymous API callers receive a stable, signed visitor identity before
 * the controller resolves the actor. The filter never authenticates a user; it
 * only provides an isolation key for anonymous sessions and rate limiting.
 */
@Order(Ordered.HIGHEST_PRECEDENCE + 20)
final class AnonymousVisitorFilter extends OncePerRequestFilter {
    private final SuperAgentProperties properties;
    private final AnonymousVisitorService visitors;

    AnonymousVisitorFilter(SuperAgentProperties properties, AnonymousVisitorService visitors) {
        this.properties = properties;
        this.visitors = visitors;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        SdkConfig config = properties.effectiveConfig();
        if (!HostIntegrationSupport.anonymousEnabled(config)) {
            chain.doFilter(request, response);
            return;
        }
        String apiPath = config.getApi().getBasePath().replaceAll("/+$", "");
        String path = request.getRequestURI();
        if (!path.equals(apiPath) && !path.startsWith(apiPath + "/")) {
            chain.doFilter(request, response);
            return;
        }
        String visitorId = visitors.resolve(request, response);
        request.setAttribute(HostIntegrationSupport.VISITOR_ATTRIBUTE, visitorId);
        chain.doFilter(request, response);
    }
}