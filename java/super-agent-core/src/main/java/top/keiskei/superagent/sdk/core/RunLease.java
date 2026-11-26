package top.keiskei.superagent.sdk.core;

import java.time.Instant;

/**
 * An immutable ownership claim for a run. The fencing token increases whenever
 * ownership is acquired or renewed and must be supplied to every fenced write.
 */
public record RunLease(String runId, String ownerId, long fencingToken, Instant expiresAt) {
}
