package io.velocache.proxy.cache;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/**
 * What is stored per key: the content type and the body, in one byte array.
 * Layout: 2-byte length of the content type, the content type in UTF-8, then the body.
 */
public record CachedResponse(String contentType, byte[] body) {

    public byte[] encode() {
        byte[] type = contentType.getBytes(StandardCharsets.UTF_8);
        if (type.length > Short.MAX_VALUE) {
            throw new IllegalArgumentException("content type too long");
        }
        return ByteBuffer.allocate(2 + type.length + body.length)
                .putShort((short) type.length).put(type).put(body).array();
    }

    /** Returns null if the bytes are not a value this class wrote. */
    public static CachedResponse decode(byte[] stored) {
        if (stored.length < 2) {
            return null;
        }
        ByteBuffer buffer = ByteBuffer.wrap(stored);
        int typeLength = buffer.getShort();
        if (typeLength < 0 || typeLength > buffer.remaining()) {
            return null;
        }
        byte[] type = new byte[typeLength];
        buffer.get(type);
        byte[] body = new byte[buffer.remaining()];
        buffer.get(body);
        return new CachedResponse(new String(type, StandardCharsets.UTF_8), body);
    }
}
