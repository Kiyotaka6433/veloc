package io.velocache.core.sim;

import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.util.LongIntHashMap;
import java.util.Arrays;
import java.util.Random;

/**
 * Model of Redis {@code allkeys-lfu}, the offline stand-in for the LFU arm.
 *
 * Follows Redis's scheme: each key carries an 8-bit logarithmic counter that starts at 5,
 * is incremented with probability {@code 1 / ((counter - 5) * 10 + 1)} on access, and
 * loses one point per minute of trace time since it was last decayed. To evict, a handful
 * of random keys is sampled and the one with the lowest counter goes.
 *
 * Simplification: Redis also keeps a small pool of good eviction candidates between
 * rounds; this model samples afresh each time.
 */
public final class SampledLfuSimulator {

    private static final int INITIAL_COUNTER = 5;
    private static final int LOG_FACTOR = 10;
    private static final int DECAY_MINUTES = 1;

    private final long capacityBytes;
    private final int samples;
    private final Random random;
    private final LongIntHashMap index = new LongIntHashMap(1 << 12);

    // Dense arrays of cached entries; removal swaps the last entry into the hole.
    private long[] keys = new long[1 << 12];
    private int[] sizes = new int[1 << 12];
    private int[] counters = new int[1 << 12];
    private int[] decayedAtMinute = new int[1 << 12];
    private int count;
    private long usedBytes;

    /**
     * @param samples keys examined per eviction; Redis's {@code maxmemory-samples}
     * @param seed    makes runs repeatable
     */
    public SampledLfuSimulator(long capacityBytes, int samples, long seed) {
        this.capacityBytes = capacityBytes;
        this.samples = samples;
        this.random = new Random(seed);
    }

    private boolean redisMemory;

    /** Charges each object its Redis memory cost, as {@link LruSimulator#chargeRedisMemory()}. */
    public SampledLfuSimulator chargeRedisMemory() {
        this.redisMemory = true;
        return this;
    }

    public SimResult run(TraceBuffer trace, int warmupRequests) {
        long requests = 0, hits = 0, requestBytes = 0, hitBytes = 0, admitted = 0, rejected = 0, evictions = 0;

        for (int i = 0; i < trace.length(); i++) {
            long key = trace.key(i);
            int size = trace.size(i);
            int minute = trace.timestamp(i) / 60;
            boolean measured = i >= warmupRequests;
            if (measured) {
                requests++;
                requestBytes += size;
            }

            int slot = index.get(key);
            if (slot != LongIntHashMap.ABSENT) {
                decay(slot, minute);
                int counter = counters[slot];
                if (counter < 255) {
                    int base = Math.max(0, counter - INITIAL_COUNTER);
                    if (random.nextDouble() < 1.0 / (base * LOG_FACTOR + 1)) {
                        counters[slot] = counter + 1;
                    }
                }
                if (measured) {
                    hits++;
                    hitBytes += size;
                }
                continue;
            }

            int cost = redisMemory ? (int) io.velocache.core.admission.RedisMemory.bytes(size) : size;
            if (cost > capacityBytes) {
                if (measured) {
                    rejected++;
                }
                continue;
            }
            // Redis frees memory before writing, so the new key is never its own victim.
            while (usedBytes + cost > capacityBytes) {
                evictOne(minute);
                if (measured) {
                    evictions++;
                }
            }
            if (count == keys.length) {
                int n = count * 2;
                keys = Arrays.copyOf(keys, n);
                sizes = Arrays.copyOf(sizes, n);
                counters = Arrays.copyOf(counters, n);
                decayedAtMinute = Arrays.copyOf(decayedAtMinute, n);
            }
            keys[count] = key;
            sizes[count] = cost;
            counters[count] = INITIAL_COUNTER;
            decayedAtMinute[count] = minute;
            index.put(key, count);
            count++;
            usedBytes += cost;
            if (measured) {
                admitted++;
            }
        }
        return new SimResult("redis-lfu", capacityBytes, requests, hits, requestBytes, hitBytes,
                admitted, rejected, evictions);
    }

    private void decay(int slot, int minute) {
        int periods = (minute - decayedAtMinute[slot]) / DECAY_MINUTES;
        if (periods > 0) {
            counters[slot] = Math.max(0, counters[slot] - periods);
            decayedAtMinute[slot] = minute;
        }
    }

    private void evictOne(int minute) {
        int victim = -1;
        for (int s = 0; s < samples; s++) {
            int candidate = random.nextInt(count);
            decay(candidate, minute);
            if (victim < 0 || counters[candidate] < counters[victim]) {
                victim = candidate;
            }
        }
        usedBytes -= sizes[victim];
        index.remove(keys[victim]);
        int last = --count;
        if (victim != last) {
            keys[victim] = keys[last];
            sizes[victim] = sizes[last];
            counters[victim] = counters[last];
            decayedAtMinute[victim] = decayedAtMinute[last];
            index.put(keys[victim], victim);
        }
    }
}
