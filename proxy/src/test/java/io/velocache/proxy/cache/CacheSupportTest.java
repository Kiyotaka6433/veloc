package io.velocache.proxy.cache;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class CacheSupportTest {

    @Test
    void cachedResponseSurvivesEncoding() {
        CachedResponse original = new CachedResponse("image/svg+xml", new byte[] {1, 2, 3, 0, -1});
        CachedResponse decoded = CachedResponse.decode(original.encode());
        assertEquals("image/svg+xml", decoded.contentType());
        assertArrayEquals(original.body(), decoded.body());
        assertEquals(0, CachedResponse.decode(new CachedResponse("", new byte[0]).encode()).body().length);
    }

    @Test
    void bytesFromSomethingElseAreRejectedNotMisread() {
        assertNull(CachedResponse.decode(new byte[] {7}));
        assertNull(CachedResponse.decode(new byte[] {0x7f, 0x7f, 1, 2}));
    }

    @Test
    void globCharactersInAPrefixAreEscaped() {
        assertEquals("v1:GET:/a\\*b\\?c\\[d\\]", LettuceCacheStore.escapeGlob("v1:GET:/a*b?c[d]"));
    }

    @Test
    void aRefusedWriteDoesNotCountAsTheCacheBeingDown() {
        CacheStore full = new CacheStore() {
            @Override
            public byte[] get(String key) {
                return null;
            }

            @Override
            public void set(String key, byte[] value, long ttlMillis) {
                throw new WriteRefusedException("OOM", null);
            }

            @Override
            public void delete(String key) {}

            @Override
            public long deleteByPrefix(String prefix) {
                return 0;
            }
        };
        FailOpenStore store = new FailOpenStore(full, 1_000_000_000L);
        assertFalse(store.set("k", new byte[1], 10));
        assertTrue(store.available());
        assertEquals(1, store.refused());
        assertEquals(0, store.errors());
    }

    @Test
    void afterAFailureTheCacheIsLeftAloneUntilTheRetryTime() {
        AtomicInteger calls = new AtomicInteger();
        AtomicLong now = new AtomicLong();
        boolean[] down = {true};
        CacheStore flaky = new CacheStore() {
            @Override
            public byte[] get(String key) {
                calls.incrementAndGet();
                if (down[0]) {
                    throw new IllegalStateException("down");
                }
                return new byte[] {42};
            }

            @Override
            public void set(String key, byte[] value, long ttlMillis) {
                get(key);
            }

            @Override
            public void delete(String key) {
                get(key);
            }

            @Override
            public long deleteByPrefix(String prefix) {
                get(prefix);
                return 0;
            }
        };
        FailOpenStore store = new FailOpenStore(flaky, 1_000, 3, now::get);

        // Two failures in a row are tolerated; the third starts the back-off.
        assertNull(store.get("k"));
        assertNull(store.get("k"));
        assertTrue(store.available());
        assertNull(store.get("k"));
        assertFalse(store.available());
        for (int i = 0; i < 50; i++) {
            assertNull(store.get("k"));
            assertFalse(store.set("k", new byte[1], 10));
        }
        assertEquals(3, calls.get(), "three failed calls, then silence");
        assertEquals(3, store.errors());
        assertEquals(100, store.skipped());

        now.set(1_000);
        down[0] = false;
        assertArrayEquals(new byte[] {42}, store.get("k"));
        assertTrue(store.available());
        assertTrue(store.set("k", new byte[1], 10));
    }
}
