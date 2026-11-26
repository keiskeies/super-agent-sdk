package top.keiskei.superagent.sdk.core;

/**
 * Implementations must be idempotent because a successful side effect can be
 * repeated when the process exits before the delivery is acknowledged.
 */
public interface EventConsumer {
    String consumerName();

    void accept(EventDelivery delivery) throws Exception;
}
