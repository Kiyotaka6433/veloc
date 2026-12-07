package io.velocache.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.proxy.Fakes.CountingOrigin;
import io.velocache.proxy.Fakes.MemoryStore;
import io.velocache.proxy.ProxyService.Source;
import io.velocache.proxy.cache.FailOpenStore;
import io.velocache.proxy.prefetch.JourneyModel;
import io.velocache.proxy.prefetch.SessionTable;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class PrefetchTest {

    private static final List<String> MODEL = List.of(
            "# test model",
            "route list /users/{user}/orders",
            "capture list order \"latestOrderId\":(\\d+)",
            "route user /users/{user}",
            "route order /orders/{order}",
            "min-count 10",
            "t1 user list 90",
            "t1 user end 10",
            "t1 list order 60",
            "t1 list end 40",
            "t2 user list order 80",
            "t2 user list end 20",
            "t2 order list order 2", // seen too rarely to be trusted: falls back to t1
            "t1 order list 50",
            "t1 order end 50");

    private final JourneyModel model = JourneyModel.parse(MODEL);
    private final CountingOrigin origin = new CountingOrigin();
    private final MemoryStore store = new MemoryStore();
    private final Arm arm = new Arm("p", new FailOpenStore(store, 0), AdmissionPolicy.always(),
            new FeatureExtractor(1 << 12, 40_960, 1 << 12, 1000), true);

    private ProxyService proxy(int maxConcurrent, int originBusyLimit) {
        // Runnable::run makes the prefetch happen before get() returns, so tests need no waiting.
        Prefetcher prefetcher = new Prefetcher(model, 100, 0.7, 30_000, maxConcurrent, originBusyLimit, Runnable::run);
        return new ProxyService(List.of(arm), "p", origin, 60_000, 1 << 20, List.of(), prefetcher);
    }

    @Test
    void pathsAreMatchedToRoutesAndBoundBack() {
        JourneyModel.Match match = model.match("/users/7/orders");
        assertEquals("list", model.routeName(match.route()));
        assertEquals(Map.of("user", "7"), match.variables());
        assertEquals("user", model.routeName(model.match("/users/7").route()));
        assertNull(model.match("/users/7/orders/extra"));
        assertNull(model.match("/users/"));
        assertEquals("/orders/42", model.bind(model.match("/orders/1").route(), Map.of("order", "42")));
        assertNull(model.bind(model.match("/orders/1").route(), Map.of("user", "7")));
    }

    @Test
    void idsAreReadFromResponseBodies() {
        Map<String, String> ids = new HashMap<>();
        model.capture(model.match("/users/7/orders").route(), "{\"userId\":7,\"latestOrderId\":74}", ids);
        assertEquals(Map.of("order", "74"), ids);
    }

    @Test
    void predictionUsesTwoStepsWhenSeenOftenEnoughAndOneStepOtherwise() {
        int user = model.match("/users/1").route();
        int list = model.match("/users/1/orders").route();
        int order = model.match("/orders/1").route();

        assertEquals(0.9, model.predict(JourneyModel.START, user).probability(), 1e-9); // only t1 exists
        assertEquals(0.8, model.predict(user, list).probability(), 1e-9); // t2
        assertEquals(0.6, model.predict(order, list).probability(), 1e-9); // t2 too thin, t1 used
        assertEquals(order, model.predict(order, list).route());
    }

    @Test
    void theLikelyNextResponseIsFetchedAheadAndThenServedFromTheCache() {
        ProxyService proxy = proxy(4, 100);

        proxy.get(arm, "/users/7", null, "s1");
        assertEquals(2, origin.gets.get()); // the request itself and the order list fetched ahead

        assertEquals(Source.HIT, proxy.get(arm, "/users/7/orders", null, "s1").source());
        assertEquals(1L, arm.stats().get("prefetchIssued"));
        assertEquals(1L, arm.stats().get("prefetchUsed"));
        assertEquals(1.0, arm.stats().get("prefetchPrecision"));
    }

    @Test
    void anIdFromAResponseBodyIsUsedForTheNextUrl() {
        ProxyService proxy = proxy(4, 100);
        // The fake origin echoes the path, so plant the list response the real origin would give.
        store.entries.put(CacheKeys.of("/users/7/orders", null),
                new io.velocache.proxy.cache.CachedResponse("application/json",
                        "{\"latestOrderId\":74}".getBytes()).encode());

        proxy.get(arm, "/users/7", null, "s1"); // list is already cached, so nothing is fetched ahead
        proxy.get(arm, "/users/7/orders", null, "s1"); // user then list: order 74 is fetched ahead

        assertNotNull(store.entries.get(CacheKeys.of("/orders/74", null)));
        assertEquals(1L, arm.stats().get("prefetchAlreadyCached"));
        assertEquals(1L, arm.stats().get("prefetchIssued"));
    }

    @Test
    void nothingIsFetchedAheadWithoutASessionOrBelowTheProbabilityBar() {
        ProxyService proxy = proxy(4, 100);

        proxy.get(arm, "/users/7", null, null);
        assertEquals(1, origin.gets.get());

        proxy.get(arm, "/orders/5", null, "s2"); // next is a coin flip between list and stopping
        assertEquals(2, origin.gets.get());
        assertEquals(0L, arm.stats().get("prefetchIssued"));
    }

    @Test
    void aBusyOriginOrAFullLimiterSkipsThePrefetch() {
        ProxyService busy = proxy(4, -1); // any origin load at all counts as busy
        busy.get(arm, "/users/7", null, "s1");
        assertEquals(1, origin.gets.get());
        assertEquals(1L, arm.stats().get("prefetchSkipped"));
    }

    @Test
    void anArmWithoutPrefetchIgnoresSessions() {
        Arm plain = new Arm("plain", new FailOpenStore(new MemoryStore(), 0), AdmissionPolicy.always(),
                new FeatureExtractor(1 << 12, 40_960, 1 << 12, 1000));
        Prefetcher prefetcher = new Prefetcher(model, 100, 0.7, 30_000, 4, 100, Runnable::run);
        ProxyService proxy = new ProxyService(List.of(plain), "plain", origin, 60_000, 1 << 20, List.of(), prefetcher);

        proxy.get(plain, "/users/7", null, "s1");
        assertEquals(1, origin.gets.get());
    }

    @Test
    void theSessionTableForgetsTheSessionQuietLongest() {
        SessionTable table = new SessionTable(2);
        SessionTable.Session first = table.get("a");
        table.get("b");
        table.get("a"); // "a" is now the most recently used
        table.get("c"); // pushes out "b"
        assertEquals(2, table.size());
        assertEquals(first, table.get("a"));
    }
}
