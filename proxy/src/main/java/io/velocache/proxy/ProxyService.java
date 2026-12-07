package io.velocache.proxy;

import io.velocache.proxy.cache.CachedResponse;
import io.velocache.proxy.origin.OriginClient;
import io.velocache.proxy.origin.OriginClient.OriginException;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The request path, free of any web framework so it can be tested directly.
 *
 * GET: look in the arm's cache; on a miss fetch from the origin (once per key, however
 * many requests are waiting), ask the arm's policy whether to store the result, answer.
 * Writes go straight to the origin and remove the matching entry from every arm.
 */
public final class ProxyService implements Prefetcher.Fetcher {

    /** How a GET was answered. */
    public enum Source { HIT, MISS, COALESCED }

    /**
     * @param source null for writes and for errors raised before the cache was consulted
     * @param stored whether this request put the response into the cache
     */
    public record Result(int status, String contentType, byte[] body, String arm, Source source, boolean stored) {}

    private final Map<String, Arm> arms;
    private final String defaultArm;
    private final OriginClient origin;
    private final long ttlMillis;
    private final int maxObjectBytes;
    private final List<String> routeClasses;
    private final SingleFlight<String, OriginClient.Response> singleFlight = new SingleFlight<>();
    private final AtomicInteger originInFlight = new AtomicInteger();
    private final Prefetcher prefetcher;

    public ProxyService(Collection<Arm> arms, String defaultArm, OriginClient origin, long ttlMillis,
            int maxObjectBytes, List<String> routeClasses) {
        this(arms, defaultArm, origin, ttlMillis, maxObjectBytes, routeClasses, null);
    }

    /** @param prefetcher null to run without prefetching */
    ProxyService(Collection<Arm> arms, String defaultArm, OriginClient origin, long ttlMillis,
            int maxObjectBytes, List<String> routeClasses, Prefetcher prefetcher) {
        this.prefetcher = prefetcher;
        this.arms = new LinkedHashMap<>();
        for (Arm arm : arms) {
            this.arms.put(arm.name(), arm);
        }
        if (!this.arms.containsKey(defaultArm)) {
            throw new IllegalArgumentException("default arm '" + defaultArm + "' is not one of " + this.arms.keySet());
        }
        this.defaultArm = defaultArm;
        this.origin = origin;
        this.ttlMillis = ttlMillis;
        this.maxObjectBytes = maxObjectBytes;
        this.routeClasses = List.copyOf(routeClasses);
    }

    public Collection<Arm> arms() {
        return arms.values();
    }

    /** The arm for a request, or null if the header names one that does not exist. */
    public Arm arm(String requested) {
        return arms.get(requested == null || requested.isEmpty() ? defaultArm : requested);
    }

    public Result get(Arm arm, String path, String rawQuery) {
        return get(arm, path, rawQuery, null);
    }

    /** @param sessionId the caller's session, or null; only used by arms that prefetch */
    public Result get(Arm arm, String path, String rawQuery, String sessionId) {
        Result result = answer(arm, path, rawQuery);
        boolean noQuery = rawQuery == null || rawQuery.isEmpty();
        if (prefetcher != null && arm.prefetch() && result.status() == 200) {
            if (result.source() != Source.MISS) {
                prefetcher.onServedWithoutOwnFetch(arm, CacheKeys.of(path, rawQuery));
            }
            if (sessionId != null && !sessionId.isEmpty() && noQuery) {
                prefetcher.afterResponse(arm, sessionId, path, result.body(), this);
            }
        }
        return result;
    }

    private Result answer(Arm arm, String path, String rawQuery) {
        String key = CacheKeys.of(path, rawQuery);
        long keyHash = CacheKeys.hash(key);
        arm.requests.increment();

        byte[] stored = arm.store().get(key);
        CachedResponse cached = stored == null ? null : CachedResponse.decode(stored);
        if (cached != null) {
            int size = cached.body().length;
            arm.observe(keyHash, size, routeClass(cached.contentType()));
            arm.hits.increment();
            arm.requestBytes.add(size);
            arm.hitBytes.add(size);
            return new Result(200, cached.contentType(), cached.body(), arm.name(), Source.HIT, false);
        }

        String target = rawQuery == null || rawQuery.isEmpty() ? path : path + "?" + rawQuery;
        boolean[] storedByOwner = new boolean[1];
        SingleFlight.Result<OriginClient.Response> loaded;
        try {
            // Keyed by arm as well: arms must not share origin fetches, or one arm's
            // traffic would hide another's misses.
            loaded = singleFlight.run(arm.name() + '\n' + key, () -> load(arm, key, keyHash, target, storedByOwner));
        } catch (OriginException e) {
            arm.originErrors.increment();
            arm.lastOriginError = e.getMessage() + (e.getCause() == null ? "" : ": " + e.getCause());
            return new Result(e.status(), "text/plain", e.getMessage().getBytes(), arm.name(), null, false);
        }

        OriginClient.Response response = loaded.value();
        if (loaded.owner()) {
            if (response.status() != 200) {
                arm.originErrors.increment();
                arm.lastOriginError = "origin answered " + response.status();
            }
        } else {
            arm.coalesced.increment();
            if (response.status() == 200) {
                arm.observe(keyHash, response.body().length, routeClass(response.contentType()));
            }
        }
        if (response.status() == 200) {
            arm.requestBytes.add(response.body().length);
        }
        return new Result(response.status(), response.contentType(), response.body(), arm.name(),
                loaded.owner() ? Source.MISS : Source.COALESCED, storedByOwner[0]);
    }

