package dev.triedge.sidecar.routing;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public class LeaderCache implements Function<String, Optional<String>>, AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LeaderCache.class);

    private final Function<String, Optional<String>> source;
    private final List<String> clusters;
    private final Duration interval;
    private final Map<String, Optional<String>> leaders = new ConcurrentHashMap<>();
    private final Set<String> failing = ConcurrentHashMap.newKeySet();
    private @Nullable ScheduledExecutorService refresher;

    public LeaderCache(Function<String, Optional<String>> source, List<String> clusters, Duration interval) {
        this.source = source;
        this.clusters = List.copyOf(clusters);
        this.interval = interval;
    }

    public synchronized void start() {
        if (refresher != null) {
            return;
        }
        refresher = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().name("leader-refresh").daemon().factory());
        refresher.scheduleWithFixedDelay(this::refresh, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    @Override
    public Optional<String> apply(String cluster) {
        return leaders.getOrDefault(cluster, Optional.empty());
    }

    void refresh() {
        for (String cluster : clusters) {
            refresh(cluster);
        }
    }

    private void refresh(String cluster) {
        try {
            Optional<String> leader = source.apply(cluster);
            Optional<String> before = leaders.put(cluster, leader);
            if (failing.remove(cluster)) {
                log.info("The leader of {} can be looked up again: {}", cluster, leader.orElse("none"));
            } else if (before != null && !before.equals(leader)) {
                log.info("The leader of {} moved from {} to {}", cluster, before.orElse("none"), leader.orElse("none"));
            }
        } catch (RuntimeException e) {
            if (failing.add(cluster)) {
                log.warn("Could not look up the leader of {}; routing keeps using {} until etcd answers: {}", cluster,
                        apply(cluster).orElse("the home region"), e.getMessage());
            }
        }
    }

    @Override
    public synchronized void close() {
        if (refresher != null) {
            refresher.shutdownNow();
            refresher = null;
        }
    }
}
