package io.velocache.proxy;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Collapses concurrent loads of the same key into one. The first caller for a key runs
 * the loader; callers that arrive while it is running wait for that result instead of
 * starting their own.
 *
 * The loader runs outside any map operation, so a slow load never blocks other keys, and
 * the entry is removed when the load ends whether it succeeded or failed: a failure is
 * shared with the callers already waiting but is never remembered for later ones.
 */
public final class SingleFlight<K, V> {

    /** @param owner true for the one caller that actually ran the loader */
    public record Result<V>(V value, boolean owner) {}

    private final ConcurrentHashMap<K, CompletableFuture<V>> inFlight = new ConcurrentHashMap<>();

    public Result<V> run(K key, Supplier<V> loader) {
        CompletableFuture<V> mine = new CompletableFuture<>();
        CompletableFuture<V> running = inFlight.putIfAbsent(key, mine);
        if (running != null) {
            try {
                return new Result<>(running.join(), false);
            } catch (CompletionException e) {
                if (e.getCause() instanceof RuntimeException cause) {
                    throw cause;
                }
                throw e;
            }
        }
        try {
            V value = loader.get();
            mine.complete(value);
            return new Result<>(value, true);
        } catch (Throwable t) {
            mine.completeExceptionally(t);
            throw t;
        } finally {
            inFlight.remove(key, mine);
        }
    }

    public int inFlight() {
        return inFlight.size();
    }
}
