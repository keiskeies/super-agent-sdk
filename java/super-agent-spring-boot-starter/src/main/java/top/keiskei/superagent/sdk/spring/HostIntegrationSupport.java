package top.keiskei.superagent.sdk.spring;

import top.keiskei.superagent.sdk.core.Actor;
import top.keiskei.superagent.sdk.core.Durations;
import top.keiskei.superagent.sdk.core.ErrorCode;
import top.keiskei.superagent.sdk.core.SdkConfig;
import top.keiskei.superagent.sdk.core.SuperAgentException;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletRequest;

import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validation and serialization helpers for the host integration profile.
 *
 * <p>The client section is the only part that may be exposed to browsers. The
 * server section must never be serialized into a client response.</p>
 */
final class HostIntegrationSupport {
    static final String ANONYMOUS_SOURCE = "anonymous";
    static final String PUBLIC_ROLE = "public";
    static final String READ_ONLY_ROLE = "super-agent:read-only";
    static final String AGENT_WILDCARD_ROLE = "super-agent:agent:*";
    static final String VISITOR_ATTRIBUTE = HostIntegrationSupport.class.getName() + ".visitor";

    private static final Set<String> AUTH_MODES = Set.of("none", "session", "token", "embed", "custom");
    private static final Set<String> MISSING_POLICIES = Set.of("wait", "anonymous", "fail");
    private static final Set<String> PERSISTENCE = Set.of("host", "memory", "localstorage", "sessionstorage", "cookie");
    private static final Set<String> SEND_IN = Set.of("header", "query", "body", "cookie", "none");
    private static final Set<String> SEND_SCOPES = Set.of("all", "bootstrap", "runs", "sessions", "attachments", "events");
    private static final Set<String> SEND_WHEN = Set.of("present", "always", "authenticated");
    private static final Set<String> VERIFY_TYPES = Set.of("none", "session", "jwt", "introspection", "embed", "custom");
    private static final Set<String> TOKEN_IN = Set.of("header", "query", "cookie");
    private static final Set<String> PROVIDERS = Set.of("localstorage", "sessionstorage", "cookie", "query", "hash",
            "global", "meta", "const", "api", "parent", "callback", "none");
    private static final Set<String> RESERVED_HEADERS = Set.of("host", "content-length", "connection",
            "transfer-encoding", "cookie", "set-cookie", "keep-alive", "te", "trailer", "upgrade");
    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$");
    private static final Pattern RATE_LIMIT = Pattern.compile("^(\\d{1,6})\\s*/\\s*(ms|s|m|h|d)$", Pattern.CASE_INSENSITIVE);

    private HostIntegrationSupport() { }

    static void validate(SdkConfig config) {
        if (config == null || config.getIntegration() == null || config.getIntegration().isEnabled() == false) return;
        SdkConfig.IntegrationConfig integration = config.getIntegration();
        String version = integration.getSchemaVersion();
        require(version == null || version.isBlank() || "1".equals(version.trim()),
                "integration.schema-version must be 1");
        validateClient(integration.getClient());
        validateServer(integration.getServer());
    }

    static boolean enabled(SdkConfig config) {
        return config != null && config.getIntegration() != null && config.getIntegration().isEnabled();
    }

    static boolean anonymousEnabled(SdkConfig config) {
        return enabled(config) && config.getIntegration().getServer().getAnonymous().isEnabled();
    }

    static boolean isAnonymous(Actor actor) {
        return actor != null && ANONYMOUS_SOURCE.equals(actor.serviceId());
    }

    static Actor anonymousActor(String visitorId, SdkConfig.AnonymousConfig anonymous) {
        String tenant = blank(anonymous.getTenant()) ? "public" : anonymous.getTenant().trim();
        String user = blank(anonymous.getUser()) ? "anonymous" : anonymous.getUser().trim();
        return new Actor(tenant, user + ":" + visitorId,
                Set.of(PUBLIC_ROLE, READ_ONLY_ROLE, AGENT_WILDCARD_ROLE), ANONYMOUS_SOURCE);
    }

    static boolean originAllowed(HttpServletRequest request, List<String> allowedOrigins) {
        String origin = request.getHeader("Origin");
        if (origin == null || origin.isBlank()) return true;
        String normalized;
        try {
            normalized = EmbedSessionService.normalizeOrigin(origin);
        } catch (RuntimeException error) {
            return false;
        }
        for (String allowed : allowedOrigins == null ? List.<String>of() : allowedOrigins) {
            try {
                if (normalized.equals(EmbedSessionService.normalizeOrigin(allowed))) return true;
            } catch (RuntimeException ignored) {
            }
        }
        try {
            return normalized.equals(EmbedSessionService.normalizeOrigin(requestOrigin(request)));
        } catch (RuntimeException error) {
            return false;
        }
    }

