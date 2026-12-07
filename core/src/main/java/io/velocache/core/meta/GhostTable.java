package io.velocache.core.meta;

import io.velocache.core.util.Hashing;
import java.util.Arrays;

/**
 * Bounded history of recently requested keys, whether or not they were cached. It is what
 * lets an admission policy recognise a key on its second visit after rejecting the first.
 *
 * Laid out like a 4-way set-associative CPU cache: a key hashes to one set of four slots,
 * and a new key replaces the slot in its set that was touched longest ago. Memory is fixed
 * up front and there is no eviction bookkeeping.
 *
 * Not thread-safe.
 */
public final class GhostTable {

    private static final int WAYS = 4;

    private final long[] keys;
    /** Sequence numbers of the last three accesses, newest first; -1 when unknown. */
    private final long[] t1;
    private final long[] t2;
    private final long[] t3;
    private final float[] freq;
    private final int setMask;

    /** @param capacity total entries; rounded up to a power of two, minimum 16 */
    public GhostTable(int capacity) {
        int slots = Integer.highestOneBit(Math.max(16, capacity) * 2 - 1);
        keys = new long[slots];
        t1 = new long[slots];
        t2 = new long[slots];
        t3 = new long[slots];
        freq = new float[slots];
        Arrays.fill(t1, -1);
        setMask = slots / WAYS - 1;
    }

    /** @return slot index for the accessors below, or -1 if the key is not remembered */
    public int find(long key) {
        int base = base(key);
        for (int i = base; i < base + WAYS; i++) {
            if (t1[i] >= 0 && keys[i] == key) {
                return i;
            }
        }
        return -1;
    }

    public long t1(int slot) {
        return t1[slot];
    }

    public long t2(int slot) {
        return t2[slot];
    }

    public long t3(int slot) {
        return t3[slot];
    }

    public float freq(int slot) {
        return freq[slot];
    }

    /** Records an access at {@code seq} and stores the key's updated decayed frequency. */
    public void record(long key, long seq, float newFreq) {
        int slot = find(key);
        if (slot >= 0) {
            t3[slot] = t2[slot];
            t2[slot] = t1[slot];
        } else {
            int base = base(key);
            slot = base;
            for (int i = base; i < base + WAYS; i++) {
                if (t1[i] < t1[slot]) {
                    slot = i; // empty slots have t1 = -1, so they win
                }
            }
            keys[slot] = key;
            t2[slot] = -1;
            t3[slot] = -1;
        }
        t1[slot] = seq;
        freq[slot] = newFreq;
    }

    public int capacity() {
        return keys.length;
    }

    public long memoryBytes() {
        return 36L * keys.length;
    }

    private int base(long key) {
        return ((int) (Hashing.mix(key) >>> 20) & setMask) * WAYS;
    }
}
