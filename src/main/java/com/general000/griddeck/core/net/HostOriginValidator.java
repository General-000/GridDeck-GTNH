package com.general000.griddeck.core.net;

import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import com.general000.griddeck.core.config.CoreConfig;

/**
 * Anti-DNS-rebinding and Cross-Site WebSocket Hijacking (CSWSH) validator for HTTP {@code Host}
 * and {@code Origin} headers.
 * Always allows loopback hosts ({@code 127.0.0.1}, {@code localhost}, {@code ::1}, {@code [::1]}),
 * explicit non-wildcard {@code bindHost}, and comma/semicolon-separated entries in {@code publicHosts}.
 */
public final class HostOriginValidator {

    private static final Set<String> LOOPBACK_HOSTS;
    private static final Set<String> WILDCARD_HOSTS;

    static {
        Set<String> lb = new HashSet<String>();
        lb.add("127.0.0.1");
        lb.add("localhost");
        lb.add("::1");
        lb.add("0:0:0:0:0:0:0:1");
        LOOPBACK_HOSTS = Collections.unmodifiableSet(lb);

        Set<String> wc = new HashSet<String>();
        wc.add("");
        wc.add("0.0.0.0");
        wc.add("::");
        wc.add("0:0:0:0:0:0:0:0");
        wc.add("*");
        WILDCARD_HOSTS = Collections.unmodifiableSet(wc);
    }

    private final CoreConfig config;

    private volatile String cachedBindHost;
    private volatile String cachedPublicHosts;
    private volatile Set<String> cachedAllowedHosts;

    public HostOriginValidator(CoreConfig config) {
        this.config = config;
    }

    public HostOriginValidator(String bindHost, String publicHosts) {
        this.config = null;
        String safeBind = bindHost == null ? "" : bindHost;
        String safePub = publicHosts == null ? "" : publicHosts;
        this.cachedBindHost = safeBind;
        this.cachedPublicHosts = safePub;
        this.cachedAllowedHosts = buildAllowedHosts(safeBind, safePub);
    }

    /**
     * Validates an HTTP {@code Host} header against loopback, explicit bindHost, and publicHosts.
     */
    public boolean isHostAllowed(String hostHeader) {
        String normalized = parseHostAuthority(hostHeader);
        if (normalized == null) {
            return false;
        }
        return getAllowedHosts().contains(normalized);
    }

    /**
     * Validates an optional HTTP {@code Origin} header.
     * Returns {@code true} when {@code originHeader} is null or empty (non-browser or same-origin client).
     * Rejects {@code "null"} origins, non-HTTP(S) schemes, and origins whose host is not whitelisted.
     */
    public boolean isOriginAllowed(String originHeader) {
        if (originHeader == null) {
            return true;
        }
        String trimmed = originHeader.trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        if ("null".equalsIgnoreCase(trimmed)) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        String authority;
        if (lower.startsWith("http://")) {
            authority = trimmed.substring(7);
        } else if (lower.startsWith("https://")) {
            authority = trimmed.substring(8);
        } else {
            return false;
        }
        // RFC 6454 Origin must not contain path, query, fragment, or userinfo
        String normalized = parseHostAuthority(authority);
        if (normalized == null) {
            return false;
        }
        return getAllowedHosts().contains(normalized);
    }

    private Set<String> getAllowedHosts() {
        if (config == null) {
            return cachedAllowedHosts;
        }
        String curBind = config.bindHost == null ? "" : config.bindHost;
        String curPub = config.publicHosts == null ? "" : config.publicHosts;
        Set<String> snap = cachedAllowedHosts;
        if (snap != null && curBind.equals(cachedBindHost) && curPub.equals(cachedPublicHosts)) {
            return snap;
        }
        Set<String> rebuilt = buildAllowedHosts(curBind, curPub);
        cachedBindHost = curBind;
        cachedPublicHosts = curPub;
        cachedAllowedHosts = rebuilt;
        return rebuilt;
    }

