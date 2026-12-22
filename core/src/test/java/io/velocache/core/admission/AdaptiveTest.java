package io.velocache.core.admission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.sim.LruSimulator;
import io.velocache.core.sim.SimResult;
import io.velocache.core.sim.SyntheticTrace;
import io.velocache.core.trace.TraceBuffer;
import java.util.Random;
import org.junit.jupiter.api.Test;

class AdaptiveTest {

    private static final int REQUESTS = 400_000;
    private static final int SIZE = 100;

    /** Skewed traffic over 20,000 objects, with {@code oneOffPercent} of requests for objects never seen again. */
    private static void generate(TraceBuffer trace, Random random, int requests, int oneOffPercent) {
        for (int i = 0; i < requests; i++) {
            double u = random.nextDouble();
            long key = random.nextInt(100) < oneOffPercent
                    ? 1_000_000_000L + trace.length()
                    : (long) (SyntheticTrace.POPULAR_KEYS * u * u * u);
            trace.accept(trace.length(), 0, key, SIZE, 0);
        }
    }

    private static double hitRatio(TraceBuffer trace, AdmissionPolicy policy, int objects, int from, int to) {
        SimResult r = new LruSimulator((long) objects * SIZE).run(trace, policy,
                HistorySizing.forCache((long) objects * SIZE, SIZE, 4).newExtractor(), from, to);
        return r.objectHitRatio();
    }

    private static Adaptive adaptive(int objects) {
        return new Adaptive(AdmissionPolicy.sketchThreshold(2), (long) objects * SIZE, SIZE, false);
    }

    @Test
    void followsTheRuleWhereTurningMissesAwayPays() {
        TraceBuffer trace = new TraceBuffer();
        generate(trace, new Random(1), REQUESTS, 45);
        int objects = 1000;
        double everything = hitRatio(trace, AdmissionPolicy.always(), objects, REQUESTS / 5, REQUESTS);
        double rule = hitRatio(trace, AdmissionPolicy.sketchThreshold(2), objects, REQUESTS / 5, REQUESTS);
        Adaptive policy = adaptive(objects);
        double both = hitRatio(trace, policy, objects, REQUESTS / 5, REQUESTS);
        assertTrue(rule > everything + 0.03, rule + " against " + everything);
        assertTrue(policy.asking());
        assertEquals(rule, both, 0.005);
    }

    @Test
    void storesEverythingWhereTheCacheHoldsItAll() {
        TraceBuffer trace = new TraceBuffer();
        generate(trace, new Random(2), REQUESTS, 10);
        int objects = 2 * SyntheticTrace.POPULAR_KEYS + REQUESTS / 5;
        double everything = hitRatio(trace, AdmissionPolicy.always(), objects, 0, REQUESTS);
        double rule = hitRatio(trace, AdmissionPolicy.sketchThreshold(2), objects, 0, REQUESTS);
        Adaptive policy = adaptive(objects);
        assertTrue(everything > rule + 0.03, everything + " against " + rule);
        assertEquals(everything, hitRatio(trace, policy, objects, 0, REQUESTS), 0);
        assertEquals(0, policy.changes());
    }

    @Test
    void changesWhenTheTrafficDoes() {
        TraceBuffer trace = new TraceBuffer();
        Random random = new Random(3);
        generate(trace, random, REQUESTS, 45);
        // Then a working set that fits and moves on often: the rule is always late.
        for (int i = 0; i < REQUESTS; i++) {
            trace.accept(trace.length(), 0, 5_000_000L + i / 2000 * 500L + random.nextInt(500), SIZE, 0);
        }
        Adaptive policy = adaptive(1000);
        hitRatio(trace, policy, 1000, 0, REQUESTS);
        assertTrue(policy.asking());

        policy = adaptive(1000);
        double both = hitRatio(trace, policy, 1000, REQUESTS + REQUESTS / 2, 2 * REQUESTS);
        assertFalse(policy.asking());
        assertEquals(2, policy.changes());
        double everything = hitRatio(trace, AdmissionPolicy.always(), 1000, REQUESTS + REQUESTS / 2, 2 * REQUESTS);
        assertEquals(everything, both, 0.005);
    }

    @Test
    void twoEqualChoicesAreLeftAlone() {
        TraceBuffer trace = new TraceBuffer();
        generate(trace, new Random(4), REQUESTS, 45);
        Adaptive policy = new Adaptive(AdmissionPolicy.always(), 1000 * SIZE, SIZE, false);
        hitRatio(trace, policy, 1000, 0, REQUESTS);
        assertEquals(0, policy.changes());
    }

    @Test
    void aSampleOfALargeCacheIsEnough() {
        TraceBuffer trace = new TraceBuffer();
        Random random = new Random(5);
        for (int i = 0; i < 2_000_000; i++) {
            double u = random.nextDouble();
            long key = random.nextInt(100) < 45 ? 1_000_000_000L + i : (long) (800_000 * u * u * u);
            trace.accept(i, 0, key, SIZE, 0);
        }
        // One key in 19 is followed, so it takes about a million requests to be sure, and the cache
        // some more to forget what it stored before. This reads the time after that.
        int objects = 80_000, from = 1_750_000, to = 2_000_000;
        double rule = hitRatio(trace, AdmissionPolicy.sketchThreshold(2), objects, from, to);
        double everything = hitRatio(trace, AdmissionPolicy.always(), objects, from, to);
        Adaptive policy = adaptive(objects);
        double both = hitRatio(trace, policy, objects, from, to);
        assertTrue(rule > everything + 0.05, rule + " against " + everything);
        assertTrue(policy.asking());
        assertEquals(rule, both, 0.01);
    }

    /** Without it, the requests that filled the cache counted for storing everything (51 % of the gain here). */
    @Test
    void startsCountingOnceTheCacheIsFull() {
        TraceBuffer trace = new TraceBuffer();
        Random random = new Random(5);
        for (int i = 0; i < 1_250_000; i++) {
            double u = random.nextDouble();
            long key = random.nextInt(100) < 45 ? 1_000_000_000L + i : (long) (800_000 * u * u * u);
            trace.accept(i, 0, key, SIZE, 0);
        }
        int objects = 80_000, from = 1_000_000, to = 1_250_000;
        double rule = hitRatio(trace, AdmissionPolicy.sketchThreshold(2), objects, from, to);
        double everything = hitRatio(trace, AdmissionPolicy.always(), objects, from, to);
        double both = hitRatio(trace, adaptive(objects), objects, from, to);
        assertTrue(both - everything > 0.6 * (rule - everything), both + " between " + everything + " and " + rule);
    }
}
