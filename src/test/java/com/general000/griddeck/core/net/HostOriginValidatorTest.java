package com.general000.griddeck.core.net;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import com.general000.griddeck.core.config.CoreConfig;

/**
 * Unit tests for P1-1 {@link HostOriginValidator} covering loopback, IPv6,
 * reverse-proxy {@code publicHosts}, DNS rebinding attacks, and cross-origin WS/CSRF blocking.
 */
public class HostOriginValidatorTest {

    @Test
    public void allowsLoopbackAndIpv6LoopbackByDefault() {
        HostOriginValidator v = new HostOriginValidator("127.0.0.1", "");

        assertTrue(v.isHostAllowed("localhost"));
        assertTrue(v.isHostAllowed("localhost:8090"));
        assertTrue(v.isHostAllowed("LOCALHOST:8090"));
        assertTrue(v.isHostAllowed("127.0.0.1"));
        assertTrue(v.isHostAllowed("127.0.0.1:8090"));
        assertTrue(v.isHostAllowed("[::1]"));
        assertTrue(v.isHostAllowed("[::1]:8090"));
        assertTrue(v.isHostAllowed("::1"));

        assertTrue(v.isOriginAllowed("http://localhost:8090"));
        assertTrue(v.isOriginAllowed("https://127.0.0.1:8443"));
        assertTrue(v.isOriginAllowed("http://[::1]:8090"));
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
    public void honorsExplicitBindHostAndPublicHostsWithSchemeOrPort() {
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

        assertTrue(v.isOriginAllowed("https://grid.example.com"));
        assertTrue(v.isOriginAllowed("http://192.168.1.10:8090"));
        assertTrue(v.isOriginAllowed("http://[fd00::42]:8090"));

        assertFalse(v.isHostAllowed("192.168.1.11:8090"));
        assertFalse(v.isHostAllowed("sub.grid.example.com"));
    }

    @Test
    public void validatesOriginForCrossSiteWebSocketAndNullOrigin() {
        HostOriginValidator v = new HostOriginValidator("127.0.0.1", "grid.example.com");

        // Missing or empty Origin is allowed (non-browser or same-origin client)
        assertTrue(v.isOriginAllowed(null));
        assertTrue(v.isOriginAllowed(""));
        assertTrue(v.isOriginAllowed("   "));

        // Sandboxed / opaque "null" origin must be rejected
        assertFalse(v.isOriginAllowed("null"));
        assertFalse(v.isOriginAllowed("NULL"));

        // Cross-origin attacker sites & non-HTTP schemes must be rejected
        assertFalse(v.isOriginAllowed("https://evil.example.org"));
        assertFalse(v.isOriginAllowed("http://localhost.attacker.io:8090"));
        assertFalse(v.isOriginAllowed("file:///etc/passwd"));
        assertFalse(v.isOriginAllowed("javascript:alert(1)"));
        assertFalse(v.isOriginAllowed("http://evil.com@localhost:8090"));

        // Whitelisted Origin passes
        assertTrue(v.isOriginAllowed("https://grid.example.com:8443"));
    }
}
