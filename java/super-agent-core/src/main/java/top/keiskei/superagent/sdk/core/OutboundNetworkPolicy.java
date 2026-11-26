package top.keiskei.superagent.sdk.core;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public final class OutboundNetworkPolicy {
    private static final int MAX_RESPONSE_BYTES = 10 * 1024 * 1024;
    private final List<String> allowedHosts;
    private final List<Cidr> allowedCidrs;
    private final Set<Integer> allowedPorts;
    private final boolean denyPrivateNetworks;
    private final boolean allowHttp;
    private final String redirects;

    public OutboundNetworkPolicy(SdkConfig.NetworkConfig config) {
        if (config == null) throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Network policy is required");
        allowedHosts = validateHosts(config.getAllowHosts());
        allowedCidrs = config.getAllowCidrs().stream().map(Cidr::new).toList();
        allowedPorts = validatePorts(config.getAllowedPorts());
        denyPrivateNetworks = config.isDenyPrivateNetworks();
        allowHttp = config.isAllowHttp();
        redirects = config.getRedirects() == null ? "deny" : config.getRedirects().toLowerCase(Locale.ROOT);
        if (!Set.of("deny", "same-origin", "follow").contains(redirects)) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Invalid outbound redirect policy: " + redirects);
        }
    }

    private static List<String> validateHosts(List<String> hosts) {
        if (hosts == null) return List.of();
        return hosts.stream().map(host -> {
            if (host == null || host.isBlank()) {
                throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Outbound host allowlist contains a blank host");
            }
            String normalized = normalizeHost(host);
            if (normalized.startsWith("*.") && normalized.length() == 2 || normalized.contains("*") && !normalized.startsWith("*.")) {
                throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Invalid outbound host pattern: " + host);
            }
            return normalized;
        }).toList();
    }

    private static Set<Integer> validatePorts(List<Integer> ports) {
        if (ports == null) return Set.of();
        if (ports.stream().anyMatch(port -> port == null || port < 1 || port > 65535)) {
            throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Outbound allowed ports must be between 1 and 65535");
        }
        return Set.copyOf(ports);
    }

    public void authorize(URI uri) {
        resolve(uri);
    }

    public InetSocketAddress resolve(URI uri) {
        if (uri == null || uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawFragment() != null) {
            throw denied("Outbound URL must be an absolute HTTP(S) URL without credentials or fragments");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !("http".equals(scheme) && allowHttp)) {
            throw denied("Outbound HTTP is disabled; use HTTPS");
        }
        int port = effectivePort(uri);
        if (!allowedPorts.isEmpty() && !allowedPorts.contains(port)) {
            throw denied("Outbound port is not allowed: " + port);
        }
        String host = normalizeHost(uri.getHost());
        List<InetAddress> addresses = resolveAddresses(host);
        for (InetAddress address : addresses) verifyAddress(address, port, host);
        return new InetSocketAddress(addresses.get(0), port);
    }

    public List<InetAddress> resolveAddresses(String hostname) {
        String host = normalizeHost(hostname);
        if (!hostAllowed(host)) throw denied("Outbound host is not allowed: " + host);
        List<InetAddress> addresses;
        try {
            addresses = List.of(InetAddress.getAllByName(host));
        } catch (Exception error) {
            throw denied("Outbound host cannot be resolved: " + host);
        }
        if (addresses.isEmpty()) throw denied("Outbound host has no addresses: " + host);
        for (InetAddress address : addresses) verifyAddress(address, -1, host);
        return addresses;
    }

    public void authorizeRedirect(URI source, URI target) {
        authorize(target);
        if ("deny".equals(redirects)) throw denied("Outbound redirects are disabled");
        if ("https".equalsIgnoreCase(source.getScheme()) && "http".equalsIgnoreCase(target.getScheme())) {
            throw denied("HTTPS outbound redirects cannot downgrade to HTTP");
        }
        if ("same-origin".equals(redirects) && !isSameOrigin(source, target)) {
            throw denied("Cross-origin outbound redirects are disabled");
        }
    }

    public static int maxResponseBytes() { return MAX_RESPONSE_BYTES; }

    public static int maxRedirects() { return 5; }

    private void verifyAddress(InetAddress address, int port, String host) {
        if (denyPrivateNetworks && isPrivate(address)) throw denied("Outbound private or loopback address is denied");
        if (!addressAllowed(address, host)) throw denied("Outbound address is not allowed: " + address.getHostAddress());
        if (port >= 0 && !allowedPorts.isEmpty() && !allowedPorts.contains(port)) throw denied("Outbound port is not allowed");
    }

    private boolean hostAllowed(String host) {
        return allowedHosts.stream().anyMatch(pattern -> matchesHost(pattern, host)) || !allowedCidrs.isEmpty();
    }

    private boolean addressAllowed(InetAddress address, String host) {
        return allowedHosts.stream().anyMatch(pattern -> matchesHost(pattern, host))
                || allowedCidrs.stream().anyMatch(cidr -> cidr.contains(address));
    }

    private boolean matchesHost(String pattern, String host) {
        String normalized = normalizeHost(pattern);
        if (normalized.startsWith("*.")) return host.endsWith(normalized.substring(1)) && host.length() > normalized.length() - 1;
        return normalized.equals(host);
    }

    private static int effectivePort(URI uri) {
        if (uri.getPort() >= 0) return uri.getPort();
        return "https".equalsIgnoreCase(uri.getScheme()) ? 443 : 80;
    }

    public static boolean isSameOrigin(URI left, URI right) {
        return left.getScheme().equalsIgnoreCase(right.getScheme())
                && effectivePort(left) == effectivePort(right)
                && normalizeHost(left.getHost()).equals(normalizeHost(right.getHost()));
    }

    private static String normalizeHost(String host) {
        String value = host.toLowerCase(Locale.ROOT);
        return value.startsWith("[") && value.endsWith("]") ? value.substring(1, value.length() - 1) : value;
    }

    private static boolean isPrivate(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return true;
        if (address instanceof Inet6Address ipv6) {
            byte[] bytes = ipv6.getAddress();
            if ((bytes[0] & 0xfe) == 0xfc) return true;
            if (java.util.Arrays.equals(bytes, 0, 10, new byte[10], 0, 10)
                    && bytes[10] == (byte) 0xff && bytes[11] == (byte) 0xff) {
                try {
                    return isPrivate(InetAddress.getByAddress(java.util.Arrays.copyOfRange(bytes, 12, 16)));
                } catch (Exception ignored) {
                    return true;
                }
            }
        }
        return address instanceof Inet4Address && address.getAddress()[0] == 100 && address.getAddress()[1] >= 64 && address.getAddress()[1] <= 127;
    }

    private SuperAgentException denied(String message) {
        return new SuperAgentException(ErrorCode.NETWORK_POLICY_DENIED, message);
    }

    private static final class Cidr {
        private final byte[] network;
        private final int prefix;

        private Cidr(String value) {
            String[] parts = value.split("/", -1);
            if (parts.length != 2) throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Invalid CIDR: " + value);
            try {
                String literal = parts[0];
                if (literal.isEmpty() || literal.indexOf('%') >= 0
                        || !literal.matches("[0-9a-fA-F:.]+")
                        || !(literal.indexOf(':') >= 0 || literal.matches("[0-9.]+"))) {
                    throw new IllegalArgumentException();
                }
                network = InetAddress.getByName(literal).getAddress();
                prefix = Integer.parseInt(parts[1]);
                if (prefix < 0 || prefix > network.length * 8) throw new IllegalArgumentException();
            } catch (Exception error) {
                throw new SuperAgentException(ErrorCode.CONFIG_SCHEMA_INVALID, "Invalid CIDR: " + value);
            }
        }

        private boolean contains(InetAddress address) {
            byte[] candidate = address.getAddress();
            if (candidate.length != network.length) return false;
            int fullBytes = prefix / 8;
            int remaining = prefix % 8;
            for (int index = 0; index < fullBytes; index++) if (candidate[index] != network[index]) return false;
            return remaining == 0 || (candidate[fullBytes] & (0xff << (8 - remaining))) == (network[fullBytes] & (0xff << (8 - remaining)));
        }
    }
}
