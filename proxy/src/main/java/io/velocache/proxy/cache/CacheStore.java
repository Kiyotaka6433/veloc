package io.velocache.proxy.cache;

/**
 * The cache behind one arm. Implementations throw a {@link RuntimeException} when the
 * cache cannot be reached or is too slow; callers decide what to do about that
 * (see {@link FailOpenStore}).
 */
public interface CacheStore extends AutoCloseable {

    /**
     * The cache is reachable but declined this one write, for example because the value
     * does not fit in its memory limit. Not a sign that the cache is down.
     */
    final class WriteRefusedException extends RuntimeException {
        public WriteRefusedException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** The stored bytes, or {@code null} if the key is absent. */
    byte[] get(String key);

    /** @throws WriteRefusedException if the cache answered but would not store the value */
    void set(String key, byte[] value, long ttlMillis);

    void delete(String key);

    /** Removes every key that starts with {@code prefix}; returns how many were removed. */
    long deleteByPrefix(String prefix);

    @Override
    default void close() {}
}
