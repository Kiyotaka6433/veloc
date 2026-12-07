package io.velocache.core.trace;

import java.util.Arrays;

/** A trace held in memory as parallel arrays, for algorithms that need to look ahead. */
public final class TraceBuffer implements RequestSink {

    private long[] keys = new long[1 << 16];
    private int[] sizes = new int[1 << 16];
    private int[] routeClasses = new int[1 << 16];
    private int[] timestamps = new int[1 << 16];
    private int length;

    @Override
    public void accept(long seq, long timestamp, long key, int size, int routeClass) {
        if (length == keys.length) {
            int n = Math.multiplyExact(length, 2);
            keys = Arrays.copyOf(keys, n);
            sizes = Arrays.copyOf(sizes, n);
            routeClasses = Arrays.copyOf(routeClasses, n);
            timestamps = Arrays.copyOf(timestamps, n);
        }
        keys[length] = key;
        sizes[length] = size;
        routeClasses[length] = routeClass;
        timestamps[length] = Math.toIntExact(timestamp);
        length++;
    }

    public int length() {
        return length;
    }

    public long key(int i) {
        return keys[i];
    }

    public int size(int i) {
        return sizes[i];
    }

    public int routeClass(int i) {
        return routeClasses[i];
    }

    /** Trace time in seconds. */
    public int timestamp(int i) {
        return timestamps[i];
    }
}
