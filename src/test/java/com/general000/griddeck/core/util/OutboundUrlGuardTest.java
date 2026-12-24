package com.general000.griddeck.core.util;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.After;
import org.junit.Test;

/**
 * Unit tests for {@link OutboundUrlGuard}: DNS-resolved SSRF protection against
 * RFC1918, cloud metadata (169.254.169.254), loopback, GridDeck's own port,
 * IPv6 ULA, IPv4-mapped IPv6, plaintext http, and allowlisted Ollama endpoints.
 */
public class OutboundUrlGuardTest {

    @After
    public void tearDown() {
        OutboundUrlGuard.setAllowLoopbackForTests(false);
    }

    private static OutboundUrlGuard.DnsResolver mockDns(final Map<String, byte[][]> records) {
        return new OutboundUrlGuard.DnsResolver() {
            @Override
            public InetAddress[] resolveAll(String host) throws UnknownHostException {
                byte[][] ips = records.get(host);
                if (ips == null) {
                    return InetAddress.getAllByName(host);
                }
                InetAddress[] out = new InetAddress[ips.length];
                for (int i = 0; i < ips.length; i++) {
                    out[i] = InetAddress.getByAddress(host, ips[i]);
                }
                return out;
            }
        };
    }

    @Test
    public void allowsPublicHttpsEndpoints() {
        Map<String, byte[][]> dns = new HashMap<String, byte[][]>();
        dns.put("api.openai.com", new byte[][] { new byte[] { (byte) 104, 18, 7, (byte) 192 } });

        URI uri = OutboundUrlGuard.validateAndResolve(
            "https://api.openai.com/v1/chat/completions",
            Collections.<String>emptyList(),
            8090,
            mockDns(dns));
        assertNotNull(uri);
        assertEquals("api.openai.com", uri.getHost());
    }

    @Test
    public void blocksPlaintextHttpRfc1918MetadataLoopbackAndIpv6Ula() {
        Map<String, byte[][]> dns = new HashMap<String, byte[][]>();
        dns.put("public.example.com", new byte[][] { new byte[] { 93, (byte) 184, (byte) 216, 34 } });
        dns.put("rebind.evil.test", new byte[][] {
            new byte[] { 93, (byte) 184, (byte) 216, 34 },
            new byte[] { 10, 0, 0, 5 } // Dual-homed DNS rebinding to RFC1918
        });
        dns.put("meta.evil.test", new byte[][] { new byte[] { (byte) 169, (byte) 254, (byte) 169, (byte) 254 } });
        dns.put("ula.evil.test", new byte[][] {
            new byte[] { (byte) 0xFD, 0x12, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 1 }
        });
        dns.put("mapped.evil.test", new byte[][] {
            new byte[] { 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, (byte) 0xFF, (byte) 0xFF, (byte) 192, (byte) 168, 1, 10 }
        });
        OutboundUrlGuard.DnsResolver resolver = mockDns(dns);

        String[] blockedUrls = new String[] {
            "http://public.example.com/webhook",          // plaintext HTTP without allowlist
            "https://10.0.0.1/secret",                    // RFC1918 10/8
            "https://172.16.5.4/secret",                  // RFC1918 172.16/12
            "https://192.168.1.1/admin",                  // RFC1918 192.168/16
            "https://169.254.169.254/latest/meta-data/",  // AWS/cloud metadata
            "https://127.0.0.1:8090/api/health",          // Loopback + GridDeck own port
            "https://[::1]:8090/api/health",              // IPv6 loopback + own port
            "https://[fc00::1]/internal",                 // IPv6 ULA
            "https://[fe80::1]/linklocal",                // IPv6 link-local
            "https://0.0.0.0/unspec",                     // Unspecified
            "https://rebind.evil.test/api",               // Mixed public + RFC1918 DNS
            "https://meta.evil.test/latest",              // DNS resolving to 169.254.169.254
            "https://ula.evil.test/api",                  // DNS resolving to fd12::1
            "https://mapped.evil.test/api",               // IPv4-mapped IPv6 RFC1918
            "https://user:pass@public.example.com/api",   // Userinfo rejected
            "file:///etc/passwd"                          // Non-HTTP scheme
        };

        for (String url : blockedUrls) {
            try {
                OutboundUrlGuard.validateAndResolve(url, Collections.<String>emptyList(), 8090, resolver);
                fail("Expected SecurityException for SSRF URL: " + url);
            } catch (SecurityException expected) {
                assertNotNull(expected.getMessage());
            }
        }
    }

    @Test
    public void allowsAllowlistedLocalOllamaWhileBlockingGridDeckOwnPort() {
        List<String> allowlist = OutboundUrlGuard.parseAllowlist("127.0.0.1:11434, ollama.local:11434");

        URI ollama = OutboundUrlGuard.validateAndResolve(
            "http://127.0.0.1:11434/api/chat",
            allowlist,
            8090);
        assertNotNull(ollama);
        assertEquals(11434, ollama.getPort());

        // Different port on loopback (GridDeck's own port 8090) MUST still be blocked
        try {
            OutboundUrlGuard.validateAndResolve("http://127.0.0.1:8090/api/auth/local", allowlist, 8090);
            fail("Expected GridDeck own port to remain blocked");
        } catch (SecurityException expected) {}

        // Even a host-only allowlist entry must NOT permit hitting GridDeck's own loopback port
        List<String> broadLoopback = OutboundUrlGuard.parseAllowlist("127.0.0.1");
        try {
            OutboundUrlGuard.validateAndResolve("http://127.0.0.1:8090/api/health", broadLoopback, 8090);
            fail("Expected GridDeck self-port protection even with host-only loopback allowlist");
        } catch (SecurityException expected) {
            assertTrue(expected.getMessage().contains("8090"));
        }
    }

    @Test
    public void testLoopbackFlagAllowsEphemeralTestPortButStillBlocksGridDeckPort() {
        OutboundUrlGuard.setAllowLoopbackForTests(true);
        URI ephemeral = OutboundUrlGuard.validateAndResolve(
            "http://127.0.0.1:19999/mock", Collections.<String>emptyList(), 8090);
        assertEquals(19999, ephemeral.getPort());

        try {
            OutboundUrlGuard.validateAndResolve(
                "http://127.0.0.1:8090/api/health", Collections.<String>emptyList(), 8090);
            fail("Expected GridDeck own port to stay blocked even with allowLoopbackForTests=true");
        } catch (SecurityException expected) {}
    }
}
