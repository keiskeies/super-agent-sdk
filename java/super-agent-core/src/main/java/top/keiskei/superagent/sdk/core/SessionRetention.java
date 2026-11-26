package top.keiskei.superagent.sdk.core;

import java.time.Duration;
import java.util.Objects;

/**
 * Archival and cleanup contract shared by built-in session stores.
 *
 * <p>Archival is deliberately non-destructive: direct history reads remain available and event delivery
 * may continue. Purge removes only archived, terminal, relationship-closed data after every configured
 * retention window has elapsed. Implementations must never purge pending delivery or in-flight state.</p>
 */
public final class SessionRetention {
    public static final int MAX_BATCH_SIZE = 10_000;

    private SessionRetention() {
    }

    public record Policy(
            Duration archiveAfter,
            Duration purgeAfter,
            Duration outboxRetention,
            Duration deliveredRetention,
            Duration deadLetterRetention,
            Duration inboxRetention,
            Duration resolvedToolOutcomeRetention
    ) {
        public Policy {
            archiveAfter = positive(archiveAfter, "archiveAfter");
            purgeAfter = positive(purgeAfter, "purgeAfter");
            outboxRetention = positive(outboxRetention, "outboxRetention");
            deliveredRetention = positive(deliveredRetention, "deliveredRetention");
            deadLetterRetention = positive(deadLetterRetention, "deadLetterRetention");
            inboxRetention = positive(inboxRetention, "inboxRetention");
            resolvedToolOutcomeRetention = positive(resolvedToolOutcomeRetention,
                    "resolvedToolOutcomeRetention");
        }

        private static Duration positive(Duration value, String name) {
            Objects.requireNonNull(value, name);
            if (value.isZero() || value.isNegative() || value.compareTo(Duration.ofDays(36_500)) > 0) {
                throw new IllegalArgumentException(name + " must be positive and at most 100 years");
            }
            return value;
        }
    }

    public record Result(
            int sessionsArchived,
            int sessionsPurged,
            int deliveredDeliveriesDeleted,
            int deadDeliveriesDeleted,
            int inboxRecordsDeleted,
            int outboxRecordsDeleted,
            int resolvedToolOutcomesDeleted
    ) {
        public Result {
            if (sessionsArchived < 0 || sessionsPurged < 0 || deliveredDeliveriesDeleted < 0
                    || deadDeliveriesDeleted < 0 || inboxRecordsDeleted < 0
                    || outboxRecordsDeleted < 0 || resolvedToolOutcomesDeleted < 0) {
                throw new IllegalArgumentException("Retention counts cannot be negative");
            }
        }

        public static Result empty() {
            return new Result(0, 0, 0, 0, 0, 0, 0);
        }
    }

    public static boolean isTerminal(RunStatus status) {
        return status == RunStatus.SUCCEEDED || status == RunStatus.FAILED
                || status == RunStatus.CANCELLED || status == RunStatus.TIMED_OUT;
    }

    public static boolean isCompletedTool(ToolExecution execution) {
        return execution != null
                && execution.dispatchPhase() == ToolExecution.DispatchPhase.RESULT_PERSISTED
                && (execution.status() == ToolExecution.ExecutionStatus.SUCCEEDED
                    || execution.status() == ToolExecution.ExecutionStatus.FAILED);
    }

    public static boolean approvalBlocksRetention(Approval approval) {
        return approval != null
                && (approval.status() == Approval.ApprovalStatus.PENDING
                    || approval.status() == Approval.ApprovalStatus.APPROVED);
    }

    public static void validateBatchSize(int batchSize) {
        if (batchSize <= 0 || batchSize > MAX_BATCH_SIZE) {
            throw new IllegalArgumentException("batchSize must be between 1 and " + MAX_BATCH_SIZE);
        }
    }
}
