package io.velocache.core.admission;

/**
 * What one cached object really costs in Redis memory, as counted against {@code maxmemory}.
 *
 * Measured on Redis 7.4 (jemalloc) with the proxy's own key and value layout, 20,000 keys
 * per size: Redis spends about {@value #PER_KEY} bytes per key on its own bookkeeping
 * (dictionary entry, key object, expiry entry, the key string itself), and the value is
 * rounded up to the allocator's next size class. With bodies of 60, 300, 3,000 and 20,000
 * bytes this predicts the measured memory per key to within 4 bytes.
 *
 * Small objects pay the most: a 60-byte body costs about 225 bytes, nearly four times
 * its size. A cache sized in body bytes therefore holds far fewer small objects than a
 * simulator that ignores this expects.
 */
public final class RedisMemory {

    /** Bytes Redis spends per key, apart from the value's own allocation. */
    public static final int PER_KEY = 145;

    /** The value header the proxy adds: a 2-byte length and a short content type. */
    static final int VALUE_HEADER = 8;

    private RedisMemory() {}

    /** Memory one object of {@code size} body bytes takes in Redis. */
    public static long bytes(long size) {
        return PER_KEY + allocation(size + VALUE_HEADER);
    }

    /** jemalloc's size classes: four per power of two, never closer than 16 bytes apart. */
    static long allocation(long n) {
        if (n <= 8) {
            return 8;
        }
        if (n <= 16) {
            return 16;
        }
        int lg = 63 - Long.numberOfLeadingZeros(n - 1);
        long spacing = Math.max(16, 1L << (lg - 2));
        return (n + spacing - 1) / spacing * spacing;
    }
}
