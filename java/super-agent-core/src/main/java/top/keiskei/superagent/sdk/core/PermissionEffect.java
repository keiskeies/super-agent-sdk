package top.keiskei.superagent.sdk.core;

public enum PermissionEffect {
    ALLOW,
    ASK,
    DENY;

    public static PermissionEffect from(String value) {
        return switch (value) {
            case "allow" -> ALLOW;
            case "ask" -> ASK;
            case "deny" -> DENY;
            default -> throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Unknown permission effect: " + value);
        };
    }

    public PermissionEffect mostSevere(PermissionEffect other) {
        return severity() >= other.severity() ? this : other;
    }

    private int severity() {
        return switch (this) {
            case ALLOW -> 0;
            case ASK -> 1;
            case DENY -> 2;
        };
    }
}
