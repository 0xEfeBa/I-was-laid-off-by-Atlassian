package dev.triedge.controlplane.validate;

import dev.triedge.tenant.TenantSpec;
import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

public class NamespaceOwnershipCheck {

    @FunctionalInterface
    public interface Resolver {
        List<InetAddress> resolve(String host) throws UnknownHostException;
    }

    public static final Resolver DNS = host -> Arrays.asList(InetAddress.getAllByName(host));

    private static final Pattern IP_LITERAL = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    private final Set<String> forbiddenHosts;
    private final Set<String> trustedHosts;
    private final Resolver resolver;

    public NamespaceOwnershipCheck(List<String> forbiddenHosts, List<String> trustedHosts, Resolver resolver) {
        this.forbiddenHosts = Set.copyOf(forbiddenHosts);
        this.trustedHosts = Set.copyOf(trustedHosts);
        this.resolver = resolver;
    }

    public List<String> violations(TenantSpec spec) {
        List<String> violations = new ArrayList<>();
        for (TenantSpec.Backend backend : spec.backends()) {
            if (!allowed(backend.host())) {
                violations.add("/backends: '" + backend.name() + "' points at " + backend.host()
                        + ", which tenants may not use");
            }
        }
        if (spec.hook() != null && !allowed(spec.hook().host())) {
            violations.add("/hook: " + spec.hook().host() + " is not an address tenants may use");
        }
        return violations;
    }

    private boolean allowed(String host) {
        if (forbiddenHosts.contains(host)
                || host.endsWith(".localhost")
                || host.endsWith(".internal")
                || IP_LITERAL.matcher(host).matches()) {
            return false;
        }
        if (trustedHosts.contains(host)) {
            return true;
        }
        return host.contains(".") && resolvesToPublicAddresses(host);
    }

    private boolean resolvesToPublicAddresses(String host) {
        List<InetAddress> addresses;
        try {
            addresses = resolver.resolve(host);
        } catch (UnknownHostException e) {
            return false;
        }
        return !addresses.isEmpty() && addresses.stream().allMatch(NamespaceOwnershipCheck::isPublic);
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet4Address) {
            int first = bytes[0] & 0xff;
            int second = bytes[1] & 0xff;
            return first != 0 && !(first == 100 && second >= 64 && second < 128);
        }
        return !(address instanceof Inet6Address) || (bytes[0] & 0xfe) != 0xfc;
    }
}
