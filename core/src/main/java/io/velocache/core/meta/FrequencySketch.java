package io.velocache.core.meta;

import io.velocache.core.util.Hashing;

/**
 * Count-Min Sketch with 4 rows of 4-bit counters. Estimates how often a key has been
 * requested recently without storing keys. Counters saturate at 15 and are all halved
 * after {@code sampleSize} increments, so old popularity fades.
 *
 * Not thread-safe; the proxy will guard it or stripe it.
 */
public final class FrequencySketch {

    private static final int ROWS = 4;
    private static final long HALVE_MASK = 0x7777777777777777L;

    private final long[] table;
    private final int width;
    private final int sampleSize;
    private int additions;

    /**
     * @param width      counters per row; rounded up to a power of two, minimum 64
     * @param sampleSize increments between halvings
     */
    public FrequencySketch(int width, int sampleSize) {
        this.width = Integer.highestOneBit(Math.max(64, width) * 2 - 1);
        this.sampleSize = sampleSize;
        this.table = new long[ROWS * this.width / 16];
    }

    /** Estimated count, 0 to 15. Never under-counts within a sample window. */
    public int estimate(long key) {
        long h = Hashing.mix(key);
        int h1 = (int) h;
        int h2 = (int) (h >>> 32) | 1;
        int min = 15;
        for (int r = 0; r < ROWS; r++) {
            int counter = r * width + ((h1 + r * h2) & (width - 1));
            int v = (int) (table[counter >>> 4] >>> ((counter & 15) << 2)) & 15;
            min = Math.min(min, v);
        }
        return min;
    }

    public void increment(long key) {
        long h = Hashing.mix(key);
        int h1 = (int) h;
        int h2 = (int) (h >>> 32) | 1;
        for (int r = 0; r < ROWS; r++) {
            int counter = r * width + ((h1 + r * h2) & (width - 1));
            int shift = (counter & 15) << 2;
            if (((table[counter >>> 4] >>> shift) & 15) != 15) {
                table[counter >>> 4] += 1L << shift;
            }
        }
        if (++additions >= sampleSize) {
            for (int i = 0; i < table.length; i++) {
                table[i] = (table[i] >>> 1) & HALVE_MASK;
            }
            additions = 0;
        }
    }

    public long memoryBytes() {
        return 8L * table.length;
    }
}
