package io.velocache.core.admission;

/** Decides, on a cache miss, whether the fetched object should be stored. */
public interface AdmissionPolicy {

    boolean admit(AdmissionContext c);

    /**
     * Told of every request, hit or miss, before the cache is asked. Only rules that learn from
     * the traffic need it ({@link Adaptive}).
     */
    default void observe(AdmissionContext c) {}

    String name();

    /** Stores every miss. With LRU eviction this is plain LRU. */
    static AdmissionPolicy always() {
        return named("lru", c -> true);
    }

    /** Stores an object only if it has been requested before and is still remembered. */
    static AdmissionPolicy secondHit() {
        return named("second-hit", c -> c.seenBefore);
    }

    /** Stores an object once the sketch has counted at least {@code threshold} earlier requests. */
    static AdmissionPolicy sketchThreshold(int threshold) {
        return named("tinylfu-" + threshold, c -> c.cmsFreq >= threshold);
    }

    /**
     * Uses knowledge of the future: stores an object only if it will be requested again
     * before {@code boundaryBytes} of other distinct objects go by. Offline only.
     *
     * @param forwardDistance output of {@code StackDistance.compute}, indexed by sequence number
     */
    static AdmissionPolicy oracle(long[] forwardDistance, long boundaryBytes) {
        return named("oracle-admit", c -> forwardDistance[(int) c.seq] <= boundaryBytes);
    }

    /**
     * Stores an object when a model's probability of reuse reaches {@code threshold}.
     * Offline only: the probabilities were computed ahead of time, one per request.
     */
    static AdmissionPolicy precomputedScores(float[] scores, float threshold) {
        return named("learned@" + threshold, c -> scores[(int) c.seq] >= threshold);
    }

    /**
     * The sketch rule with the same size weighting the learned policy can use:
     * {@code frequency * (meanSize / size)^alpha}. The fair heuristic comparison for
     * {@link #densityScores}.
     */
    static AdmissionPolicy sketchDensity(float threshold, double alpha, long meanSize) {
        return sketchDensity(threshold, alpha, meanSize, false);
    }

    /**
     * @param redisCost weigh by what objects cost in Redis memory ({@link RedisMemory})
     *                  instead of by body size
     */
    static AdmissionPolicy sketchDensity(float threshold, double alpha, long meanSize, boolean redisCost) {
        return named("tinylfu a=" + alpha + " t=" + threshold + (redisCost ? " redis" : ""),
                c -> c.cmsFreq * sizeWeight(meanSize, c.size, alpha, redisCost) >= threshold);
    }

    /**
     * {@code (meanSize / size)^alpha}, or the same ratio of Redis memory costs when
     * {@code redisCost} is set. Shared by every size-weighted rule, offline and live.
     */
    static double sizeWeight(long meanSize, int size, double alpha, boolean redisCost) {
        if (alpha == 0) {
            return 1;
        }
        double ratio = redisCost
                ? (double) RedisMemory.bytes(meanSize) / RedisMemory.bytes(size)
                : (double) meanSize / size;
        return Math.pow(ratio, alpha);
    }

    /**
     * Like {@link #precomputedScores}, but weighs the probability by how little room the
     * object takes: {@code p * (meanSize / size)^alpha}. With alpha 0 size is ignored; with
     * alpha 1 the score is reuse probability per byte. Offline only.
     */
    static AdmissionPolicy densityScores(float[] scores, float threshold, double alpha, long meanSize) {
        return densityScores(scores, threshold, alpha, meanSize, false);
    }

    /** @param redisCost as in {@link #sketchDensity(float, double, long, boolean)} */
    static AdmissionPolicy densityScores(float[] scores, float threshold, double alpha, long meanSize,
            boolean redisCost) {
        return named("learned a=" + alpha + " t=" + threshold + (redisCost ? " redis" : ""),
                c -> scores[(int) c.seq] * sizeWeight(meanSize, c.size, alpha, redisCost) >= threshold);
    }

    /**
     * The oracle, restricted to keys the history remembers. Shows how much of the oracle's
     * advantage is out of reach for any policy that cannot judge a key on first sight.
     */
    static AdmissionPolicy oracleSeenOnly(long[] forwardDistance, long boundaryBytes) {
        return named("oracle-seen", c -> c.seenBefore && forwardDistance[(int) c.seq] <= boundaryBytes);
    }

    private static AdmissionPolicy named(String name, java.util.function.Predicate<AdmissionContext> rule) {
        return new AdmissionPolicy() {
            @Override
            public boolean admit(AdmissionContext c) {
                return rule.test(c);
            }

            @Override
            public String name() {
                return name;
            }
        };
    }
}
