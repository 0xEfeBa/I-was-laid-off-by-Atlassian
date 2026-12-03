package dev.triedge.controlplane;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.rpc.Code;
import com.google.rpc.Status;
import com.sun.net.httpserver.HttpServer;
import dev.triedge.controlplane.render.ConfigRenderer;
import dev.triedge.controlplane.source.ActiveTenant;
import dev.triedge.controlplane.xds.AckTracker;
import dev.triedge.controlplane.xds.SnapshotPublisher;
import dev.triedge.controlplane.xds.XdsServer;
import dev.triedge.tenant.TenantSpec;
import io.envoyproxy.controlplane.cache.v3.SimpleCache;
import io.envoyproxy.envoy.service.auth.v3.AuthorizationGrpc;
import io.envoyproxy.envoy.service.auth.v3.CheckRequest;
import io.envoyproxy.envoy.service.auth.v3.CheckResponse;
import io.envoyproxy.envoy.service.auth.v3.OkHttpResponse;
import io.grpc.Server;
import io.grpc.health.v1.HealthCheckResponse;
import io.grpc.protobuf.services.HealthStatusManager;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.StreamObserver;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.Testcontainers;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.images.builder.Transferable;

class EnvoyReplicasIT {

    private static final String HOST = "host.testcontainers.internal";
    private static final String BOOTSTRAP = """
            node: { id: envoy-replicas, cluster: edge }
            admin:
              address: { socket_address: { address: 0.0.0.0, port_value: 9901 } }
            dynamic_resources:
              ads_config:
                api_type: DELTA_GRPC
                transport_api_version: V3
                grpc_services: [{ envoy_grpc: { cluster_name: xds } }]
              cds_config: { ads: {}, resource_api_version: V3 }
              lds_config: { ads: {}, resource_api_version: V3 }
            static_resources:
              clusters:
                - name: xds
                  type: STRICT_DNS
                  typed_extension_protocol_options:
                    envoy.extensions.upstreams.http.v3.HttpProtocolOptions:
                      "@type": type.googleapis.com/envoy.extensions.upstreams.http.v3.HttpProtocolOptions
                      explicit_http_config: { http2_protocol_options: {} }
                  load_assignment:
                    cluster_name: xds
                    endpoints: [{ lb_endpoints: [{ endpoint: { address: { socket_address: { address: %s, port_value: %d } } } }] }]
            """;

    private static final HttpClient http = HttpClient.newHttpClient();
    private static final int[] sidecarPorts = new int[2];
    private static final Server[] sidecars = new Server[2];
    private static final HealthStatusManager[] healths = new HealthStatusManager[2];
    private static HttpServer upstream;
    private static final int[] backendPorts = new int[2];
    private static final HttpServer[] backends = new HttpServer[2];
    private static final HttpServer[] readiness = new HttpServer[2];
    private static final boolean[] ready = {true, true};
    private static XdsServer xds;
    private static SnapshotPublisher publisher;
    private static GenericContainer<?> envoy;

