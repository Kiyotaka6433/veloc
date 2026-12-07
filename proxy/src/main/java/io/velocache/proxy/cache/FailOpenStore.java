package io.velocache.proxy.cache;

import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;

/**
 * Makes a cache failure cost a cache miss and nothing more.
 *
 * Any exception from the underlying store is swallowed and counted: a failed read looks
 * like a miss, a failed write is dropped. After several failures in a row the store is
 * left alone for {@code retryAfterNanos}, so a dead Redis costs a few timed-out calls per
 * interval rather than one per request. One slow command on its own does not trigger
 * this: a single timeout says little about whether the cache is healthy.
 */
public final class FailOpenStore {

    private final CacheStore store;
    private final long retryAfterNanos;
    private final int failuresToBackOff;
    private final LongSupplier clock;
    private final java.util.concurrent.atomic.AtomicInteger consecutiveFailures =
            new java.util.concurrent.atomic.AtomicInteger();
    private final LongAdder errors = new LongAdder();
    private final LongAdder skipped = new LongAdder();
    private final LongAdder refused = new LongAdder();
    private volatile boolean open;
    private volatile long retryAt;

    /** Failures in a row before the cache is left alone for a while. */
    public static final int DEFAULT_FAILURES_TO_BACK_OFF = 3;

    public FailOpenStore(CacheStore store, long retryAfterNanos) {
        this(store, retryAfterNanos, DEFAULT_FAILURES_TO_BACK_OFF, System::nanoTime);
    }

    FailOpenStore(CacheStore store, long retryAfterNanos, int failuresToBackOff, LongSupplier clock) {
        this.store = store;
        this.retryAfterNanos = retryAfterNanos;
        this.failuresToBackOff = failuresToBackOff;
        this.clock = clock;
    }

    /** False while the cache is being left alone after a failure. */
    public boolean available() {
        return !open || clock.getAsLong() - retryAt >= 0;
    }

    public byte[] get(String key) {
        if (!available()) {
            skipped.increment();
            return null;
        }
        try {
            byte[] value = store.get(key);
            succeeded();
            return value;
        } catch (RuntimeException e) {
            failed();
            return null;
        }
    }

    /** Returns whether the value was written. */
    public boolean set(String key, byte[] value, long ttlMillis) {
        if (!available()) {
            skipped.increment();
            return false;
        }
        try {
            store.set(key, value, ttlMillis);
            succeeded();
            return true;
        } catch (CacheStore.WriteRefusedException e) {
            refused.increment(); // the cache is up; only this value was turned away
            succeeded();
            return false;
        } catch (RuntimeException e) {
            failed();
            return false;
        }
    }

    /**
     * Unlike reads and writes, a failed delete cannot be shrugged off: the stale entry may
     * still be there when the cache comes back. Returns false so the caller can report it.
     */
    public boolean delete(String key) {
        try {
            store.delete(key);
            return true;
        } catch (RuntimeException e) {
            failed();
            return false;
        }
    }

    /** Number of keys removed, or -1 if the cache could not be reached. */
    public long deleteByPrefix(String prefix) {
        try {
            return store.deleteByPrefix(prefix);
        } catch (RuntimeException e) {
            failed();
            return -1;
        }
    }

    private void succeeded() {
        consecutiveFailures.set(0);
        open = false;
    }

    private void failed() {
        errors.increment();
        // While backing off, the one probe call per interval re-arms the back-off on failure.
        if (open || consecutiveFailures.incrementAndGet() >= failuresToBackOff) {
            retryAt = clock.getAsLong() + retryAfterNanos;
            open = true;
        }
    }

    public long errors() {
        return errors.sum();
    }

    /** Writes the cache answered but declined. */
    public long refused() {
        return refused.sum();
    }

    public long skipped() {
        return skipped.sum();
    }

    public void close() {
        store.close();
    }
}
