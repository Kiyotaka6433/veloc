package io.velocache.proxy;

import io.velocache.proxy.prefetch.JourneyModel;
import io.velocache.proxy.prefetch.SessionTable;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.Semaphore;

/**
 * Warms the cache with the response a session is likely to ask for next.
 *
 * After each answered GET that carries a session id, the session's last two routes are
 * looked up in the {@link JourneyModel}. If one next route is likely enough and its URL
 * can be built from ids already seen, that URL is fetched in the background and stored
 * for a short time, so the next request finds it in the cache.
 *
 * Prefetching spends origin capacity on a guess, so it is limited twice: at most
 * {@code maxConcurrent} prefetches run at once, and none start while the origin already
 * has more than {@code originBusyLimit} requests in flight. A skipped prefetch costs
 * nothing but the speed-up.
 *
 * Counters (on the arm): issued, used (a client request found or joined the prefetch
 * before it expired), already cached, skipped, failed. Issued minus used is the waste.
 */
final class Prefetcher {

    /** What became of one prefetch. */
    enum Outcome { STORED, ALREADY_CACHED, IN_FLIGHT, FAILED }

    /** The part of the proxy the prefetcher drives. */
    interface Fetcher {
        /** Fetches a path into the arm's cache unless it is there or already being fetched. */
        Outcome prefetch(Arm arm, String path, long ttlMillis);

        int originInFlight();
    }

    private final JourneyModel model;
    private final SessionTable sessions;
    private final double minProbability;
    private final long ttlMillis;
    private final Semaphore slots;
    private final int originBusyLimit;
    private final Executor executor;
    /** Prefetched and not yet used: arm and cache key, to the time the entry expires. */
    private final ConcurrentHashMap<String, Long> unused = new ConcurrentHashMap<>();

    Prefetcher(JourneyModel model, int maxSessions, double minProbability, long ttlMillis, int maxConcurrent,
            int originBusyLimit, Executor executor) {
        this.model = model;
        this.sessions = new SessionTable(maxSessions);
        this.minProbability = minProbability;
        this.ttlMillis = ttlMillis;
        this.slots = new Semaphore(maxConcurrent);
        this.originBusyLimit = originBusyLimit;
        this.executor = executor;
    }

    /** Called after a GET was answered with status 200. */
    void afterResponse(Arm arm, String sessionId, String path, byte[] body, Fetcher fetcher) {
        JourneyModel.Match match = model.match(path);
        if (match == null) {
            return;
        }
        String next;
        SessionTable.Session session = sessions.get(sessionId);
        synchronized (session) {
            session.variables.putAll(match.variables());
            if (model.hasCaptures(match.route())) {
                model.capture(match.route(), new String(body, StandardCharsets.UTF_8), session.variables);
            }
            session.previous2 = session.previous1;
            session.previous1 = match.route();
            JourneyModel.Prediction prediction = model.predict(session.previous2, session.previous1);
            if (prediction == null || prediction.probability() < minProbability) {
                return;
            }
            next = model.bind(prediction.route(), session.variables);
        }
        if (next == null) {
            return;
        }
        if (fetcher.originInFlight() > originBusyLimit || !slots.tryAcquire()) {
            arm.prefetchSkipped.increment();
            return;
        }
        String target = next;
        String marker = marker(arm, CacheKeys.of(target, null));
        executor.execute(() -> {
            try {
                // Marked before the fetch starts, so a client that joins it mid-flight counts as a use.
                unused.put(marker, System.nanoTime() + ttlMillis * 1_000_000L);
                switch (fetcher.prefetch(arm, target, ttlMillis)) {
                    case STORED -> arm.prefetchIssued.increment();
                    case FAILED -> {
                        // The origin was called, so it counts as issued, and it can never be used.
                        arm.prefetchIssued.increment();
                        arm.prefetchFailed.increment();
                        unused.remove(marker);
                    }
                    case ALREADY_CACHED, IN_FLIGHT -> {
                        arm.prefetchAlreadyCached.increment();
                        unused.remove(marker);
                    }
                }
            } finally {
                slots.release();
            }
            if (unused.size() > 50_000) {
                long now = System.nanoTime();
                unused.values().removeIf(expiry -> now - expiry > 0);
            }
        });
    }

    /** Called when a client request was answered from the cache or joined a fetch in flight. */
    void onServedWithoutOwnFetch(Arm arm, String cacheKey) {
        Long expiry = unused.remove(marker(arm, cacheKey));
        if (expiry != null && System.nanoTime() - expiry < 0) {
            arm.prefetchUsed.increment();
        }
    }

    int sessions() {
        return sessions.size();
    }

    private static String marker(Arm arm, String cacheKey) {
        return arm.name() + '\n' + cacheKey;
    }
}
