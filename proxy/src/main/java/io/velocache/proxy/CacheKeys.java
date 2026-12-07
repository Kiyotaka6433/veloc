package io.velocache.proxy;

import io.velocache.core.util.Hashing;
import java.util.Arrays;

/** Builds cache keys and the 64-bit hashes the request history is indexed by. */
public final class CacheKeys {

    /** Bump when the stored value format changes, so old entries are never misread. */
    static final String PREFIX = "v1:GET:";

    private CacheKeys() {}

    /**
     * The key for a GET. Query parameters are sorted, so {@code ?a=1&b=2} and
     * {@code ?b=2&a=1} share one entry.
     */
    public static String of(String path, String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return PREFIX + path;
        }
        String[] parts = rawQuery.split("&");
        Arrays.sort(parts);
        return PREFIX + path + "?" + String.join("&", parts);
    }

    /** The key prefix covering every GET whose path starts with {@code pathPrefix}. */
    public static String prefix(String pathPrefix) {
        return PREFIX + pathPrefix;
    }

    /** FNV-1a over the characters, then a finalizer so nearby keys land far apart. */
    public static long hash(String key) {
        long h = 0xcbf29ce484222325L;
        for (int i = 0; i < key.length(); i++) {
            h ^= key.charAt(i);
            h *= 0x100000001b3L;
        }
        return Hashing.mix(h);
    }
}
