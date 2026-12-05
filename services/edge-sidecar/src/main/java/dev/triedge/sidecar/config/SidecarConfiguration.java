package dev.triedge.sidecar.config;

import dev.triedge.common.db.ClusterConnection;
import dev.triedge.common.db.ClusterDataSources;
import dev.triedge.common.db.ClusterProperties;
import dev.triedge.common.etcd.EtcdClient;
import dev.triedge.common.etcd.EtcdCredentials;
import dev.triedge.common.http.RestClients;
import dev.triedge.common.outbox.OutboxMetrics;
import dev.triedge.common.region.LeaderResolver;
import dev.triedge.sidecar.auth.JwksProvider;
import dev.triedge.sidecar.auth.JwtValidator;
import dev.triedge.sidecar.auth.PatValidator;
import dev.triedge.sidecar.authz.AuthPolicy;
import dev.triedge.sidecar.directory.IdentityDirectory;
import dev.triedge.sidecar.directory.IdentityEventApplier;
import dev.triedge.sidecar.directory.IdentityIndex;
import dev.triedge.sidecar.directory.InitialLoader;
import dev.triedge.sidecar.directory.PatLookup;
import dev.triedge.sidecar.directory.PrimaryPatLookup;
import dev.triedge.sidecar.grpc.AuthorizationService;
import dev.triedge.sidecar.grpc.GrpcServer;
import dev.triedge.sidecar.grpc.Warmup;
import dev.triedge.sidecar.hooks.HeaderAllowlist;
import dev.triedge.sidecar.hooks.HookChannels;
import dev.triedge.sidecar.hooks.HookClient;
import dev.triedge.sidecar.routing.LeaderCache;
import dev.triedge.sidecar.routing.PlatformRouting;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.availability.AvailabilityChangeEvent;
import org.springframework.boot.availability.ReadinessState;
import org.springframework.context.ApplicationListener;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({SidecarProperties.class, ClusterProperties.class})
@EnableScheduling
public class SidecarConfiguration {

    static final Duration PAT_LOOKUP_DEADLINE = Duration.ofMillis(150);
    static final int PAT_LOOKUP_IN_FLIGHT = 16;
    static final Duration PAT_LOOKUP_REMEMBER_MISSING = Duration.ofSeconds(5);
    static final int PAT_LOOKUP_POOL = 2;

    @Bean(destroyMethod = "close")
    ClusterDataSources clusterDataSources(ClusterProperties properties) {
        return new ClusterDataSources(properties.clusters());
    }

    @Bean(destroyMethod = "close")
    PrimaryPatLookup primaryPatLookup(ClusterProperties properties, Clock clock) {
        Map<String, ClusterConnection> primaries = new LinkedHashMap<>();
        properties.clusters().forEach((name, connection) -> primaries.put(name, new ClusterConnection(
                primary(connection.url()), connection.username(), connection.password(), PAT_LOOKUP_POOL)));
        return PrimaryPatLookup.of(new ClusterDataSources(primaries), PAT_LOOKUP_DEADLINE, PAT_LOOKUP_IN_FLIGHT,
                PAT_LOOKUP_REMEMBER_MISSING, clock);
    }

    static String primary(String url) {
        if (url.contains("targetServerType=")) {
            return url.replaceAll("targetServerType=[A-Za-z]+", "targetServerType=primary");
        }
        return url + (url.contains("?") ? "&" : "?") + "targetServerType=primary";
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    @Bean
    IdentityDirectory identityDirectory(ClusterDataSources clusters, IdentityIndex index, JsonMapper json, Clock clock,
            MeterRegistry registry, SidecarProperties properties) {
        return new IdentityDirectory(clusters, new InitialLoader(index), new IdentityEventApplier(index, json),
                Duration.ofSeconds(2), properties.pollInterval(), clock, new OutboxMetrics(registry, "identity", clock));
    }

    @Bean
    JwksProvider jwksProvider(SidecarProperties properties, Clock clock, RestClient.Builder http) {
        return new JwksProvider(RestClients.create(http, properties.jwksTimeout()), properties.jwksUrl(),
                properties.jwksMinRefresh(), clock);
    }

    @Bean
    AuthPolicy authPolicy(JwksProvider jwks, SidecarProperties properties, IdentityIndex index, PatLookup lookup,
            Clock clock) {
        return new AuthPolicy(new JwtValidator(jwks, properties.issuer(), clock), new PatValidator(index, lookup, clock), index);
    }

    @Bean(destroyMethod = "close")
    HookClient hookClient(SidecarProperties properties) {
        return new HookClient(target -> HookChannels.create(target, properties.hookSourceAddress()),
                properties.hookTimeout());
    }

    @Bean(initMethod = "start", destroyMethod = "close")
    @ConditionalOnProperty(prefix = "triedge.sidecar", name = "etcd-url")
    LeaderCache leaderCache(SidecarProperties properties, ClusterProperties clusters, RestClient.Builder http) {
        LeaderResolver leaders = new LeaderResolver(
                new EtcdClient(RestClients.create(http, properties.etcdUrl(), properties.etcdTimeout()),
                        EtcdCredentials.of(properties.etcdUsername(), properties.etcdPassword())),
                properties.leaderNamespace());
        return new LeaderCache(leaders::leaderRegionHint, List.copyOf(clusters.clusters().keySet()),
                properties.leaderRefreshInterval());
    }

    @Bean
    PlatformRouting platformRouting(ClusterProperties clusters, ObjectProvider<LeaderCache> leaders) {
        LeaderCache cache = leaders.getIfAvailable();
        return cache == null ? new PlatformRouting(clusters.region()) : new PlatformRouting(clusters.region(), cache);
    }

    @Bean
    AuthorizationService authorizationService(AuthPolicy policy, HookClient hooks, PlatformRouting routing) {
        return new AuthorizationService(policy, routing, hooks, new HeaderAllowlist());
    }

    @Bean
    ApplicationListener<AvailabilityChangeEvent<ReadinessState>> refuseAuthorizationWhenDraining(GrpcServer server) {
        return event -> {
            if (event.getState() == ReadinessState.REFUSING_TRAFFIC) {
                server.refuseTraffic();
            }
        };
    }

    @Bean
    GrpcServer grpcServer(SidecarProperties properties, AuthorizationService service) {
        return new GrpcServer(properties.grpcAddress(), properties.grpcPort(), service, properties.grpcThreads(),
                new Warmup(service, 200));
    }
}
