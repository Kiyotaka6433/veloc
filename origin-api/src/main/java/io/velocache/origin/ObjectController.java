package io.velocache.origin;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * The slow backend the proxy sits in front of, for trace replay.
 *
 * {@code GET /obj/{key}?size=N&type=png} returns N bytes that depend only on the key and
 * its version, so any two fetches of the same object are byte-identical and a stale cache
 * entry is detectable. Every request waits a fixed, configurable time first, which keeps
 * runs comparable across machines.
 */
@RestController
public class ObjectController {

    private final long latencyMillis;
    private final int maxObjectBytes;
    private final Map<String, Integer> versions = new ConcurrentHashMap<>();
    private final AtomicLong reads = new AtomicLong();
    private final AtomicLong writes = new AtomicLong();

    public ObjectController(@Value("${origin.latency-ms:20}") long latencyMillis,
            @Value("${origin.max-object-bytes:8388608}") int maxObjectBytes) {
        this.latencyMillis = latencyMillis;
        this.maxObjectBytes = maxObjectBytes;
    }

    @GetMapping("/obj/{key}")
    public ResponseEntity<byte[]> get(@PathVariable String key,
            @RequestParam(defaultValue = "1024") int size,
            @RequestParam(defaultValue = "octet-stream") String type) throws InterruptedException {
        if (size < 0 || size > maxObjectBytes) {
            return ResponseEntity.badRequest().build();
        }
        reads.incrementAndGet();
        Thread.sleep(latencyMillis);
        int version = versions.getOrDefault(key, 0);
        return ResponseEntity.ok()
                .contentType(mediaType(type))
                .header("X-Origin-Version", Integer.toString(version))
                .body(payload(key, version, size));
    }

    /** A write: the object's content changes, so anything cached for it is now stale. */
    @PutMapping("/obj/{key}")
    public ResponseEntity<Void> put(@PathVariable String key) throws InterruptedException {
        writes.incrementAndGet();
        Thread.sleep(latencyMillis);
        versions.merge(key, 1, Integer::sum);
        return ResponseEntity.noContent().build();
    }

    @DeleteMapping("/obj/{key}")
    public ResponseEntity<Void> delete(@PathVariable String key) throws InterruptedException {
        return put(key);
    }

    /** Counters for tests and benchmarks: how much work actually reached the origin. */
    @GetMapping("/admin/stats")
    public Map<String, Long> stats() {
        return Map.of("reads", reads.get(), "writes", writes.get());
    }

    private static MediaType mediaType(String type) {
        if (type.equals("octet-stream") || !type.matches("[a-z0-9.+-]{1,32}")) {
            return MediaType.APPLICATION_OCTET_STREAM;
        }
        return new MediaType("image", type);
    }

    /** Pseudo-random bytes from a xorshift generator seeded by key and version. */
    static byte[] payload(String key, int version, int size) {
        long state = key.hashCode() * 0x9E3779B97F4A7C15L + version + 1;
        byte[] out = new byte[size];
        for (int i = 0; i < size; i += 8) {
            state ^= state << 13;
            state ^= state >>> 7;
            state ^= state << 17;
            for (int b = 0; b < 8 && i + b < size; b++) {
                out[i + b] = (byte) (state >>> (8 * b));
            }
        }
        return out;
    }
}
