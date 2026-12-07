package io.velocache.core.sim;

import io.velocache.core.trace.TraceBuffer;
import java.util.Random;

/**
 * A small generated workload with the two properties that make admission matter: a
 * skewed set of popular objects, and a long tail of objects requested exactly once.
 * Sizes span three orders of magnitude and are fixed per key.
 *
 * It exists so that hit ratios can be checked in a build that has no trace file, and to
 * drive the dashboard demo. It is not a model of real traffic and no published number
 * comes from it. Everything is integer or exact floating-point arithmetic, so a seed
 * gives the same trace on any machine.
 */
public final class SyntheticTrace {

    /** Distinct popular objects. */
    public static final int POPULAR_KEYS = 20_000;

    private SyntheticTrace() {}

    public static TraceBuffer generate(long seed, int requests) {
        Random random = new Random(seed);
        TraceBuffer trace = new TraceBuffer();
        for (int i = 0; i < requests; i++) {
            long key = key(random, i);
            trace.accept(i, i / 100, key, size(key), (int) Math.floorMod(key, 3L));
        }
        return trace;
    }

    /** 55 % of requests go to the popular set, cubically skewed; the rest are one-off keys. */
    public static long key(Random random, int index) {
        if (random.nextInt(100) < 55) {
            double u = random.nextDouble();
            return (long) (POPULAR_KEYS * (u * u * u));
        }
        return 1_000_000_000L + index;
    }

    /** 200 bytes to about 200 KB, in powers of two, fixed for a key. */
    public static int size(long key) {
        int step = (int) ((key * 0x9E3779B97F4A7C15L) >>> 60) % 11;
        return 200 << step;
    }
}
