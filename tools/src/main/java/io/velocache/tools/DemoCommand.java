package io.velocache.tools;

import io.velocache.core.sim.SyntheticTrace;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.LockSupport;

/**
 * Generated load for watching the dashboard. Every request is sent to each arm at the
 * same moment, so the arms see identical traffic and any difference on screen is the
 * admission rule.
 *
 * Two scenarios, each in three equal phases:
 * <ul>
 *   <li>{@code scan}: normal traffic, then a crawler requesting thousands of objects once
 *       each on top of it, then normal traffic again. Shows whether one-off requests push
 *       useful objects out of the cache.</li>
 *   <li>{@code flash}: normal traffic, then the popular set is replaced by objects never
 *       seen before, then that continues. Shows how quickly each arm picks up new
 *       popular objects, which is where waiting for a second request costs something.</li>
 * </ul>
 *
 * This is a demonstration, not a benchmark: nothing is measured from the client side
 * beyond a running hit count, and no published number comes from it.
 */
final class DemoCommand {

    private DemoCommand() {}

    private static final double RAMP_SECONDS = 15;

    /** Popular objects: about 45 MB in total; bench/run-demo.sh gives each arm an 8 MB cache. */
    private static final int POPULAR_KEYS = 5_000;

    /** 50 bytes to about 50 KB, fixed for a key; small enough that writing every miss does not swamp a local Redis. */
    private static int size(long key) {
        return SyntheticTrace.size(key) / 4;
    }

    static void run(String scenario, String baseUrl, String[] arms, int rate, int seconds, long seed)
            throws IOException, InterruptedException {
        if (!scenario.equals("scan") && !scenario.equals("flash")) {
            System.err.println("demo scenario must be scan or flash");
            System.exit(2);
        }
        int total = rate * seconds;
        int phase = total / 3;
        Random random = new Random(seed);
        LongAdder[] requests = new LongAdder[arms.length];
        LongAdder[] hits = new LongAdder[arms.length];
        LongAdder errors = new LongAdder();
        java.util.concurrent.atomic.AtomicReference<String> firstError = new java.util.concurrent.atomic.AtomicReference<>();
        for (int a = 0; a < arms.length; a++) {
            requests[a] = new LongAdder();
            hits[a] = new LongAdder();
        }
        System.out.printf(Locale.ROOT, "demo %s: %d requests/s to each of %s for %d s. Watch %s/admin/dashboard%n",
                scenario, rate, String.join(", ", arms), seconds, baseUrl);

        Semaphore inFlight = new Semaphore(2000);
        long start = System.nanoTime();
        // The first seconds climb to the full rate: servers that have just started are slow
        // until their connections are open and their hot code is compiled.
        double rampSeconds = Math.min(RAMP_SECONDS, seconds / 3.0);
        double rampRequests = rate * rampSeconds / 2;
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(5)).build();
                ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < total; i++) {
                long wait;
                double dueSeconds = i < rampRequests
                        ? Math.sqrt(2 * rampSeconds * i / rate)
                        : rampSeconds + (i - rampRequests) / rate;
                long due = start + (long) (dueSeconds * 1e9);
                while ((wait = due - System.nanoTime()) > 0) {
                    LockSupport.parkNanos(wait);
                }
                if (i % phase == 0 && i / phase < 3) {
                    System.out.printf(Locale.ROOT, "  %s  (failed so far: %,d)%n", phaseName(scenario, i / phase),
                            errors.sum());
                }
                long key = key(scenario, i / phase, random, i);
                String path = "/obj/demo" + key + "?size=" + size(key) + "&type=png";
                for (int a = 0; a < arms.length; a++) {
                    int arm = a;
                    inFlight.acquire();
                    workers.execute(() -> {
                        try {
                            HttpResponse<Void> response = client.send(
                                    HttpRequest.newBuilder(URI.create(baseUrl + path)).timeout(Duration.ofSeconds(10))
                                            .header("X-Velo-Arm", arms[arm]).build(),
                                    HttpResponse.BodyHandlers.discarding());
                            requests[arm].increment();
                            if (response.statusCode() != 200) {
                                errors.increment();
                                firstError.compareAndSet(null, path + " -> status " + response.statusCode());
                            } else if (response.headers().firstValue("X-Velo-Cache").orElse("").equals("HIT")) {
                                hits[arm].increment();
                            }
                        } catch (IOException e) {
                            errors.increment();
                            firstError.compareAndSet(null, path + " -> " + e);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } finally {
                            inFlight.release();
                        }
                    });
                }
            }
        }
        System.out.println("done. Hit ratio over the whole run:");
        for (int a = 0; a < arms.length; a++) {
            long n = requests[a].sum();
            System.out.printf(Locale.ROOT, "  %-8s %5.1f %%  (%,d requests)%n", arms[a],
                    n == 0 ? 0 : 100.0 * hits[a].sum() / n, n);
        }
        System.out.printf(Locale.ROOT, "  failed requests: %,d%n", errors.sum());
        if (firstError.get() != null) {
            System.out.println("  first failure: " + firstError.get());
        }
    }

    private static String phaseName(String scenario, int phase) {
        if (scenario.equals("scan")) {
            return phase == 1 ? "phase 2 of 3: a crawler requests thousands of objects once each"
                    : "phase " + (phase + 1) + " of 3: normal traffic";
        }
        return phase == 0 ? "phase 1 of 3: normal traffic"
                : phase == 1 ? "phase 2 of 3: the popular objects are replaced by new ones"
                : "phase 3 of 3: the new popular objects stay popular";
    }

    /** Popular keys are cubically skewed over a fixed set; one-off keys are never repeated. */
    private static long key(String scenario, int phase, Random random, int index) {
        boolean scanning = scenario.equals("scan") && phase == 1;
        int oneOffPercent = scanning ? 70 : 10;
        if (random.nextInt(100) < oneOffPercent) {
            return 1_000_000_000L + index;
        }
        double u = random.nextDouble();
        long popular = (long) (POPULAR_KEYS * (u * u * u));
        boolean shifted = scenario.equals("flash") && phase >= 1;
        return shifted ? 5_000_000L + popular : popular;
    }
}
