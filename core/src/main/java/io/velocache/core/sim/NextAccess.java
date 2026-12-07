package io.velocache.core.sim;

import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.util.LongIntHashMap;

public final class NextAccess {

    /** Marks a request whose key is never requested again. */
    public static final int NEVER = Integer.MAX_VALUE;

    private NextAccess() {}

    /** For each request, the index of the next request for the same key, or {@link #NEVER}. */
    public static int[] compute(TraceBuffer trace) {
        int n = trace.length();
        int[] next = new int[n];
        LongIntHashMap later = new LongIntHashMap(1 << 16);
        for (int i = n - 1; i >= 0; i--) {
            int seen = later.put(trace.key(i), i);
            next[i] = seen == LongIntHashMap.ABSENT ? NEVER : seen;
        }
        return next;
    }
}
