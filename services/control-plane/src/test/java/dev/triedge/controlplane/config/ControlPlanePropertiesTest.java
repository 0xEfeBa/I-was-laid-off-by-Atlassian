package dev.triedge.controlplane.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

class ControlPlanePropertiesTest {

    @Test
    void secondCopiesAreReadFromTheEnvironment() {
        ControlPlaneProperties properties = bind(Map.of(
                "triedge.control-plane.etcd-url", "http://127.0.0.1:2379",
                "triedge.control-plane.sidecar-ports", "9001,9002",
                "triedge.control-plane.system-replicas.identity", "identity:8131",
                "triedge.control-plane.system-replicas.broker", "broker:8111"));

        assertThat(properties.sidecarPorts()).containsExactly(9001, 9002);
        assertThat(properties.systemReplicas())
                .containsEntry("identity", List.of("identity:8131"))
                .containsEntry("broker", List.of("broker:8111"));
    }

    @Test
    void mapsAreReadFromTheEnvironmentVariablesTheDeploymentSets() {
        MutablePropertySources sources = new MutablePropertySources();
        sources.addFirst(new SystemEnvironmentPropertySource(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                Map.of("TRIEDGE_CONTROL_PLANE_ETCD_URL", "http://127.0.0.1:2379",
                        "TRIEDGE_CONTROLPLANE_REMOTEREGIONS_EU", "10.66.0.1",
                        "TRIEDGE_CONTROLPLANE_SYSTEMREPLICAS_IDENTITY", "identity:8131",
                        "TRIEDGE_CONTROLPLANE_SYSTEMREPLICAS_BROKER", "broker:8111")));

        ControlPlaneProperties properties = new Binder(ConfigurationPropertySources.from(sources))
                .bindOrCreate("triedge.control-plane", ControlPlaneProperties.class);

        assertThat(properties.remoteRegions()).containsEntry("eu", "10.66.0.1");
        assertThat(properties.systemReplicas())
                .containsEntry("identity", List.of("identity:8131"))
                .containsEntry("broker", List.of("broker:8111"));
    }

    @Test
    void withoutSettingsThereAreNoSecondCopies() {
        ControlPlaneProperties properties = bind(Map.of("triedge.control-plane.etcd-url", "http://127.0.0.1:2379"));

        assertThat(properties.sidecarPorts()).isEmpty();
        assertThat(properties.systemReplicas()).isEmpty();
    }

    private static ControlPlaneProperties bind(Map<String, String> values) {
        return new Binder(new MapConfigurationPropertySource(values))
                .bindOrCreate("triedge.control-plane", ControlPlaneProperties.class);
    }
}
