package dev.triedge.regionloss;

import java.io.IOException;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

final class RemoteRegions implements Regions {

    static final String PREFIX = "triedge.remote.";

    private static final String OPTIONS = "/postgres?targetServerType=primary&connectTimeout=10&loginTimeout=15&socketTimeout=30";

    private final String everyMember;
    private final String survivors;
    private final String lost;
    private final String password;
    private final List<String> killCommand;
    private long lostAt;

    private RemoteRegions(Map<String, String> members, String lost, String password, List<String> killCommand) {
        if (!members.containsKey(lost)) {
            throw new IllegalArgumentException("Cannot lose unknown region " + lost);
        }
        this.everyMember = String.join(",", members.values());
        this.survivors = members.entrySet().stream()
                .filter(member -> !member.getKey().equals(lost))
                .map(Map.Entry::getValue)
                .collect(Collectors.joining(","));
        this.lost = lost;
        this.password = password;
        this.killCommand = killCommand;
    }

    static RemoteRegions fromSystemProperties() {
        Map<String, String> members = new LinkedHashMap<>();
        for (String region : List.of("eu", "us", "ap")) {
            members.put(region, property(region));
        }
        return new RemoteRegions(members, System.getProperty(PREFIX + "lose", "eu"), property("password"),
                List.of(property("kill").split(" ")));
    }

    @Override
    public Connection primary() throws SQLException {
        return connect(everyMember);
    }

    @Override
    public void losePrimaryRegion() {
        try {
            Process process = new ProcessBuilder(killCommand).inheritIO().start();
            if (!process.waitFor(2, TimeUnit.MINUTES) || process.exitValue() != 0) {
                throw new IllegalStateException("Could not power off the primary region: " + killCommand);
            }
            lostAt = System.nanoTime();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Override
    public Connection failOver() throws SQLException {
        long deadline = System.nanoTime() + Duration.ofMinutes(3).toNanos();
        SQLException last = null;
        while (System.nanoTime() < deadline) {
            try {
                Connection promoted = connect(survivors);
                System.out.printf("a new primary took over %d seconds after %s went down%n",
                        Duration.ofNanos(System.nanoTime() - lostAt).toSeconds(), lost);
                return promoted;
            } catch (SQLException e) {
                last = e;
                sleep();
            }
        }
        throw new SQLException("No primary was elected within three minutes", last);
    }

    private Connection connect(String members) throws SQLException {
        return DriverManager.getConnection("jdbc:postgresql://" + members + OPTIONS, "postgres", password);
    }

    private static void sleep() {
        try {
            Thread.sleep(Duration.ofSeconds(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static String property(String name) {
        String value = System.getProperty(PREFIX + name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Missing system property " + PREFIX + name);
        }
        return value;
    }
}
