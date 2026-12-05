package dev.triedge.sidecar.directory;

import java.util.Optional;

public interface PatLookup {

    PatLookup NONE = tokenHash -> Optional.empty();

    record Found(IdentityIndex.PatEntry pat, IdentityIndex.UserEntry user) {
    }

    Optional<Found> find(String tokenHash);
}
