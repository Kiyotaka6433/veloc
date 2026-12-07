package io.velocache.core.sim;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.core.trace.TraceBuffer;
import java.util.Random;
import org.junit.jupiter.api.Test;

class SimulatorTest {

    private static TraceBuffer trace(long[] keys, int[] sizes) {
        TraceBuffer t = new TraceBuffer();
        for (int i = 0; i < keys.length; i++) {
            t.accept(i, i, keys[i], sizes[i], 0);
        }
        return t;
    }

    /** Skewed keys with a tail of one-off keys; each key has one fixed size. */
    private static TraceBuffer randomTrace(long seed, int n) {
        Random random = new Random(seed);
        TraceBuffer t = new TraceBuffer();
        for (int i = 0; i < n; i++) {
            long key = random.nextInt(10) < 6
                    ? (long) (300 * Math.pow(random.nextDouble(), 3))
                    : 1_000_000L + i;
            t.accept(i, i, key, 10 + Math.floorMod(key * 31, 90), 0);
        }
        return t;
    }

    private static FeatureExtractor features() {
        return new FeatureExtractor(1 << 12, 40_960, 1 << 12, 1000);
    }

    @Test
    void nextAccessPointsAtTheNextRequestForTheSameKey() {
        TraceBuffer t = trace(new long[] {1, 2, 1, 3, 2, 1}, new int[] {1, 1, 1, 1, 1, 1});
        int never = NextAccess.NEVER;
        assertArrayEquals(new int[] {2, 4, 5, never, never, never}, NextAccess.compute(t));
    }

    @Test
    void stackDistanceCountsDistinctBytesBetweenAccesses() {
        // A(10) B(20) B(20) C(5) A(10): between the two A's, B counts once -> 10 + 20 + 5.
        TraceBuffer t = trace(new long[] {1, 2, 2, 3, 1}, new int[] {10, 20, 20, 5, 10});
        long never = StackDistance.NEVER;
        assertArrayEquals(new long[] {35, 20, never, never, never}, StackDistance.compute(t));
    }

    @Test
    void lruEvictsLeastRecentlyUsedByBytes() {
        // Capacity 30. A B A C(evicts B) B(miss, evicts A) A(miss)
        TraceBuffer t = trace(new long[] {1, 2, 1, 3, 2, 1}, new int[] {10, 20, 10, 10, 20, 10});
        SimResult r = new LruSimulator(30).run(t, AdmissionPolicy.always(), features(), 0);
        assertEquals(1, r.hits());
        assertEquals(10, r.hitBytes());
        assertEquals(5, r.admitted());
        assertEquals(3, r.evictions());
    }

    @Test
    void fillFreelyAdmitsWhileThereIsRoomThenLeavesItToThePolicy() {
        // Capacity 30, a policy that rejects everything. A(10) B(10) fit and are stored
        // anyway; C(20) would need an eviction, so the policy decides and rejects it.
        // Then A and B are hits.
        TraceBuffer t = trace(new long[] {1, 2, 3, 1, 2}, new int[] {10, 10, 20, 10, 10});
        AdmissionPolicy never = new AdmissionPolicy() {
            @Override
            public boolean admit(io.velocache.core.admission.AdmissionContext c) {
                return false;
            }

            @Override
            public String name() {
                return "never";
            }
        };
        SimResult free = new LruSimulator(30).fillFreely().run(t, never, features(), 0);
        assertEquals(2, free.admitted());
        assertEquals(1, free.rejected());
        assertEquals(2, free.hits());
        assertEquals(0, free.evictions());

        // Once the cache has been full, it stays strict. A policy that admits only key 9:
        // 1(25) is stored freely; 9(28) does not fit, so the policy admits it and 1 is
        // evicted, leaving 2 bytes of slack. 4(2) would fit in that slack, but free filling
        // is over, so the policy rejects it, twice.
        TraceBuffer t2 = trace(new long[] {1, 9, 4, 4}, new int[] {25, 28, 2, 2});
        AdmissionPolicy onlyX = new AdmissionPolicy() {
            @Override
            public boolean admit(io.velocache.core.admission.AdmissionContext c) {
                return c.key == 9;
            }

            @Override
            public String name() {
                return "only 9";
            }
        };
        SimResult latched = new LruSimulator(30).fillFreely().run(t2, onlyX, features(), 0);
        assertEquals(2, latched.admitted());
        assertEquals(2, latched.rejected());
        assertEquals(0, latched.hits());

        SimResult strict = new LruSimulator(30).run(t, never, features(), 0);
        assertEquals(0, strict.admitted());
        assertEquals(0, strict.hits());
    }

