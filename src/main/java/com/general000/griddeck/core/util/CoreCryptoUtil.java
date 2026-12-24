package com.general000.griddeck.core.util;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

/**
 * Shared cryptographic hashing, constant-time comparison, and streaming JSON nesting guard
 * for GridDeck Core and extensions. Pure Java 8 + Gson.
 */
public final class CoreCryptoUtil {

    public static final int DEFAULT_MAX_JSON_DEPTH = 32;
    private static final char[] HEX = "0123456789abcdef".toCharArray();

    private CoreCryptoUtil() {}

    /**
     * Computes lowercase 64-character SHA-256 hex digest of raw bytes.
     */
    public static String sha256Hex(byte[] input) {
        byte[] data = input == null ? new byte[0] : input;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return toHex(digest, digest.length);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Computes lowercase 64-character SHA-256 hex digest of a UTF-8 string.
     */
    public static String sha256Hex(String input) {
        return sha256Hex(input == null ? new byte[0] : input.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Computes a compact 20-character (80-bit) lowercase SHA-256 hex prefix suitable for cache filenames and ETags.
     */
    public static String sha256Short(byte[] input) {
        byte[] data = input == null ? new byte[0] : input;
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            return toHex(digest, 10);
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    /**
     * Computes a compact 20-character lowercase SHA-256 hex prefix of a UTF-8 string.
     */
    public static String sha256Short(String input) {
        return sha256Short(input == null ? new byte[0] : input.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Constant-time equality comparison for secrets, tokens, and codes.
     */
    public static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(
            a.getBytes(StandardCharsets.UTF_8),
            b.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Constant-time equality comparison for byte arrays.
     */
    public static boolean constantTimeEquals(byte[] a, byte[] b) {
        if (a == null || b == null) {
            return false;
        }
        return MessageDigest.isEqual(a, b);
    }

    /**
     * Validates JSON syntax and enforces a strict maximum nesting depth using Gson's streaming
     * {@link JsonReader} BEFORE invoking recursive {@code JsonParser.parse(...)}, preventing
     * {@link StackOverflowError} DoS from deeply nested {@code [[[[...]]]]} payloads.
     *
     * @throws IllegalArgumentException if {@code raw} is null, empty, malformed, or nests deeper than {@code maxDepth}
     */
    public static void validateJsonDepth(String raw, int maxDepth) {
        if (raw == null || raw.trim().isEmpty()) {
            throw new IllegalArgumentException("Empty JSON payload");
        }
        int limit = Math.max(1, maxDepth);
        JsonReader reader = new JsonReader(new StringReader(raw));
        try {
            reader.setLenient(false);
            int depth = 0;
            boolean sawToken = false;
            while (true) {
                JsonToken token = reader.peek();
                if (token == JsonToken.END_DOCUMENT) {
                    break;
                }
                sawToken = true;
                switch (token) {
                    case BEGIN_OBJECT:
                        reader.beginObject();
                        depth++;
                        if (depth > limit) {
                            throw new IllegalArgumentException("JSON nesting depth exceeds limit (" + limit + ")");
                        }
                        break;
                    case END_OBJECT:
                        reader.endObject();
                        depth--;
                        break;
                    case BEGIN_ARRAY:
                        reader.beginArray();
                        depth++;
                        if (depth > limit) {
                            throw new IllegalArgumentException("JSON nesting depth exceeds limit (" + limit + ")");
                        }
                        break;
                    case END_ARRAY:
                        reader.endArray();
                        depth--;
                        break;
                    case NAME:
                        reader.nextName();
                        break;
                    case STRING:
                    case NUMBER:
                        reader.nextString();
                        break;
                    case BOOLEAN:
                        reader.nextBoolean();
                        break;
                    case NULL:
                        reader.nextNull();
                        break;
                    default:
                        throw new IllegalArgumentException("Unexpected JSON token: " + token);
                }
            }
            if (!sawToken) {
                throw new IllegalArgumentException("Empty JSON payload");
            }
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (IOException e) {
            throw new IllegalArgumentException("Malformed JSON: " + e.getMessage(), e);
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Malformed JSON: " + e.getMessage(), e);
        } finally {
            try {
                reader.close();
            } catch (IOException closeErr) {
                // Safe to ignore: JsonReader wraps an in-memory StringReader with no external OS handle.
            }
        }
    }

    private static String toHex(byte[] bytes, int byteCount) {
        int len = Math.min(bytes.length, byteCount);
        char[] chars = new char[len * 2];
        for (int i = 0; i < len; i++) {
            int v = bytes[i] & 0xFF;
            chars[i * 2] = HEX[v >>> 4];
            chars[i * 2 + 1] = HEX[v & 0x0F];
        }
        return new String(chars);
    }
}
