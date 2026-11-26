package top.keiskei.superagent.sdk.core;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

abstract class ResourceWriteCoordinationContractTest {
    private static final Duration TTL = Duration.ofMinutes(2);
    private static final String TENANT = "tenant-a";
    private static final String TYPE = "document";
    private static final String RESOURCE = "resource-1";

    protected SessionStore store;
    protected SessionStore secondStore;

    @BeforeEach
    void setUpStores() throws Exception {
        store = newStore();
        secondStore = secondStore();
    }

    protected abstract SessionStore newStore() throws Exception;

    protected SessionStore secondStore() throws Exception {
        return store;
    }

    protected abstract void expire(ResourceWriteLock lock) throws Exception;

    @Test
    void lockRecordRejectsInvalidValues() {
        Instant expiry = Instant.now().plusSeconds(60);
        assertThatThrownBy(() -> new ResourceWriteLock(null, TYPE, RESOURCE, "owner", 1, expiry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceWriteLock(TENANT, " ", RESOURCE, "owner", 1, expiry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceWriteLock(TENANT, TYPE, null, "owner", 1, expiry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceWriteLock(TENANT, TYPE, RESOURCE, "", 1, expiry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceWriteLock(TENANT, TYPE, RESOURCE, "owner", 0, expiry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceWriteLock(TENANT, TYPE, RESOURCE, "owner", -1, expiry))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ResourceWriteLock(TENANT, TYPE, RESOURCE, "owner", 1, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void sessionStoreDefaultsAreUnsupported() {
        SessionStore unsupported = (SessionStore) Proxy.newProxyInstance(
                SessionStore.class.getClassLoader(), new Class<?>[] {SessionStore.class},
                (proxy, method, args) -> java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args));

        assertThat(unsupported.supportsResourceWriteCoordination()).isFalse();
        assertThatThrownBy(() -> unsupported.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner", TTL))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> unsupported.renewResourceWrite(null, TTL))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThatThrownBy(() -> unsupported.releaseResourceWrite(null))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void validatesAcquisitionInputsConsistently() {
        assertThat(store.supportsResourceWriteCoordination()).isTrue();
        assertThat(store.tryAcquireResourceWrite(null, TYPE, RESOURCE, "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(" ", TYPE, RESOURCE, "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, null, RESOURCE, "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, " ", RESOURCE, "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, null, "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, " ", "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, null, TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, " ", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite("t".repeat(256), TYPE, RESOURCE, "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, "t".repeat(256), RESOURCE, "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, "r".repeat(256), "owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "o".repeat(256), TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner", null)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner", Duration.ZERO)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner", Duration.ofSeconds(-1))).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner",
                Duration.ofSeconds(Long.MAX_VALUE))).isEmpty();
        assertThat(store.renewResourceWrite(null, TTL)).isFalse();
        assertThat(store.releaseResourceWrite(null)).isFalse();

        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner", TTL))
                .hasValueSatisfying(lock -> assertThat(lock.fencingToken()).isEqualTo(1));
    }

    @Test
    void knownWritesAreExclusiveOnlyForTheSameTenantTypeAndId() {
        ResourceWriteLock first = store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-a", TTL)
                .orElseThrow();
        assertThat(secondStore.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-b", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, "resource-2", "owner-c", TTL)).isPresent();
        assertThat(store.tryAcquireResourceWrite(TENANT, "image", RESOURCE, "owner-d", TTL)).isPresent();
        assertThat(secondStore.tryAcquireResourceWrite("tenant-b", TYPE, RESOURCE, "owner-e", TTL)).isPresent();
        assertThat(store.releaseResourceWrite(first)).isTrue();
        assertThat(secondStore.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-b", TTL)).isPresent();
    }

    @Test
    void unknownWritesConflictWithEveryKnownWriteInBothDirections() {
        ResourceWriteLock unknown = store.tryAcquireResourceWrite(TENANT, "*", "*", "unknown-owner", TTL)
                .orElseThrow();
        assertThat(secondStore.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "known-owner", TTL)).isEmpty();
        assertThat(secondStore.tryAcquireResourceWrite(TENANT, "image", "resource-2", "known-owner", TTL)).isEmpty();
        assertThat(secondStore.tryAcquireResourceWrite(TENANT, "*", "*", "other-unknown", TTL)).isEmpty();
        assertThat(secondStore.tryAcquireResourceWrite("tenant-b", TYPE, RESOURCE, "known-owner", TTL)).isPresent();
        assertThat(store.releaseResourceWrite(unknown)).isTrue();

        ResourceWriteLock known = secondStore.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "known-owner", TTL)
                .orElseThrow();
        assertThat(store.tryAcquireResourceWrite(TENANT, "*", "*", "unknown-owner", TTL)).isEmpty();
        assertThat(store.tryAcquireResourceWrite(TENANT, TYPE, "resource-2", "other-known", TTL)).isPresent();
        assertThat(store.releaseResourceWrite(known)).isTrue();
    }

    @Test
    void renewalAndReleaseRequireTheExactOwnerAndFencingToken() {
        ResourceWriteLock lock = store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-a", TTL)
                .orElseThrow();
        ResourceWriteLock wrongToken = new ResourceWriteLock(TENANT, TYPE, RESOURCE, "owner-a",
                lock.fencingToken() + 1, lock.expiresAt());
        ResourceWriteLock wrongOwner = new ResourceWriteLock(TENANT, TYPE, RESOURCE, "owner-b",
                lock.fencingToken(), lock.expiresAt());

        assertThat(store.renewResourceWrite(wrongToken, TTL)).isFalse();
        assertThat(store.releaseResourceWrite(wrongToken)).isFalse();
        assertThat(secondStore.renewResourceWrite(wrongOwner, TTL)).isFalse();
        assertThat(secondStore.releaseResourceWrite(wrongOwner)).isFalse();
        assertThat(store.renewResourceWrite(lock, Duration.ofSeconds(Long.MAX_VALUE))).isFalse();
        assertThat(secondStore.renewResourceWrite(lock, TTL)).isTrue();
        assertThat(store.releaseResourceWrite(lock)).isTrue();
        assertThat(secondStore.releaseResourceWrite(lock)).isTrue();

        ResourceWriteLock next = store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-b", TTL)
                .orElseThrow();
        assertThat(next.fencingToken()).isGreaterThan(lock.fencingToken());
    }

    @Test
    void expiredLeasesCannotBeRenewedAndTakeoversRejectStaleOwners() throws Exception {
        ResourceWriteLock first = store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-a",
                Duration.ofNanos(1)).orElseThrow();
        expire(first);
        assertThat(secondStore.renewResourceWrite(first, TTL)).isFalse();

        ResourceWriteLock replacement = secondStore.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-b", TTL)
                .orElseThrow();
        assertThat(replacement.fencingToken()).isGreaterThan(first.fencingToken());
        assertThat(store.renewResourceWrite(first, TTL)).isFalse();
        assertThat(store.releaseResourceWrite(first)).isFalse();
        assertThat(secondStore.renewResourceWrite(replacement, TTL)).isTrue();
        assertThat(store.releaseResourceWrite(replacement)).isTrue();
        assertThat(secondStore.releaseResourceWrite(replacement)).isTrue();

        ResourceWriteLock next = store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "owner-c", TTL)
                .orElseThrow();
        assertThat(next.fencingToken()).isGreaterThan(replacement.fencingToken());
    }

    @Test
    void wildcardTakeoversAlsoRejectStaleReleases() throws Exception {
        ResourceWriteLock known = store.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "known-owner",
                Duration.ofNanos(1)).orElseThrow();
        expire(known);
        ResourceWriteLock unknown = secondStore.tryAcquireResourceWrite(TENANT, "*", "*", "unknown-owner", TTL)
                .orElseThrow();
        assertThat(store.releaseResourceWrite(known)).isFalse();
        assertThat(secondStore.releaseResourceWrite(unknown)).isTrue();

        ResourceWriteLock expiredUnknown = store.tryAcquireResourceWrite(TENANT, "*", "*", "unknown-owner",
                Duration.ofNanos(1)).orElseThrow();
        expire(expiredUnknown);
        ResourceWriteLock replacement = secondStore.tryAcquireResourceWrite(TENANT, TYPE, RESOURCE, "known-owner", TTL)
                .orElseThrow();
        assertThat(store.releaseResourceWrite(expiredUnknown)).isFalse();
        assertThat(secondStore.releaseResourceWrite(replacement)).isTrue();
    }

    @Test
    void concurrentAcquisitionOfOneResourceHasExactlyOneWinner() throws Exception {
        List<Optional<ResourceWriteLock>> results = acquireConcurrently(TYPE, RESOURCE, TYPE, RESOURCE);
        assertThat(results).filteredOn(Optional::isPresent).hasSize(1);
        ResourceWriteLock winner = results.stream().filter(Optional::isPresent).findFirst().orElseThrow().orElseThrow();
        assertThat(winner.fencingToken()).isEqualTo(1);
        assertThat(store.releaseResourceWrite(winner)).isTrue();
    }

    @Test
    void differentKnownResourcesCanBeAcquiredConcurrently() throws Exception {
        List<Optional<ResourceWriteLock>> results = acquireConcurrently(TYPE, "resource-1", TYPE, "resource-2");
        assertThat(results).allMatch(Optional::isPresent);
        List<ResourceWriteLock> locks = results.stream().map(optional -> optional.orElseThrow()).toList();
        assertThat(locks).extracting(ResourceWriteLock::fencingToken).containsExactlyInAnyOrder(1L, 2L);
        locks.forEach(store::releaseResourceWrite);
    }

    @Test
    void concurrentWildcardAndKnownAcquisitionHasExactlyOneWinnerInBothDirections() throws Exception {
        assertSingleConcurrentWinner("*", "*", TYPE, RESOURCE);
        assertSingleConcurrentWinner(TYPE, RESOURCE, "*", "*");
    }

    private void assertSingleConcurrentWinner(String firstType, String firstId, String secondType, String secondId)
            throws Exception {
        List<Optional<ResourceWriteLock>> results = acquireConcurrently(firstType, firstId, secondType, secondId);
        assertThat(results).filteredOn(Optional::isPresent).hasSize(1);
        ResourceWriteLock winner = results.stream().filter(Optional::isPresent).findFirst().orElseThrow().orElseThrow();
        assertThat(store.releaseResourceWrite(winner)).isTrue();
    }

    private List<Optional<ResourceWriteLock>> acquireConcurrently(String firstType, String firstId,
                                                                  String secondType, String secondId) throws Exception {
        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Optional<ResourceWriteLock>> first = executor.submit(() -> {
                ready.countDown();
                start.await();
                return store.tryAcquireResourceWrite(TENANT, firstType, firstId, "owner-a", TTL);
            });
            Future<Optional<ResourceWriteLock>> second = executor.submit(() -> {
                ready.countDown();
                start.await();
                return secondStore.tryAcquireResourceWrite(TENANT, secondType, secondId, "owner-b", TTL);
            });
            assertThat(ready.await(15, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            List<Optional<ResourceWriteLock>> results = new ArrayList<>();
            results.add(first.get(20, TimeUnit.SECONDS));
            results.add(second.get(20, TimeUnit.SECONDS));
            return results;
        } finally {
            start.countDown();
            executor.shutdownNow();
        }
    }
}
