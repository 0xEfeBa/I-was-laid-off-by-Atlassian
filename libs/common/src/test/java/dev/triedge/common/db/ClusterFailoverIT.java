package dev.triedge.common.db;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.postgresql.PostgreSQLContainer;

class ClusterFailoverIT {

    private static final PostgreSQLContainer OLD = new PostgreSQLContainer("postgres:17.11");
    private static final PostgreSQLContainer NEW = new PostgreSQLContainer("postgres:17.11");

    private record Sample(long at, boolean ok) {
    }

    @BeforeAll
    static void start() {
        OLD.start();
        NEW.start();
        readOnly(NEW, true);
    }

    @AfterAll
    static void stop() {
        OLD.stop();
        NEW.stop();
    }

    @Test
    void requestsReachTheNewPrimarySoonAfterTheOldOneFreezes() throws Exception {
        assertThat(outageAfterFailover(hosts(NEW, OLD))).isLessThan(Duration.ofSeconds(15));
    }

    @Test
    void aDeadHostAtTheFrontOfTheListDoesNotStretchTheOutage() throws Exception {
        assertThat(outageAfterFailover("10.255.255.1:5432," + hosts(NEW, OLD))).isLessThan(Duration.ofSeconds(15));
    }

    private static String hosts(PostgreSQLContainer... containers) {
        List<String> hosts = new ArrayList<>();
        for (PostgreSQLContainer container : containers) {
            hosts.add(container.getHost() + ":" + container.getMappedPort(5432));
        }
        return String.join(",", hosts);
    }

    private static Duration outageAfterFailover(String hosts) throws Exception {
        readOnly(OLD, false);
        readOnly(NEW, true);
        String url = "jdbc:postgresql://" + hosts + "/" + OLD.getDatabaseName() + "?targetServerType=primary";
        ClusterConnection cluster = new ClusterConnection(url, OLD.getUsername(), OLD.getPassword(), 8);
        ConcurrentLinkedQueue<Sample> samples = new ConcurrentLinkedQueue<>();
        AtomicBoolean running = new AtomicBoolean(true);
        ExecutorService clients = Executors.newFixedThreadPool(8);
        try (ClusterDataSources dataSources = new ClusterDataSources(Map.of("eu", cluster))) {
            JdbcClient jdbc = dataSources.jdbc("eu");
            List<Future<?>> loops = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                loops.add(clients.submit(() -> {
                    while (running.get()) {
                        boolean ok;
                        try {
                            ok = "off".equals(jdbc.sql("SHOW transaction_read_only").query(String.class).single());
                        } catch (RuntimeException e) {
                            ok = false;
                        }
                        samples.add(new Sample(System.nanoTime(), ok));
                        sleep(50);
                    }
                }));
            }
            sleep(8_000);
            samples.clear();
            sleep(2_000);
            assertThat(samples).isNotEmpty().allMatch(Sample::ok);

            long frozenAt = System.nanoTime();
            DockerClientFactory.instance().client().pauseContainerCmd(OLD.getContainerId()).exec();
            readOnly(NEW, false);
            sleep(45_000);
            running.set(false);
            for (Future<?> loop : loops) {
                loop.get(1, TimeUnit.MINUTES);
            }

            long firstSuccess = samples.stream().filter(s -> s.at() > frozenAt && s.ok()).mapToLong(Sample::at)
                    .min().orElse(Long.MAX_VALUE);
            long lastFailure = samples.stream().filter(s -> s.at() > frozenAt && !s.ok()).mapToLong(Sample::at)
                    .max().orElse(frozenAt);
            long failures = samples.stream().filter(s -> s.at() > frozenAt && !s.ok()).count();
            System.out.printf("%s: first success after %d ms, last failure after %d ms, %d failed requests%n",
                    hosts, Duration.ofNanos(firstSuccess - frozenAt).toMillis(),
                    Duration.ofNanos(lastFailure - frozenAt).toMillis(), failures);
            return Duration.ofNanos(lastFailure - frozenAt);
        } finally {
            running.set(false);
            clients.shutdownNow();
            DockerClientFactory.instance().client().unpauseContainerCmd(OLD.getContainerId()).exec();
        }
    }

    private static void readOnly(PostgreSQLContainer container, boolean readOnly) {
        try {
            container.execInContainer("psql", "-U", container.getUsername(), "-d", container.getDatabaseName(), "-c",
                    "ALTER SYSTEM SET default_transaction_read_only = " + (readOnly ? "on" : "off"));
            container.execInContainer("psql", "-U", container.getUsername(), "-d", container.getDatabaseName(), "-c",
                    "SELECT pg_reload_conf()");
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
