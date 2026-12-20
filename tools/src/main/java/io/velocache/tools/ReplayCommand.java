package io.velocache.tools;

import io.velocache.core.admission.Adaptive;
import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.HistorySizing;
import io.velocache.core.sim.LruSimulator;
import io.velocache.core.sim.SampledLfuSimulator;
import io.velocache.core.sim.SimResult;
import io.velocache.core.trace.TraceBuffer;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * Replays a trace against the running proxy, and predicts what that replay should show.
 *
 * Real traces are too big for a laptop's Redis, so every object size is multiplied by a
 * fixed factor first. The same scaled trace feeds both the simulator ({@link #plan}) and
 * the live run ({@link #run}), which is what makes the two comparable.
 *
 * The replay is open-loop: request i is due at {@code start + i / rate} no matter how
 * long earlier requests took, and its latency is measured from that due time, not from
 * when it was actually sent. A slow server therefore cannot hide its own queueing by
 * slowing the load down (the "coordinated omission" mistake).
 */
final class ReplayCommand {

    private ReplayCommand() {}

    /**
     * Prints, as {@code key=value} lines, the cache size to configure and the hit ratios
     * the simulator expects from each arm on the measured part of the trace.
     *
     * @param cacheBytes cache size in bytes; 0 to use {@code cacheFraction} of the slice's working set
     * @param scores model scores for every request of the slice, or null to leave the
     *               learned arm out
     */
    static void plan(TraceSlice.Loaded loaded, double cacheFraction, long cacheBytes, double warmupFraction,
            float threshold,
            double alpha, Path scores, float learnedThreshold, double learnedAlpha, boolean fillFreely,
            boolean adaptive)
            throws IOException {
        TraceBuffer trace = loaded.trace();
        int warmup = (int) (trace.length() * warmupFraction);
        long capacity = cacheBytes > 0 ? cacheBytes : Math.max(1, (long) (loaded.workingSetBytes() * cacheFraction));
        long meanSize = loaded.meanObjectBytes();
        HistorySizing sizing = HistorySizing.forCache(capacity, meanSize, HistorySizing.DEFAULT_GHOST_FACTOR);

        SimResult lru = RedisFlags.lru(capacity).run(trace, AdmissionPolicy.always(), sizing.newExtractor(), warmup);
        SampledLfuSimulator lfuSim = new SampledLfuSimulator(capacity, 10, 42);
        SimResult lfu = (RedisFlags.redisMemory ? lfuSim.chargeRedisMemory() : lfuSim).run(trace, warmup);
        SimResult velo = RedisFlags.lru(capacity)
                .run(trace, AdmissionPolicy.sketchDensity(threshold, alpha, meanSize, RedisFlags.redisCost), sizing.newExtractor(), warmup);

        System.out.printf(Locale.ROOT, "requests=%d%n", trace.length());
        System.out.printf(Locale.ROOT, "unique_objects=%d%n", loaded.stats().uniqueKeys());
        System.out.printf(Locale.ROOT, "working_set_bytes=%d%n", loaded.workingSetBytes());
        System.out.printf(Locale.ROOT, "cache_bytes=%d%n", capacity);
        System.out.printf(Locale.ROOT, "mean_object_bytes=%d%n", meanSize);
        for (SimResult[] pair : new SimResult[][] {{lru}, {lfu}, {velo}}) {
            SimResult r = pair[0];
            String arm = r == lru ? "lru" : r == lfu ? "lfu" : "velo";
            System.out.printf(Locale.ROOT, "sim_%s_object_hit=%.4f%n", arm, r.objectHitRatio());
            System.out.printf(Locale.ROOT, "sim_%s_byte_hit=%.4f%n", arm, r.byteHitRatio());
        }
        if (scores != null) {
            float[] values = EvaluateCommand.readScores(scores, trace.length());
            SimResult learned = RedisFlags.lru(capacity).run(trace,
                    AdmissionPolicy.densityScores(values, learnedThreshold, learnedAlpha, meanSize, RedisFlags.redisCost),
                    sizing.newExtractor(), warmup);
            System.out.printf(Locale.ROOT, "sim_learned_object_hit=%.4f%n", learned.objectHitRatio());
            System.out.printf(Locale.ROOT, "sim_learned_byte_hit=%.4f%n", learned.byteHitRatio());
        }

        if (adaptive) {
            printAdaptive("velo", trace, AdmissionPolicy.sketchDensity(threshold, alpha, meanSize, RedisFlags.redisCost),
                    capacity, meanSize, sizing, warmup);
            if (scores != null) {
                printAdaptive("learned", trace, AdmissionPolicy.densityScores(EvaluateCommand.readScores(scores, trace.length()),
                        learnedThreshold, learnedAlpha, meanSize, RedisFlags.redisCost), capacity, meanSize, sizing, warmup);
            }
        }
        if (!fillFreely) {
            return;
        }
        // The same two rules, but admitting every miss until the cache is first full.
        SimResult veloFill = RedisFlags.lru(capacity).fillFreely()
                .run(trace, AdmissionPolicy.sketchDensity(threshold, alpha, meanSize, RedisFlags.redisCost), sizing.newExtractor(), warmup);
        System.out.printf(Locale.ROOT, "sim_velo_fill_object_hit=%.4f%n", veloFill.objectHitRatio());
        System.out.printf(Locale.ROOT, "sim_velo_fill_byte_hit=%.4f%n", veloFill.byteHitRatio());
        if (scores != null) {
            float[] values = EvaluateCommand.readScores(scores, trace.length());
            SimResult learnedFill = RedisFlags.lru(capacity).fillFreely().run(trace,
                    AdmissionPolicy.densityScores(values, learnedThreshold, learnedAlpha, meanSize, RedisFlags.redisCost),
                    sizing.newExtractor(), warmup);
            System.out.printf(Locale.ROOT, "sim_learned_fill_object_hit=%.4f%n", learnedFill.objectHitRatio());
            System.out.printf(Locale.ROOT, "sim_learned_fill_byte_hit=%.4f%n", learnedFill.byteHitRatio());
        }
    }

    /** The same rule, used only while it earns more hits than storing everything ({@link Adaptive}). */
    private static void printAdaptive(String arm, TraceBuffer trace, AdmissionPolicy rule, long capacity, long meanSize,
            HistorySizing sizing, int warmup) {
        Adaptive policy = new Adaptive(rule, capacity, meanSize, RedisFlags.redisMemory);
        SimResult r = RedisFlags.lru(capacity).run(trace, policy, sizing.newExtractor(), warmup);
        System.out.printf(Locale.ROOT, "sim_%s_adaptive_object_hit=%.4f%n", arm, r.objectHitRatio());
        System.out.printf(Locale.ROOT, "sim_%s_adaptive_byte_hit=%.4f%n", arm, r.byteHitRatio());
        System.out.printf(Locale.ROOT, "sim_%s_adaptive_changes=%d%n", arm, policy.changes());
        System.out.printf(Locale.ROOT, "sim_%s_adaptive_ends=%s%n", arm, policy.asking() ? "rule" : "everything");
    }

    private static final byte HIT = 0, MISS = 1, COALESCED = 2, ERROR = 3;
    private static final long RAMP_SECONDS = 10;

    static void run(TraceSlice.Loaded loaded, String baseUrl, String arm,
            int rate, double warmupFraction, int maxInFlight, Path out) throws IOException, InterruptedException {
        TraceBuffer trace = loaded.trace();
        List<String> types = loaded.routeClasses();
        int n = trace.length();
        int warmup = (int) (n * warmupFraction);

        long[] latency = new long[n];
        byte[] outcome = new byte[n];
        AtomicInteger sizeMismatches = new AtomicInteger();
        Semaphore inFlight = new Semaphore(maxInFlight);
        long intervalNanos = 1_000_000_000L / rate;
        long maxLagNanos = 0;

        System.out.printf(Locale.ROOT, "replaying %,d requests to %s arm=%s at %,d/s (first %,d are warm-up)%n",
                n, baseUrl, arm, rate, warmup);

        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
                HttpClient client = HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(5))
                        // The client keeps its own executor. Handing it the per-request virtual
                        // thread executor made it open a new connection for almost every request.
                        .build()) {
            // The first seconds run below the target rate, rising steadily to it, so that
            // cold servers are not hit with hundreds of new connections at once. Those
            // requests are inside the warm-up that is discarded anyway.
            long rampNanos = RAMP_SECONDS * 1_000_000_000L;
            long start = System.nanoTime() + 200_000_000L;
            long due = start;
            for (int i = 0; i < n; i++) {
                long elapsed = due - start;
                double speed = elapsed >= rampNanos ? 1.0 : 0.1 + 0.9 * elapsed / rampNanos;
                due += (long) (intervalNanos / speed);
                final long dueAt = due;
                long wait;
                while ((wait = due - System.nanoTime()) > 0) {
                    if (wait > 2_000_000L) {
                        LockSupport.parkNanos(wait - 1_000_000L);
                    } else {
                        Thread.onSpinWait();
                    }
                }
                inFlight.acquire(); // if the server is saturated this blocks, and the lag shows up as latency
                if (elapsed >= rampNanos) {
                    maxLagNanos = Math.max(maxLagNanos, System.nanoTime() - due);
                }

                int index = i;
                int size = trace.size(i);
                int routeClass = trace.routeClass(i);
                String type = routeClass > 0 && routeClass < types.size() ? types.get(routeClass) : "octet-stream";
                URI uri = URI.create(baseUrl + "/obj/" + Long.toUnsignedString(trace.key(i), 36)
                        + "?size=" + size + "&type=" + type.replace("+", "%2B"));
                workers.execute(() -> {
                    try {
                        HttpResponse<byte[]> response = client.send(
                                HttpRequest.newBuilder(uri).timeout(Duration.ofSeconds(30))
                                        .header("X-Velo-Arm", arm).build(),
                                HttpResponse.BodyHandlers.ofByteArray());
                        if (response.statusCode() != 200) {
                            outcome[index] = ERROR;
                        } else {
                            String source = response.headers().firstValue("X-Velo-Cache").orElse("");
                            outcome[index] = source.equals("HIT") ? HIT : source.equals("COALESCED") ? COALESCED : MISS;
                            if (response.body().length != size) {
                                sizeMismatches.incrementAndGet();
                            }
                        }
                    } catch (IOException | RuntimeException e) {
                        outcome[index] = ERROR;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        outcome[index] = ERROR;
                    } finally {
                        latency[index] = System.nanoTime() - dueAt;
                        inFlight.release();
                    }
                });
                if ((i + 1) % Math.max(1, n / 10) == 0) {
                    System.out.printf(Locale.ROOT, "  %3d%%%n", (int) (100L * (i + 1) / n));
                }
            }
            inFlight.acquire(maxInFlight); // wait for the stragglers
            double seconds = (System.nanoTime() - start) / 1e9;

            long requests = 0, hits = 0, misses = 0, coalesced = 0, errors = 0, bytes = 0, hitBytes = 0;
            long[] all = new long[n - warmup];
            long[] hitLatency = new long[n - warmup];
            long[] missLatency = new long[n - warmup];
            int hitCount = 0, missCount = 0;
            for (int i = warmup; i < n; i++) {
                all[(int) requests++] = latency[i];
                bytes += trace.size(i);
                switch (outcome[i]) {
                    case HIT -> {
                        hits++;
                        hitBytes += trace.size(i);
                        hitLatency[hitCount++] = latency[i];
                    }
                    case MISS -> {
                        misses++;
                        missLatency[missCount++] = latency[i];
                    }
                    case COALESCED -> coalesced++;
                    default -> errors++;
                }
            }
            Arrays.sort(all);
            long[] hitSorted = Arrays.copyOf(hitLatency, hitCount);
            long[] missSorted = Arrays.copyOf(missLatency, missCount);
            Arrays.sort(hitSorted);
            Arrays.sort(missSorted);

            String json = String.format(Locale.ROOT, """
                    {
                      "arm": "%s",
                      "requests_total": %d,
                      "requests_measured": %d,
                      "target_rate": %d,
                      "achieved_rate": %.1f,
                      "object_hit_ratio": %.4f,
                      "byte_hit_ratio": %.4f,
                      "origin_offload": %.4f,
                      "hits": %d,
                      "misses": %d,
                      "coalesced": %d,
                      "errors": %d,
                      "size_mismatches": %d,
                      "max_send_lag_ms": %.2f,
                      "latency_ms": {"p50": %.2f, "p95": %.2f, "p99": %.2f, "max": %.2f},
                      "hit_latency_ms": {"p50": %.2f, "p99": %.2f},
                      "miss_latency_ms": {"p50": %.2f, "p99": %.2f}
                    }
                    """, arm, n, requests, rate, n / seconds,
                    ratio(hits, requests), ratio(hitBytes, bytes), 1 - ratio(misses, requests),
                    hits, misses, coalesced, errors, sizeMismatches.get(), maxLagNanos / 1e6,
                    ms(all, 0.50), ms(all, 0.95), ms(all, 0.99), ms(all, 1.0),
                    ms(hitSorted, 0.50), ms(hitSorted, 0.99), ms(missSorted, 0.50), ms(missSorted, 0.99));
            System.out.print(json);
            if (out != null) {
                Files.createDirectories(out.toAbsolutePath().getParent());
                Files.writeString(out, json);
            }
        }
    }

    private static double ratio(long part, long whole) {
        return whole == 0 ? 0 : (double) part / whole;
    }

    private static double ms(long[] sorted, double quantile) {
        if (sorted.length == 0) {
            return 0;
        }
        return sorted[(int) Math.min(sorted.length - 1, (long) (sorted.length * quantile))] / 1e6;
    }
}
