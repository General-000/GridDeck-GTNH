package com.general000.griddeck.core.net;

import java.net.InetAddress;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import com.general000.griddeck.core.config.CoreConfig;

/**
 * Anti-DNS-rebinding and Cross-Site WebSocket Hijacking (CSWSH) validator for HTTP {@code Host}
 * and {@code Origin} headers.
 *
 * <p>Security properties:
 * <ul>
 *   <li>Always allows loopback hosts ({@code 127.0.0.1}, {@code localhost}, canonicalized {@code ::1}),
 *       explicit non-wildcard {@code bindHost}, and entries in {@code publicHosts}.</li>
 *   <li>Canonicalizes IPv6 literals via {@link InetAddress#getByName(String)} ONLY after strict literal syntax
 *       verification (zero DNS lookups).</li>
 *   <li>Rejects blank/whitespace-only {@code Origin} headers, {@code "null"} origins, and non-HTTP(S) schemes.</li>
 *   <li>Validates exact {@code host:effectivePort} authority matching between {@code Origin} and request {@code Host}
 *       (or an explicit {@code publicHosts} entry including port if specified).</li>
 * </ul>
 */
public final class HostOriginValidator {

    static final class Authority {
        final String host;
        final int port; // -1 if unspecified

        Authority(String host, int port) {
            this.host = host;
            this.port = port;
        }

        int effectivePort(int defaultPort) {
            return port > 0 ? port : defaultPort;
        }
    }

    private static final Set<String> LOOPBACK_HOSTS;
    private static final Set<String> WILDCARD_HOSTS;

    static {
        Set<String> lb = new HashSet<String>();
        lb.add("127.0.0.1");
        lb.add("localhost");
        lb.add("0:0:0:0:0:0:0:1");
        LOOPBACK_HOSTS = Collections.unmodifiableSet(lb);

        Set<String> wc = new HashSet<String>();
        wc.add("");
        wc.add("0.0.0.0");
        wc.add("0:0:0:0:0:0:0:0");
        wc.add("*");
        WILDCARD_HOSTS = Collections.unmodifiableSet(wc);
    }

    private static final class AllowedSnapshot {
        final Set<String> hosts;
        final List<Authority> publicAuthorities;

        AllowedSnapshot(Set<String> hosts, List<Authority> publicAuthorities) {
            this.hosts = hosts;
            this.publicAuthorities = publicAuthorities;
        }
    }

    private final CoreConfig config;

    private volatile String cachedBindHost;
    private volatile String cachedPublicHosts;
    private volatile AllowedSnapshot cachedSnapshot;

    public HostOriginValidator(CoreConfig config) {
        this.config = config;
    }

    public HostOriginValidator(String bindHost, String publicHosts) {
        this.config = null;
        String safeBind = bindHost == null ? "" : bindHost;
        String safePub = publicHosts == null ? "" : publicHosts;
        this.cachedBindHost = safeBind;
        this.cachedPublicHosts = safePub;
        this.cachedSnapshot = buildSnapshot(safeBind, safePub);
    }

    /**
     * Validates an HTTP {@code Host} header against loopback, explicit bindHost, and publicHosts.
     */
    public boolean isHostAllowed(String hostHeader) {
        Authority auth = parseAuthority(hostHeader);
        if (auth == null) {
            return false;
        }
        return getSnapshot().hosts.contains(auth.host);
    }

    /**
     * Validates an optional HTTP {@code Origin} header without request Host context.
     * Returns {@code true} when {@code originHeader} is {@code null} (header absent).
     * Rejects blank/whitespace-only headers, {@code "null"} origins, non-HTTP(S) schemes, and disallowed hosts.
     */
    public boolean isOriginAllowed(String originHeader) {
        return isOriginAllowed(originHeader, null);
    }

