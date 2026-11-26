package top.keiskei.superagent.sdk.core;

class InMemoryBusinessIdempotencyTest extends BusinessIdempotencyContractTest {
    @Override
    protected SessionStore newStore() {
        return new InMemorySessionStore();
    }
}
