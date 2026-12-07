package io.velocache.core.admission;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class RedisMemoryTest {

    @Test
    void allocationFollowsJemallocSizeClasses() {
        assertEquals(8, RedisMemory.allocation(1));
        assertEquals(16, RedisMemory.allocation(9));
        assertEquals(80, RedisMemory.allocation(68));
        assertEquals(128, RedisMemory.allocation(128));
        assertEquals(160, RedisMemory.allocation(129));
        assertEquals(3072, RedisMemory.allocation(3008));
        assertEquals(20480, RedisMemory.allocation(20008));
    }

    @Test
    void matchesMemoryMeasuredOnRedis74() {
        // used_memory per key, 20,000 keys each, proxy key and value layout (body sizes)
        long[][] measured = {{60, 228}, {300, 465}, {3000, 3214}, {20000, 20626}};
        for (long[] m : measured) {
            long predicted = RedisMemory.bytes(m[0]);
            assertTrue(Math.abs(predicted - m[1]) <= 16, m[0] + ": predicted " + predicted + ", measured " + m[1]);
        }
    }

    @Test
    void redisCostWeighsSmallObjectsLess() {
        double body = AdmissionPolicy.sizeWeight(3000, 60, 1, false);
        double redis = AdmissionPolicy.sizeWeight(3000, 60, 1, true);
        assertEquals(50, body, 1e-9);
        assertTrue(redis < 15 && redis > 10, "Redis cost ratio " + redis);
        assertEquals(1, AdmissionPolicy.sizeWeight(3000, 60, 0, true));
    }
}
