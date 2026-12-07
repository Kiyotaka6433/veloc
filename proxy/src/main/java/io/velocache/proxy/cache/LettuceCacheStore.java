package io.velocache.proxy.cache;

import io.lettuce.core.ClientOptions;
import io.lettuce.core.KeyScanCursor;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisCommandExecutionException;
import io.lettuce.core.RedisURI;
import io.lettuce.core.ScanArgs;
import io.lettuce.core.ScanCursor;
import io.lettuce.core.SetArgs;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import io.lettuce.core.codec.ByteArrayCodec;
import io.lettuce.core.codec.RedisCodec;
import io.lettuce.core.codec.StringCodec;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReferenceArray;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Redis through Lettuce, over two small sets of connections: one set for reads, one for
 * writes and deletes. Commands are spread over a set in turn.
 *
 * A Redis connection answers commands strictly in order, so a large write delays every
 * command queued behind it. With reads on their own connection, storing a big object
 * cannot make an unrelated lookup miss its deadline. Writes also get a longer deadline
 * than reads: a slow write costs nothing but a missed chance to cache, while a slow read
 * holds up a client.
 *
 * More than one connection per set matters when each round trip is slow, as it is through
 * Docker Desktop's port forwarding (about 2 ms): measured there, one connection carried
 * about 500 small writes a second, four carried 1,700 and sixteen 3,500.
 *
 * Connections are opened on first use rather than at start-up, so the proxy starts and
 * serves from the origin even when Redis is not there yet. While disconnected, commands
 * are rejected immediately instead of queueing behind a reconnect.
 */
public final class LettuceCacheStore implements CacheStore {

    private static final RedisCodec<String, byte[]> CODEC = RedisCodec.of(StringCodec.UTF8, ByteArrayCodec.INSTANCE);

    /** Opening a connection includes a handshake and is allowed far longer than one command. */
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(1);

    private final RedisClient client;
    private final Duration readTimeout;
    private final Duration writeTimeout;
    private final ReentrantLock connecting = new ReentrantLock();
    private final AtomicReferenceArray<StatefulRedisConnection<String, byte[]>> reads;
    private final AtomicReferenceArray<StatefulRedisConnection<String, byte[]>> writes;
    private final AtomicInteger nextRead = new AtomicInteger();
    private final AtomicInteger nextWrite = new AtomicInteger();

    /**
     * @param readTimeout  longest wait for a lookup on an open connection
     * @param writeTimeout longest wait for a store, delete or purge step
     * @param connections  connections in each of the two sets, at least 1
     */
    public LettuceCacheStore(String uri, Duration readTimeout, Duration writeTimeout, int connections) {
        this.reads = new AtomicReferenceArray<>(Math.max(1, connections));
        this.writes = new AtomicReferenceArray<>(Math.max(1, connections));
        this.readTimeout = readTimeout;
        this.writeTimeout = writeTimeout;
        RedisURI redisUri = RedisURI.create(uri);
        redisUri.setTimeout(CONNECT_TIMEOUT);
        client = RedisClient.create(redisUri);
        client.setOptions(ClientOptions.builder()
                .disconnectedBehavior(ClientOptions.DisconnectedBehavior.REJECT_COMMANDS)
                .socketOptions(SocketOptions.builder().connectTimeout(CONNECT_TIMEOUT).build())
                .build());
    }

    private RedisCommands<String, byte[]> commands(AtomicReferenceArray<StatefulRedisConnection<String, byte[]>> set,
            AtomicInteger next, Duration timeout) {
        int slot = Math.floorMod(next.getAndIncrement(), set.length());
        StatefulRedisConnection<String, byte[]> c = set.get(slot);
        if (c == null) {
            connecting.lock();
            try {
                c = set.get(slot);
                if (c == null) {
                    c = client.connect(CODEC);
                    c.setTimeout(timeout);
                    set.set(slot, c);
                }
            } finally {
                connecting.unlock();
            }
        }
        return c.sync();
    }

    @Override
    public byte[] get(String key) {
        return commands(reads, nextRead, readTimeout).get(key);
    }

    @Override
    public void set(String key, byte[] value, long ttlMillis) {
        try {
            commands(writes, nextWrite, writeTimeout).set(key, value, SetArgs.Builder.px(ttlMillis));
        } catch (RedisCommandExecutionException e) {
            // Redis replied with an error, typically OOM for a value larger than maxmemory.
            throw new WriteRefusedException(e.getMessage(), e);
        }
    }

    @Override
    public void delete(String key) {
        commands(writes, nextWrite, writeTimeout).unlink(key);
    }

    @Override
    public long deleteByPrefix(String prefix) {
        RedisCommands<String, byte[]> commands = commands(writes, nextWrite, writeTimeout);
        ScanArgs args = ScanArgs.Builder.matches(escapeGlob(prefix) + "*").limit(1000);
        long removed = 0;
        ScanCursor cursor = ScanCursor.INITIAL;
        do {
            KeyScanCursor<String> page = commands.scan(cursor, args);
            if (!page.getKeys().isEmpty()) {
                removed += commands.unlink(page.getKeys().toArray(String[]::new));
            }
            cursor = page;
        } while (!cursor.isFinished());
        return removed;
    }

    /** Redis MATCH treats these characters as wildcards; a prefix must match literally. */
    static String escapeGlob(String s) {
        return s.replaceAll("([\\\\*?\\[\\]])", "\\\\$1");
    }

    @Override
    public void close() {
        client.shutdown(Duration.ZERO, Duration.ofSeconds(1));
    }
}
