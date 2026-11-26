package top.keiskei.superagent.sdk.core;

import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class Durations {
    private static final Pattern PATTERN = Pattern.compile("^(\\d+)(ms|s|m|h|d)$");
    private Durations() {}

    public static Duration parse(String value) {
        if (value == null || value.isBlank()) return Duration.ofSeconds(60);
        Matcher matcher = PATTERN.matcher(value.trim());
        if (!matcher.matches()) return Duration.parse(value);
        long amount = Long.parseLong(matcher.group(1));
        return switch (matcher.group(2)) {
            case "ms" -> Duration.ofMillis(amount);
            case "s" -> Duration.ofSeconds(amount);
            case "m" -> Duration.ofMinutes(amount);
            case "h" -> Duration.ofHours(amount);
            case "d" -> Duration.ofDays(amount);
            default -> Duration.ofSeconds(amount);
        };
    }
}
