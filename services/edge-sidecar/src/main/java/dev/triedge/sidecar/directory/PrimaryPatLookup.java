package dev.triedge.sidecar.directory;

import dev.triedge.common.db.ClusterDataSources;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;

public class PrimaryPatLookup implements PatLookup, AutoCloseable {

    public interface Query {
        Optional<Found> find(String tokenHash);
    }

    private static final Logger log = LoggerFactory.getLogger(PrimaryPatLookup.class);
    private static final int MAX_REMEMBERED = 10_000;

    private final Map<String, Query> clusters;
    private final Duration deadline;
    private final Semaphore inFlight;
    private final Duration rememberMissing;
    private final Clock clock;
    private final Map<String, Instant> missing = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final @Nullable ClusterDataSources resources;

    public PrimaryPatLookup(Map<String, Query> clusters, Duration deadline, int maxInFlight, Duration rememberMissing,
            Clock clock) {
        this(clusters, deadline, maxInFlight, rememberMissing, clock, null);
    }

    private PrimaryPatLookup(Map<String, Query> clusters, Duration deadline, int maxInFlight,
            Duration rememberMissing, Clock clock, @Nullable ClusterDataSources resources) {
        this.resources = resources;
        this.clusters = Map.copyOf(clusters);
        this.deadline = deadline;
        this.inFlight = new Semaphore(maxInFlight);
        this.rememberMissing = rememberMissing;
        this.clock = clock;
    }

    public static PrimaryPatLookup of(ClusterDataSources primaries, Duration deadline, int maxInFlight,
            Duration rememberMissing, Clock clock) {
        Map<String, Query> queries = new LinkedHashMap<>();
        for (String cluster : primaries.clusters()) {
            JdbcClient jdbc = primaries.jdbc(cluster);
            queries.put(cluster, tokenHash -> query(jdbc, tokenHash));
        }
        return new PrimaryPatLookup(queries, deadline, maxInFlight, rememberMissing, clock, primaries);
    }

    @Override
    public Optional<Found> find(String tokenHash) {
        Instant until = missing.get(tokenHash);
        if (until != null) {
            if (until.isAfter(clock.instant())) {
                return Optional.empty();
            }
            missing.remove(tokenHash, until);
        }
        if (!inFlight.tryAcquire()) {
            return Optional.empty();
        }
        try {
            return ask(tokenHash);
        } finally {
            inFlight.release();
        }
    }

    private Optional<Found> ask(String tokenHash) {
        List<CompletableFuture<Optional<Found>>> answers = new ArrayList<>();
        for (Query query : clusters.values()) {
            answers.add(CompletableFuture.supplyAsync(() -> query.find(tokenHash), executor));
        }
        long stopAt = System.nanoTime() + deadline.toNanos();
        boolean everyClusterAnswered = true;
        for (CompletableFuture<Optional<Found>> answer : answers) {
            try {
                Optional<Found> found = answer.get(Math.max(0, stopAt - System.nanoTime()), TimeUnit.NANOSECONDS);
                if (found.isPresent()) {
                    answers.forEach(other -> other.cancel(true));
                    return found;
                }
            } catch (TimeoutException | ExecutionException e) {
                everyClusterAnswered = false;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Optional.empty();
            }
        }
        if (everyClusterAnswered) {
            remember(tokenHash);
        } else {
            log.debug("Not every cluster answered for an unknown token within {}", deadline);
        }
        return Optional.empty();
    }

    private void remember(String tokenHash) {
        if (missing.size() >= MAX_REMEMBERED) {
            Instant now = clock.instant();
            missing.values().removeIf(until -> !until.isAfter(now));
            if (missing.size() >= MAX_REMEMBERED) {
                missing.clear();
            }
        }
        missing.put(tokenHash, clock.instant().plus(rememberMissing));
    }

    private static Optional<Found> query(JdbcClient jdbc, String tokenHash) {
        return jdbc.sql("""
                SELECT p.id, p.user_id, p.scopes, p.expires_at,
                       u.username, u.role, u.home_region, u.banned_at IS NOT NULL AS banned, u.version
                FROM identity.personal_access_tokens p
                JOIN identity.users u ON u.id = p.user_id
                WHERE p.token_hash = :hash AND p.revoked_at IS NULL
                """)
                .param("hash", HexFormat.of().parseHex(tokenHash))
                .query((row, n) -> {
                    OffsetDateTime expiresAt = row.getObject("expires_at", OffsetDateTime.class);
                    UUID userId = row.getObject("user_id", UUID.class);
                    return new Found(
                            new IdentityIndex.PatEntry(row.getObject("id", UUID.class), userId,
                                    Arrays.asList((String[]) row.getArray("scopes").getArray()),
                                    expiresAt == null ? null : expiresAt.toInstant()),
                            new IdentityIndex.UserEntry(userId, row.getString("username"), row.getString("role"),
                                    row.getString("home_region"), row.getBoolean("banned"), row.getLong("version")));
                })
                .optional();
    }

    @Override
    public void close() {
        executor.shutdownNow();
        if (resources != null) {
            resources.close();
        }
    }
}