    /**
     * Validates an optional HTTP {@code Origin} header with exact {@code host:effectivePort} authority matching
     * against {@code requestHostHeader} (or an explicit {@code publicHosts} entry including port if specified).
     *
     * @param originHeader raw HTTP {@code Origin} header ({@code null} means header absent -&gt; allowed)
     * @param requestHostHeader raw HTTP {@code Host} header from the same request (nullable for legacy callers)
     */
    public boolean isOriginAllowed(String originHeader, String requestHostHeader) {
        if (originHeader == null) {
            return true;
        }
        String trimmed = originHeader.trim();
        // Reject blank / whitespace-only Origin headers explicitly
        if (trimmed.isEmpty()) {
            return false;
        }
        if ("null".equalsIgnoreCase(trimmed)) {
            return false;
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        int defaultPort;
        String authorityStr;
        if (lower.startsWith("http://")) {
            defaultPort = 80;
            authorityStr = trimmed.substring(7);
        } else if (lower.startsWith("https://")) {
            defaultPort = 443;
            authorityStr = trimmed.substring(8);
        } else {
            return false;
        }

        // RFC 6454 Origin must not contain path, query, fragment, or userinfo
        Authority originAuth = parseAuthority(authorityStr);
        if (originAuth == null) {
            return false;
        }

        AllowedSnapshot snap = getSnapshot();
        if (!snap.hosts.contains(originAuth.host)) {
            return false;
        }

        int originEffectivePort = originAuth.effectivePort(defaultPort);

        // If no request Host header was provided (legacy 1-arg call), host allowlist check is sufficient
        if (requestHostHeader == null) {
            return true;
        }
        Authority reqAuth = parseAuthority(requestHostHeader);
        if (reqAuth == null) {
            return false;
        }

        // 1. Exact host:effectivePort match with request Host header
        int reqEffectivePort = reqAuth.effectivePort(defaultPort);
        if (originAuth.host.equals(reqAuth.host) && originEffectivePort == reqEffectivePort) {
            return true;
        }

        // 2. Explicit publicHosts match (e.g. reverse proxy rewriting Host to 127.0.0.1:8090 while
        //    browser sends Origin: https://grid.example.com or https://grid.example.com:8443)
        for (Authority pub : snap.publicAuthorities) {
            if (!pub.host.equals(originAuth.host)) {
                continue;
            }
            if (pub.port > 0) {
                if (originEffectivePort == pub.port) {
                    return true;
                }
            } else {
                // Host-only publicHosts entry matches standard HTTP/HTTPS ports or request port
                if (originEffectivePort == 80 || originEffectivePort == 443 || originEffectivePort == reqEffectivePort) {
                    return true;
                }
            }
        }

        return false;
    }

    private AllowedSnapshot getSnapshot() {
        if (config == null) {
            return cachedSnapshot;
        }
        String curBind = config.bindHost == null ? "" : config.bindHost;
        String curPub = config.publicHosts == null ? "" : config.publicHosts;
        AllowedSnapshot snap = cachedSnapshot;
        if (snap != null && curBind.equals(cachedBindHost) && curPub.equals(cachedPublicHosts)) {
            return snap;
        }
        AllowedSnapshot rebuilt = buildSnapshot(curBind, curPub);
        cachedBindHost = curBind;
        cachedPublicHosts = curPub;
        cachedSnapshot = rebuilt;
        return rebuilt;
    }

    private static AllowedSnapshot buildSnapshot(String bindHost, String publicHosts) {
        Set<String> allowed = new HashSet<String>(LOOPBACK_HOSTS);
        List<Authority> pubList = new ArrayList<Authority>();

        Authority bindAuth = parseConfigAuthorityEntry(bindHost);
        if (bindAuth != null && !WILDCARD_HOSTS.contains(bindAuth.host)) {
            allowed.add(bindAuth.host);
        }
        if (publicHosts != null && !publicHosts.trim().isEmpty()) {
            String[] entries = publicHosts.split("[,;]");
            for (String raw : entries) {
                Authority pubAuth = parseConfigAuthorityEntry(raw);
                if (pubAuth != null && !WILDCARD_HOSTS.contains(pubAuth.host)) {
                    allowed.add(pubAuth.host);
                    pubList.add(pubAuth);
                }
            }
        }
        return new AllowedSnapshot(Collections.unmodifiableSet(allowed), Collections.unmodifiableList(pubList));
    }

    /**
     * Parses a user-configured host entry (e.g. {@code grid.example.com}, {@code 192.168.1.10:8090},
     * {@code https://grid.example.com:8443/}, or {@code [::1]:8090}) preserving any explicit port.
     */
    static Authority parseConfigAuthorityEntry(String raw) {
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
        return parseAuthority(s);
    }

    static String parseConfigHostEntry(String raw) {
        Authority a = parseConfigAuthorityEntry(raw);
        return a != null ? a.host : null;
    }

    /**
     * Strictly parses an authority {@code host}, {@code host:port}, or {@code [ipv6]:port}
     * and returns the canonical host (IPv6 literals normalized without DNS) and optional port.
     */
    static Authority parseAuthority(String raw) {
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
            String canonical = canonicalizeIpv6Literal(ipv6);
            if (canonical == null) {
                return null;
            }
            String rest = s.substring(close + 1);
            int port = -1;
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) {
                    return null;
                }
                port = parsePort(rest.substring(1));
                if (port < 0) {
                    return null;
                }
            }
            return new Authority(canonical, port);
        }

        int firstColon = s.indexOf(':');
        if (firstColon < 0) {
            return new Authority(s.toLowerCase(Locale.ROOT), -1);
        }
        int lastColon = s.lastIndexOf(':');
        if (firstColon == lastColon) {
            String host = s.substring(0, firstColon);
            int port = parsePort(s.substring(firstColon + 1));
            if (host.isEmpty() || port < 0) {
                return null;
            }
            return new Authority(host.toLowerCase(Locale.ROOT), port);
        }
        // Multiple colons: bare IPv6 literal (e.g. ::1)
        String canonical = canonicalizeIpv6Literal(s.toLowerCase(Locale.ROOT));
        return canonical != null ? new Authority(canonical, -1) : null;
    }

    static String parseHostAuthority(String raw) {
        Authority a = parseAuthority(raw);
        return a != null ? a.host : null;
    }

    /**
     * Canonicalizes a verified IPv6 literal via {@link InetAddress#getByName(String)} without ever
     * triggering DNS lookups (all characters are strictly verified as IPv6 literal syntax first).
     */
    public static String canonicalizeIpv6Literal(String ipv6) {
        if (!isValidIpv6Literal(ipv6)) {
            return null;
        }
        try {
            InetAddress addr = InetAddress.getByName(ipv6);
            return addr.getHostAddress().toLowerCase(Locale.ROOT);
        } catch (Exception e) {
            return null;
        }
    }

    private static int parsePort(String portStr) {
        if (portStr == null || portStr.isEmpty() || portStr.length() > 5) {
            return -1;
        }
        int val = 0;
        for (int i = 0; i < portStr.length(); i++) {
            char c = portStr.charAt(i);
            if (c < '0' || c > '9') {
                return -1;
            }
            val = val * 10 + (c - '0');
        }
        return (val >= 1 && val <= 65535) ? val : -1;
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