    private static Set<String> buildAllowedHosts(String bindHost, String publicHosts) {
        Set<String> allowed = new HashSet<String>(LOOPBACK_HOSTS);
        String normBind = parseConfigHostEntry(bindHost);
        if (normBind != null && !WILDCARD_HOSTS.contains(normBind)) {
            allowed.add(normBind);
        }
        if (publicHosts != null && !publicHosts.trim().isEmpty()) {
            String[] entries = publicHosts.split("[,;]");
            for (String raw : entries) {
                String norm = parseConfigHostEntry(raw);
                if (norm != null && !WILDCARD_HOSTS.contains(norm)) {
                    allowed.add(norm);
                }
            }
        }
        return Collections.unmodifiableSet(allowed);
    }

    /**
     * Parses a user-configured host entry (e.g. {@code grid.example.com}, {@code 192.168.1.10:8090},
     * {@code https://grid.example.com/}, or {@code [::1]:8090}).
     */
    static String parseConfigHostEntry(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        String lower = s.toLowerCase(Locale.ROOT);
        if (lower.startsWith("http://")) {
            s = s.substring(7);
        } else if (lower.startsWith("https://")) {
            s = s.substring(8);
        } else if (lower.startsWith("ws://")) {
            s = s.substring(5);
        } else if (lower.startsWith("wss://")) {
            s = s.substring(6);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        int query = s.indexOf('?');
        if (query >= 0) {
            s = s.substring(0, query);
        }
        int frag = s.indexOf('#');
        if (frag >= 0) {
            s = s.substring(0, frag);
        }
        return parseHostAuthority(s);
    }

    /**
     * Strictly parses an authority {@code host} or {@code host:port} or {@code [ipv6]:port}
     * and returns the lowercased host without brackets or port, or {@code null} if malformed.
     */
    static String parseHostAuthority(String raw) {
        if (raw == null) {
            return null;
        }
        String s = raw.trim();
        if (s.isEmpty()) {
            return null;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c <= 0x20 || c >= 0x7F || c == '/' || c == '\\' || c == '@' || c == '?' || c == '#') {
                return null;
            }
        }
        if (s.startsWith("[")) {
            int close = s.indexOf(']');
            if (close <= 1) {
                return null;
            }
            String ipv6 = s.substring(1, close).toLowerCase(Locale.ROOT);
            if (!isValidIpv6Literal(ipv6)) {
                return null;
            }
            String rest = s.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":") || !isValidPort(rest.substring(1))) {
                    return null;
                }
            }
            return ipv6;
        }

        int firstColon = s.indexOf(':');
        if (firstColon < 0) {
            return s.toLowerCase(Locale.ROOT);
        }
        int lastColon = s.lastIndexOf(':');
        if (firstColon == lastColon) {
            // host:port
            String host = s.substring(0, firstColon);
            String port = s.substring(firstColon + 1);
            if (host.isEmpty() || !isValidPort(port)) {
                return null;
            }
            return host.toLowerCase(Locale.ROOT);
        }
        // Multiple colons: bare IPv6 address (e.g. ::1)
        String lowerIpv6 = s.toLowerCase(Locale.ROOT);
        return isValidIpv6Literal(lowerIpv6) ? lowerIpv6 : null;
    }

    private static boolean isValidPort(String portStr) {
        if (portStr == null || portStr.isEmpty() || portStr.length() > 5) {
            return false;
        }
        int val = 0;
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
            val = val * 10 + (c - '0');
        }
        return val >= 1 && val <= 65535;
    }

    private static boolean isValidIpv6Literal(String ipv6) {
        if (ipv6 == null || ipv6.isEmpty() || ipv6.indexOf(':') < 0) {
            return false;
        }
        for (int i = 0; i < ipv6.length(); i++) {
            char c = ipv6.charAt(i);
            boolean ok = (c >= '0' && c <= '9')
                || (c >= 'a' && c <= 'f')
                || c == ':'
                || c == '.';
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
