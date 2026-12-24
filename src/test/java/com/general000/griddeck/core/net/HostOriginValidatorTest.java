package com.general000.griddeck.core.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.general000.griddeck.core.config.CoreConfig;

/**
 * Unit tests for {@link HostOriginValidator} covering loopback, IPv6 canonicalization,
 * reverse-proxy {@code publicHosts}, exact {@code host:port} authority matching,
 * blank Origin rejection, DNS rebinding attacks, and cross-origin WS/CSRF blocking.
 */
public class HostOriginValidatorTest {

    @Test
    public void allowsLoopbackAndCanonicalizedIpv6LoopbackByDefault() {
        HostOriginValidator v = new HostOriginValidator("127.0.0.1", "");

        assertTrue(v.isHostAllowed("localhost"));
        assertTrue(v.isHostAllowed("localhost:8090"));
        assertTrue(v.isHostAllowed("LOCALHOST:8090"));
        assertTrue(v.isHostAllowed("127.0.0.1"));
        assertTrue(v.isHostAllowed("127.0.0.1:8090"));
        assertTrue(v.isHostAllowed("[::1]"));
        assertTrue(v.isHostAllowed("[::1]:8090"));
        assertTrue(v.isHostAllowed("[0:0:0:0:0:0:0:1]:8090"));
        assertTrue(v.isHostAllowed("[0000::0001]:8090"));
        assertTrue(v.isHostAllowed("::1"));

        assertTrue(v.isOriginAllowed("http://localhost:8090", "localhost:8090"));
        assertTrue(v.isOriginAllowed("http://127.0.0.1:8090", "127.0.0.1:8090"));
        assertTrue(v.isOriginAllowed("http://[::1]:8090", "[::1]:8090"));
        // Canonical IPv6 comparison matches compressed & expanded forms
        assertTrue(v.isOriginAllowed("http://[::1]:8090", "[0:0:0:0:0:0:0:1]:8090"));
    }

    @Test
    public void rejectsPortMismatchesAndCrossPortLocalhostAttacks() {
        HostOriginValidator v = new HostOriginValidator("127.0.0.1", "");

        // Another local app on port 3000 cannot hijack GridDeck on port 8090
        assertFalse(v.isOriginAllowed("http://localhost:3000", "localhost:8090"));
        assertFalse(v.isOriginAllowed("http://127.0.0.1:3000", "127.0.0.1:8090"));
        assertFalse(v.isOriginAllowed("http://localhost", "localhost:8090")); // port 80 != 8090
        assertFalse(v.isOriginAllowed("https://localhost", "localhost:8090")); // port 443 != 8090
        assertFalse(v.isOriginAllowed("http://127.0.0.1:8090", "localhost:8090")); // host mismatch
        assertFalse(v.isOriginAllowed("http://[::1]:9000", "[::1]:8090"));

        // Exact authority match succeeds
        assertTrue(v.isOriginAllowed("http://localhost:80", "localhost"));
        assertTrue(v.isOriginAllowed("https://localhost:443", "localhost"));
    }

    @Test
    public void rejectsDnsRebindingAndMalformedHosts() {
        HostOriginValidator v = new HostOriginValidator("0.0.0.0", "");

        assertFalse(v.isHostAllowed(null));
        assertFalse(v.isHostAllowed(""));
        assertFalse(v.isHostAllowed("   "));
        assertFalse(v.isHostAllowed("evil.rebind.attacker.example:8090"));
        assertFalse(v.isHostAllowed("localhost.evil.com:8090"));
        assertFalse(v.isHostAllowed("evil.com@localhost:8090"));
        assertFalse(v.isHostAllowed("0.0.0.0:8090"));
        assertFalse(v.isHostAllowed("localhost:notaport"));
        assertFalse(v.isHostAllowed("[::1"));
    }

    @Test
    public void honorsExplicitBindHostAndPublicHostsWithSchemePortAndIpv6Canonicalization() {
        CoreConfig cfg = new CoreConfig();
        cfg.bindHost = "10.0.0.5";
        cfg.publicHosts = "https://Grid.Example.COM:8443/dashboard, 192.168.1.10:8090 ; [fd00::42]:8090";
        HostOriginValidator v = new HostOriginValidator(cfg);

        assertTrue(v.isHostAllowed("10.0.0.5:8090"));
        assertTrue(v.isHostAllowed("grid.example.com"));
        assertTrue(v.isHostAllowed("GRID.EXAMPLE.COM:443"));
        assertTrue(v.isHostAllowed("192.168.1.10:8090"));
        assertTrue(v.isHostAllowed("192.168.1.10"));
        assertTrue(v.isHostAllowed("[fd00::42]:8090"));
        assertTrue(v.isHostAllowed("[fd00:0:0:0:0:0:0:0042]:8090"));

        // Reverse proxy forwarding Host: 127.0.0.1:8090 while browser Origin matches explicit publicHosts host:port
        assertTrue(v.isOriginAllowed("https://grid.example.com:8443", "127.0.0.1:8090"));
        assertFalse(v.isOriginAllowed("https://grid.example.com:9999", "127.0.0.1:8090"));
        assertTrue(v.isOriginAllowed("http://192.168.1.10:8090", "192.168.1.10:8090"));
        assertTrue(v.isOriginAllowed("http://[fd00:0:0:0:0:0:0:42]:8090", "[fd00::42]:8090"));

        assertFalse(v.isHostAllowed("192.168.1.11:8090"));
        assertFalse(v.isHostAllowed("sub.grid.example.com"));
    }

    @Test
    public void validatesOriginForCrossSiteWebSocketBlankAndNullOrigin() {
        HostOriginValidator v = new HostOriginValidator("127.0.0.1", "grid.example.com");

        // Absent Origin header (null) is allowed (non-browser / curl)
        assertTrue(v.isOriginAllowed(null, "localhost:8090"));
        // Blank / whitespace-only Origin header MUST be rejected
        assertFalse(v.isOriginAllowed(""));
        assertFalse(v.isOriginAllowed("   "));
        assertFalse(v.isOriginAllowed("", "localhost:8090"));
        assertFalse(v.isOriginAllowed("   ", "localhost:8090"));

        // Sandboxed / opaque "null" origin must be rejected
        assertFalse(v.isOriginAllowed("null", "localhost:8090"));
        assertFalse(v.isOriginAllowed("NULL", "localhost:8090"));

        // Cross-origin attacker sites & non-HTTP schemes must be rejected
        assertFalse(v.isOriginAllowed("https://evil.example.org", "grid.example.com"));
        assertFalse(v.isOriginAllowed("http://localhost.attacker.io:8090", "localhost:8090"));
        assertFalse(v.isOriginAllowed("file:///etc/passwd", "localhost:8090"));
        assertFalse(v.isOriginAllowed("javascript:alert(1)", "localhost:8090"));
        assertFalse(v.isOriginAllowed("http://evil.com@localhost:8090", "localhost:8090"));

        // Whitelisted host-only publicHosts Origin matches HTTPS standard port 443
        assertTrue(v.isOriginAllowed("https://grid.example.com", "127.0.0.1:8090"));
    }
}
