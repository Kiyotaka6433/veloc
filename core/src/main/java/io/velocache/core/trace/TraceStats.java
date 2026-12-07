package io.velocache.core.trace;

/**
 * One-pass summary of a trace: how many requests, how many distinct objects, how many of
 * those are requested exactly once, and how many bytes the distinct objects add up to.
 *
 * Per-key state lives in an open-addressing table over primitive arrays (16 bytes per
 * slot) so a trace with tens of millions of distinct keys fits in a normal heap.
 */
public final class TraceStats implements RequestSink {

    /** Size histogram bucket i counts objects with 2^i <= size < 2^(i+1). */
    public static final int SIZE_BUCKETS = 32;

    private long[] keys = new long[1 << 16];
    private int[] counts = new int[1 << 16];
    private int[] firstSizes = new int[1 << 16];
    private int used;

    private long requests;
    private long requestBytes;
    private long workingSetBytes;
    private long firstTimestamp = -1;
    private long lastTimestamp = -1;
    private final long[] sizeHistogram = new long[SIZE_BUCKETS];

    @Override
    public void accept(long seq, long timestamp, long key, int size, int routeClass) {
        requests++;
        requestBytes += size;
        if (firstTimestamp < 0) {
            firstTimestamp = timestamp;
        }
        lastTimestamp = timestamp;

        int slot = findSlot(keys, counts, key);
        if (counts[slot] == 0) {
            keys[slot] = key;
            counts[slot] = 1;
            firstSizes[slot] = size;
            used++;
            workingSetBytes += size;
            sizeHistogram[31 - Integer.numberOfLeadingZeros(size)]++;
            if (used * 10L > keys.length * 6L) {
                grow();
            }
        } else if (counts[slot] != Integer.MAX_VALUE) {
            counts[slot]++;
        }
    }

    public long requests() {
        return requests;
    }

    public long uniqueKeys() {
        return used;
    }

    /** Distinct objects requested exactly once. */
    public long oneHitKeys() {
        long n = 0;
        for (int c : counts) {
            if (c == 1) {
                n++;
            }
        }
        return n;
    }

    /** Bytes requested in total, counting repeats. */
    public long requestBytes() {
        return requestBytes;
    }

    /** Bytes needed to hold every distinct object once (size taken at first sight). */
    public long workingSetBytes() {
        return workingSetBytes;
    }

    public long durationSeconds() {
        return requests == 0 ? 0 : lastTimestamp - firstTimestamp;
    }

    public long[] sizeHistogram() {
        return sizeHistogram.clone();
    }

    /**
     * Best object hit ratio any cache could reach on this trace: every request except the
     * first for each key.
     */
    public double maxObjectHitRatio() {
        return requests == 0 ? 0 : (double) (requests - used) / requests;
    }

    private void grow() {
        int newLength = keys.length * 2;
        long[] newKeys = new long[newLength];
        int[] newCounts = new int[newLength];
        int[] newSizes = new int[newLength];
        for (int i = 0; i < keys.length; i++) {
            if (counts[i] != 0) {
                int slot = findSlot(newKeys, newCounts, keys[i]);
                newKeys[slot] = keys[i];
                newCounts[slot] = counts[i];
                newSizes[slot] = firstSizes[i];
            }
        }
        keys = newKeys;
        counts = newCounts;
        firstSizes = newSizes;
    }

    /** Linear probing; a slot is empty when its count is 0. Table length is a power of two. */
    private static int findSlot(long[] keys, int[] counts, long key) {
        int mask = keys.length - 1;
        int slot = (int) ((key * 0x9E3779B97F4A7C15L) >>> 32) & mask;
        while (counts[slot] != 0 && keys[slot] != key) {
            slot = (slot + 1) & mask;
        }
        return slot;
    }
}
