package io.velocache.core.admission;

import io.velocache.core.util.Hashing;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Uses an admission rule only while that rule is earning more hits than storing everything.
 *
 * Turning misses away pays off when the cache is small for its traffic and costs hits when it
 * is not, and no property of the traffic alone says which one it is. So both choices are tried
 * all the time, in miniature: two shadow caches follow the same small sample of keys, one
 * storing every miss and one asking the rule. They are scaled down with the sample, which is
 * what makes their hit ratios stand for the real cache's (Waldspurger et al., "Cache Modeling
 * and Optimization using Miniature Simulations", ATC 2017). They hold keys and sizes, no bodies.
 *
 * Every miss of the real cache is then decided by whichever shadow is ahead. It starts by
 * storing everything, since an empty cache has nothing to protect, and changes only when the
 * lead is larger than luck would explain. The lead is counted from the moment the shadows are
 * full: while they fill, storing everything cannot lose, and those requests would only delay
 * the change.
 *
 * One instance belongs to one cache. Thread-safe; a rule that is slow to ask, such as a model,
 * is asked once more for each sampled request the second shadow misses.
 */
public final class Adaptive implements AdmissionPolicy {

    /** Objects each shadow holds, about. Fewer would be a poor sample, more would cost memory. */
    static final int SHADOW_OBJECTS = 4096;
    /** Sampled requests after which earlier hits count half: some turnovers of a shadow cache. */
    static final int HALF_LIFE = 8 * SHADOW_OBJECTS;
    /** How many standard deviations the lead must be ahead of zero before the choice changes. */
    static final double SURE = 3;

    private static final double FADE = Math.pow(0.5, 1.0 / HALF_LIFE);

    private final AdmissionPolicy rule;
    private final boolean redisMemory;
    private final int sampleOneIn;
    private final Shadow everything;
    private final Shadow ruled;

    // Requests that exactly one shadow would have served, fading: their number, and how many
    // more of them went to the shadow that stores everything.
    private double disagreements;
    private double lead;
    private volatile boolean asking;
    private long changes;

    /**
     * @param rule          the rule to use when it pays; it must not depend on being asked only once
     * @param capacityBytes size of the real cache
     * @param meanObjectBytes average object size, to see how many objects that is
     * @param redisMemory   count what objects cost in Redis ({@link RedisMemory}), not only their bodies
     */
    public Adaptive(AdmissionPolicy rule, long capacityBytes, long meanObjectBytes, boolean redisMemory) {
        this.rule = rule;
        this.redisMemory = redisMemory;
        long perObject = Math.max(1, redisMemory ? RedisMemory.bytes(meanObjectBytes) : meanObjectBytes);
        this.sampleOneIn = (int) Math.clamp(capacityBytes / perObject / SHADOW_OBJECTS, 1, 1 << 16);
        this.everything = new Shadow(capacityBytes / sampleOneIn);
        this.ruled = new Shadow(capacityBytes / sampleOneIn);
    }

    /** Whether the rule is in charge at the moment; if not, every miss is stored. */
    public boolean asking() {
        return asking;
    }

    /** How often the choice has changed. */
    public synchronized long changes() {
        return changes;
    }

    public AdmissionPolicy rule() {
        return rule;
    }

    @Override
    public boolean admit(AdmissionContext c) {
        return !asking || rule.admit(c);
    }

    @Override
    public void observe(AdmissionContext c) {
        // Mixed with a constant, so that the sample is not a slice of some other use of the same hash.
        if (Long.remainderUnsigned(Hashing.mix(c.key ^ 0x9E3779B97F4A7C15L), sampleOneIn) != 0) {
            return;
        }
        long cost = redisMemory ? RedisMemory.bytes(c.size) : c.size;
        synchronized (this) {
            boolean hitEverything = everything.touch(c.key);
            boolean hitRuled = ruled.touch(c.key);
            if (!hitEverything && everything.store(c.key, cost)) {
                // The shadow that stores everything is full for the first time. Until now storing
                // everything could not lose, so what was counted says nothing about the full cache.
                disagreements = 0;
                lead = 0;
            }
            if (!hitRuled && rule.admit(c)) {
                ruled.store(c.key, cost);
            }
            disagreements *= FADE;
            lead *= FADE;
            if (hitEverything != hitRuled) {
                disagreements++;
                lead += hitEverything ? 1 : -1;
                // If the shadows were equally good, the lead would be a random walk of this many steps.
                if (Math.abs(lead) > SURE * Math.sqrt(disagreements) && asking == lead > 0) {
                    asking = !asking;
                    changes++;
                }
            }
        }
    }

    @Override
    public String name() {
        return "adaptive " + rule.name();
    }

    /** An LRU cache of keys and sizes. */
    private static final class Shadow {
        private final long capacity;
        private final Map<Long, Long> costs = new LinkedHashMap<>(16, 0.75f, true);
        private long used;

        Shadow(long capacity) {
            this.capacity = capacity;
        }

        boolean touch(long key) {
            return costs.get(key) != null;
        }

        private boolean full;

        /** Stores the key; true the first time that pushes something else out. */
        boolean store(long key, long cost) {
            if (cost > capacity) {
                return false;
            }
            costs.put(key, cost);
            used += cost;
            Iterator<Long> oldest = costs.values().iterator();
            boolean evicted = false;
            while (used > capacity) {
                used -= oldest.next();
                oldest.remove();
                evicted = true;
            }
            if (evicted && !full) {
                full = true;
                return true;
            }
            return false;
        }
    }
}
