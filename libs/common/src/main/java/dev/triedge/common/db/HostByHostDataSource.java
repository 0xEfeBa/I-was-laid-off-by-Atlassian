package dev.triedge.common.db;

import java.io.IOException;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;
import javax.sql.DataSource;
import org.jspecify.annotations.Nullable;

final class HostByHostDataSource implements DataSource {

    static final Duration FAILED_HOSTS_GO_LAST_FOR = Duration.ofSeconds(10);
    private static final String PREFIX = "jdbc:postgresql://";

    @FunctionalInterface
    interface Connector {
        @Nullable Connection connect(String url, Properties properties) throws SQLException;
    }

    private final List<String> urls;
    private final Properties properties;
    private final Connector connector;
    private final Clock clock;
    private final Map<String, Instant> failedAt = new ConcurrentHashMap<>();
    private volatile @Nullable String lastGood;
    private volatile int loginTimeoutSeconds;

    HostByHostDataSource(List<String> urls, Properties properties, Connector connector, Clock clock) {
        this.urls = List.copyOf(urls);
        this.properties = properties;
        this.connector = connector;
        this.clock = clock;
    }

    static HostByHostDataSource of(List<String> urls, Properties properties) {
        return new HostByHostDataSource(urls, properties,
                (url, props) -> DriverManager.getDriver(url).connect(url, props), Clock.systemUTC());
    }

    static Optional<List<String>> split(String url) {
        if (!url.startsWith(PREFIX)) {
            return Optional.empty();
        }
        int slash = url.indexOf('/', PREFIX.length());
        String hosts = slash < 0 ? url.substring(PREFIX.length()) : url.substring(PREFIX.length(), slash);
        String rest = slash < 0 ? "/" : url.substring(slash);
        String[] each = hosts.split(",");
        if (each.length < 2) {
            return Optional.empty();
        }
        List<String> urls = new ArrayList<>();
        for (String host : each) {
            String single = PREFIX + host.trim() + rest;
            if (!urls.contains(single)) {
                urls.add(single);
            }
        }
        return Optional.of(urls);
    }

    List<String> order() {
        Instant now = clock.instant();
        String preferred = lastGood;
        List<String> healthy = new ArrayList<>();
        List<String> failed = new ArrayList<>();
        for (String url : urls) {
            Instant failure = failedAt.get(url);
            if (failure != null && now.isBefore(failure.plus(FAILED_HOSTS_GO_LAST_FOR))) {
                failed.add(url);
            } else if (url.equals(preferred)) {
                healthy.addFirst(url);
            } else {
                healthy.add(url);
            }
        }
        failed.sort(Comparator.comparing(failedAt::get));
        healthy.addAll(failed);
        return healthy;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return connect(properties);
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Properties withUser = new Properties();
        withUser.putAll(properties);
        withUser.setProperty("user", username);
        withUser.setProperty("password", password);
        return connect(withUser);
    }

    private Connection connect(Properties props) throws SQLException {
        SQLException first = null;
        for (String url : order()) {
            try {
                Connection connection = connector.connect(url, props);
                if (connection != null) {
                    lastGood = url;
                    failedAt.remove(url);
                    return connection;
                }
            } catch (SQLException e) {
                if (unreachable(e)) {
                    failedAt.put(url, clock.instant());
                }
                if (first == null) {
                    first = e;
                } else {
                    first.addSuppressed(e);
                }
            }
        }
        throw first != null ? first : new SQLException("No database host accepted the connection");
    }

    private static boolean unreachable(SQLException e) {
        for (Throwable cause = e; cause != null; cause = cause.getCause()) {
            if (cause instanceof IOException) {
                return true;
            }
        }
        String state = e.getSQLState();
        return state != null && state.startsWith("08") && !String.valueOf(e.getMessage()).contains("targetServerType");
    }

    @Override
    public @Nullable PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(@Nullable PrintWriter out) {
    }

    @Override
    public void setLoginTimeout(int seconds) {
        loginTimeoutSeconds = seconds;
    }

    @Override
    public int getLoginTimeout() {
        return loginTimeoutSeconds;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        if (type.isInstance(this)) {
            return type.cast(this);
        }
        throw new SQLException("Not a wrapper for " + type);
    }

    @Override
    public boolean isWrapperFor(Class<?> type) {
        return type.isInstance(this);
    }
}
