package dev.triedge.controlplane.render;

import static org.assertj.core.api.Assertions.assertThat;

import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import dev.triedge.controlplane.TestTenants;
import dev.triedge.controlplane.source.ActiveTenant;
import dev.triedge.controlplane.validate.BootstrapJson;
import dev.triedge.tenant.TenantSpec;
import io.envoyproxy.envoy.config.cluster.v3.CircuitBreakers;
import io.envoyproxy.envoy.config.cluster.v3.Cluster;
import io.envoyproxy.envoy.config.core.v3.HttpProtocolOptions;
import io.envoyproxy.envoy.config.route.v3.HeaderMatcher;
import io.envoyproxy.envoy.config.route.v3.Route;
import io.envoyproxy.envoy.config.route.v3.RouteConfiguration;
import io.envoyproxy.envoy.config.route.v3.VirtualHost;
import io.envoyproxy.envoy.config.trace.v3.OpenTelemetryConfig;
import io.envoyproxy.envoy.extensions.common.ratelimit.v3.LocalRateLimitDescriptor;
import io.envoyproxy.envoy.extensions.filters.http.ext_authz.v3.ExtAuthz;
import io.envoyproxy.envoy.extensions.filters.http.local_ratelimit.v3.LocalRateLimit;
import io.envoyproxy.envoy.extensions.filters.network.http_connection_manager.v3.HttpConnectionManager;
import io.envoyproxy.envoy.type.v3.StatusCode;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class ConfigRendererTest {

    private final ConfigRenderer renderer = new ConfigRenderer("eu", 8080, "edge-sidecar", 9001);

    private final TenantSpec shop = new TenantSpec("shop", List.of("eu", "us"), List.of("shop.test"),
            List.of(new TenantSpec.Backend("api", "api.t-shop.svc", 9000)),
            List.of(
                    new TenantSpec.Route("/orders", TenantSpec.Match.PREFIX, List.of("GET", "HEAD"), "api",
                            TenantSpec.Auth.ANY, List.of("edge:read"), TenantSpec.RouteBy.HOME, 5, null),
                    new TenantSpec.Route("/health", TenantSpec.Match.EXACT, List.of(), "api",
                            TenantSpec.Auth.NONE, List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
            new TenantSpec.Hook("authz.t-shop.svc", 9002, true));

    @Test
    void everyTenantGetsAVirtualHostAndOnlyPlatformHostsBlockInternalPaths() {
        ActiveTenant platform = new ActiveTenant(UUID.randomUUID(), "platform", 1,
                TestTenants.tenant("platform", "api.test", "identity", 8130).spec(), true);
        RouteConfiguration routes = routes(List.of(TestTenants.tenant("shop", 3, shop),
                TestTenants.tenant("blog", "blog.test", "blog.t-blog.svc", 80), platform));

        assertThat(routes.getVirtualHostsList()).extracting(VirtualHost::getName)
                .containsExactly("tenant.blog", "tenant.platform", "tenant.shop", "unknown-host");
        VirtualHost platformHost = routes.getVirtualHosts(1);
        assertThat(platformHost.getRoutes(0).getMatch().getPrefix()).isEqualTo("/internal/");
        assertThat(platformHost.getRoutes(0).getDirectResponse().getStatus()).isEqualTo(404);
        assertThat(platformHost.getRoutes(0).getTypedPerFilterConfigMap()).containsKey("envoy.filters.http.ext_authz");
        VirtualHost host = routes.getVirtualHosts(2);
        assertThat(host.getDomainsList()).containsExactly("shop.test");
        assertThat(host.getRoutesList()).noneMatch(route -> route.getMatch().getPrefix().equals("/internal/"));
        assertThat(routes.getVirtualHosts(3).getDomainsList()).containsExactly("*");
        assertThat(routes.getResponseHeadersToAdd(0).getHeader().getValue()).isEqualTo("eu");
    }

    @Test
    void routesCarryMatchersTimeoutsAndTheSidecarRule() {
        VirtualHost host = routes(List.of(TestTenants.tenant("shop", 3, shop))).getVirtualHosts(0);
        Route orders = host.getRoutes(0);
        Route health = host.getRoutes(1);

        assertThat(orders.getMatch().getPathSeparatedPrefix()).isEqualTo("/orders");
        assertThat(orders.getMatch().getHeaders(0).getName()).isEqualTo(":method");
        assertThat(orders.getMatch().getHeaders(0).getStringMatch().getSafeRegex().getRegex()).isEqualTo("GET|HEAD");
        assertThat(orders.getRoute().getCluster()).isEqualTo("tenant.shop.api");
        assertThat(orders.getRoute().getTimeout().getSeconds()).isEqualTo(5);
        assertThat(health.getMatch().getPath()).isEqualTo("/health");
        assertThat(health.getRoute().getTimeout().getSeconds()).isEqualTo(15);

        Struct rule = orders.getMetadata().getFilterMetadataOrThrow(ConfigRenderer.AUTH_METADATA);
        assertThat(rule.getFieldsOrThrow("tenant").getStringValue()).isEqualTo("shop");
        assertThat(rule.getFieldsOrThrow("auth").getStringValue()).isEqualTo("jwt_or_pat");
        assertThat(rule.getFieldsOrThrow("route_by").getStringValue()).isEqualTo("home");
        assertThat(strings(rule.getFieldsOrThrow("scopes"))).containsExactly("edge:read");
        assertThat(strings(rule.getFieldsOrThrow("regions"))).containsExactly("eu", "us");
        assertThat(strings(rule.getFieldsOrThrow("backends"))).containsExactly("api");
        assertThat(rule.getFieldsOrThrow("hook").getStringValue()).isEqualTo("authz.t-shop.svc:9002");
        assertThat(rule.getFieldsOrThrow("hook_fail_open").getBoolValue()).isTrue();
    }

    @Test
    void clustersPointAtTenantBackendsAndTheSidecarSpeaksHttp2() {
        EnvoyResources resources = renderer.render(List.of(TestTenants.tenant("shop", 3, shop)), false);

        assertThat(resources.clusters()).extracting(Cluster::getName)
                .containsExactly(ConfigRenderer.SIDECAR_CLUSTER, "tenant.shop.api");
        Cluster api = resources.clusters().get(1);
        assertThat(api.getLoadAssignment().getEndpoints(0).getLbEndpoints(0).getEndpoint().getAddress()
                .getSocketAddress().getAddress()).isEqualTo("api.t-shop.svc");
        assertThat(resources.clusters().getFirst().getTypedExtensionProtocolOptionsMap())
                .containsKey("envoy.extensions.upstreams.http.v3.HttpProtocolOptions");
        CircuitBreakers.Thresholds limits =
                resources.clusters().getFirst().getCircuitBreakers().getThresholds(0);
        assertThat(limits.getMaxRequests().getValue()).isEqualTo(ConfigRenderer.SIDECAR_MAX_REQUESTS);
        assertThat(limits.getMaxPendingRequests().getValue()).isEqualTo(ConfigRenderer.SIDECAR_MAX_REQUESTS);
        assertThat(api.hasCircuitBreakers()).isFalse();
    }

    @Test
    void listenerUsesRdsOrInlineRoutes() throws Exception {
        EnvoyResources served = renderer.render(List.of(), false);
        EnvoyResources validated = renderer.render(List.of(), true);

        HttpConnectionManager servedManager = manager(served);
        assertThat(servedManager.getRds().getRouteConfigName()).isEqualTo(ConfigRenderer.ROUTE_CONFIGURATION);
        assertThat(servedManager.getStripAnyHostPort()).isTrue();
        assertThat(servedManager.getHttpFiltersList()).extracting(f -> f.getName())
                .containsExactly("envoy.filters.http.local_ratelimit", "envoy.filters.http.ext_authz",
                        "envoy.filters.http.router");
        assertThat(servedManager.getHttpFilters(0).getTypedConfig().unpack(LocalRateLimit.class).hasTokenBucket())
                .isFalse();
        assertThat(servedManager.getHttpFilters(1).getTypedConfig().unpack(ExtAuthz.class).getStatusOnError().getCode())
                .isEqualTo(StatusCode.ServiceUnavailable);
        assertThat(served.routes()).hasSize(1);
        assertThat(manager(validated).hasRouteConfig()).isTrue();
        assertThat(validated.routes()).isEmpty();
        assertThat(served.listeners().getFirst().getAddress().getSocketAddress().getPortValue()).isEqualTo(8080);
    }

    @Test
    void rateLimitedRoutesGetABucketPerClientAddress() throws Exception {
        TenantSpec limited = new TenantSpec("auth", List.of("eu"), List.of("auth.test"),
                List.of(new TenantSpec.Backend("api", "api.t-auth.svc", 9000)),
                List.of(new TenantSpec.Route("/login", TenantSpec.Match.EXACT, List.of("POST"), "api",
                        TenantSpec.Auth.NONE, List.of(), TenantSpec.RouteBy.LOCAL, null,
                        new TenantSpec.RateLimit(20, TenantSpec.RateLimit.Unit.MINUTE))),
                null);
        VirtualHost host = routes(List.of(TestTenants.tenant("auth", 1, limited))).getVirtualHosts(0);

        LocalRateLimit limit = host.getRoutes(0).getTypedPerFilterConfigOrThrow("envoy.filters.http.local_ratelimit")
                .unpack(LocalRateLimit.class);
        assertThat(limit.getAlwaysConsumeDefaultTokenBucket().getValue()).isFalse();
        assertThat(limit.getFilterEnabled().getDefaultValue().getNumerator()).isEqualTo(100);
        assertThat(limit.getFilterEnforced().getDefaultValue().getNumerator()).isEqualTo(100);
        assertThat(limit.getRateLimits(0).getActions(0).hasRemoteAddress()).isTrue();
        LocalRateLimitDescriptor perClient = limit.getDescriptors(0);
        assertThat(perClient.getEntries(0).getKey()).isEqualTo("remote_address");
        assertThat(perClient.getEntries(0).getValue()).isEmpty();
        assertThat(perClient.getTokenBucket().getMaxTokens()).isEqualTo(20);
        assertThat(perClient.getTokenBucket().getTokensPerFill().getValue()).isEqualTo(20);
        assertThat(perClient.getTokenBucket().getFillInterval().getSeconds()).isEqualTo(60);
        assertThat(limit.getMaxDynamicDescriptors().getValue()).isPositive();
    }

    @Test
    void routesWithoutALimitAreNotLimited() {
        VirtualHost host = routes(List.of(TestTenants.tenant("shop", 3, shop))).getVirtualHosts(0);

        assertThat(host.getRoutesList()).allSatisfy(route ->
                assertThat(route.getTypedPerFilterConfigMap()).doesNotContainKey("envoy.filters.http.local_ratelimit"));
    }

    @Test
    void hostileValuesStayLiteralValues() {
        String hostile = "evil.test\"},{\"domains\":[\"*\"]";
        String backend = "x\n- name: other";
        ActiveTenant tenant = TestTenants.tenant("evil", hostile, backend, 80);

        EnvoyResources resources = renderer.render(List.of(tenant), true);
        JsonNode bootstrap = JsonMapper.builder().build().readTree(BootstrapJson.of(resources));

        assertThat(routes(List.of(tenant)).getVirtualHosts(0).getDomainsList()).containsExactly(hostile);
        assertThat(bootstrap.findValues("domains")).anySatisfy(d -> assertThat(d.get(0).asString()).isEqualTo(hostile));
        assertThat(bootstrap.findValues("socketAddress"))
                .anySatisfy(a -> assertThat(a.get("address").asString()).isEqualTo(backend));
        assertThat(bootstrap.findValues("domains")).hasSize(2);
    }

    @Test
    void homeRoutesOfPlatformTenantsCanReachOtherRegions() {
        ConfigRenderer multiRegion = new ConfigRenderer("eu", 8080, "edge-sidecar", 9001,
                Map.of("eu", "ignored", "us", "{host}.us.internal", "ap", "10.66.0.3"));
        TenantSpec platform = new TenantSpec("platform", List.of("eu", "us", "ap"), List.of("localhost"),
                List.of(new TenantSpec.Backend("broker", "broker", 8110)),
                List.of(new TenantSpec.Route("/v2/", TenantSpec.Match.PREFIX, List.of(), "broker",
                                TenantSpec.Auth.ANY, List.of(), TenantSpec.RouteBy.HOME, null, null),
                        new TenantSpec.Route("/health", TenantSpec.Match.EXACT, List.of(), "broker",
                                TenantSpec.Auth.NONE, List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
                null);
        ActiveTenant system = new ActiveTenant(UUID.randomUUID(), "platform", 0, platform, true);
        ActiveTenant user = TestTenants.tenant("shop", 1, shop);

        EnvoyResources resources = multiRegion.render(List.of(system, user), false);
        VirtualHost host = resources.routes().getFirst().getVirtualHostsList().stream()
                .filter(h -> h.getName().equals("tenant.platform")).findFirst().orElseThrow();

        assertThat(host.getRoutesList()).extracting(r -> r.getRoute().getCluster())
                .containsExactly("", "tenant.platform.broker.ap", "tenant.platform.broker.us",
                        "tenant.platform.broker", "tenant.platform.broker");
        HeaderMatcher target = host.getRoutes(1).getMatch().getHeaders(0);
        assertThat(target.getName()).isEqualTo(ConfigRenderer.TARGET_REGION_HEADER);
        assertThat(target.getStringMatch().getExact()).isEqualTo("ap");
        assertThat(host.getRoutes(1).getMetadata()).isEqualTo(host.getRoutes(3).getMetadata());
        assertThat(resources.clusters()).extracting(Cluster::getName)
                .contains("tenant.platform.broker.ap", "tenant.platform.broker.us")
                .doesNotContain("tenant.platform.broker.eu", "tenant.shop.api.us");
        assertThat(resources.clusters().stream().filter(c -> c.getName().equals("tenant.platform.broker.us")).findFirst()
                .orElseThrow().getLoadAssignment().getEndpoints(0).getLbEndpoints(0).getEndpoint().getAddress()
                .getSocketAddress().getAddress()).isEqualTo("broker.us.internal");
        assertThat(resources.clusters().stream().filter(c -> c.getName().equals("tenant.platform.broker.ap")).findFirst()
                .orElseThrow().getLoadAssignment().getEndpoints(0).getLbEndpoints(0).getEndpoint().getAddress()
                .getSocketAddress().getAddress()).isEqualTo("10.66.0.3");
    }

    private final ConfigRenderer threeRegions = new ConfigRenderer("eu", 8080, "edge-sidecar", 9001,
            Map.of("us", "10.66.0.2", "ap", "10.66.0.3"), List.of("10.66.0.0/24"));

    @Test
    void userTenantsOutsideTheirRegionsAreForwardedToTheFirstListedRegion() {
        TenantSpec blog = new TenantSpec("blog", List.of("us", "ap"), List.of("blog.test"),
                List.of(new TenantSpec.Backend("web", "web.t-blog.svc", 80)),
                List.of(new TenantSpec.Route("/", TenantSpec.Match.PREFIX, List.of(), "web",
                        TenantSpec.Auth.NONE, List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
                null);

        EnvoyResources resources = threeRegions.render(List.of(TestTenants.tenant("blog", 1, blog)), false);
        VirtualHost host = resources.routes().getFirst().getVirtualHosts(0);

        assertThat(host.getRoutesList()).extracting(r -> r.getRoute().getCluster())
                .containsExactly("edge.us", "");
        Route forward = host.getRoutes(0);
        assertThat(forward.getMatch().getHeaders(0).getName()).isEqualTo(ConfigRenderer.HOP_HEADER);
        assertThat(forward.getMatch().getHeaders(0).getInvertMatch()).isTrue();
        assertThat(forward.getRequestHeadersToAdd(0).getHeader().getKey()).isEqualTo(ConfigRenderer.HOP_HEADER);
        assertThat(forward.getRequestHeadersToAdd(0).getHeader().getValue()).isEqualTo("eu");
        assertThat(forward.getResponseHeadersToAddList()).isEmpty();
        assertThat(host.getRoutes(1).getDirectResponse().getStatus()).isEqualTo(508);
        assertThat(resources.clusters()).extracting(Cluster::getName)
                .contains("edge.us", "edge.ap").doesNotContain("edge.eu", "tenant.blog.web");
        Cluster edge = resources.clusters().stream().filter(c -> c.getName().equals("edge.us")).findFirst().orElseThrow();
        assertThat(edge.getLoadAssignment().getEndpoints(0).getLbEndpoints(0).getEndpoint().getAddress()
                .getSocketAddress().getAddress()).isEqualTo("10.66.0.2");
        assertThat(edge.getLoadAssignment().getEndpoints(0).getLbEndpoints(0).getEndpoint().getAddress()
                .getSocketAddress().getPortValue()).isEqualTo(8080);
    }

    @Test
    void homeRoutesOfUserTenantsGoToTheCallersRegion() {
        VirtualHost host = threeRegions.render(List.of(TestTenants.tenant("shop", 3, shop)), false)
                .routes().getFirst().getVirtualHosts(0);

        assertThat(host.getRoutesList()).extracting(r -> r.getRoute().getCluster())
                .containsExactly("edge.us", "tenant.shop.api", "tenant.shop.api");
        Route home = host.getRoutes(0);
        assertThat(home.getMatch().getHeadersList()).extracting(HeaderMatcher::getName)
                .contains(ConfigRenderer.TARGET_REGION_HEADER, ConfigRenderer.HOP_HEADER);
        assertThat(home.getMetadata()).isEqualTo(host.getRoutes(1).getMetadata());
        assertThat(host.getRoutes(1).getResponseHeadersToAdd(0).getHeader().getKey())
                .isEqualTo(ConfigRenderer.SERVED_BY_HEADER);
    }

    @Test
    void aTenantWithNoReachableRegionIsUnavailable() {
        TenantSpec far = new TenantSpec("far", List.of("ap"), List.of("far.test"),
                List.of(new TenantSpec.Backend("web", "web.t-far.svc", 80)),
                List.of(new TenantSpec.Route("/", TenantSpec.Match.PREFIX, List.of(), "web",
                        TenantSpec.Auth.NONE, List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
                null);

        VirtualHost host = routes(List.of(TestTenants.tenant("far", 1, far))).getVirtualHosts(0);

        assertThat(host.getRoutesList()).hasSize(1);
        assertThat(host.getRoutes(0).getDirectResponse().getStatus()).isEqualTo(503);
    }

    @Test
    void peerEnvoysAreTrustedForTheClientAddress() throws Exception {
        EnvoyResources resources = threeRegions.render(List.of(), false);

        assertThat(resources.listeners().getFirst().getFilterChainsList()).hasSize(2);
        assertThat(manager(resources).getXffNumTrustedHops()).isZero();
        var peers = resources.listeners().getFirst().getFilterChains(1);
        assertThat(peers.getFilterChainMatch().getSourcePrefixRanges(0).getAddressPrefix()).isEqualTo("10.66.0.0");
        assertThat(peers.getFilterChainMatch().getSourcePrefixRanges(0).getPrefixLen().getValue()).isEqualTo(24);
        assertThat(peers.getFilters(0).getTypedConfig().unpack(HttpConnectionManager.class).getXffNumTrustedHops())
                .isEqualTo(1);
    }

    @Test
    void onlyPeerEnvoysMaySendTheHopHeader() throws Exception {
        EnvoyResources resources = threeRegions.render(List.of(TestTenants.tenant("shop", 3, shop)), false);
        var chains = resources.listeners().getFirst().getFilterChainsList();

        HttpConnectionManager outside = chains.get(0).getFilters(0).getTypedConfig().unpack(HttpConnectionManager.class);
        assertThat(outside.getEarlyHeaderMutationExtensionsList()).hasSize(1);
        var mutation = outside.getEarlyHeaderMutationExtensions(0).getTypedConfig().unpack(
                io.envoyproxy.envoy.extensions.http.early_header_mutation.header_mutation.v3.HeaderMutation.class);
        assertThat(mutation.getMutations(0).getRemove()).isEqualTo(ConfigRenderer.HOP_HEADER);
        HttpConnectionManager peers = chains.get(1).getFilters(0).getTypedConfig().unpack(HttpConnectionManager.class);
        assertThat(peers.getEarlyHeaderMutationExtensionsList()).isEmpty();

        VirtualHost host = resources.routes().getFirst().getVirtualHosts(0);
        assertThat(host.getRoutes(0).getRequestHeadersToRemoveList()).doesNotContain(ConfigRenderer.HOP_HEADER);
        assertThat(host.getRoutes(1).getRequestHeadersToRemoveList()).contains(ConfigRenderer.HOP_HEADER);
        assertThat(host.getRoutes(2).getRequestHeadersToRemoveList()).contains(ConfigRenderer.HOP_HEADER);
    }

    @Test
    void backendConnectionsAreClosedBeforeTheBackendClosesThem() throws Exception {
        EnvoyResources resources = threeRegions.render(List.of(TestTenants.tenant("shop", 3, shop)), false);

        for (var cluster : resources.clusters()) {
            if (cluster.getName().startsWith("platform.")) {
                continue;
            }
            var options = cluster.getTypedExtensionProtocolOptionsOrThrow(
                    "envoy.extensions.upstreams.http.v3.HttpProtocolOptions")
                    .unpack(io.envoyproxy.envoy.extensions.upstreams.http.v3.HttpProtocolOptions.class);
            assertThat(options.getCommonHttpProtocolOptions().getIdleTimeout().getSeconds())
                    .as(cluster.getName())
                    .isEqualTo(ConfigRenderer.UPSTREAM_IDLE_SECONDS);
        }
    }

    @Test
    void theTargetRegionStaysInsideThePlatform() throws Exception {
        EnvoyResources resources = threeRegions.render(List.of(TestTenants.tenant("shop", 3, shop)), false);

        VirtualHost host = resources.routes().getFirst().getVirtualHosts(0);
        assertThat(host.getRoutes(0).getRequestHeadersToRemoveList()).doesNotContain(ConfigRenderer.TARGET_REGION_HEADER);
        assertThat(host.getRoutes(1).getRequestHeadersToRemoveList()).contains(ConfigRenderer.TARGET_REGION_HEADER);
        assertThat(host.getRoutes(2).getRequestHeadersToRemoveList()).contains(ConfigRenderer.TARGET_REGION_HEADER);
    }

    @Test
    void withoutPeersTheHopHeaderIsKeptSoForwardingCannotLoop() throws Exception {
        ConfigRenderer noPeers = new ConfigRenderer("eu", 8080, "edge-sidecar", 9001,
                Map.of("us", "10.66.0.2", "ap", "10.66.0.3"), List.of());

        EnvoyResources resources = noPeers.render(List.of(TestTenants.tenant("shop", 3, shop)), false);

        assertThat(manager(resources).getEarlyHeaderMutationExtensionsList()).isEmpty();
    }

    private static ActiveTenant platform() {
        TenantSpec spec = new TenantSpec("platform", List.of("eu", "us", "ap"), List.of("localhost"),
                List.of(new TenantSpec.Backend("identity", "identity", 8130), new TenantSpec.Backend("broker", "broker", 8110)),
                List.of(new TenantSpec.Route("/v1/", TenantSpec.Match.PREFIX, List.of(), "identity", TenantSpec.Auth.NONE,
                        List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
                null);
        return new ActiveTenant(java.util.UUID.randomUUID(), "platform", 1, spec, true);
    }

    @Test
    void secondCopiesAreHealthCheckedEjectedAndRetried() throws Exception {
        ConfigRenderer replicated = new ConfigRenderer("eu", 8080, "127.0.0.1", 9001, Map.of(), List.of(), null, null,
                new ConfigRenderer.Replicas(List.of(9001, 9002), Map.of("identity", List.of("identity:8131"))));

        EnvoyResources resources = replicated.render(List.of(platform()), false);

        Cluster sidecar = cluster(resources, ConfigRenderer.SIDECAR_CLUSTER);
        assertThat(sidecar.getLoadAssignment().getEndpoints(0).getLbEndpointsList())
                .extracting(e -> e.getEndpoint().getAddress().getSocketAddress().getPortValue())
                .containsExactly(9001, 9002);
        assertThat(sidecar.hasOutlierDetection()).isTrue();
        ExtAuthz authz = manager(resources).getHttpFiltersList().stream()
                .filter(f -> f.getName().equals("envoy.filters.http.ext_authz")).findFirst().orElseThrow()
                .getTypedConfig().unpack(ExtAuthz.class);
        assertThat(authz.getGrpcService().getRetryPolicy().getNumRetries().getValue()).isEqualTo(1);
        assertThat(authz.getGrpcService().getRetryPolicy().getRetryOn()).contains("unavailable");

        Cluster identity = cluster(resources, "tenant.platform.identity");
        assertThat(identity.getLoadAssignment().getEndpoints(0).getLbEndpointsList())
                .extracting(e -> e.getEndpoint().getAddress().getSocketAddress().getPortValue() + "/"
                        + e.getEndpoint().getHealthCheckConfig().getPortValue())
                .containsExactly("8130/9130", "8131/9131");
        assertThat(identity.getHealthChecks(0).getHttpHealthCheck().getPath()).isEqualTo("/actuator/health/readiness");
        assertThat(identity.getHealthChecks(0).getInterval().getSeconds()).isEqualTo(1);
        assertThat(identity.hasOutlierDetection()).isTrue();
        Route toIdentity = identityRoute(resources);
        assertThat(toIdentity.getRoute().getRetryPolicy().getRetryOn())
                .isEqualTo("connect-failure,refused-stream,reset-before-request");

        Cluster broker = cluster(resources, "tenant.platform.broker");
        assertThat(broker.getHealthChecksList()).isEmpty();
        assertThat(broker.getLoadAssignment().getEndpoints(0).getLbEndpointsCount()).isEqualTo(1);
    }

    @Test
    void secondCopiesInOtherRegionsAreReachedToo() throws Exception {
        ConfigRenderer replicated = new ConfigRenderer("eu", 8080, "127.0.0.1", 9001,
                Map.of("us", "10.66.0.2", "ap", "{host}.ap.internal"), List.of(), null, null,
                new ConfigRenderer.Replicas(List.of(9001, 9002), Map.of("identity", List.of("identity:8131"))));
        EnvoyResources resources = replicated.render(List.of(platform()), false);

        Cluster us = cluster(resources, "tenant.platform.identity.us");
        assertThat(us.getLoadAssignment().getEndpoints(0).getLbEndpointsList())
                .extracting(e -> e.getEndpoint().getAddress().getSocketAddress().getAddress() + ":"
                        + e.getEndpoint().getAddress().getSocketAddress().getPortValue() + "/"
                        + e.getEndpoint().getHealthCheckConfig().getPortValue())
                .containsExactly("10.66.0.2:8130/9130", "10.66.0.2:8131/9131");
        assertThat(us.getHealthChecks(0).getHttpHealthCheck().getPath()).isEqualTo("/actuator/health/readiness");
        assertThat(us.hasOutlierDetection()).isTrue();
        assertThat(cluster(resources, "tenant.platform.identity.ap").getLoadAssignment().getEndpoints(0)
                .getLbEndpointsList())
                .extracting(e -> e.getEndpoint().getAddress().getSocketAddress().getAddress())
                .containsExactly("identity.ap.internal", "identity.ap.internal");
        assertThat(cluster(resources, "tenant.platform.broker.us").getLoadAssignment().getEndpoints(0)
                .getLbEndpointsCount()).isEqualTo(1);
    }

    @Test
    void aSingleCopyIsLeftAsItWas() throws Exception {
        EnvoyResources resources = renderer.render(List.of(platform()), false);

        Cluster sidecar = cluster(resources, ConfigRenderer.SIDECAR_CLUSTER);
        assertThat(sidecar.getLoadAssignment().getEndpoints(0).getLbEndpointsCount()).isEqualTo(1);
        assertThat(sidecar.hasOutlierDetection()).isFalse();
        assertThat(cluster(resources, "tenant.platform.identity").getHealthChecksList()).isEmpty();
        assertThat(identityRoute(resources).getRoute().hasRetryPolicy()).isFalse();
    }

    private static Route identityRoute(EnvoyResources resources) {
        return resources.routes().getFirst().getVirtualHosts(0).getRoutesList().stream()
                .filter(r -> r.getRoute().getCluster().equals("tenant.platform.identity")).findFirst().orElseThrow();
    }

    private static Cluster cluster(EnvoyResources resources, String name) {
        return resources.clusters().stream().filter(c -> c.getName().equals(name)).findFirst().orElseThrow();
    }

    @Test
    void requestsAreNormalizedAndBounded() throws Exception {
        EnvoyResources resources = renderer.render(List.of(), false);
        HttpConnectionManager manager = manager(resources);

        assertThat(manager.getNormalizePath().getValue()).isTrue();
        assertThat(manager.getMergeSlashes()).isTrue();
        assertThat(manager.getPathWithEscapedSlashesAction())
                .isEqualTo(HttpConnectionManager.PathWithEscapedSlashesAction.REJECT_REQUEST);
        assertThat(manager.getCommonHttpProtocolOptions().getHeadersWithUnderscoresAction())
                .isEqualTo(HttpProtocolOptions.HeadersWithUnderscoresAction.REJECT_REQUEST);
        assertThat(manager.getRequestHeadersTimeout().getSeconds()).isEqualTo(10);
        assertThat(manager.getStreamIdleTimeout().getSeconds()).isEqualTo(300);
        assertThat(manager.getHttp2ProtocolOptions().getMaxConcurrentStreams().getValue()).isEqualTo(100);
        assertThat(resources.listeners().getFirst().getPerConnectionBufferLimitBytes().getValue()).isEqualTo(32768);
    }

    @Test
    void prefixesOnlyMatchWholePathSegments() {
        TenantSpec docs = new TenantSpec("docs", List.of("eu"), List.of("docs.test"),
                List.of(new TenantSpec.Backend("web", "web.t-docs.svc", 80)),
                List.of(
                        new TenantSpec.Route("/api", TenantSpec.Match.PREFIX, List.of(), "web",
                                TenantSpec.Auth.NONE, List.of(), TenantSpec.RouteBy.LOCAL, null, null),
                        new TenantSpec.Route("/files/", TenantSpec.Match.PREFIX, List.of(), "web",
                                TenantSpec.Auth.NONE, List.of(), TenantSpec.RouteBy.LOCAL, null, null)),
                null);

        VirtualHost host = routes(List.of(TestTenants.tenant("docs", 1, docs))).getVirtualHosts(0);

        assertThat(host.getRoutes(0).getMatch().getPathSeparatedPrefix()).isEqualTo("/api");
        assertThat(host.getRoutes(1).getMatch().getPrefix()).isEqualTo("/files/");
    }

    @Test
    void userBackendsAreReachedFromTheTenantAddressOverIpv4Only() {
        ConfigRenderer egress = new ConfigRenderer("eu", 8080, "edge-sidecar", 9001, Map.of(), List.of(), "10.99.0.1");
        ActiveTenant platform = new ActiveTenant(UUID.randomUUID(), "platform", 1,
                TestTenants.tenant("platform", "api.test", "identity", 8130).spec(), true);

        List<Cluster> clusters = egress.render(List.of(TestTenants.tenant("shop", 3, shop), platform), false).clusters();

        Cluster user = cluster(clusters, "tenant.shop.api");
        assertThat(user.getUpstreamBindConfig().getSourceAddress().getAddress()).isEqualTo("10.99.0.1");
        assertThat(user.getDnsLookupFamily()).isEqualTo(Cluster.DnsLookupFamily.V4_ONLY);
        assertThat(cluster(clusters, "tenant.platform.main").hasUpstreamBindConfig()).isFalse();
        assertThat(cluster(clusters, ConfigRenderer.SIDECAR_CLUSTER).hasUpstreamBindConfig()).isFalse();
        assertThat(clusters).filteredOn(c -> c.getName().startsWith("tenant.shop."))
                .allMatch(c -> c.getUpstreamBindConfig().getSourceAddress().getAddress().equals("10.99.0.1"));
        assertThat(cluster(renderer.render(List.of(TestTenants.tenant("shop", 3, shop)), false).clusters(),
                "tenant.shop.api").hasUpstreamBindConfig()).isFalse();
    }

    @Test
    void envoyStartsTracesWhenACollectorIsSet() throws Exception {
        ConfigRenderer traced = new ConfigRenderer("eu", 8080, "edge-sidecar", 9001, Map.of(), List.of(), null,
                new ConfigRenderer.Tracing("tempo", 4318, 10));

        EnvoyResources resources = traced.render(List.of(), false);

        HttpConnectionManager.Tracing tracing = manager(resources).getTracing();
        assertThat(tracing.getRandomSampling().getValue()).isEqualTo(10);
        assertThat(tracing.getProvider().getTypedConfig().unpack(OpenTelemetryConfig.class).getHttpService()
                .getHttpUri().getCluster()).isEqualTo(ConfigRenderer.TRACING_CLUSTER);
        assertThat(cluster(resources.clusters(), ConfigRenderer.TRACING_CLUSTER).getLoadAssignment().getEndpoints(0)
                .getLbEndpoints(0).getEndpoint().getAddress().getSocketAddress().getPortValue()).isEqualTo(4318);
        assertThat(manager(renderer.render(List.of(), false)).hasTracing()).isFalse();
    }

    private static Cluster cluster(List<Cluster> clusters, String name) {
        return clusters.stream().filter(c -> c.getName().equals(name)).findFirst().orElseThrow();
    }

    private RouteConfiguration routes(List<ActiveTenant> tenants) {
        return renderer.render(tenants, false).routes().getFirst();
    }

    private static HttpConnectionManager manager(EnvoyResources resources) throws Exception {
        return resources.listeners().getFirst().getFilterChains(0).getFilters(0).getTypedConfig()
                .unpack(HttpConnectionManager.class);
    }

    private static List<String> strings(Value value) {
        return value.getListValue().getValuesList().stream().map(Value::getStringValue).toList();
    }
}
