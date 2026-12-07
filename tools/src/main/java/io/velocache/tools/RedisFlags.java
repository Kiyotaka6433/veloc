package io.velocache.tools;

import io.velocache.core.sim.LruSimulator;

/**
 * The two Redis-memory switches shared by {@code replay-plan} and {@code evaluate}, read
 * once from the command line.
 *
 * <ul>
 *   <li>{@code --redis-memory}: the simulator charges each object what it costs in Redis
 *       memory against the cache size, so its prediction matches a live Redis.</li>
 *   <li>{@code --redis-cost}: the size-weighted rules weigh objects by that cost instead of
 *       by body size.</li>
 * </ul>
 */
final class RedisFlags {

    static boolean redisMemory;
    static boolean redisCost;

    private RedisFlags() {}

    static void read(String[] args) {
        java.util.List<String> list = java.util.Arrays.asList(args);
        redisMemory = list.contains("--redis-memory");
        redisCost = list.contains("--redis-cost");
    }

    static LruSimulator lru(long capacity) {
        LruSimulator sim = new LruSimulator(capacity);
        return redisMemory ? sim.chargeRedisMemory() : sim;
    }
}
