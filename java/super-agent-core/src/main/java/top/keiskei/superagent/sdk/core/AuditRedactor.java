package top.keiskei.superagent.sdk.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

public final class AuditRedactor {
    private static final String REDACTED = "[REDACTED]";
    private static final Set<String> SENSITIVE_KEYS = Set.of(
            "password", "passwd", "secret", "token", "accesstoken", "refreshtoken", "idtoken",
            "apikey", "authorization", "credential", "credentials", "cookie", "setcookie", "privatekey");
    private static final Pattern ASSIGNMENT = Pattern.compile(
            "(?i)(authorization|api[-_]?key|access[-_]?token|refresh[-_]?token|secret|password|passwd|credential|cookie)"
                    + "\\s*[:=]\\s*[\"']?([^\"',;\\s&}]+)");
    private static final Pattern BEARER = Pattern.compile("(?i)\\bbearer\\s+[A-Za-z0-9._~+/=-]+");
    private static final Pattern JWT = Pattern.compile("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\b");
    private static final Pattern PRIVATE_KEY = Pattern.compile("(?s)-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----");
    private static final Pattern URL_CREDENTIALS = Pattern.compile("(?i)(https?://)[^/@\\s:]+:[^/@\\s]+@");
    private final List<String> deniedKeys;

    public AuditRedactor(SdkConfig.DataPolicyConfig config) {
        deniedKeys = config == null ? List.of() : config.getDeny().stream().map(AuditRedactor::normalizeKey).toList();
    }

    public Object redact(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((key, item) -> {
                String name = String.valueOf(key);
                result.put(name, isSensitive(name, item) ? REDACTED : redact(item));
            });
            return result;
        }
        if (value instanceof Iterable<?> values) {
            List<Object> result = new ArrayList<>();
            values.forEach(item -> result.add(redact(item)));
            return result;
        }
        if (value != null && value.getClass().isArray()) {
            List<Object> result = new ArrayList<>();
            int length = java.lang.reflect.Array.getLength(value);
            for (int index = 0; index < length; index++) result.add(redact(java.lang.reflect.Array.get(value, index)));
            return result;
        }
        if (value instanceof String text) return redactText(text);
        return value;
    }

    @SuppressWarnings("unchecked")
    public Map<String, Object> redactMap(Map<String, Object> value) {
        return (Map<String, Object>) redact(value);
    }

    public SuperAgentException redactError(SuperAgentException error) {
        if (error == null) return null;
        return new SuperAgentException(error.getCode(), redactText(error.getMessage()), error.isRetryable(),
                error.getDetails() == null ? Map.of() : redactMap(error.getDetails()));
    }

    public String redactText(String value) {
        if (value == null || value.isEmpty()) return value;
        String result = PRIVATE_KEY.matcher(value).replaceAll(REDACTED);
        result = URL_CREDENTIALS.matcher(result).replaceAll("$1" + REDACTED + "@");
        result = BEARER.matcher(result).replaceAll("Bearer " + REDACTED);
        result = JWT.matcher(result).replaceAll(REDACTED);
        result = ASSIGNMENT.matcher(result).replaceAll(match -> match.group(1) + "=" + REDACTED);
        return result;
    }

    private boolean isSensitive(String key, Object value) {
        String normalized = normalizeKey(key);
        if ("authorization".equals(normalized) && value instanceof String mode
                && Set.of("read-only", "controlled", "auto-approved").contains(mode)) return false;
        if (SENSITIVE_KEYS.contains(normalized)) return true;
        return deniedKeys.stream().anyMatch(normalized::contains);
    }

    private static String normalizeKey(String key) {
        return key.toLowerCase(Locale.ROOT).replaceAll("[-_.\\s]", "");
    }
}
