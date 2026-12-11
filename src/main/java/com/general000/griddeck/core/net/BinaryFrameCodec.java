package com.general000.griddeck.core.net;

import java.io.ByteArrayOutputStream;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;

/**
 * 12-byte big-endian binary WebSocket frame header codec + manual Deflate helper.
 * Layout:
 * <pre>
 *   0      1      2..3        4..7     8..11    12..N
 *   Ver(1) Op(1)  Channel(2)  Seq(4)   Flags(4) Payload
 * </pre>
 */
public final class BinaryFrameCodec {

    public static final byte PROTOCOL_VERSION = 0x01;
    public static final byte CORE_CONTROL_OP = 0x00;
    public static final int HEADER_SIZE = 12;

    public static final int FLAG_DEFLATED = 1;
    public static final int FLAG_LAST_CHUNK = 1 << 1;

    private static final int MAX_INFLATE_BYTES = 8 * 1024 * 1024;

    public static final class DecodedFrame {
        public final byte version;
        public final byte op;
        public final int channel;
        public final int seq;
        public final int flags;
        public final byte[] payload;

        public DecodedFrame(byte version, byte op, int channel, int seq, int flags, byte[] payload) {
            this.version = version;
            this.op = op;
            this.channel = channel;
            this.seq = seq;
            this.flags = flags;
            this.payload = payload;
        }

        public boolean isDeflated() {
            return (flags & FLAG_DEFLATED) != 0;
        }

        public boolean isLastChunk() {
            return (flags & FLAG_LAST_CHUNK) != 0;
        }
    }

    private BinaryFrameCodec() {}

    public static ByteBuf encode(byte op, int channel, int seq, int flags, byte[] payload) {
        if (channel < 0 || channel > 0xFFFF) {
            throw new IllegalArgumentException("Channel out of uint16 range: " + channel);
        }
        byte[] body = payload == null ? new byte[0] : payload;
        ByteBuf buf = Unpooled.buffer(HEADER_SIZE + body.length);
        buf.writeByte(PROTOCOL_VERSION);
        buf.writeByte(op);
        buf.writeShort(channel & 0xFFFF);
        buf.writeInt(seq);
        buf.writeInt(flags);
        if (body.length > 0) {
            buf.writeBytes(body);
        }
        return buf;
    }

    public static DecodedFrame decode(ByteBuf buf) {
        if (buf == null || buf.readableBytes() < HEADER_SIZE) {
            throw new IllegalArgumentException("Binary frame shorter than 12-byte header");
        }
        int readerIndex = buf.readerIndex();
        byte ver = buf.getByte(readerIndex);
        if (ver != PROTOCOL_VERSION) {
            throw new IllegalArgumentException("Unsupported binary frame version: " + ver);
        }
        byte op = buf.getByte(readerIndex + 1);
        int channel = buf.getUnsignedShort(readerIndex + 2);
        int seq = buf.getInt(readerIndex + 4);
        int flags = buf.getInt(readerIndex + 8);
        int bodyLen = buf.readableBytes() - HEADER_SIZE;
        byte[] payload = new byte[bodyLen];
        if (bodyLen > 0) {
            buf.getBytes(readerIndex + HEADER_SIZE, payload);
        }
        return new DecodedFrame(ver, op, channel, seq, flags, payload);
    }

    public static byte[] deflate(byte[] raw) {
        if (raw == null || raw.length == 0) {
            return new byte[0];
        }
        Deflater deflater = new Deflater(Deflater.DEFAULT_COMPRESSION);
        try {
            deflater.setInput(raw);
            deflater.finish();
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, raw.length / 2));
            byte[] chunk = new byte[1024];
            while (!deflater.finished()) {
                int count = deflater.deflate(chunk);
                if (count > 0) {
                    out.write(chunk, 0, count);
                } else if (deflater.needsInput()) {
                    break;
                }
            }
            return out.toByteArray();
        } finally {
            deflater.end();
        }
    }

    public static byte[] inflate(byte[] compressed) throws DataFormatException {
        if (compressed == null || compressed.length == 0) {
            return new byte[0];
        }
        Inflater inflater = new Inflater();
        try {
            inflater.setInput(compressed);
            ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(64, compressed.length * 2));
            byte[] chunk = new byte[1024];
            int total = 0;
            while (!inflater.finished()) {
                int count = inflater.inflate(chunk);
                if (count > 0) {
                    total += count;
                    if (total > MAX_INFLATE_BYTES) {
                        throw new DataFormatException("Inflated payload exceeds safety limit");
                    }
                    out.write(chunk, 0, count);
                } else if (inflater.needsInput() || inflater.needsDictionary()) {
                    break;
                }
            }
            return out.toByteArray();
        } finally {
            inflater.end();
        }
    }
}
