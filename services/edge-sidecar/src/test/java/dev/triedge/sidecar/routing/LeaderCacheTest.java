package dev.triedge.sidecar.routing;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class LeaderCacheTest {

    private final Map<String, Optional<String>> etcd = new ConcurrentHashMap<>();
    private final AtomicInteger lookups = new AtomicInteger();
    private volatile boolean etcdDown;
    private final LeaderCache cache = new LeaderCache(cluster -> {
        lookups.incrementAndGet();
        if (etcdDown) {
            throw new IllegalStateException("etcd is down");
        }
        return etcd.getOrDefault(cluster, Optional.empty());
    }, List.of("eu", "us", "ap"), Duration.ofSeconds(1));

    @Test
    void aRequestNeverLooksTheLeaderUpItself() {
        etcd.put("eu", Optional.of("us"));

        assertThat(cache.apply("eu")).isEmpty();
        assertThat(lookups).hasValue(0);

        cache.refresh();

        assertThat(cache.apply("eu")).contains("us");
        assertThat(cache.apply("eu")).contains("us");
        assertThat(lookups).hasValue(3);
    }

    @Test
    void aRefreshFollowsTheLeaderWhenItMoves() {
        etcd.put("ap", Optional.of("ap"));
        cache.refresh();
        etcd.put("ap", Optional.of("eu"));
        cache.refresh();

        assertThat(cache.apply("ap")).contains("eu");
    }

    @Test
    void aClusterWithoutALeaderIsForgotten() {
        etcd.put("us", Optional.of("us"));
        cache.refresh();
        etcd.remove("us");
        cache.refresh();

        assertThat(cache.apply("us")).isEmpty();
    }

    @Test
    void whileEtcdIsDownTheLastKnownLeaderIsKept() {
        etcd.put("ap", Optional.of("eu"));
        cache.refresh();
        etcdDown = true;
        cache.refresh();
        cache.refresh();

        assertThat(cache.apply("ap")).contains("eu");
        assertThat(cache.apply("us")).isEmpty();

        etcdDown = false;
        etcd.put("ap", Optional.of("ap"));
        cache.refresh();

        assertThat(cache.apply("ap")).contains("ap");
    }

    @Test
    void onlyTheConfiguredClustersAreLookedUp() {
        etcd.put("sa", Optional.of("sa"));
        cache.refresh();

        assertThat(cache.apply("sa")).isEmpty();
        assertThat(lookups).hasValue(3);
    }

    @Test
    void requestsDoNotWaitForASlowLookup() throws InterruptedException {
        CountDownLatch slow = new CountDownLatch(1);
        CountDownLatch looking = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        LeaderCache waiting = new LeaderCache(cluster -> {
            if (calls.incrementAndGet() > 1) {
                looking.countDown();
                await(slow);
            }
            return Optional.of("us");
        }, List.of("eu"), Duration.ofSeconds(1));
        waiting.refresh();
        Thread refresher = Thread.ofVirtual().start(waiting::refresh);
        assertThat(looking.await(5, TimeUnit.SECONDS)).isTrue();

        long started = System.nanoTime();
        assertThat(waiting.apply("eu")).contains("us");
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofMillis(50));

        slow.countDown();
        refresher.join();
    }

    @Test
    void startedCacheRefreshesInTheBackground() throws InterruptedException {
        etcd.put("eu", Optional.of("eu"));
        LeaderCache running = new LeaderCache(cluster -> etcd.getOrDefault(cluster, Optional.empty()),
                List.of("eu"), Duration.ofMillis(20));
        try {
            running.start();
            waitUntil(() -> running.apply("eu").equals(Optional.of("eu")));
            etcd.put("eu", Optional.of("us"));
            waitUntil(() -> running.apply("eu").equals(Optional.of("us")));
        } finally {
            running.close();
        }
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("condition met within 5 s").isLessThan(deadline);
            Thread.sleep(10);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