    @Test
    void lruHitsMatchStackDistancesExactly() {
        // Two independent implementations of the same definition must agree.
        TraceBuffer t = randomTrace(7, 50_000);
        long[] distance = StackDistance.compute(t);
        for (long capacity : new long[] {200, 2_000, 10_000}) {
            long expected = 0;
            for (long d : distance) {
                if (d <= capacity) {
                    expected++;
                }
            }
            SimResult r = new LruSimulator(capacity).run(t, AdmissionPolicy.always(), features(), 0);
            assertEquals(expected, r.hits(), "capacity " + capacity);
        }
    }

    @Test
    void warmupRequestsFillTheCacheButAreNotCounted() {
        TraceBuffer t = trace(new long[] {1, 1, 1, 1}, new int[] {5, 5, 5, 5});
        SimResult r = new LruSimulator(100).run(t, AdmissionPolicy.always(), features(), 2);
        assertEquals(2, r.requests());
        assertEquals(2, r.hits());
        assertEquals(0, r.admitted());
    }

    @Test
    void secondHitNeverStoresOneOffKeys() {
        TraceBuffer t = trace(new long[] {1, 2, 3, 1, 1}, new int[] {5, 5, 5, 5, 5});
        SimResult r = new LruSimulator(100).run(t, AdmissionPolicy.secondHit(), features(), 0);
        assertEquals(1, r.admitted()); // key 1 on its second request
        assertEquals(3, r.rejected());
        assertEquals(1, r.hits());
    }

    @Test
    void objectsLargerThanTheCacheAreNeverStored() {
        TraceBuffer t = trace(new long[] {1, 1}, new int[] {50, 50});
        assertEquals(0, new LruSimulator(40).run(t, AdmissionPolicy.always(), features(), 0).hits());
        assertEquals(0, BeladySimulator.run(t, NextAccess.compute(t), 40, 0).hits());
    }

    @Test
    void beladyKeepsWhatIsNeededSoonest() {
        // Capacity for two unit objects. LRU would lose A; Belady drops C or B wisely.
        TraceBuffer t = trace(new long[] {1, 2, 3, 1, 2, 1}, new int[] {1, 1, 1, 1, 1, 1});
        SimResult r = BeladySimulator.run(t, NextAccess.compute(t), 2, 0);
        assertEquals(3, r.hits());
    }

    @Test
    void sizeWeightedPoliciesPreferSmallObjectsAtEqualScore() {
        // Keys 1 (small) and 2 (large) are each requested three times with the same score.
        TraceBuffer t = trace(new long[] {1, 2, 1, 2, 1, 2}, new int[] {10, 1000, 10, 1000, 10, 1000});
        float[] scores = {0.5f, 0.5f, 0.5f, 0.5f, 0.5f, 0.5f};

        SimResult plain = new LruSimulator(5_000)
                .run(t, AdmissionPolicy.densityScores(scores, 0.4f, 0, 100), features(), 0);
        assertEquals(4, plain.hits(), "alpha 0 ignores size, so both keys are stored");

        SimResult weighted = new LruSimulator(5_000)
                .run(t, AdmissionPolicy.densityScores(scores, 0.4f, 1, 100), features(), 0);
        assertEquals(2, weighted.hits(), "only the small key clears the bar: 0.5 * 100/10 vs 0.5 * 100/1000");
        assertEquals(20, weighted.hitBytes());

        // The sketch rule with the same weighting: by its third request key 1 has frequency 2.
        SimResult sketch = new LruSimulator(5_000)
                .run(t, AdmissionPolicy.sketchDensity(15f, 1, 100), features(), 0);
        assertEquals(0, sketch.hits());
        assertEquals(1, sketch.admitted(), "2 * 100/10 = 20 clears 15; the large key never does");
    }

