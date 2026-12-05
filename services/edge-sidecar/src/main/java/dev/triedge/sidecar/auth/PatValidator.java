package dev.triedge.sidecar.auth;

import dev.triedge.sidecar.directory.IdentityIndex;
import dev.triedge.sidecar.directory.PatLookup;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.util.HexFormat;
import java.util.Optional;

public class PatValidator {

    public static final String PREFIX = "tep_";

    private final IdentityIndex index;
    private final PatLookup lookup;
    private final Clock clock;

    public PatValidator(IdentityIndex index, Clock clock) {
        this(index, PatLookup.NONE, clock);
    }

    public PatValidator(IdentityIndex index, PatLookup lookup, Clock clock) {
        this.index = index;
        this.lookup = lookup;
        this.clock = clock;
    }

    public Optional<AuthenticatedUser> validate(String token) {
        if (!token.startsWith(PREFIX)) {
            return Optional.empty();
        }
        String hash = hash(token);
        Optional<PatLookup.Found> known = index.pat(hash)
                .flatMap(pat -> index.user(pat.userId()).map(user -> new PatLookup.Found(pat, user)));
        return known.or(() -> lookup.find(hash))
                .filter(found -> found.pat().expiresAt() == null || found.pat().expiresAt().isAfter(clock.instant()))
                .filter(found -> !found.user().banned())
                .map(found -> new AuthenticatedUser(found.user().id(), found.user().username(), found.user().role(),
                        found.user().homeRegion(), AuthenticatedUser.Kind.PERSONAL_ACCESS_TOKEN, found.pat().scopes()));
    }

    public static String hash(String token) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
