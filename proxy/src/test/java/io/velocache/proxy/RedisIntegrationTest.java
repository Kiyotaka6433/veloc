package io.velocache.proxy;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.proxy.Fakes.CountingOrigin;
import io.velocache.proxy.ProxyService.Result;
import io.velocache.proxy.ProxyService.Source;
import io.velocache.proxy.cache.FailOpenStore;
import io.velocache.proxy.cache.LettuceCacheStore;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/** Against a real Redis in a container. Skipped when Docker is not running. */
@Testcontainers(disabledWithoutDocker = true)
class RedisIntegrationTest {

    private static GenericContainer<?> redis() {
        return new GenericContainer<>("redis:7.4-alpine").withExposedPorts(6379);
    }

    private static String uri(GenericContainer<?> redis) {
        return "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379);
    }

    @Test
    void storesExpiresAndPurgesByPrefix() throws Exception {
        try (GenericContainer<?> redis = redis()) {
            redis.start();
            LettuceCacheStore store = new LettuceCacheStore(uri(redis), Duration.ofMillis(500), Duration.ofMillis(500), 3);
            try {
                assertNull(store.get("v1:GET:/a"));
                store.set("v1:GET:/a", new byte[] {1, 2, 3}, 60_000);
                store.set("v1:GET:/a*b", new byte[] {4}, 60_000);
                store.set("v1:GET:/b", new byte[] {5}, 60_000);
                store.set("v1:GET:/short", new byte[] {6}, 50);
                assertArrayEquals(new byte[] {1, 2, 3}, store.get("v1:GET:/a"));

                Thread.sleep(120);
                assertNull(store.get("v1:GET:/short"), "expired");

                assertEquals(1, store.deleteByPrefix("v1:GET:/a*"), "the star is literal, not a wildcard");
                assertEquals(1, store.deleteByPrefix("v1:GET:/a"));
                assertArrayEquals(new byte[] {5}, store.get("v1:GET:/b"));
                store.delete("v1:GET:/b");
                assertNull(store.get("v1:GET:/b"));
            } finally {
                store.close();
            }
        }
    }

    @Test
    void requestsStillSucceedWhenRedisIsKilledMidTest() {
        CountingOrigin origin = new CountingOrigin();
        GenericContainer<?> redis = redis();
        redis.start();
        FailOpenStore store = new FailOpenStore(new LettuceCacheStore(uri(redis), Duration.ofMillis(50), Duration.ofMillis(500), 2),
                TimeUnit.SECONDS.toNanos(1));
        Arm arm = new Arm("lru", store, AdmissionPolicy.always(), new FeatureExtractor(1 << 12, 40_960, 1 << 12, 1000));
        ProxyService proxy = new ProxyService(List.of(arm), "lru", origin, 60_000, 1 << 20, List.of());
        try {
            assertEquals(Source.MISS, proxy.get(arm, "/obj/1", null).source());
            assertEquals(Source.HIT, proxy.get(arm, "/obj/1", null).source());

            redis.stop();

            long start = System.nanoTime();
            for (int i = 0; i < 200; i++) {
                Result r = proxy.get(arm, "/obj/" + (i % 5), null);
                assertEquals(200, r.status());
                assertEquals(Source.MISS, r.source());
            }
            long millis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertTrue(store.errors() >= 1);
            assertTrue(millis < 5_000, "a dead Redis must not slow every request down: " + millis + " ms");
        } finally {
            store.close();
            redis.stop();
        }
    }
}
