package dev.triedge.broker.service;

import dev.triedge.common.db.ClusterContext;
import dev.triedge.common.db.ClusterProperties;
import dev.triedge.common.etcd.EtcdClient;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

@Component
public class TenantReservations {

    public static final String NAMES = "/triedge/tenant-names/";
    public static final String HOSTS = "/triedge/tenant-hosts/";

    public record Holder(UUID tenantId, String region, Instant createdAt) {

        String encode() {
            return tenantId + "|" + region + "|" + createdAt.getEpochSecond();
        }

        static Optional<Holder> decode(String value) {
            String[] parts = value.split("\\|");
            try {
                return parts.length == 3
                        ? Optional.of(new Holder(UUID.fromString(parts[0]), parts[1], Instant.ofEpochSecond(Long.parseLong(parts[2]))))
                        : Optional.empty();
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        }
    }

    private static final Logger log = LoggerFactory.getLogger(TenantReservations.class);

    public record Reserved(List<String> conflicts, List<String> createdHosts) {
    }

    private final EtcdClient etcd;
    private final Clock clock;
    private final String region;

    public TenantReservations(EtcdClient etcd, Clock clock, ClusterProperties clusters) {
        this.etcd = etcd;
        this.clock = clock;
        this.region = clusters.region();
    }

    public Reserved reserve(UUID tenantId, @Nullable String name, Collection<String> hosts) {
        String value = new Holder(tenantId, ClusterContext.current().orElse(region), clock.instant()).encode();
        Map<String, String> create = new LinkedHashMap<>();
        Map<String, String> unchanged = new LinkedHashMap<>();
        List<String> conflicts = new ArrayList<>();
        if (name != null && taken(NAMES + name, tenantId, value, create, unchanged)) {
            conflicts.add("/name: '" + name + "' is already taken");
        }
        for (String host : hosts) {
            if (taken(HOSTS + host, tenantId, value, create, unchanged)) {
                conflicts.add("/hosts: " + host + " is already used by another tenant");
            }
        }
        if (!conflicts.isEmpty()) {
            return new Reserved(conflicts, List.of());
        }
        if (!etcd.putAllIfUnchanged(create, unchanged)) {
            return new Reserved(List.of("Another change claimed the same name or host at the same time, try again"),
                    List.of());
        }
        return new Reserved(List.of(), create.keySet().stream()
                .filter(key -> key.startsWith(HOSTS))
                .map(key -> key.substring(HOSTS.length()))
                .toList());
    }

    public void releaseName(UUID tenantId, String name) {
        release(NAMES + name, tenantId);
    }

    public int releaseHosts(UUID tenantId, Collection<String> hosts) {
        int released = 0;
        for (String host : hosts) {
            if (release(HOSTS + host, tenantId)) {
                released++;
            }
        }
        return released;
    }

    public Map<String, Holder> names() {
        return list(NAMES);
    }

    public Map<String, Holder> hosts() {
        return list(HOSTS);
    }

    private boolean taken(String key, UUID tenantId, String value, Map<String, String> create,
            Map<String, String> unchanged) {
        Optional<String> current = etcd.get(key);
        if (current.isEmpty()) {
            create.put(key, value);
            return false;
        }
        if (heldBy(current.get(), tenantId)) {
            unchanged.put(key, current.get());
            return false;
        }
        return true;
    }

    private boolean release(String key, UUID tenantId) {
        Optional<String> current = etcd.get(key);
        if (current.isEmpty() || !heldBy(current.get(), tenantId)) {
            return false;
        }
        return etcd.deleteIfValue(key, current.get());
    }

    static boolean heldBy(String value, UUID tenantId) {
        return Holder.decode(value).map(holder -> holder.tenantId().equals(tenantId)).orElse(false);
    }

    private Map<String, Holder> list(String prefix) {
        Map<String, Holder> result = new LinkedHashMap<>();
        etcd.getPrefix(prefix).forEach((key, value) -> Holder.decode(value).ifPresentOrElse(
                holder -> result.put(key.substring(prefix.length()), holder),
                () -> log.warn("Skipping reservation {} with an unreadable value", key)));
        return result;
    }
}
