package com.general000.griddeck.core.net;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.netty.handler.codec.http.DefaultFullHttpResponse;
import io.netty.handler.codec.http.FullHttpResponse;
import io.netty.handler.codec.http.HttpHeaders;
import io.netty.handler.codec.http.HttpResponseStatus;
import io.netty.handler.codec.http.HttpVersion;

/**
 * Unit tests for P1-2 HTTP security response headers ({@link HttpStaticHandler#applySecurityHeaders}).
 */
public class SecurityHeadersTest {

    @Test
    public void appliesFullHeadersIncludingCspToHtmlResponses() {
        FullHttpResponse resp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        resp.headers().set(HttpHeaders.Names.CONTENT_TYPE, "text/html; charset=utf-8");

        HttpStaticHandler.applySecurityHeaders(resp);

        assertEquals("nosniff", resp.headers().get("X-Content-Type-Options"));
        assertEquals("DENY", resp.headers().get("X-Frame-Options"));
        assertEquals("no-referrer", resp.headers().get("Referrer-Policy"));

        String csp = resp.headers().get("Content-Security-Policy");
        assertNotNull(csp);
        assertTrue(csp.contains("default-src 'self'"));
        assertTrue(csp.contains("script-src 'self'"));
        assertTrue(csp.contains("style-src 'self' 'unsafe-inline'"));
        assertTrue(csp.contains("connect-src 'self' ws: wss:"));
        assertTrue(csp.contains("object-src 'none'"));
        assertTrue(csp.contains("frame-ancestors 'none'"));
        assertTrue(csp.contains("base-uri 'self'"));
        assertEquals(HttpStaticHandler.HTML_CSP_POLICY, csp);
    }

    @Test
    public void appliesBaselineHeadersWithoutHtmlCspToNonHtmlResponses() {
        FullHttpResponse jsonResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.OK);
        jsonResp.headers().set(HttpHeaders.Names.CONTENT_TYPE, "application/json; charset=utf-8");

        HttpStaticHandler.applySecurityHeaders(jsonResp);

        assertEquals("nosniff", jsonResp.headers().get("X-Content-Type-Options"));
        assertEquals("DENY", jsonResp.headers().get("X-Frame-Options"));
        assertEquals("no-referrer", jsonResp.headers().get("Referrer-Policy"));
        assertNull(jsonResp.headers().get("Content-Security-Policy"));

        FullHttpResponse emptyResp = new DefaultFullHttpResponse(HttpVersion.HTTP_1_1, HttpResponseStatus.NO_CONTENT);
        HttpStaticHandler.applySecurityHeaders(emptyResp);

        assertEquals("nosniff", emptyResp.headers().get("X-Content-Type-Options"));
        assertEquals("DENY", emptyResp.headers().get("X-Frame-Options"));
        assertEquals("no-referrer", emptyResp.headers().get("Referrer-Policy"));
        assertNull(emptyResp.headers().get("Content-Security-Policy"));
    }
}
