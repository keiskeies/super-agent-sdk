package top.keiskei.superagent.sdk.core;

class InMemoryRunLeaseTest extends RunLeaseContractTest {
    @Override
    protected SessionStore newStore() {
        return new InMemorySessionStore();
    }
}