    @BeforeAll
    static void start() throws IOException {
        sidecarPorts[0] = freePort();
        sidecarPorts[1] = freePort();
        sidecars[0] = sidecar(0);
        sidecars[1] = sidecar(1);
        upstream = HttpServer.create(new InetSocketAddress("0.0.0.0", 0), 0);
        upstream.createContext("/", exchange -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();

        for (int i = 0; i < 2; i++) {
            backendPorts[i] = portWithFreeManagementPort();
            backends[i] = backend(i);
            readiness[i] = readiness(i);
        }

        int xdsPort = freePort();
        Testcontainers.exposeHostPorts(xdsPort, sidecarPorts[0], sidecarPorts[1], upstream.getAddress().getPort(),
                backendPorts[0], backendPorts[1], backendPorts[0] + 1000, backendPorts[1] + 1000);
        ConfigRenderer renderer = new ConfigRenderer("eu", 10000, HOST, sidecarPorts[0], Map.of(), List.of(), null, null,
                new ConfigRenderer.Replicas(List.of(sidecarPorts[0], sidecarPorts[1]),
                        Map.of("web", List.of(HOST + ":" + backendPorts[1]))));
        TenantSpec platform = new TenantSpec("platform", List.of("eu"), List.of("platform.test"),
                List.of(new TenantSpec.Backend("web", HOST, backendPorts[0])),
                List.of(new TenantSpec.Route("/", TenantSpec.Match.PREFIX, List.of(), "web", TenantSpec.Auth.NONE,
                        List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
                null);
        List<ActiveTenant> tenants = List.of(TestTenants.tenant("shop", "shop.test", HOST, upstream.getAddress().getPort()),
                new ActiveTenant(java.util.UUID.randomUUID(), "platform", 1, platform, true));
        SimpleCache<String> cache = new SimpleCache<>(node -> SnapshotPublisher.GROUP);
        publisher = new SnapshotPublisher(cache, renderer, () -> tenants, Duration.ofMillis(100));
        xds = new XdsServer(xdsPort, cache, new AckTracker(publisher::version), publisher);
        xds.start();

        envoy = new GenericContainer<>("envoyproxy/envoy:v1.39.4")
                .withCopyToContainer(Transferable.of(BOOTSTRAP.formatted(HOST, xdsPort)), "/etc/envoy/envoy.yaml")
                .withCommand("-c", "/etc/envoy/envoy.yaml", "--log-level", "warn")
                .withExposedPorts(10000, 9901)
                .waitingFor(Wait.forHttp("/ready").forPort(9901));
        envoy.start();
    }

    @AfterAll
    static void stop() {
        if (envoy != null) {
            envoy.stop();
        }
        if (xds != null) {
            xds.stop();
        }
        if (publisher != null) {
            publisher.close();
        }
        for (Server sidecar : sidecars) {
            if (sidecar != null) {
                sidecar.shutdownNow();
            }
        }
        if (upstream != null) {
            upstream.stop(0);
        }
        for (HttpServer server : backends) {
            if (server != null) {
                server.stop(0);
            }
        }
        for (HttpServer server : readiness) {
            if (server != null) {
                server.stop(0);
            }
        }
    }

    @Test
    void aGracefulRestartOfEachSidecarInTurnLosesNoRequest() throws Exception {
        eventually200();

        for (int restarting = 0; restarting < 2; restarting++) {
            healths[restarting].setStatus("", HealthCheckResponse.ServingStatus.NOT_SERVING);
            Thread.sleep(3_000);
            sidecars[restarting].shutdown().awaitTermination(5, TimeUnit.SECONDS);

            assertThat(statuses(100)).as("statuses while sidecar %d restarts", restarting).containsOnly(200);

            sidecars[restarting] = sidecar(restarting);
            Thread.sleep(3_000);
        }
    }

    @Test
    void aCrashedSidecarIsRoutedAroundWithinASecond() throws Exception {
        eventually200();

        sidecars[0].shutdownNow().awaitTermination(5, TimeUnit.SECONDS);
        List<Integer> statuses = statuses(100);

        assertThat(statuses.stream().filter(status -> status != 200).count()).isLessThanOrEqualTo(3);
        assertThat(statuses.subList(10, 100)).containsOnly(200);

        sidecars[0] = sidecar(0);
        Thread.sleep(3_000);
    }

    @Test
    void aGracefulRestartOfEachPlatformBackendInTurnLosesNoRequest() throws Exception {
        eventually200("platform.test");

        for (int restarting = 0; restarting < 2; restarting++) {
            ready[restarting] = false;
            Thread.sleep(3_000);
            backends[restarting].stop(0);

            assertThat(statuses("platform.test", 100)).as("statuses while backend %d restarts", restarting)
                    .containsOnly(200);

            backends[restarting] = backend(restarting);
            ready[restarting] = true;
            Thread.sleep(3_000);
        }
    }

    private static List<Integer> statuses(String host, int count) throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            statuses.add(status(host));
        }
        return statuses;
    }

    private static HttpServer backend(int index) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", backendPorts[index]), 0);
        server.createContext("/", exchange -> {
            byte[] body = ("backend " + index).getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static HttpServer readiness(int index) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("0.0.0.0", backendPorts[index] + 1000), 0);
        server.createContext("/actuator/health/readiness", exchange -> {
            exchange.sendResponseHeaders(ready[index] ? 200 : 503, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    private static int portWithFreeManagementPort() throws IOException {
        for (int attempt = 0; attempt < 50; attempt++) {
            int port = freePort();
            if (port + 1000 < 65536) {
                try (ServerSocket management = new ServerSocket(port + 1000)) {
                    if (management.isBound()) {
                        return port;
                    }
                } catch (IOException taken) {
                    continue;
                }
            }
        }
        throw new IOException("No port with a free management port");
    }

    private static List<Integer> statuses(int count) throws Exception {
        List<Integer> statuses = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            statuses.add(status());
        }
        return statuses;
    }

    private static Server sidecar(int index) throws IOException {
        HealthStatusManager health = new HealthStatusManager();
        health.setStatus("", HealthCheckResponse.ServingStatus.SERVING);
        healths[index] = health;
        return NettyServerBuilder.forPort(sidecarPorts[index]).addService(health.getHealthService())
                .addService(new AuthorizationGrpc.AuthorizationImplBase() {
                    @Override
                    public void check(CheckRequest request, StreamObserver<CheckResponse> responses) {
                        responses.onNext(CheckResponse.newBuilder()
                                .setStatus(Status.newBuilder().setCode(Code.OK_VALUE))
                                .setOkResponse(OkHttpResponse.getDefaultInstance())
                                .build());
                        responses.onCompleted();
                    }
                }).build().start();
    }

    private static int status() throws Exception {
        return status("shop.test");
    }

    private static int status(String host) throws Exception {
        URI uri = URI.create("http://" + envoy.getHost() + ":" + envoy.getMappedPort(10000) + "/");
        return http.send(HttpRequest.newBuilder(uri).header("Host", host).GET().build(),
                HttpResponse.BodyHandlers.ofString()).statusCode();
    }

    private static void eventually200() throws Exception {
        eventually200("shop.test");
    }

    private static void eventually200(String host) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            if (status(host) == 200) {
                return;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("Envoy never served the tenant");
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
