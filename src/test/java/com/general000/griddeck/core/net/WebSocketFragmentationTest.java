package com.general000.griddeck.core.net;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.websocketx.BinaryWebSocketFrame;
import io.netty.handler.codec.http.websocketx.ContinuationWebSocketFrame;
import io.netty.handler.codec.http.websocketx.TextWebSocketFrame;

public class WebSocketFragmentationTest {

    @Test
    public void testMultiFragmentTextReassemblyForLargeScreenshotJson() {
        WebServerLayer.FrameReassembler reassembler = new WebServerLayer.FrameReassembler(4 * 1024 * 1024);

        // Simulate Chrome splitting a ~260 KiB screenshot upload JSON into 3 WebSocket frames
        StringBuilder bigPayload = new StringBuilder(270_000);
        bigPayload.append("{\"type\":\"ext.social.screenshot.upload\",\"reqId\":\"r42\",\"payload\":{\"dataBase64\":\"");
        for (int i = 0; i < 260_000; i++) {
            bigPayload.append((char) ('A' + (i % 26)));
        }
        bigPayload.append("\"}}");
        String expected = bigPayload.toString();

        String part1 = expected.substring(0, 131_072);
        String part2 = expected.substring(131_072, 240_000);
        String part3 = expected.substring(240_000);

        TextWebSocketFrame f1 = new TextWebSocketFrame(false, 0, part1);
        ContinuationWebSocketFrame f2 = new ContinuationWebSocketFrame(false, 0, part2);
        ContinuationWebSocketFrame f3 = new ContinuationWebSocketFrame(true, 0, part3);
        try {
            assertNull(reassembler.onText(f1));
            assertNull(reassembler.onContinuation(f2));
            Object done = reassembler.onContinuation(f3);
            assertEquals(expected, done);
        } finally {
            f1.release();
            f2.release();
            f3.release();
        }
    }

    @Test
    public void testMultiFragmentBinaryReassembly() {
        WebServerLayer.FrameReassembler reassembler = new WebServerLayer.FrameReassembler(1024);
        byte[] a = new byte[] { 1, 2, 3, 4 };
        byte[] b = new byte[] { 5, 6, 7, 8 };

        BinaryWebSocketFrame f1 = new BinaryWebSocketFrame(false, 0, Unpooled.wrappedBuffer(a));
        ContinuationWebSocketFrame f2 = new ContinuationWebSocketFrame(true, 0, Unpooled.wrappedBuffer(b));
        try {
            assertNull(reassembler.onBinary(f1));
            Object done = reassembler.onContinuation(f2);
            assertTrue(done instanceof byte[]);
            assertArrayEquals(new byte[] { 1, 2, 3, 4, 5, 6, 7, 8 }, (byte[]) done);
        } finally {
            f1.release();
            f2.release();
        }
    }

    @Test
    public void testOversizedFragmentRejectedSafely() {
        WebServerLayer.FrameReassembler reassembler = new WebServerLayer.FrameReassembler(100);
        TextWebSocketFrame f1 = new TextWebSocketFrame(false, 0, "012345678901234567890123456789012345678901234567890123456789");
        ContinuationWebSocketFrame f2 = new ContinuationWebSocketFrame(true, 0, "012345678901234567890123456789012345678901234567890123456789");
        try {
            assertNull(reassembler.onText(f1));
            assertNull(reassembler.onContinuation(f2));
            assertTrue(reassembler.wasOverflowed());
        } finally {
            f1.release();
            f2.release();
        }
    }

    @Test
    public void testUtf8ByteCapAndMaxFragmentCapTriggerOverflow() {
        // Multi-byte UTF-8: 4 Chinese chars = 12 bytes > 10 byte cap
        WebServerLayer.FrameReassembler utf8Cap = new WebServerLayer.FrameReassembler(10);
        TextWebSocketFrame cjk = new TextWebSocketFrame(true, 0, "工业高炉");
        try {
            assertNull(utf8Cap.onText(cjk));
            assertTrue(utf8Cap.wasOverflowed());
        } finally {
            cjk.release();
        }

        // Fragment count cap (> 4 fragments triggers overflow)
        WebServerLayer.FrameReassembler fragCap = new WebServerLayer.FrameReassembler(1024, 4);
        TextWebSocketFrame start = new TextWebSocketFrame(false, 0, "a");
        try {
            assertNull(fragCap.onText(start));
            for (int i = 0; i < 4; i++) {
                ContinuationWebSocketFrame cont = new ContinuationWebSocketFrame(i == 3, 0, "b");
                try {
                    assertNull(fragCap.onContinuation(cont));
                } finally {
                    cont.release();
                }
            }
            assertTrue(fragCap.wasOverflowed());
        } finally {
            start.release();
        }
    }
}
