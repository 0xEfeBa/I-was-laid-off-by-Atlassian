package dev.triedge.sidecar.directory;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class PrimaryPatLookupTest {

    private static final Duration DEADLINE = Duration.ofMillis(150);
    private static final Duration REMEMBER = Duration.ofSeconds(5);

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-04T12:00:00Z"));
    private final UUID userId = UUID.randomUUID();
    private final PatLookup.Found found = new PatLookup.Found(
            new IdentityIndex.PatEntry(UUID.randomUUID(), userId, List.of("edge:read"), null),
            new IdentityIndex.UserEntry(userId, "efe", "USER", "ap", false, 1));

    @Test
    void findsATokenInWhicheverClusterHoldsIt() {
        PrimaryPatLookup lookup = lookup(Map.of(
                "eu", hash -> Optional.empty(),
                "ap", hash -> hash.equals("abcd") ? Optional.of(found) : Optional.empty()), 4);

        assertThat(lookup.find("abcd")).contains(found);
    }

    @Test
    void anUnknownTokenIsRememberedForAShortWhile() {
        AtomicInteger asked = new AtomicInteger();
        PrimaryPatLookup lookup = lookup(Map.of("eu", hash -> {
            asked.incrementAndGet();
            return Optional.empty();
        }), 4);

        assertThat(lookup.find("abcd")).isEmpty();
        assertThat(lookup.find("abcd")).isEmpty();
        assertThat(asked).hasValue(1);

        clock.advance(REMEMBER.plusMillis(1));
        assertThat(lookup.find("abcd")).isEmpty();
        assertThat(asked).hasValue(2);
    }

    @Test
    void aSlowClusterNeitherHoldsTheRequestNorMarksTheTokenUnknown() {
        AtomicInteger asked = new AtomicInteger();
        PrimaryPatLookup lookup = lookup(Map.of(
                "eu", hash -> Optional.empty(),
                "ap", hash -> {
                    asked.incrementAndGet();
                    sleep(Duration.ofSeconds(2));
                    return Optional.of(found);
                }), 4);

        long started = System.nanoTime();
        assertThat(lookup.find("abcd")).isEmpty();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(1));

        lookup.find("abcd");
        assertThat(asked).hasValue(2);
    }

    @Test
    void aFailingClusterDoesNotMarkTheTokenUnknown() {
        AtomicInteger asked = new AtomicInteger();
        PrimaryPatLookup lookup = lookup(Map.of("eu", hash -> {
            asked.incrementAndGet();
            throw new IllegalStateException("primary is down");
        }), 4);

        assertThat(lookup.find("abcd")).isEmpty();
        assertThat(lookup.find("abcd")).isEmpty();
        assertThat(asked).hasValue(2);
    }

    @Test
    void tooManyLookupsAtOnceAreRefusedWithoutAskingTheDatabase() throws Exception {
        CountDownLatch inside = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger asked = new AtomicInteger();
        PrimaryPatLookup lookup = new PrimaryPatLookup(Map.of("eu", hash -> {
            asked.incrementAndGet();
            inside.countDown();
            await(release);
            return Optional.empty();
        }), Duration.ofSeconds(5), 1, REMEMBER, clock);

        Thread first = Thread.startVirtualThread(() -> lookup.find("first"));
        inside.await();

        assertThat(lookup.find("second")).isEmpty();
        assertThat(asked).hasValue(1);

        release.countDown();
        first.join();
        lookup.close();
    }

    private PrimaryPatLookup lookup(Map<String, PrimaryPatLookup.Query> clusters, int inFlight) {
        return new PrimaryPatLookup(clusters, DEADLINE, inFlight, REMEMBER, clock);
    }

    private static void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static final class MutableClock extends Clock {

        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
