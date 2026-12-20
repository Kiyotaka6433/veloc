package io.velocache.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.admission.Adaptive;
import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.proxy.Fakes.CountingOrigin;
import io.velocache.proxy.Fakes.MemoryStore;
import io.velocache.proxy.ProxyService.Result;
import io.velocache.proxy.ProxyService.Source;
import io.velocache.proxy.cache.FailOpenStore;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ProxyServiceTest {

    private final CountingOrigin origin = new CountingOrigin();
    private final MemoryStore lruStore = new MemoryStore();
    private final MemoryStore veloStore = new MemoryStore();
    private final Arm lru = arm("lru", lruStore, AdmissionPolicy.always());
    private final Arm velo = arm("velo", veloStore, AdmissionPolicy.secondHit());
    private final ProxyService proxy = new ProxyService(List.of(lru, velo), "lru", origin, 60_000, 1 << 20,
            List.of("png", "jpeg"));

    @Test
    void anAdaptiveArmStoresEverythingUntilItsRuleHasProvenItself() {
        MemoryStore store = new MemoryStore();
        Arm arm = arm("velo", store, new Adaptive(AdmissionPolicy.secondHit(), 4 * 4096 * 1000L, 1000, true));
        ProxyService adaptive = new ProxyService(List.of(arm), "velo", origin, 60_000, 1 << 20, List.of("png"));
        assertTrue(adaptive.get(arm, "/obj/1", null).stored());
        assertEquals(Source.HIT, adaptive.get(arm, "/obj/1", null).source());
        assertEquals("adaptive second-hit", arm.stats().get("policy"));
        assertEquals(false, arm.stats().get("ruleInCharge"));
        assertEquals(0L, arm.stats().get("ruleChanges"));
    }

    private static Arm arm(String name, MemoryStore store, AdmissionPolicy policy) {
        // Retry immediately, so tests can bring the cache back without waiting.
        return new Arm(name, new FailOpenStore(store, 0), policy, new FeatureExtractor(1 << 12, 40_960, 1 << 12, 1000));
    }

    @Test
    void aMissIsFetchedAndTheNextRequestIsAHit() {
        Result first = proxy.get(lru, "/obj/1", "size=10");
        Result second = proxy.get(lru, "/obj/1", "size=10");

        assertEquals(Source.MISS, first.source());
        assertTrue(first.stored());
        assertEquals(Source.HIT, second.source());
        assertEquals("image/png", second.contentType());
        assertEquals(new String(first.body()), new String(second.body()));
        assertEquals(1, origin.gets.get());
        assertEquals(1L, lru.stats().get("hits"));
    }

    @Test
    void queryParameterOrderDoesNotSplitTheEntry() {
        proxy.get(lru, "/obj/1", "a=1&b=2");
        assertEquals(Source.HIT, proxy.get(lru, "/obj/1", "b=2&a=1").source());
    }

    @Test
    void theDefaultArmIsUsedWhenNoneIsNamedAndUnknownNamesAreRefused() {
        assertEquals("lru", proxy.arm(null).name());
        assertEquals("velo", proxy.arm("velo").name());
        assertNull(proxy.arm("nope"));
    }

    @Test
    void armsDoNotShareTheirCaches() {
        proxy.get(lru, "/obj/1", null);
        assertEquals(Source.MISS, proxy.get(velo, "/obj/1", null).source());
        assertEquals(2, origin.gets.get());
    }

    @Test
    void theAdmissionPolicyDecidesWhatIsStored() {
        // second-hit: the first sighting is served but not stored, the second is stored.
        assertFalse(proxy.get(velo, "/obj/1", null).stored());
        assertTrue(veloStore.entries.isEmpty());
        assertTrue(proxy.get(velo, "/obj/1", null).stored());
        assertEquals(Source.HIT, proxy.get(velo, "/obj/1", null).source());
        assertEquals(1L, velo.stats().get("admitted"));
        assertEquals(1L, velo.stats().get("rejected"));
    }

    @Test
    void oneHundredConcurrentMissesOnOneKeyReachTheOriginOnce() throws Exception {
        origin.gate = new CountDownLatch(1);
        int callers = 100;
        List<Future<Result>> results = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < callers; i++) {
                results.add(pool.submit(() -> proxy.get(lru, "/obj/hot", null)));
            }
            // Hold the origin until every caller has had time to arrive and queue up.
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while ((Long) lru.stats().get("requests") < callers && System.nanoTime() < deadline) {
                Thread.sleep(5);
            }
            Thread.sleep(50);
            origin.gate.countDown();

            int owners = 0;
            for (Future<Result> f : results) {
                Result r = f.get(5, TimeUnit.SECONDS);
                assertEquals(200, r.status());
                assertEquals("/obj/hot#v0", new String(r.body()));
                if (r.source() == Source.MISS) {
                    owners++;
                }
            }
            assertEquals(1, owners);
        }
        assertEquals(1, origin.gets.get(), "exactly one origin call");
        assertEquals(99L, lru.stats().get("coalesced"));
    }

    @Test
    void requestsStillSucceedWhenTheCacheGoesDownMidway() {
        assertEquals(Source.MISS, proxy.get(lru, "/obj/1", null).source());
        assertEquals(Source.HIT, proxy.get(lru, "/obj/1", null).source());

        lruStore.down = true;
        for (int i = 0; i < 20; i++) {
            Result r = proxy.get(lru, "/obj/1", null);
            assertEquals(200, r.status());
            assertEquals(Source.MISS, r.source());
            assertFalse(r.stored());
        }
        assertTrue((Long) lru.stats().get("cacheErrors") > 0);

        lruStore.down = false;
        assertEquals(Source.HIT, proxy.get(lru, "/obj/1", null).source(), "the entry from before the outage");
    }

    @Test
    void errorResponsesArePassedOnButNeverStored() {
        origin.status = 404;
        assertEquals(404, proxy.get(lru, "/obj/missing", null).status());
        assertTrue(lruStore.entries.isEmpty());

        origin.status = 200;
        origin.unreachable = true;
        Result r = proxy.get(lru, "/obj/1", null);
        assertEquals(502, r.status());
        assertTrue(lruStore.entries.isEmpty());

        // A failed load is not remembered: the next request tries the origin again.
        origin.unreachable = false;
        assertEquals(200, proxy.get(lru, "/obj/1", null).status());
    }

    @Test
    void objectsOverTheSizeLimitAreServedButNotStored() {
        ProxyService tiny = new ProxyService(List.of(lru), "lru", origin, 60_000, 4, List.of());
        assertFalse(tiny.get(lru, "/obj/1", null).stored());
        assertEquals(Source.MISS, tiny.get(lru, "/obj/1", null).source());
    }

    @Test
    void aWriteRemovesTheEntryFromEveryArm() {
        proxy.get(lru, "/obj/1", null);
        proxy.get(velo, "/obj/1", null);
        proxy.get(velo, "/obj/1", null);
        assertEquals(1, lruStore.entries.size());
        assertEquals(1, veloStore.entries.size());

        assertEquals(204, proxy.write("PUT", "/obj/1", null, "text/plain", "x".getBytes()).status());

        assertTrue(lruStore.entries.isEmpty());
        assertTrue(veloStore.entries.isEmpty());
        assertEquals("/obj/1#v1", new String(proxy.get(lru, "/obj/1", null).body()), "fresh content after the write");
    }

    @Test
    void aFetchThatOverlapsAWriteIsNotStored() throws Exception {
        origin.gate = new CountDownLatch(1);
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Result> read = pool.submit(() -> proxy.get(lru, "/obj/1", null));
            while (origin.gets.get() == 0) {
                Thread.sleep(2);
            }
            proxy.write("PUT", "/obj/1", null, null, null); // lands while the read is in flight
            origin.gate.countDown();
            assertFalse(read.get(5, TimeUnit.SECONDS).stored());
        }
        assertTrue(lruStore.entries.isEmpty());
    }

    @Test
    void purgeByPrefixRemovesMatchingEntriesOnly() {
        proxy.get(lru, "/obj/1", null);
        proxy.get(lru, "/obj/2", "size=3");
        proxy.get(lru, "/other/1", null);

        assertEquals(2, proxy.purgePrefix("/obj/"));
        assertEquals(1, lruStore.entries.size());
        assertTrue(proxy.purgeKey("/other/1", null));
        assertTrue(lruStore.entries.isEmpty());
    }

    @Test
    void routeClassComesFromTheContentSubType() {
        assertEquals(1, proxy.routeClass("image/png"));
        assertEquals(2, proxy.routeClass("image/jpeg; charset=binary"));
        assertEquals(0, proxy.routeClass("text/html"));
        assertEquals(0, proxy.routeClass(""));
    }
}
