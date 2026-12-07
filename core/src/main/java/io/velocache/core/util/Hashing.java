package io.velocache.core.util;

public final class Hashing {

    private Hashing() {}

    /** MurmurHash3 64-bit finalizer: every input bit affects every output bit. */
    public static long mix(long x) {
        x ^= x >>> 33;
        x *= 0xff51afd7ed558ccdL;
        x ^= x >>> 33;
        x *= 0xc4ceb9fe1a85ec53L;
        x ^= x >>> 33;
        return x;
    }
}
