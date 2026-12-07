package io.velocache.core.sim;

import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.util.LongIntHashMap;
import java.util.Arrays;

/**
 * Byte stack distance, the training label and the oracle's knowledge.
 *
 * For request i, the forward distance is the object's own size plus the bytes of all
 * <em>distinct</em> other objects requested before the same key comes back. An LRU cache
 * that stores everything serves that next request from cache exactly when the distance is
 * at most the cache size.
 */
public final class StackDistance {

    /** Marks a request whose key is never requested again. */
    public static final long NEVER = Long.MAX_VALUE;

    private StackDistance() {}

    /**
     * One forward pass with a Fenwick tree that holds each key's size at the position of
     * its most recent access, so a range sum counts every distinct key once. O(n log n).
     */
    public static long[] compute(TraceBuffer trace) {
        int n = trace.length();
        long[] distance = new long[n];
        Arrays.fill(distance, NEVER);
        long[] tree = new long[n + 1];
        LongIntHashMap lastSeen = new LongIntHashMap(1 << 16);

        for (int i = 0; i < n; i++) {
            int p = lastSeen.put(trace.key(i), i);
            if (p != LongIntHashMap.ABSENT) {
                int size = trace.size(p);
                // Distinct bytes at positions p+1 .. i-1, plus the object itself.
                distance[p] = prefix(tree, i - 1) - prefix(tree, p) + size;
                add(tree, p, -size);
            }
            add(tree, i, trace.size(i));
        }
        return distance;
    }

    /** Sum of positions 0..index inclusive. */
    private static long prefix(long[] tree, int index) {
        long sum = 0;
        for (int i = index + 1; i > 0; i -= i & -i) {
            sum += tree[i];
        }
        return sum;
    }

    private static void add(long[] tree, int index, long delta) {
        for (int i = index + 1; i < tree.length; i += i & -i) {
            tree[i] += delta;
        }
    }
}
