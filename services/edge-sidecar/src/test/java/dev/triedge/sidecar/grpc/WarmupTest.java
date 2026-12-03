package dev.triedge.sidecar.grpc;

import static org.assertj.core.api.Assertions.assertThat;

import dev.triedge.sidecar.TestTokens;
import dev.triedge.sidecar.auth.JwksProvider;
import dev.triedge.sidecar.auth.JwtValidator;
import dev.triedge.sidecar.auth.PatValidator;
import dev.triedge.sidecar.authz.AuthPolicy;
import dev.triedge.sidecar.directory.IdentityIndex;
import dev.triedge.sidecar.hooks.HeaderAllowlist;
import dev.triedge.sidecar.hooks.HookClient;
import dev.triedge.sidecar.routing.PlatformRouting;
import io.envoyproxy.envoy.service.auth.v3.CheckRequest;
import io.envoyproxy.envoy.service.auth.v3.CheckResponse;
import io.grpc.stub.StreamObserver;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

class WarmupTest {

    private final TestTokens tokens = new TestTokens();
    private final IdentityIndex index = new IdentityIndex();
    private final AtomicInteger checks = new AtomicInteger();
    private final AuthorizationService service = new AuthorizationService(
            new AuthPolicy(new JwtValidator(new JwksProvider(RestClient.create(), tokens.jwksUrl(), Duration.ofSeconds(30),
                    Clock.systemUTC()), TestTokens.ISSUER, Clock.systemUTC()), new PatValidator(index, Clock.systemUTC()), index),
            new PlatformRouting("eu"),
            new HookClient(target -> {
                throw new IllegalStateException("not used");
            }, Duration.ofMillis(50)),
            new HeaderAllowlist()) {
        @Override
        public void check(CheckRequest request, StreamObserver<CheckResponse> responses) {
            checks.incrementAndGet();
            super.check(request, responses);
        }
    };

    @AfterEach
    void close() {
        tokens.close();
    }

    @Test
    void everyKindOfCheckRunsBeforeTheServerListens() {
        new Warmup(service, 5).run();

        assertThat(checks).hasValue(20);
    }

    @Test
    void aFailingServiceDoesNotStopStartup() {
        AuthorizationService broken = new AuthorizationService(null, null, null, null) {
            @Override
            public void check(CheckRequest request, StreamObserver<CheckResponse> responses) {
                throw new IllegalStateException("broken");
            }
        };

        new Warmup(broken, 1).run();
    }
}
