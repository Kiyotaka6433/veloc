package io.velocache.proxy;

import io.velocache.proxy.cache.CacheStore;
import io.velocache.proxy.origin.OriginClient;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

/** Stand-ins for Redis and the origin, so the request path can be tested without either. */
final class Fakes {

    private Fakes() {}

    /** A map that can be switched to throw on every call, like a Redis that has gone away. */
    static final class MemoryStore implements CacheStore {
        final Map<String, byte[]> entries = new ConcurrentHashMap<>();
        final AtomicInteger calls = new AtomicInteger();
        volatile boolean down;

        private void check() {
            calls.incrementAndGet();
            if (down) {
                throw new IllegalStateException("cache is down");
            }
        }

        @Override
        public byte[] get(String key) {
            check();
            return entries.get(key);
        }

        @Override
        public void set(String key, byte[] value, long ttlMillis) {
            check();
            entries.put(key, value);
        }

        @Override
        public void delete(String key) {
            check();
            entries.remove(key);
        }

        @Override
        public long deleteByPrefix(String prefix) {
            check();
            long before = entries.size();
            entries.keySet().removeIf(k -> k.startsWith(prefix));
            return before - entries.size();
        }
    }

    /** Answers every GET with the path as the body; counts calls; can be made slow or failing. */
    static final class CountingOrigin implements OriginClient {
        final AtomicInteger gets = new AtomicInteger();
        final AtomicInteger writes = new AtomicInteger();
        final Map<String, Integer> versions = new ConcurrentHashMap<>();
        volatile int status = 200;
        volatile boolean unreachable;
        /** If set, every GET waits here before answering. */
        volatile CountDownLatch gate;

        @Override
        public Response get(String pathAndQuery) {
            gets.incrementAndGet();
            CountDownLatch g = gate;
            if (g != null) {
                try {
                    g.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
            if (unreachable) {
                throw new OriginException(502, "origin unreachable", null);
            }
            String path = pathAndQuery.split("\\?")[0];
            String body = pathAndQuery + "#v" + versions.getOrDefault(path, 0);
            return new Response(status, "image/png", body.getBytes());
        }

        @Override
        public Response send(String method, String pathAndQuery, String contentType, byte[] body) {
            writes.incrementAndGet();
            versions.merge(pathAndQuery.split("\\?")[0], 1, Integer::sum);
            return new Response(204, "", new byte[0]);
        }
    }
}