    static String requestOrigin(HttpServletRequest request) {
        String scheme = request.getScheme();
        String host = request.getServerName();
        if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
        int port = request.getServerPort();
        boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
        return scheme + "://" + host + (defaultPort ? "" : ":" + port);
    }

    static Map<String, Object> clientPayload(SdkConfig config, ObjectMapper mapper, String apiBase) {
        SdkConfig.ClientConfig client = config.getIntegration().getClient();
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = mapper.convertValue(client, Map.class);
        removeNulls(payload);
        payload.put("schemaVersion", config.getIntegration().getSchemaVersion());
        payload.put("apiBase", blank(client.getApiBase()) ? apiBase : client.getApiBase());
        return payload;
    }

    static List<SdkConfig.HeaderBinding> headerBindings(SdkConfig.ClientConfig client, ObjectMapper mapper) {
        Object raw = client.getHeaders();
        if (raw == null) return List.of();
        List<SdkConfig.HeaderBinding> result = new ArrayList<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((name, value) -> result.add(headerFromMap(String.valueOf(name), value, mapper)));
            return result;
        }
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof SdkConfig.HeaderBinding binding) {
                    result.add(binding);
                } else if (item instanceof Map<?, ?> map) {
                    SdkConfig.HeaderBinding binding = mapper.convertValue(map, SdkConfig.HeaderBinding.class);
                    result.add(binding);
                }
            }
        }
        return result;
    }

    static Duration parseRateWindow(String value) {
        if (value == null || value.isBlank()) return Duration.ofMinutes(1);
        var matcher = RATE_LIMIT.matcher(value.trim());
        if (!matcher.matches()) throw invalid("integration.server.anonymous.rate-limit must look like 20/m");
        long amount = Long.parseLong(matcher.group(1));
        return switch (matcher.group(2).toLowerCase(Locale.ROOT)) {
            case "ms" -> Duration.ofMillis(amount);
            case "s" -> Duration.ofSeconds(amount);
            case "h" -> Duration.ofHours(amount);
            case "d" -> Duration.ofDays(amount);
            default -> Duration.ofMinutes(amount);
        };
    }

    static int parseRateCount(String value) {
        if (value == null || value.isBlank()) return 20;
        var matcher = RATE_LIMIT.matcher(value.trim());
        if (!matcher.matches()) throw invalid("integration.server.anonymous.rate-limit must look like 20/m");
        return Integer.parseInt(matcher.group(1));
    }

    private static SdkConfig.HeaderBinding headerFromMap(String name, Object value, ObjectMapper mapper) {
        if (value instanceof Map<?, ?> map) {
            SdkConfig.HeaderBinding binding = mapper.convertValue(map, SdkConfig.HeaderBinding.class);
            if (blank(binding.getName())) binding.setName(name);
            return binding;
        }
        SdkConfig.HeaderBinding binding = new SdkConfig.HeaderBinding();
        binding.setName(name);
        binding.setRead(value == null ? null : String.valueOf(value));
        return binding;
    }

    private static void validateClient(SdkConfig.ClientConfig client) {
        if (client == null) return;
        String mode = lower(client.getAuth().getMode());
        require(AUTH_MODES.contains(mode), "integration.client.auth.mode must be one of " + AUTH_MODES);
        SdkConfig.TokenBinding token = client.getAuth().getToken();
        require(MISSING_POLICIES.contains(lower(token.getMissingPolicy())),
                "integration.client.auth.token.missing-policy must be one of " + MISSING_POLICIES);
        require(PERSISTENCE.contains(lower(token.getPersistence())),
                "integration.client.auth.token.persistence must be one of " + PERSISTENCE);
        if ("token".equals(mode)) {
            require(!blank(token.getRead()) || !blank(token.getSourceType()),
                    "integration.client.auth.token.read is required for token mode");
            validateSend(token.getSend(), "integration.client.auth.token.send");
        }
        if ("embed".equals(mode)) {
            SdkConfig.EmbedConfig embed = client.getAuth().getEmbed();
            require(!blank(embed.getExchangePath()) && embed.getExchangePath().startsWith("/"),
                    "integration.client.auth.embed.exchange-path must start with /");
            require(validHeaderName(embed.getAccessTokenHeader()),
                    "integration.client.auth.embed.access-token-header is invalid");
            require(embed.getTokenFragment() != null && embed.getTokenFragment().matches("[A-Za-z0-9_-]{1,64}"),
                    "integration.client.auth.embed.token-fragment is invalid");
        }
        validateUri(token.getRead(), "integration.client.auth.token.read");
        validateUri(token.getWrite(), "integration.client.auth.token.write");
        SdkConfig.RefreshConfig refresh = client.getAuth().getRefresh();
        String strategy = lower(refresh.getStrategy());
        require(Set.of("none", "host", "sdk").contains(strategy),
                "integration.client.auth.refresh.strategy must be none, host or sdk");
        if ("sdk".equals(strategy)) {
            require(!blank(refresh.getEndpoint()), "integration.client.auth.refresh.endpoint is required for sdk refresh");
            validateRefreshEndpoint(refresh);
            validateSend(refresh.getSend(), "integration.client.auth.refresh.send");
        }
        validateUri(refresh.getRead(), "integration.client.auth.refresh.read");
        validateStringMap(refresh.getHeaders(), "integration.client.auth.refresh.headers");
        require(client.getAuth().getOnUnauthorized() == null
                        || Set.of("refresh", "reauth", "fail").contains(lower(client.getAuth().getOnUnauthorized())),
                "integration.client.auth.on-unauthorized must be refresh, reauth or fail");
        SdkConfig.RequestConfig request = client.getRequest();
        require(Set.of("include", "same-origin", "omit").contains(lower(request.getCredentials())),
                "integration.client.request.credentials must be include, same-origin or omit");
        if (request.getCsrf() != null && request.getCsrf().isEnabled()) {
            require(validHeaderName(request.getCsrf().getCookie()), "integration.client.request.csrf.cookie is invalid");
            require(validHeaderName(request.getCsrf().getHeader()), "integration.client.request.csrf.header is invalid");
        }
        validateTheme(client.getTheme());
        validateUser(client.getUser());
        if (client.getContext() != null) {
            for (SdkConfig.ContextBinding binding : client.getContext()) {
                require(binding != null && !blank(binding.getId()), "integration.client.context[].id is required");
                validateUri(binding.getRead(), "integration.client.context[" + binding.getId() + "].read");
                require(binding.getSend() == null
                                || Set.of("run-context", "header", "query").contains(lower(binding.getSend())),
                        "integration.client.context[" + binding.getId() + "].send must be run-context, header or query");
            }
        }
        if (client.getPreferences() != null) {
            client.getPreferences().forEach((name, binding) -> {
                require(!blank(name), "integration.client.preferences name is required");
                if (binding != null) {
                    validateUri(binding.getRead(), "integration.client.preferences." + name + ".read");
                    validateUri(binding.getWrite(), "integration.client.preferences." + name + ".write");
                }
            });
        }
        // Headers are normalized by the controller; validate the raw form conservatively here.
        Object rawHeaders = client.getHeaders();
        if (rawHeaders instanceof Map<?, ?> map) {
            map.keySet().forEach(name -> validateHeaderName(String.valueOf(name), "integration.client.headers"));
        } else if (rawHeaders instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof SdkConfig.HeaderBinding binding) {
                    validateHeaderName(binding.getName(), "integration.client.headers");
                } else if (item instanceof Map<?, ?> map) {
                    validateHeaderName(String.valueOf(map.get("name")), "integration.client.headers");
                }
            }
        } else {
            require(rawHeaders == null, "integration.client.headers must be a list or map");
        }
    }

    private static void validateTheme(SdkConfig.ThemeConfig theme) {
        if (theme == null) return;
        validateUri(theme.getRead(), "integration.client.theme.read");
        validateUri(theme.getWrite(), "integration.client.theme.write");
        require(Set.of("light-dark", "system").contains(lower(theme.getMode())),
                "integration.client.theme.mode must be light-dark or system");
        String fallback = lower(theme.getDefaultTheme());
        require(Set.of("dark", "light", "system").contains(fallback),
                "integration.client.theme.default must be dark, light or system");
    }

    private static void validateUser(SdkConfig.UserConfig user) {
        if (user == null) return;
        require(Set.of("host", "server").contains(lower(user.getDisplaySource())),
                "integration.client.user.display-source must be host or server");
        validateUri(user.getId() == null ? null : user.getId().getRead(), "integration.client.user.id.read");
        validateUri(user.getName() == null ? null : user.getName().getRead(), "integration.client.user.name.read");
        validateUri(user.getAvatar() == null ? null : user.getAvatar().getRead(), "integration.client.user.avatar.read");
        validateUri(user.getTenantId() == null ? null : user.getTenantId().getRead(), "integration.client.user.tenant-id.read");
        validateUri(user.getRoles() == null ? null : user.getRoles().getRead(), "integration.client.user.roles.read");
    }

    private static void validateServer(SdkConfig.ServerConfig server) {
        if (server == null) return;
        String verify = lower(server.getAuth().getVerify().getType());
        require(VERIFY_TYPES.contains(verify), "integration.server.auth.verify.type must be one of " + VERIFY_TYPES);
        String in = lower(server.getAuth().getToken().getIn());
        require(TOKEN_IN.contains(in), "integration.server.auth.token.in must be header, query or cookie");
        if (!"session".equals(verify) && !"none".equals(verify)) {
            require(validHeaderName(server.getAuth().getToken().getName()),
                    "integration.server.auth.token.name is invalid");
        }
        if ("jwt".equals(verify)) {
            require(validHttpUrl(server.getAuth().getVerify().getJwkSetUri()),
                    "integration.server.auth.verify.jwk-set-uri must be an absolute HTTP(S) URL");
            List<String> algorithms = server.getAuth().getVerify().getAlgorithms();
            require(algorithms != null && !algorithms.isEmpty(),
                    "integration.server.auth.verify.algorithms must not be empty");
            for (String algorithm : algorithms) {
                require(Set.of("RS256", "RS384", "RS512", "ES256", "ES384", "ES512",
                                "PS256", "PS384", "PS512", "HS256", "HS384", "HS512").contains(algorithm),
                        "integration.server.auth.verify.algorithms contains an unsupported algorithm: " + algorithm);
            }
        }
        if ("introspection".equals(verify)) {
            require(validHttpUrl(server.getAuth().getVerify().getIntrospectionUri()),
                    "integration.server.auth.verify.introspection-uri must be an absolute HTTP(S) URL");
        }
        if ("custom".equals(verify)) {
            require(!blank(server.getAuth().getVerify().getBean()),
                    "integration.server.auth.verify.bean is required for custom verification");
        }
        SdkConfig.AnonymousConfig anonymous = server.getAnonymous();
        if (anonymous.isEnabled()) {
            require(validHeaderName(anonymous.getVisitorCookie()),
                    "integration.server.anonymous.visitor-cookie is invalid");
            require(Set.of("read-only", "controlled", "auto-approved").contains(lower(anonymous.getAuthorizationMode())),
                    "integration.server.anonymous.authorization-mode is invalid");
            parseRateWindow(anonymous.getRateLimit());
        }
        SdkConfig.ClientConfigEndpoint endpoint = server.getClientConfig();
        if (endpoint.isEnabled()) {
            require(!blank(endpoint.getPath()) && endpoint.getPath().startsWith("/"),
                    "integration.server.client-config.path must start with /");
            validateOrigins(endpoint.getAllowOrigins(), "integration.server.client-config.allow-origins");
        }
    }

    private static void validateSend(SdkConfig.SendBinding send, String path) {
        if (send == null) return;
        String in = lower(send.getIn());
        require(SEND_IN.contains(in), path + ".in must be one of " + SEND_IN);
        require(SEND_SCOPES.contains(lower(send.getScope())), path + ".scope must be one of " + SEND_SCOPES);
        require(SEND_WHEN.contains(lower(send.getWhen())), path + ".when must be one of " + SEND_WHEN);
        if ("header".equals(in) || "query".equals(in)) {
            require(!blank(send.getName()), path + ".name is required when in=" + in);
            if ("header".equals(in)) validateHeaderName(send.getName(), path + ".name");
        }
        if ("body".equals(in)) require(!blank(send.getField()), path + ".field is required when in=body");
        String template = send.getTemplate();
        if (template != null) {
            String stripped = template.replace("{value}", "");
            require(stripped.indexOf('{') < 0 && stripped.indexOf('}') < 0,
                    path + ".template only supports the {value} placeholder");
        }
    }

    private static void validateRefreshEndpoint(SdkConfig.RefreshConfig refresh) {
        String endpoint = refresh.getEndpoint();
        if (endpoint.startsWith("/")) return;
        require(validHttpUrl(endpoint), "integration.client.auth.refresh.endpoint must be a path or absolute HTTP(S) URL");
        require(refresh.getAllowOrigins() != null && !refresh.getAllowOrigins().isEmpty(),
                "cross-origin integration.client.auth.refresh.endpoint requires allow-origins");
        validateOrigins(refresh.getAllowOrigins(), "integration.client.auth.refresh.allow-origins");
        String origin = originOf(endpoint);
        require(origin != null && refresh.getAllowOrigins().stream().anyMatch(allowed -> origin.equals(originOf(allowed))),
                "integration.client.auth.refresh.endpoint origin is not in allow-origins");
    }

    private static void validateUri(String uri, String path) {
        if (uri == null || uri.isBlank()) return;
        require(uri.length() <= 2048, path + " exceeds 2048 characters");
        int separator = uri.indexOf(':');
        require(separator > 0, path + " must use <provider>:<locator> syntax");
        String provider = uri.substring(0, separator).toLowerCase(Locale.ROOT);
        require(PROVIDERS.contains(provider), path + " uses unknown provider: " + provider);
        String locator = uri.substring(separator + 1);
        int hash = locator.indexOf('#');
        String pathPart = hash < 0 ? null : locator.substring(hash + 1);
        if (pathPart != null) {
            require(!pathPart.isBlank(), path + " has an empty JSON path");
            for (String segment : pathPart.split("\\.", -1)) {
                require(!segment.isBlank(), path + " has an empty JSON path segment");
                require(!Set.of("__proto__", "prototype", "constructor").contains(segment),
                        path + " contains an unsafe JSON path segment");
            }
        }
        if ("api".equals(provider)) {
            String target = hash < 0 ? locator : locator.substring(0, hash);
            require(!target.isBlank(), path + " api provider requires a URL");
        }
    }

    private static void validateStringMap(Map<String, String> values, String path) {
        if (values == null) return;
        values.forEach((name, value) -> validateHeaderName(name, path));
    }

    private static void validateHeaderName(String name, String path) {
        if (blank(name)) return;
        require(validHeaderName(name), path + " contains an invalid header name: " + name);
        require(!RESERVED_HEADERS.contains(name.toLowerCase(Locale.ROOT)),
                path + " must not override the reserved header: " + name);
    }

    private static boolean validHeaderName(String name) {
        return name != null && !name.isBlank() && HEADER_NAME.matcher(name).matches();
    }

    private static void validateOrigins(List<String> origins, String path) {
        if (origins == null) return;
        for (String origin : origins) {
            require(origin != null && !origin.isBlank(), path + " must not contain blank origins");
            try {
                EmbedSessionService.normalizeOrigin(origin);
            } catch (RuntimeException error) {
                throw invalid(path + " entries must be exact HTTP(S) origins");
            }
        }
    }

    private static boolean validHttpUrl(String value) {
        if (value == null || value.isBlank()) return false;
        try {
            URI uri = URI.create(value);
            return ("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    && uri.getHost() != null && uri.getRawUserInfo() == null;
        } catch (IllegalArgumentException error) {
            return false;
        }
    }

    private static String originOf(String value) {
        try {
            return EmbedSessionService.normalizeOrigin(value);
        } catch (RuntimeException error) {
            try {
                URI uri = URI.create(value);
                String scheme = uri.getScheme();
                if (scheme == null || uri.getHost() == null) return null;
                String host = uri.getHost().toLowerCase(Locale.ROOT);
                if (host.contains(":") && !host.startsWith("[")) host = "[" + host + "]";
                int port = uri.getPort();
                boolean defaultPort = ("http".equalsIgnoreCase(scheme) && port == 80)
                        || ("https".equalsIgnoreCase(scheme) && port == 443);
                return scheme.toLowerCase(Locale.ROOT) + "://" + host + (port < 0 || defaultPort ? "" : ":" + port);
            } catch (IllegalArgumentException ignored) {
                return null;
            }
        }
    }

    private static void removeNulls(Map<String, Object> map) {
        map.entrySet().removeIf(entry -> entry.getValue() == null);
        map.values().forEach(value -> {
            if (value instanceof Map<?, ?> nested) {
                @SuppressWarnings("unchecked")
                Map<String, Object> typed = (Map<String, Object>) nested;
                removeNulls(typed);
            }
            if (value instanceof List<?> list) {
                for (Object item : list) {
                    if (item instanceof Map<?, ?> nested) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> typed = (Map<String, Object>) nested;
                        removeNulls(typed);
                    }
                }
            }
        });
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static String lower(String value) {
        return value == null ? "" : value.trim().toLowerCase(Locale.ROOT);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw invalid(message);
    }

    private static SuperAgentException invalid(String message) {
        return new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, message);
    }
}