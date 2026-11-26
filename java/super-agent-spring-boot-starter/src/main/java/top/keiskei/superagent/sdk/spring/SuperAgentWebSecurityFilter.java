package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.SdkConfig;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Order(Ordered.HIGHEST_PRECEDENCE + 10)
final class SuperAgentWebSecurityFilter extends OncePerRequestFilter {
    private static final Set<String> MUTATING_METHODS = Set.of("POST", "PUT", "PATCH", "DELETE");
    private static final Pattern INLINE_SCRIPT = Pattern.compile("<script(?![^>]*\\bsrc=)[^>]*>(.*?)</script>", Pattern.DOTALL);
    private static final Pattern INLINE_STYLE = Pattern.compile("<style[^>]*>(.*?)</style>", Pattern.DOTALL);
    private final SuperAgentProperties properties;
    private final ObjectMapper mapper;
    private final String scriptHashes;
    private final String styleHashes;

    SuperAgentWebSecurityFilter(SuperAgentProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        List<String> scripts = new ArrayList<>();
        List<String> styles = new ArrayList<>();
        if (properties.getApi().getWeb().isStrictCsp()) {
            for (String resource : List.of("chat.html", "embed-demo.html")) {
                String html = webResource(resource);
                collectHashes(INLINE_SCRIPT, html, scripts);
                collectHashes(INLINE_STYLE, html, styles);
            }
        }
        scriptHashes = String.join(" ", scripts);
        styleHashes = String.join(" ", styles);
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        SdkConfig config = properties.effectiveConfig();
        SdkConfig.ApiConfig api = config.getApi();
        String path = request.getRequestURI();
        String apiPath = api.getBasePath().replaceAll("/+$", "");
        String webPath = api.getWeb().getPath().replaceAll("/+$", "");
        boolean apiRequest = path.equals(apiPath) || path.startsWith(apiPath + "/");
        boolean webRequest = api.getWeb().isEnabled() && (path.equals(webPath) || path.startsWith(webPath + "/"));
        if (!apiRequest && !webRequest) {
            chain.doFilter(request, response);
            return;
        }

        response.setHeader("Referrer-Policy", "no-referrer");
        response.setHeader("X-Content-Type-Options", "nosniff");
        response.setHeader("Permissions-Policy", "camera=(), microphone=(self), geolocation=()");
        if (apiRequest) response.setHeader("Cache-Control", "no-store");
        if (webRequest) {
            response.setHeader("X-Frame-Options", null);
            response.setHeader("Content-Security-Policy", contentSecurityPolicy(config));
        }
        if (apiRequest && MUTATING_METHODS.contains(request.getMethod()) && !csrfValid(request, config)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json");
            mapper.writeValue(response.getOutputStream(), Map.of("error", Map.of(
                    "code", "AUTH_FAILED", "message", "Cross-origin request denied", "retryable", false)));
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean csrfValid(HttpServletRequest request, SdkConfig config) {
        SdkConfig.ApiConfig api = config.getApi();
        String origin = request.getHeader("Origin");
        if (origin != null) {
            try {
                String normalized = EmbedSessionService.normalizeOrigin(origin);
                return SuperAgentWebConfiguration.allowedOrigins(config).contains(normalized)
                        || normalized.equals(requestOrigin(request));
            } catch (RuntimeException error) {
                return false;
            }
        }
        return request.getHeader("Authorization") != null || "1".equals(request.getHeader("X-Super-Agent-Request"));
    }

    private String requestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        return scheme + "://" + host + (defaultPort ? "" : ":" + port);
    }

    private String contentSecurityPolicy(SdkConfig config) {
        SdkConfig.ApiConfig api = config.getApi();
        StringBuilder connect = new StringBuilder("connect-src 'self'");
        SuperAgentWebConfiguration.allowedOrigins(config).forEach(origin -> connect.append(' ').append(origin));
        String parents = api.getWeb().getAllowedOrigins().isEmpty() ? "'none'"
                : String.join(" ", api.getWeb().getAllowedOrigins().stream()
                .map(EmbedSessionService::normalizeOrigin).toList());
        if (api.getWeb().isStrictCsp()) {
            return "default-src 'self'; script-src 'self' " + scriptHashes + "; style-src 'self' " + styleHashes + "; "
                    + "img-src 'self' data: blob:; font-src 'self' data:; " + connect
                    + "; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors " + parents;
        }
        return "default-src 'self'; script-src 'self' 'unsafe-inline'; style-src 'self' 'unsafe-inline'; "
                + "img-src 'self' data: blob:; font-src 'self' data:; " + connect
                + "; object-src 'none'; base-uri 'none'; form-action 'self'; frame-ancestors " + parents;
    }

    private static String webResource(String name) {
        try (InputStream stream = SuperAgentWebSecurityFilter.class.getResourceAsStream(
                "/META-INF/super-agent/web/" + name)) {
            if (stream == null) throw new IllegalStateException("Packaged web resource is missing: " + name);
            return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("Packaged web resource cannot be read: " + name, error);
        }
    }

    private static void collectHashes(Pattern pattern, String html, List<String> hashes) {
        Matcher matcher = pattern.matcher(html);
        while (matcher.find()) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256")
                        .digest(matcher.group(1).getBytes(StandardCharsets.UTF_8));
                hashes.add("'sha256-" + Base64.getEncoder().encodeToString(digest) + "'");
            } catch (java.security.NoSuchAlgorithmException error) {
                throw new IllegalStateException("SHA-256 is unavailable", error);
            }
        }
    }
}
