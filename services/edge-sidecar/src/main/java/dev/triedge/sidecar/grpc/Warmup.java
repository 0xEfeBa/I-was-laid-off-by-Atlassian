package dev.triedge.sidecar.grpc;

import com.google.protobuf.Struct;
import com.google.protobuf.Value;
import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.ECDSASigner;
import com.nimbusds.jose.crypto.ECDSAVerifier;
import com.nimbusds.jose.jwk.Curve;
import com.nimbusds.jose.jwk.ECKey;
import com.nimbusds.jose.jwk.gen.ECKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import dev.triedge.sidecar.authz.RouteRule;
import io.envoyproxy.envoy.config.core.v3.Metadata;
import io.envoyproxy.envoy.service.auth.v3.AttributeContext;
import io.envoyproxy.envoy.service.auth.v3.CheckRequest;
import io.envoyproxy.envoy.service.auth.v3.CheckResponse;
import io.grpc.stub.StreamObserver;
import java.time.Duration;
import java.util.Date;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Warmup implements Runnable {

    private static final Logger log = LoggerFactory.getLogger(Warmup.class);

    private final AuthorizationService service;
    private final int rounds;

    public Warmup(AuthorizationService service, int rounds) {
        this.service = service;
        this.rounds = rounds;
    }

    @Override
    public void run() {
        long started = System.nanoTime();
        try {
            List<CheckRequest> requests = requests(signedToken());
            for (int i = 0; i < rounds; i++) {
                for (CheckRequest request : requests) {
                    service.check(request, Discard.INSTANCE);
                }
            }
            log.info("Warmed up authorization with {} checks in {} ms", rounds * requests.size(),
                    Duration.ofNanos(System.nanoTime() - started).toMillis());
        } catch (RuntimeException | JOSEException e) {
            log.warn("Could not warm up authorization: {}", e.getMessage());
        }
    }

    private static String signedToken() throws JOSEException {
        ECKey key = new ECKeyGenerator(Curve.P_256).keyID("warm-up").generate();
        SignedJWT jwt = new SignedJWT(new JWSHeader.Builder(JWSAlgorithm.ES256).keyID(key.getKeyID()).build(),
                new JWTClaimsSet.Builder().subject("warm-up").expirationTime(new Date(System.currentTimeMillis() + 60_000))
                        .build());
        jwt.sign(new ECDSASigner(key));
        if (!jwt.verify(new ECDSAVerifier(key.toPublicJWK()))) {
            throw new IllegalStateException("A freshly signed token did not verify");
        }
        return jwt.serialize();
    }

    private static List<CheckRequest> requests(String jwt) {
        return List.of(
                request(Struct.getDefaultInstance(), Map.of()),
                request(rule("none"), Map.of()),
                request(rule("any"), Map.of("authorization", "Bearer " + jwt)),
                request(rule("any"), Map.of("authorization", "Bearer tri_warmupwarmupwarmupwarmupwarmup")));
    }

    private static Struct rule(String auth) {
        return Struct.newBuilder()
                .putFields("tenant", Value.newBuilder().setStringValue("warm-up").build())
                .putFields("auth", Value.newBuilder().setStringValue(auth).build())
                .build();
    }

    private static CheckRequest request(Struct rule, Map<String, String> headers) {
        return CheckRequest.newBuilder()
                .setAttributes(AttributeContext.newBuilder()
                        .setRequest(AttributeContext.Request.newBuilder()
                                .setHttp(AttributeContext.HttpRequest.newBuilder()
                                        .setHost("warm-up.invalid")
                                        .setPath("/")
                                        .putAllHeaders(headers)))
                        .setRouteMetadataContext(Metadata.newBuilder()
                                .putFilterMetadata(RouteRule.METADATA_NAMESPACE, rule)))
                .build();
    }

    private enum Discard implements StreamObserver<CheckResponse> {
        INSTANCE;

        @Override
        public void onNext(CheckResponse value) {
        }

        @Override
        public void onError(Throwable t) {
        }

        @Override
        public void onCompleted() {
        }
    }
}
