package io.velocache.core.meta;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.admission.AdmissionContext;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.core.util.LongIntHashMap;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import org.junit.jupiter.api.Test;

class MetadataTest {

    @Test
    void sketchCountsSaturatesAndHalves() {
        FrequencySketch sketch = new FrequencySketch(1 << 10, 40);
        assertEquals(0, sketch.estimate(42));
        for (int i = 0; i < 3; i++) {
            sketch.increment(42);
        }
        assertEquals(3, sketch.estimate(42));
        for (int i = 0; i < 30; i++) {
            sketch.increment(42);
        }
        assertEquals(15, sketch.estimate(42), "4-bit counters stop at 15");
        for (int i = 0; i < 7; i++) {
            sketch.increment(42); // 40th increment triggers the halving
        }
        assertEquals(7, sketch.estimate(42));
    }

    @Test
    void sketchNeverUnderCountsWithinAWindow() {
        FrequencySketch sketch = new FrequencySketch(1 << 8, Integer.MAX_VALUE);
        Random random = new Random(3);
        Map<Long, Integer> truth = new HashMap<>();
        for (int i = 0; i < 2_000; i++) {
            long key = random.nextInt(400);
            sketch.increment(key);
            truth.merge(key, 1, Integer::sum);
        }
        truth.forEach((key, count) -> assertTrue(sketch.estimate(key) >= Math.min(15, count)));
    }

    @Test
    void ghostRemembersLastThreeAccessesAndStaysBounded() {
        GhostTable ghost = new GhostTable(64);
        assertEquals(-1, ghost.find(9));
        ghost.record(9, 10, 1f);
        ghost.record(9, 14, 2f);
        ghost.record(9, 20, 3f);
        ghost.record(9, 21, 4f);
        int slot = ghost.find(9);
        assertEquals(21, ghost.t1(slot));
        assertEquals(20, ghost.t2(slot));
        assertEquals(14, ghost.t3(slot));
        assertEquals(4f, ghost.freq(slot));

        for (int i = 0; i < 10_000; i++) {
            ghost.record(1000 + i, 100 + i, 1f);
        }
        assertEquals(-1, ghost.find(9), "old keys are displaced once the table is full");
        assertTrue(ghost.find(1000 + 9_999) >= 0, "the newest key is always remembered");
    }

    @Test
    void featuresDescribeHistoryBeforeTheRequest() {
        FeatureExtractor features = new FeatureExtractor(1 << 10, 10_240, 1 << 10, 100);
        AdmissionContext c = new AdmissionContext();

        features.observe(0, 5, 2048, 3, c);
        assertFalse(c.seenBefore);
        assertEquals(0, c.cmsFreq);
        assertEquals(-1, c.delta1);
        assertEquals(0f, c.decayedFreq);

        features.observe(100, 5, 2048, 3, c);
        assertTrue(c.seenBefore);
        assertEquals(1, c.cmsFreq);
        assertEquals(100, c.delta1);
        assertEquals(-1, c.delta2);
        assertEquals(0.5f, c.decayedFreq, 1e-4f, "one half-life after a single access");

        features.observe(130, 5, 2048, 3, c);
        assertEquals(30, c.delta1);
        assertEquals(100, c.delta2);
        assertEquals(-1, c.delta3);

        float[] vector = new float[AdmissionContext.FEATURE_COUNT];
        c.toFeatures(vector);
        assertEquals(2f, vector[0]);
        assertEquals(30f, vector[2]);
        assertEquals(11f, vector[5], 1e-5f);
        assertEquals(1f, vector[6]);
        // Content type 3 sets the third type column and no other.
        for (int slot = 0; slot < AdmissionContext.ROUTE_CLASS_SLOTS; slot++) {
            assertEquals(slot == 2 ? 1f : 0f, vector[AdmissionContext.BASE_FEATURES + slot], "type column " + (slot + 1));
        }

        // No type, or a type beyond the columns, sets none of them.
        for (int unknown : new int[] {0, AdmissionContext.ROUTE_CLASS_SLOTS + 1}) {
            c.routeClass = unknown;
            c.toFeatures(vector);
            for (int slot = 0; slot < AdmissionContext.ROUTE_CLASS_SLOTS; slot++) {
                assertEquals(0f, vector[AdmissionContext.BASE_FEATURES + slot]);
            }
        }
    }

    @Test
    void longIntMapMatchesHashMapUnderRandomPutsAndRemoves() {
        LongIntHashMap map = new LongIntHashMap(8);
        Map<Long, Integer> reference = new HashMap<>();
        Random random = new Random(5);
        for (int i = 0; i < 200_000; i++) {
            long key = random.nextInt(5_000) - 2_500;
            if (random.nextInt(3) == 0) {
                Integer expected = reference.remove(key);
                assertEquals(expected == null ? LongIntHashMap.ABSENT : expected, map.remove(key));
            } else {
                Integer expected = reference.put(key, i);
                assertEquals(expected == null ? LongIntHashMap.ABSENT : expected, map.put(key, i));
            }
        }
        assertEquals(reference.size(), map.size());
        reference.forEach((key, value) -> assertEquals(value, map.get(key)));
    }
}
