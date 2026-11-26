package top.keiskei.superagent.sdk.core;

public record ToolIdempotencyReservation(
        ToolExecution execution,
        BusinessIdempotencyRecord record,
        boolean execute
) { }
