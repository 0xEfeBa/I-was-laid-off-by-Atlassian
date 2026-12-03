package dev.triedge.controlplane.config;

import dev.triedge.common.db.ClusterDataSources;
import dev.triedge.common.db.ClusterProperties;
import dev.triedge.common.etcd.EtcdClient;
import dev.triedge.common.etcd.EtcdCredentials;
import dev.triedge.common.http.RestClients;
import dev.triedge.controlplane.health.ControlPlaneHealth;
import dev.triedge.common.outbox.OutboxMetrics;
import dev.triedge.controlplane.render.ConfigRenderer;
import io.micrometer.core.instrument.FunctionCounter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.binder.MeterBinder;
import dev.triedge.controlplane.report.AppliedReporter;
import dev.triedge.controlplane.source.SystemTenants;
import dev.triedge.controlplane.source.TenantDirectory;
import dev.triedge.controlplane.validate.EnvoyValidator;
import dev.triedge.controlplane.validate.NamespaceOwnershipCheck;
import dev.triedge.controlplane.validate.ProcessEnvoyValidator;
import dev.triedge.controlplane.validate.ValidationService;
import dev.triedge.controlplane.xds.AckTracker;
import dev.triedge.controlplane.xds.SnapshotPublisher;
import dev.triedge.controlplane.xds.XdsServer;
import io.envoyproxy.controlplane.cache.v3.SimpleCache;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ControlPlaneProperties.class, ClusterProperties.class})
@EnableScheduling
public class ControlPlaneConfiguration {

    private static final Logger log = LoggerFactory.getLogger(ControlPlaneConfiguration.class);

    @Bean(destroyMethod = "close")
    ClusterDataSources clusterDataSources(ClusterProperties properties) {
        return new ClusterDataSources(properties.clusters());
    }

    @Bean
    TenantDirectory tenantDirectory(ClusterDataSources clusters, ControlPlaneProperties properties, JsonMapper json,
            MeterRegistry registry) {
        return new TenantDirectory(clusters, SystemTenants.load(properties.systemTenantsDir()), json, Duration.ofSeconds(2),
                properties.pollInterval(), Clock.systemUTC(), new OutboxMetrics(registry, "platform", Clock.systemUTC()));
    }

    @Bean
    ConfigRenderer configRenderer(ClusterProperties clusters, ControlPlaneProperties properties) {
        return new ConfigRenderer(clusters.region(), properties.listenerPort(), properties.sidecarHost(),
                properties.sidecarPort(), properties.remoteRegions(), properties.peerCidrs(),
                properties.tenantSourceAddress(), tracing(properties),
                new ConfigRenderer.Replicas(properties.sidecarPorts(), properties.systemReplicas()));
    }

    @Bean
    SimpleCache<String> snapshotCache() {
        return new SimpleCache<>(node -> SnapshotPublisher.GROUP);
    }

    @Bean(destroyMethod = "close")
    SnapshotPublisher snapshotPublisher(SimpleCache<String> cache, ConfigRenderer renderer, TenantDirectory directory,
            ControlPlaneProperties properties) {
        SnapshotPublisher publisher = new SnapshotPublisher(cache, renderer, directory::all, properties.coalesce());
        directory.onChange(publisher::requestPublish);
        return publisher;
    }

    @Bean
    AckTracker ackTracker(SnapshotPublisher publisher) {
        return new AckTracker(publisher::version);
    }

    @Bean
    MeterBinder xdsMetrics(SnapshotPublisher publisher, AckTracker tracker) {
        return registry -> {
            Gauge.builder("triedge.xds.version", publisher, SnapshotPublisher::version)
                    .description("Latest configuration version published to the proxies")
                    .register(registry);
            Gauge.builder("triedge.xds.connected", tracker, AckTracker::connectedNodes)
                    .description("Proxies connected to this control plane")
                    .register(registry);
            Gauge.builder("triedge.xds.synced", tracker, t -> synced(publisher, t) ? 1 : 0)
                    .description("1 when every connected proxy has accepted the latest configuration")
                    .register(registry);
            FunctionCounter.builder("triedge.xds.nacks", tracker, AckTracker::totalNacks)
                    .description("Configurations rejected by a proxy")
                    .register(registry);
            FunctionCounter.builder("triedge.xds.publish.failures", publisher, SnapshotPublisher::failures)
                    .description("Configurations that could not be built and were not published")
                    .register(registry);
        };
    }

    private static ConfigRenderer.@Nullable Tracing tracing(ControlPlaneProperties properties) {
        String collector = properties.tracingCollector();
        if (collector == null || collector.isBlank()) {
            return null;
        }
        int colon = collector.lastIndexOf(':');
        return new ConfigRenderer.Tracing(collector.substring(0, colon), Integer.parseInt(collector.substring(colon + 1)),
                properties.tracingSampling());
    }

    private static boolean synced(SnapshotPublisher publisher, AckTracker tracker) {
        SnapshotPublisher.Published latest = publisher.latest();
        return latest != null && tracker.allSynced(latest.requiredAcks());
    }

    @Bean
    XdsServer xdsServer(ControlPlaneProperties properties, SimpleCache<String> cache, AckTracker tracker,
            SnapshotPublisher publisher) {
        return new XdsServer(properties.xdsAddress(), properties.xdsPort(), cache, tracker, publisher);
    }

    @Bean
    ControlPlaneHealth controlPlaneHealth(TenantDirectory directory, XdsServer xds, ControlPlaneProperties properties) {
        return new ControlPlaneHealth(directory, xds, Clock.systemUTC(), properties.maxFollowAge());
    }

    @Bean
    AppliedReporter appliedReporter(SnapshotPublisher publisher, AckTracker tracker, ControlPlaneProperties properties,
            ClusterProperties clusters, RestClient.Builder http) {
        return new AppliedReporter(publisher, tracker,
                new EtcdClient(RestClients.create(http, properties.etcdUrl(), properties.etcdTimeout()),
                        EtcdCredentials.of(properties.etcdUsername(), properties.etcdPassword())),
                clusters.region());
    }

    @Bean
    EnvoyValidator envoyValidator(ControlPlaneProperties properties) {
        if (properties.envoyValidation()) {
            return new ProcessEnvoyValidator(properties.envoyBinary());
        }
        log.warn("Envoy validation is disabled; configurations are only checked by the schema");
        return resources -> List.of();
    }

    @Bean
    ValidationService validationService(TenantDirectory directory, ControlPlaneProperties properties,
            ConfigRenderer renderer, EnvoyValidator envoy) {
        return new ValidationService(directory, new NamespaceOwnershipCheck(properties.forbiddenBackendHosts(),
                properties.trustedBackendHosts(), NamespaceOwnershipCheck.DNS),
                renderer, envoy);
    }
}