    /** Runs in exactly one thread per key at a time. */
    private OriginClient.Response load(Arm arm, String key, long keyHash, String target, boolean[] stored) {
        long epoch = arm.writeEpoch();
        arm.originFetches.increment();
        OriginClient.Response response = fetch(target);
        if (response.status() != 200) {
            return response; // errors and redirects are passed on, never stored
        }
        int size = response.body().length;
        boolean admit = arm.observeAndDecide(keyHash, size, routeClass(response.contentType()));
        // A write that happened while we were fetching may have made this response stale.
        if (admit && size <= maxObjectBytes && arm.writeEpoch() == epoch) {
            stored[0] = arm.store().set(key, new CachedResponse(response.contentType(), response.body()).encode(),
                    ttlMillis);
        }
        // These count the policy's decisions, whether or not the write then succeeded.
        if (admit) {
            arm.admitted.increment();
        } else {
            arm.rejected.increment();
        }
        return response;
    }

    private OriginClient.Response fetch(String target) {
        originInFlight.incrementAndGet();
        try {
            return origin.get(target);
        } finally {
            originInFlight.decrementAndGet();
        }
    }

    @Override
    public int originInFlight() {
        return originInFlight.get();
    }

    /**
     * Fetches a path into the arm's cache ahead of any request for it. The admission
     * policy is not asked and the request history is not touched: no client has asked for
     * this yet. Goes through the same single-flight as client requests, so a client that
     * arrives while the prefetch is running waits for it instead of fetching again.
     */
    @Override
    public Prefetcher.Outcome prefetch(Arm arm, String path, long prefetchTtlMillis) {
        String key = CacheKeys.of(path, null);
        if (arm.store().get(key) != null) {
            return Prefetcher.Outcome.ALREADY_CACHED;
        }
        boolean[] stored = new boolean[1];
        try {
            SingleFlight.Result<OriginClient.Response> loaded = singleFlight.run(arm.name() + '\n' + key, () -> {
                long epoch = arm.writeEpoch();
                OriginClient.Response response = fetch(path);
                if (response.status() == 200 && response.body().length <= maxObjectBytes
                        && arm.writeEpoch() == epoch) {
                    stored[0] = arm.store().set(key,
                            new CachedResponse(response.contentType(), response.body()).encode(), prefetchTtlMillis);
                }
                return response;
            });
            if (!loaded.owner()) {
                return Prefetcher.Outcome.IN_FLIGHT;
            }
            return stored[0] ? Prefetcher.Outcome.STORED : Prefetcher.Outcome.FAILED;
        } catch (OriginException e) {
            return Prefetcher.Outcome.FAILED;
        }
    }

    /**
     * Forwards a write and, if the origin accepted it, removes the entry for the same
     * path and query from every arm. Entries for the same path under a different query
     * string are not found this way; use {@link #purgePrefix} for those.
     */
    public Result write(String method, String path, String rawQuery, String contentType, byte[] body) {
        String target = rawQuery == null || rawQuery.isEmpty() ? path : path + "?" + rawQuery;
        // Bumped before and after: a fetch that overlaps any part of the write is not stored.
        arms.values().forEach(Arm::bumpWriteEpoch);
        OriginClient.Response response;
        try {
            response = origin.send(method, target, contentType, body);
        } catch (OriginException e) {
            return new Result(e.status(), "text/plain", e.getMessage().getBytes(), null, null, false);
        }
        if (response.status() >= 200 && response.status() < 300) {
            String key = CacheKeys.of(path, rawQuery);
            for (Arm arm : arms.values()) {
                arm.bumpWriteEpoch();
                arm.store().delete(key);
            }
        }
        return new Result(response.status(), response.contentType(), response.body(), null, null, false);
    }

    /** Removes one entry from every arm. Returns false if any arm's cache could not be reached. */
    public boolean purgeKey(String path, String rawQuery) {
        String key = CacheKeys.of(path, rawQuery);
        boolean ok = true;
        for (Arm arm : arms.values()) {
            arm.bumpWriteEpoch();
            ok &= arm.store().delete(key);
        }
        return ok;
    }

    /** Removes every entry whose path starts with the prefix; -1 if any arm's cache could not be reached. */
    public long purgePrefix(String pathPrefix) {
        long removed = 0;
        boolean ok = true;
        for (Arm arm : arms.values()) {
            arm.bumpWriteEpoch();
            long n = arm.store().deleteByPrefix(CacheKeys.prefix(pathPrefix));
            ok &= n >= 0;
            removed += Math.max(0, n);
        }
        return ok ? removed : -1;
    }

    /** Position of the content sub-type ("png" in "image/png") in the configured list, 1-based; 0 if absent. */
    int routeClass(String contentType) {
        if (routeClasses.isEmpty() || contentType == null) {
            return 0;
        }
        int slash = contentType.indexOf('/');
        int end = contentType.indexOf(';');
        String subtype = contentType.substring(slash + 1, end < 0 ? contentType.length() : end).trim();
        return routeClasses.indexOf(subtype) + 1;
    }
}
