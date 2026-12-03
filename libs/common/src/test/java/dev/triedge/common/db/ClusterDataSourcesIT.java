package dev.triedge.common.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.zaxxer.hikari.HikariDataSource;
import dev.triedge.common.testing.TestDatabase;
import java.sql.Connection;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessException;

class ClusterDataSourcesIT {

    @Test
    void connectsToEveryConfiguredCluster() {
        Map<String, ClusterConnection> clusters = new LinkedHashMap<>();
        clusters.put("eu", TestDatabase.connection(2));
        clusters.put("us", TestDatabase.connection(2));

        try (ClusterDataSources dataSources = new ClusterDataSources(clusters)) {
            assertThat(dataSources.clusters()).containsExactly("eu", "us");
            for (String cluster : dataSources.clusters()) {
                assertThat(dataSources.jdbc(cluster).sql("SELECT 1").query(Integer.class).single()).isEqualTo(1);
            }
        }
    }

    @Test
    void unreachableClusterDoesNotBlockStartup() {
        ClusterConnection down = new ClusterConnection("jdbc:postgresql://127.0.0.1:1/none", "u", "p", 1);

        try (ClusterDataSources dataSources = new ClusterDataSources(Map.of("ap", down))) {
            ((HikariDataSource) dataSources.dataSource("ap")).setConnectionTimeout(250);
            assertThatThrownBy(() -> dataSources.jdbc("ap").sql("SELECT 1").query(Integer.class).single())
                    .isInstanceOf(DataAccessException.class);
        }
    }

    @Test
    void aSilentHostAtTheFrontOfTheListDoesNotHideTheOthers() {
        ClusterConnection base = TestDatabase.connection(1);
        String url = base.url().replace("jdbc:postgresql://", "jdbc:postgresql://10.255.255.1:5432,");
        ClusterConnection behindADeadHost = new ClusterConnection(url, base.username(), base.password(), 1);

        try (ClusterDataSources dataSources = new ClusterDataSources(Map.of("eu", behindADeadHost))) {
            long started = System.nanoTime();
            assertThat(dataSources.jdbc("eu").sql("SELECT 1").query(Integer.class).single()).isEqualTo(1);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(4));
        }
    }

    @Test
    void queriesThatHangAreCutOff() {
        ClusterConnection base = TestDatabase.connection(1);
        String url = base.url() + (base.url().contains("?") ? "&" : "?") + "socketTimeout=1";
        ClusterConnection impatient = new ClusterConnection(url, base.username(), base.password(), 1);

        try (ClusterDataSources dataSources = new ClusterDataSources(Map.of("eu", impatient))) {
            long started = System.nanoTime();
            assertThatThrownBy(() -> dataSources.jdbc("eu").sql("SELECT pg_sleep(10)").query(Object.class).single())
                    .isInstanceOf(DataAccessException.class);
            assertThat(Duration.ofNanos(System.nanoTime() - started)).isLessThan(Duration.ofSeconds(5));
        }
    }

    @Test
    void everyPoolHasTimeouts() {
        try (ClusterDataSources dataSources = new ClusterDataSources(Map.of("eu", TestDatabase.connection(1)))) {
            HikariDataSource pool = (HikariDataSource) dataSources.dataSource("eu");

            assertThat(pool.getConnectionTimeout()).isEqualTo(5_000);
            assertThat(pool.getValidationTimeout()).isEqualTo(1_000);
            assertThat(pool.getKeepaliveTime()).isEqualTo(30_000);
            assertThat(pool.getDataSourceProperties())
                    .containsEntry("connectTimeout", "2")
                    .containsEntry("socketTimeout", "10")
                    .containsEntry("tcpKeepAlive", "true")
                    .containsEntry("hostRecheckSeconds", "2");
        }
    }

    @Test
    void theDriverReallyUsesTheTimeouts() throws Exception {
        try (ClusterDataSources dataSources = new ClusterDataSources(Map.of("eu", TestDatabase.connection(1)));
                Connection connection = dataSources.dataSource("eu").getConnection()) {
            assertThat(connection.getNetworkTimeout()).isEqualTo(10_000);
        }
    }

    @Test
    void closeShutsDownEveryPool() {
        ClusterDataSources dataSources = new ClusterDataSources(Map.of("eu", TestDatabase.connection(1)));
        HikariDataSource pool = (HikariDataSource) dataSources.dataSource("eu");

        dataSources.close();

        assertThat(pool.isClosed()).isTrue();
    }

    @Test
    void rejectsUnknownClusterAndEmptyConfiguration() {
        try (ClusterDataSources dataSources = new ClusterDataSources(Map.of("eu", TestDatabase.connection(1)))) {
            assertThatThrownBy(() -> dataSources.jdbc("mars")).isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> dataSources.dataSource("mars")).isInstanceOf(IllegalArgumentException.class);
        }
        assertThatThrownBy(() -> new ClusterDataSources(Map.of())).isInstanceOf(IllegalArgumentException.class);
    }
}
