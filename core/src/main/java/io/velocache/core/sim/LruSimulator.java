package io.velocache.core.sim;

import io.velocache.core.admission.AdmissionContext;
import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.core.admission.RedisMemory;
import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.util.LongIntHashMap;
import java.util.Arrays;

/**
 * Byte-capacity cache with exact LRU eviction and a pluggable admission policy. This is
 * the offline stand-in for "Redis with allkeys-lru behind the proxy".
 */
public final class LruSimulator {

    private static final int NIL = -1;

    private final long capacityBytes;
    private final LongIntHashMap index = new LongIntHashMap(1 << 12);

    // Doubly linked list over arrays; head is most recently used.
    private long[] nodeKey = new long[1 << 12];
    private int[] nodeSize = new int[1 << 12];
    private int[] prev = new int[1 << 12];
    private int[] next = new int[1 << 12];
    private int head = NIL;
    private int tail = NIL;
    private int freeList = NIL;
    private int allocated;
    private long usedBytes;

    private boolean fillFreely;
    private boolean redisMemory;

    public LruSimulator(long capacityBytes) {
        this.capacityBytes = capacityBytes;
    }

    /**
     * Admits every miss without asking the policy until the cache is full for the first
     * time; from then on the policy decides. A cold cache has room that costs nothing to
     * use, which is also how Caffeine's W-TinyLFU treats a cache that is not yet full.
     * Only the first fill counts: the slack an eviction leaves behind would otherwise let
     * one-off objects in for ever. Off by default.
     */
    public LruSimulator fillFreely() {
        this.fillFreely = true;
        return this;
    }

    /**
     * Charges each object what it costs in Redis memory ({@link RedisMemory}: body plus
     * per-key bookkeeping and allocator rounding) against the capacity, the way Redis's
     * {@code maxmemory} does, instead of its body size alone. Byte hit ratio still counts
     * body bytes. Off by default.
     */
    public LruSimulator chargeRedisMemory() {
        this.redisMemory = true;
        return this;
    }

    /**
     * @param features       fresh extractor for this run
     * @param warmupRequests leading requests that fill the cache but are not counted
     */
    public SimResult run(TraceBuffer trace, AdmissionPolicy policy, FeatureExtractor features, int warmupRequests) {
        return run(trace, policy, features, warmupRequests, trace.length());
    }

    /**
     * @param endRequests stop before this request, so a result can cover one slice of the
     *                    trace (for example a validation window)
     */
    public SimResult run(TraceBuffer trace, AdmissionPolicy policy, FeatureExtractor features, int warmupRequests,
            int endRequests) {
        AdmissionContext c = new AdmissionContext();
        long requests = 0, hits = 0, requestBytes = 0, hitBytes = 0, admitted = 0, rejected = 0, evictions = 0;

        for (int i = 0; i < endRequests; i++) {
            long key = trace.key(i);
            int size = trace.size(i);
            boolean measured = i >= warmupRequests;
            features.observe(i, key, size, trace.routeClass(i), c);
            policy.observe(c);

            if (measured) {
                requests++;
                requestBytes += size;
            }

            int node = index.get(key);
            if (node != LongIntHashMap.ABSENT) {
                unlink(node);
                linkFirst(node);
                if (measured) {
                    hits++;
                    hitBytes += size;
                }
                continue;
            }

            long cost = redisMemory ? RedisMemory.bytes(size) : size;
            boolean free = false;
            if (fillFreely) {
                free = usedBytes + cost <= capacityBytes;
                fillFreely = free;
            }
            if (cost > capacityBytes || !(free || policy.admit(c))) {
                if (measured) {
                    rejected++;
                }
                continue;
            }
            node = allocate(key, (int) cost);
            index.put(key, node);
            linkFirst(node);
            usedBytes += cost;
            if (measured) {
                admitted++;
            }
            while (usedBytes > capacityBytes) {
                int victim = tail;
                unlink(victim);
                index.remove(nodeKey[victim]);
                usedBytes -= nodeSize[victim];
                next[victim] = freeList;
                freeList = victim;
                if (measured) {
                    evictions++;
                }
            }
        }
        return new SimResult(policy.name(), capacityBytes, requests, hits, requestBytes, hitBytes,
                admitted, rejected, evictions);
    }

    private int allocate(long key, int size) {
        int node;
        if (freeList != NIL) {
            node = freeList;
            freeList = next[node];
        } else {
            if (allocated == nodeKey.length) {
                int n = allocated * 2;
                nodeKey = Arrays.copyOf(nodeKey, n);
                nodeSize = Arrays.copyOf(nodeSize, n);
                prev = Arrays.copyOf(prev, n);
                next = Arrays.copyOf(next, n);
            }
            node = allocated++;
        }
        nodeKey[node] = key;
        nodeSize[node] = size;
        return node;
    }

    private void linkFirst(int node) {
        prev[node] = NIL;
        next[node] = head;
        if (head != NIL) {
            prev[head] = node;
        } else {
            tail = node;
        }
        head = node;
    }

    private void unlink(int node) {
        int p = prev[node];
        int n = next[node];
        if (p != NIL) {
            next[p] = n;
        } else {
            head = n;
        }
        if (n != NIL) {
            prev[n] = p;
        } else {
            tail = p;
        }
    }
}
