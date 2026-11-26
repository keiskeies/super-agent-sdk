package top.keiskei.superagent.sdk.core;

class InMemorySessionRetentionTest extends SessionRetentionContractTest {
    @Override
    protected SessionStore newStore() {
        return new InMemorySessionStore();
    }
}
