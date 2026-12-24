package com.general000.griddeck.core.util;

import java.net.Inet4Address;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * DNS-resolved SSRF guard for outbound HTTP(S) clients (LLM providers, webhooks, ephemeral AI proxy).
 *
 * <p>Policy:
 * <ul>
 *   <li>Only {@code https://} URLs are accepted by default; {@code http://} is rejected unless the target
 *       host[:port] explicitly matches {@code outboundAllowedHosts} (e.g. {@code 127.0.0.1:11434} for Ollama).</li>
 *   <li>Resolves ALL DNS records via {@link InetAddress#getAllByName(String)} and rejects loopback,
 *       RFC1918 private, CGNAT ({@code 100.64.0.0/10}), link-local / cloud metadata ({@code 169.254.0.0/16},
 *       {@code fe80::/10}), IPv6 ULA ({@code fc00::/7}), unspecified ({@code 0.0.0.0/8}, {@code ::}),
 *       multicast, IPv4-mapped IPv6 private/loopback, and GridDeck's own configured loopback port — unless
 *       explicitly matched in {@code outboundAllowedHosts}.</li>
 * </ul>
 */
public final class OutboundUrlGuard {

    /**
     * Test-only toggle permitting loopback destinations on non-GridDeck ports during local JUnit tests.
     * Must remain {@code false} in production.
     */
    public static volatile boolean allowLoopbackForTests = false;

    public interface DnsResolver {
        InetAddress[] resolveAll(String host) throws UnknownHostException;
    }

    private static final DnsResolver SYSTEM_DNS = new DnsResolver() {
        @Override
        public InetAddress[] resolveAll(String host) throws UnknownHostException {
            return InetAddress.getAllByName(host);
        }
    };

    private static final class AllowRule {
        final String host;
        final int port; // -1 means any port (except GridDeck selfPort on loopback)

        AllowRule(String host, int port) {
            this.host = host;
            this.port = port;
        }

        boolean matches(String targetHost, int targetPort) {
            if (!host.equals(targetHost)) {
                return false;
            }
            return port < 0 || port == targetPort;
        }

        boolean matchesExactPort(String targetHost, int targetPort) {
            return host.equals(targetHost) && port == targetPort;
        }
    }

    private OutboundUrlGuard() {}

    public static void setAllowLoopbackForTests(boolean allow) {
        allowLoopbackForTests = allow;
    }

    /**
     * Parses a comma/semicolon-separated {@code outboundAllowedHosts} config string into clean entries.
     */
    public static List<String> parseAllowlist(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return Collections.emptyList();
        }
        String[] parts = raw.split("[,;]");
        List<String> out = new ArrayList<String>();
        for (String p : parts) {
            String t = p.trim();
            if (!t.isEmpty()) {
                out.add(t);
            }
        }
        return Collections.unmodifiableList(out);
    }

    /**
     * Non-throwing convenience check returning {@code true} iff {@code rawUrl} passes SSRF validation.
     */
    public static boolean isAllowed(String rawUrl, Collection<String> allowedHosts, int gridDeckPort) {
        try {
            validateAndResolve(rawUrl, allowedHosts, gridDeckPort);
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    /**
     * Validates {@code rawUrl} against scheme, allowlist, port, and DNS-resolved IP restrictions.
     *
     * @throws IllegalArgumentException if the URL syntax is invalid
     * @throws SecurityException if the URL is blocked by SSRF policy
     */
    public static URI validateAndResolve(String rawUrl, Collection<String> allowedHosts, int gridDeckPort) {
        return validateAndResolve(rawUrl, allowedHosts, gridDeckPort, SYSTEM_DNS);
    }

    /**
     * Validates {@code rawUrl} using an injectable {@link DnsResolver} (used by deterministic tests).
     */
    public static URI validateAndResolve(String rawUrl, Collection<String> allowedHosts, int gridDeckPort,
        DnsResolver resolver) {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IllegalArgumentException("Outbound URL cannot be empty");
        }
        URI uri;
        try {
            uri = new URI(rawUrl.trim());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("Malformed outbound URL: " + e.getMessage(), e);
        }

        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"https".equals(scheme) && !"http".equals(scheme)) {
            throw new SecurityException("Disallowed outbound URL scheme: " + scheme);
        }
        if (uri.getRawUserInfo() != null && !uri.getRawUserInfo().isEmpty()) {
            throw new SecurityException("Outbound URL must not contain userinfo credentials");
        }
        String rawHost = uri.getHost();
        if (rawHost == null || rawHost.trim().isEmpty()) {
            throw new IllegalArgumentException("Outbound URL is missing a valid host");
        }

        String host = normalizeHost(rawHost);
        int effectivePort = uri.getPort() > 0 ? uri.getPort() : ("https".equals(scheme) ? 443 : 80);
        if (effectivePort < 1 || effectivePort > 65535) {
            throw new IllegalArgumentException("Invalid outbound URL port: " + effectivePort);
        }

        List<AllowRule> rules = parseRules(allowedHosts);
        boolean allowlisted = false;
        boolean exactPortAllowlisted = false;
        for (AllowRule r : rules) {
            if (r.matches(host, effectivePort)) {
                allowlisted = true;
            }
            if (r.matchesExactPort(host, effectivePort)) {
                exactPortAllowlisted = true;
            }
        }

        boolean testLoopback = allowLoopbackForTests && isLoopbackHostName(host);

        if ("http".equals(scheme) && !allowlisted && !testLoopback) {
            throw new SecurityException(
                "Plaintext http:// outbound URL rejected (use https:// or add host:port to outboundAllowedHosts): "
                    + host + ":" + effectivePort);
        }

        DnsResolver dns = resolver != null ? resolver : SYSTEM_DNS;
        InetAddress[] resolved;
        try {
            resolved = dns.resolveAll(stripBrackets(rawHost));
        } catch (UnknownHostException e) {
            throw new SecurityException("Failed to resolve outbound host '" + host + "': " + e.getMessage(), e);
        }
        if (resolved == null || resolved.length == 0) {
            throw new SecurityException("DNS returned no addresses for outbound host: " + host);
        }

        for (InetAddress addr : resolved) {
            if (addr == null) {
                continue;
            }
            boolean loopbackAddr = isLoopbackAddress(addr);
            if (loopbackAddr && gridDeckPort > 0 && effectivePort == gridDeckPort && !exactPortAllowlisted) {
                throw new SecurityException(
                    "Outbound URL targeting GridDeck's own loopback port (" + gridDeckPort + ") is blocked");
            }
            if (allowlisted) {
                continue;
            }
            if (allowLoopbackForTests && loopbackAddr) {
                continue;
            }
            if (isPrivateOrRestrictedAddress(addr)) {
                throw new SecurityException(
                    "Outbound URL resolved to restricted/private address (" + addr.getHostAddress() + ")");
            }
        }

        return uri;
    }

    /**
     * Returns {@code true} if {@code addr} falls in loopback, RFC1918, CGNAT, link-local / cloud metadata,
     * IPv6 ULA, unspecified, multicast, or IPv4-mapped IPv6 restricted address space.
     */
    public static boolean isPrivateOrRestrictedAddress(InetAddress addr) {
        if (addr == null) {
            return true;
        }
        if (addr.isAnyLocalAddress()
            || addr.isLoopbackAddress()
            || addr.isLinkLocalAddress()
            || addr.isSiteLocalAddress()
            || addr.isMulticastAddress()) {
            return true;
        }

        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            return isRestrictedIpv4(raw[0] & 0xFF, raw[1] & 0xFF, raw[2] & 0xFF, raw[3] & 0xFF);
        }
        if (raw.length == 16) {
            // IPv6 ULA fc00::/7
            int b0 = raw[0] & 0xFF;
            if ((b0 & 0xFE) == 0xFC) {
                return true;
            }
            // IPv6 link-local fe80::/10
            int b1 = raw[1] & 0xFF;
            if (b0 == 0xFE && (b1 & 0xC0) == 0x80) {
                return true;
            }
            // IPv6 site-local deprecated fec0::/10
            if (b0 == 0xFE && (b1 & 0xC0) == 0xC0) {
                return true;
            }
            // IPv4-mapped IPv6 ::ffff:a.b.c.d or IPv4-compatible ::a.b.c.d
            boolean prefixZero10 = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    prefixZero10 = false;
                    break;
                }
            }
            if (prefixZero10) {
                boolean isMapped = (raw[10] == (byte) 0xFF && raw[11] == (byte) 0xFF);
                boolean isCompat = (raw[10] == 0 && raw[11] == 0);
                if (isMapped || isCompat) {
                    return isRestrictedIpv4(raw[12] & 0xFF, raw[13] & 0xFF, raw[14] & 0xFF, raw[15] & 0xFF);
                }
            }
            // NAT64 well-known prefix 64:ff9b::/96 -> embedded IPv4 in bytes 12..15
            if (b0 == 0x00 && b1 == 0x64 && (raw[2] & 0xFF) == 0xFF && (raw[3] & 0xFF) == 0x9B) {
                return isRestrictedIpv4(raw[12] & 0xFF, raw[13] & 0xFF, raw[14] & 0xFF, raw[15] & 0xFF);
            }
            // 6to4 prefix 2002::/16 -> embedded IPv4 in bytes 2..5
            if (b0 == 0x20 && b1 == 0x02) {
                return isRestrictedIpv4(raw[2] & 0xFF, raw[3] & 0xFF, raw[4] & 0xFF, raw[5] & 0xFF);
            }
        }
        return false;
    }

    public static boolean isLoopbackAddress(InetAddress addr) {
        if (addr == null) {
            return false;
        }
        if (addr.isLoopbackAddress()) {
            return true;
        }
        byte[] raw = addr.getAddress();
        if (raw.length == 4) {
            return (raw[0] & 0xFF) == 127;
        }
        if (raw.length == 16) {
            boolean prefixZero10 = true;
            for (int i = 0; i < 10; i++) {
                if (raw[i] != 0) {
                    prefixZero10 = false;
                    break;
                }
            }
            if (prefixZero10 && raw[10] == (byte) 0xFF && raw[11] == (byte) 0xFF) {
                return (raw[12] & 0xFF) == 127;
            }
            boolean allZero15 = true;
            for (int i = 0; i < 15; i++) {
                if (raw[i] != 0) {
                    allZero15 = false;
                    break;
                }
            }
            return allZero15 && raw[15] == 1;
        }
        return false;
    }

    private static boolean isRestrictedIpv4(int a, int b, int c, int d) {
        // 0.0.0.0/8 (unspecified / current network)
        if (a == 0) return true;
        // 10.0.0.0/8 (RFC1918)
        if (a == 10) return true;
        // 100.64.0.0/10 (RFC6598 CGNAT)
        if (a == 100 && b >= 64 && b <= 127) return true;
        // 127.0.0.0/8 (loopback)
        if (a == 127) return true;
        // 169.254.0.0/16 (link-local & AWS/GCP/Azure metadata 169.254.169.254)
        if (a == 169 && b == 254) return true;
        // 172.16.0.0/12 (RFC1918)
        if (a == 172 && b >= 16 && b <= 31) return true;
        // 192.0.0.0/24 (IETF protocol assignments)
        if (a == 192 && b == 0 && c == 0) return true;
        // 192.168.0.0/16 (RFC1918)
        if (a == 192 && b == 168) return true;
        // 198.18.0.0/15 (benchmarking)
        if (a == 198 && (b == 18 || b == 19)) return true;
        // 224.0.0.0/4 (multicast) & 240.0.0.0/4 (reserved / broadcast)
        if (a >= 224) return true;
        return false;
    }

    private static List<AllowRule> parseRules(Collection<String> allowedHosts) {
        if (allowedHosts == null || allowedHosts.isEmpty()) {
            return Collections.emptyList();
        }
        List<AllowRule> rules = new ArrayList<AllowRule>(allowedHosts.size());
        for (String entry : allowedHosts) {
            AllowRule r = parseSingleRule(entry);
            if (r != null) {
                rules.add(r);
            }
        }
        return rules;
    }

    private static AllowRule parseSingleRule(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        int defaultPort = -1;
        if (lower.startsWith("http://")) {
            s = s.substring(7);
        } else if (lower.startsWith("https://")) {
            s = s.substring(8);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        if (s.isEmpty()) {
            return null;
        }

        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close <= 1) {
                return null;
            }
            String host = normalizeHost(s.substring(1, close));
            String rest = s.substring(close + 1);
            int port = defaultPort;
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) {
                    return null;
                }
                port = parsePort(rest.substring(1));
                if (port < 0) {
                    return null;
                }
            }
            return new AllowRule(host, port);
        }

        int firstColon = s.indexOf(':');
        int lastColon = s.lastIndexOf(':');
        if (firstColon < 0) {
            return new AllowRule(normalizeHost(s), defaultPort);
        }
        if (firstColon == lastColon) {
            String host = normalizeHost(s.substring(0, firstColon));
            int port = parsePort(s.substring(firstColon + 1));
            if (host.isEmpty() || port < 0) {
                return null;
            }
            return new AllowRule(host, port);
        }
        // Bare IPv6 literal without port
        return new AllowRule(normalizeHost(s), defaultPort);
    }

    private static int parsePort(String s) {
        if (s == null || s.isEmpty() || s.length() > 5) {
            return -1;
        }
        int val = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            val = val * 10 + (c - '0');
        }
        return (val >= 1 && val <= 65535) ? val : -1;
    }

    private static String stripBrackets(String host) {
        String s = host.trim();
        if (s.startsWith("[") && s.endsWith("]") && s.length() > 2) {
            s = s.substring(1, s.length() - 1);
        }
        return s;
    }

    private static String normalizeHost(String rawHost) {
        String s = stripBrackets(rawHost).toLowerCase(Locale.ROOT);
        int pct = s.indexOf('%');
        if (pct > 0) {
            s = s.substring(0, pct);
        }
        if (s.indexOf(':') >= 0 && isIpv6LiteralChars(s)) {
            try {
                InetAddress addr = InetAddress.getByName(s);
                if (addr instanceof Inet6Address || addr instanceof Inet4Address) {
                    return addr.getHostAddress().toLowerCase(Locale.ROOT);
                }
            } catch (Exception parseErr) {
                // Safe fallback: leave malformed literal unchanged so downstream DNS/IP validation rejects it cleanly.
            }
        }
        return s;
    }

    private static boolean isLoopbackHostName(String normalizedHost) {
        if ("localhost".equals(normalizedHost) || "127.0.0.1".equals(normalizedHost)
            || "::1".equals(normalizedHost) || "0:0:0:0:0:0:0:1".equals(normalizedHost)) {
            return true;
        }
        return normalizedHost.startsWith("127.");
    }

    private static boolean isIpv6LiteralChars(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || c == ':' || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
