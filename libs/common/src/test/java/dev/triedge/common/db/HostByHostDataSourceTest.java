package dev.triedge.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Proxy;
import java.net.SocketTimeoutException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArraySet;
import org.junit.jupiter.api.Test;

class HostByHostDataSourceTest {

    private static final String EU = "jdbc:postgresql://10.66.0.1:5431/triedge?targetServerType=primary";
    private static final String US = "jdbc:postgresql://10.66.0.2:5431/triedge?targetServerType=primary";
    private static final String AP = "jdbc:postgresql://10.66.0.3:5431/triedge?targetServerType=primary";

    private Instant now = Instant.parse("2026-12-04T12:00:00Z");
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    };
    private final Set<String> dead = new CopyOnWriteArraySet<>();
    private final Set<String> replicas = new CopyOnWriteArraySet<>();
    private final List<String> tried = new ArrayList<>();
    private final HostByHostDataSource dataSource = new HostByHostDataSource(List.of(EU, US, AP), new Properties(),
            (url, properties) -> {
                tried.add(url);
                if (dead.contains(url)) {
                    throw new SQLException("The connection attempt failed.", "08001", new SocketTimeoutException("Connect timed out"));
                }
                if (replicas.contains(url)) {
                    throw new SQLException("Could not find a server with specified targetServerType: primary");
                }
                return connection(url);
            }, clock);

    @Test
    void aMultiHostUrlIsSplitIntoOneUrlPerHostKeepingItsSettings() {
        assertThat(HostByHostDataSource.split(
                "jdbc:postgresql://10.66.0.1:5431,10.66.0.2:5431,10.66.0.3:5431/triedge?targetServerType=primary"))
                .contains(List.of(EU, US, AP));
        assertThat(HostByHostDataSource.split("jdbc:postgresql://a:1,b:2,a:1/db")).contains(List.of(
                "jdbc:postgresql://a:1/db", "jdbc:postgresql://b:2/db"));
        assertThat(HostByHostDataSource.split("jdbc:postgresql://10.66.0.1:5431/triedge")).isEmpty();
        assertThat(HostByHostDataSource.split("jdbc:h2:mem:test")).isEmpty();
    }

    @Test
    void aSilentHostDoesNotHideTheHostsAfterIt() throws SQLException {
        dead.add(EU);
        replicas.add(US);

        assertThat(dataSource.getConnection().toString()).isEqualTo(AP);
        assertThat(tried).containsExactly(EU, US, AP);
    }

    @Test
    void theLastPrimaryIsTriedFirstAndAFailedHostGoesLast() throws SQLException {
        replicas.add(EU);
        replicas.add(US);
        dataSource.getConnection();
        tried.clear();

        dataSource.getConnection();

        assertThat(tried).containsExactly(AP);
        assertThat(dataSource.order()).containsExactly(AP, EU, US);
    }

    @Test
    void aReplicaSayingItIsNotThePrimaryIsNotTreatedAsDown() throws SQLException {
        replicas.add(EU);
        dataSource.getConnection();

        assertThat(dataSource.order()).containsExactly(US, EU, AP);
    }

    @Test
    void aHostThatFailedRecentlyIsTriedOnlyAfterTheOthers() throws SQLException {
        dead.add(EU);
        replicas.add(US);
        dataSource.getConnection();
        tried.clear();
        dead.clear();
        replicas.clear();

        dataSource.getConnection();
        assertThat(tried).containsExactly(AP);
        assertThat(dataSource.order()).containsExactly(AP, US, EU);

        now = now.plus(HostByHostDataSource.FAILED_HOSTS_GO_LAST_FOR).plusSeconds(1);
        assertThat(dataSource.order()).containsExactly(AP, EU, US);
    }


    @Test
    void whenEveryHostFailsTheFirstErrorIsReportedWithTheOthers() {
        dead.add(EU);
        replicas.add(US);
        replicas.add(AP);

        assertThatThrownBy(dataSource::getConnection)
                .isInstanceOf(SQLException.class)
                .hasMessage("The connection attempt failed.")
                .satisfies(e -> assertThat(e.getSuppressed()).hasSize(2));
    }

    @Test
    void credentialsPassedByThePoolReachTheDriver() throws SQLException {
        List<Properties> seen = new ArrayList<>();
        HostByHostDataSource withUser = new HostByHostDataSource(List.of(EU, US), new Properties(), (url, properties) -> {
            seen.add(properties);
            return connection(url);
        }, clock);

        withUser.getConnection("identity_service", "secret");

        assertThat(seen.getFirst()).containsEntry("user", "identity_service").containsEntry("password", "secret");
    }

    private static Connection connection(String url) {
        return (Connection) Proxy.newProxyInstance(Connection.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> method.getName().equals("toString") ? url : null);
    }
}
