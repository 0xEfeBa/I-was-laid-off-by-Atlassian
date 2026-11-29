package dev.triedge.controlplane.validate;

import static org.assertj.core.api.Assertions.assertThat;

import dev.triedge.tenant.TenantSpec;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class NamespaceOwnershipCheckTest {

    private final NamespaceOwnershipCheck check = new NamespaceOwnershipCheck(List.of("identity", "postgres", "localhost"),
            List.of("echo"), NamespaceOwnershipCheckTest::resolve);

    static List<InetAddress> resolve(String host) throws UnknownHostException {
        return switch (host) {
            case "loopback.example.com" -> List.of(InetAddress.getByName("127.0.0.1"));
            case "private.example.com" -> List.of(InetAddress.getByName("10.99.0.1"));
            case "mixed.example.com" -> List.of(InetAddress.getByName("203.0.113.10"), InetAddress.getByName("172.18.0.5"));
            case "cgnat.example.com" -> List.of(InetAddress.getByName("100.64.0.1"));
            case "ula.example.com" -> List.of(InetAddress.getByName("fd00::1"));
            case "missing.example.com" -> throw new UnknownHostException(host);
            default -> List.of(InetAddress.getByName("203.0.113.10"));
        };
    }

    @ParameterizedTest
    @ValueSource(strings = {"identity", "postgres", "localhost", "db.localhost", "metadata.google.internal",
            "169.254.169.254", "127.0.0.1", "10.0.0.5", "control-plane-2", "postgres-exporter", "tri-edge-identity-1",
            "loopback.example.com", "private.example.com", "mixed.example.com", "cgnat.example.com", "ula.example.com",
            "missing.example.com"})
    void tenantsCannotPointAtPlatformOrLocalAddresses(String host) {
        assertThat(check.violations(spec(host, null))).hasSize(1);
        assertThat(check.violations(spec("api.t-shop.svc", new TenantSpec.Hook(host, 9002, false)))).hasSize(1);
    }

    @Test
    void tenantServicesAreFine() {
        assertThat(check.violations(spec("api.t-shop.svc", new TenantSpec.Hook("authz.t-shop.svc", 9002, false)))).isEmpty();
        assertThat(check.violations(spec("echo", null))).isEmpty();
    }

    private static TenantSpec spec(String backendHost, TenantSpec.Hook hook) {
        return new TenantSpec("shop", List.of("eu"), List.of("shop.test"),
                List.of(new TenantSpec.Backend("api", backendHost, 80)),
                List.of(new TenantSpec.Route("/", TenantSpec.Match.PREFIX, List.of(), "api", TenantSpec.Auth.NONE,
                        List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
                hook);
    }
}
