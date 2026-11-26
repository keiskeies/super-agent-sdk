package top.keiskei.superagent.sdk.core;

import java.time.Instant;
import java.util.concurrent.TimeUnit;

class InMemoryResourceWriteCoordinationTest extends ResourceWriteCoordinationContractTest {
    @Override
    protected SessionStore newStore() {
        return new InMemorySessionStore();
    }

    @Override
    protected void expire(ResourceWriteLock lock) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (Instant.now().isBefore(lock.expiresAt())) {
            if (System.nanoTime() >= deadline) {
                throw new AssertionError("Resource write lease did not expire");
            }
            Thread.sleep(1);
        }
    }
}
