package com.general000.griddeck.core;

import static org.junit.Assert.*;

import java.nio.charset.StandardCharsets;

import org.junit.Test;

import com.general000.griddeck.core.net.BinaryFrameCodec;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

public class BinaryFrameCodecTest {

    @Test
    public void roundTripHeaderAndDeflate() throws Exception {
        byte[] raw = "GridDeck RTS Voxel Chunk Payload 0123456789 repeated repeated repeated".getBytes(StandardCharsets.UTF_8);
        byte[] deflated = BinaryFrameCodec.deflate(raw);
        assertTrue(deflated.length < raw.length);

        ByteBuf encoded = BinaryFrameCodec.encode(
            (byte) 0x05,
            42,
            1001,
            BinaryFrameCodec.FLAG_DEFLATED | BinaryFrameCodec.FLAG_LAST_CHUNK,
            deflated);
        try {
            BinaryFrameCodec.DecodedFrame dec = BinaryFrameCodec.decode(encoded);
            assertEquals(BinaryFrameCodec.PROTOCOL_VERSION, dec.version);
            assertEquals((byte) 0x05, dec.op);
            assertEquals(42, dec.channel);
            assertEquals(1001, dec.seq);
            assertTrue(dec.isDeflated());
            assertTrue(dec.isLastChunk());
            assertArrayEquals(raw, BinaryFrameCodec.inflate(dec.payload));
        } finally {
            encoded.release();
        }
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsTooShortFrame() {
        ByteBuf buf = Unpooled.wrappedBuffer(new byte[8]);
        try {
            BinaryFrameCodec.decode(buf);
        } finally {
            buf.release();
        }
    }
}