    @Test
    void oracleLimitedToHistoryCannotStoreOnFirstSight() {
        TraceBuffer t = trace(new long[] {1, 1, 1}, new int[] {5, 5, 5});
        long[] distance = StackDistance.compute(t);
        assertEquals(2, new LruSimulator(100).run(t, AdmissionPolicy.oracle(distance, 100), features(), 0).hits());
        assertEquals(1, new LruSimulator(100)
                .run(t, AdmissionPolicy.oracleSeenOnly(distance, 100), features(), 0).hits());
    }

    @Test
    void lfuKeepsTheFrequentKeyWhenOneOffKeysFloodIn() {
        // Key 1 is requested every other request; the rest are one-off keys. Room for 3.
        TraceBuffer t = new TraceBuffer();
        for (int i = 0; i < 4_000; i++) {
            t.accept(i, i / 100, i % 2 == 0 ? 1 : 1000 + i, 10, 0);
        }
        SimResult lfu = new SampledLfuSimulator(30, 10, 1).run(t, 0);
        // Sampling is random, so allow the hot key to be unlucky a handful of times.
        assertTrue(lfu.hits() >= 1_990, "nearly every repeat of the hot key is a hit: " + lfu.hits());
        assertEquals(4_000, lfu.requests());
        assertTrue(lfu.evictions() > 1_900);
    }

    @Test
    void lfuIsRepeatableForAGivenSeed() {
        TraceBuffer t = randomTrace(3, 30_000);
        SimResult a = new SampledLfuSimulator(2_000, 10, 9).run(t, 0);
        SimResult b = new SampledLfuSimulator(2_000, 10, 9).run(t, 0);
        assertEquals(a, b);
        assertTrue(a.hits() > 0);
    }

    @Test
    void policiesAreOrderedAsExpectedOnASkewedTrace() {
        TraceBuffer t = randomTrace(11, 100_000);
        int[] next = NextAccess.compute(t);
        long[] distance = StackDistance.compute(t);
        long capacity = 3_000;

        double lru = new LruSimulator(capacity).run(t, AdmissionPolicy.always(), features(), 0).objectHitRatio();
        double secondHit = new LruSimulator(capacity).run(t, AdmissionPolicy.secondHit(), features(), 0).objectHitRatio();
        double oracle = new LruSimulator(capacity)
                .run(t, AdmissionPolicy.oracle(distance, capacity), features(), 0).objectHitRatio();
        double belady = BeladySimulator.run(t, next, capacity, 0).objectHitRatio();

        assertTrue(secondHit > lru, "filtering one-off keys should beat plain LRU: " + secondHit + " vs " + lru);
        assertTrue(oracle >= lru, oracle + " vs " + lru);
        assertTrue(belady >= oracle && belady >= secondHit, "belady is the upper bound: " + belady);
    }

    @Test
    void chargingRedisMemoryFitsFewerSmallObjects() {
        // Ten distinct 50-byte objects, each requested twice. In body bytes all ten fit in
        // 600; at about 225 bytes each in Redis only two do.
        long[] keys = new long[20];
        int[] sizes = new int[20];
        for (int i = 0; i < 20; i++) {
            keys[i] = i % 10;
            sizes[i] = 50;
        }
        TraceBuffer t = trace(keys, sizes);
        assertEquals(10, new LruSimulator(600).run(t, AdmissionPolicy.always(), features(), 0).hits());
        assertEquals(0, new LruSimulator(600).chargeRedisMemory()
                .run(t, AdmissionPolicy.always(), features(), 0).hits());
    }
}
