package io.velocache.tools;

import io.velocache.core.admission.Adaptive;
import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.core.admission.HistorySizing;
import io.velocache.core.sim.BeladySimulator;
import io.velocache.core.sim.SampledLfuSimulator;
import io.velocache.core.sim.LruSimulator;
import io.velocache.core.sim.NextAccess;
import io.velocache.core.sim.SimResult;
import io.velocache.core.sim.StackDistance;
import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.trace.TraceStats;
import io.velocache.core.trace.WikimediaTraceReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Replays a trace through every non-learned policy at several cache sizes and prints the
 * hit ratios. This is the baseline table the learned model has to beat.
 */
final class SimulateCommand {

    private SimulateCommand() {}

    static void run(Path file, long limit, double[] sizeFractions, double warmupFraction, int ghostFactor, Path csv)
            throws IOException {
        TraceBuffer trace = new TraceBuffer();
        TraceStats stats = new TraceStats();
        WikimediaTraceReader.read(file, limit, (seq, ts, key, size, route) -> {
            trace.accept(seq, ts, key, size, route);
            stats.accept(seq, ts, key, size, route);
        });
        int n = trace.length();
        if (n == 0) {
            System.err.println("trace is empty");
            System.exit(2);
        }
        int warmup = (int) (n * warmupFraction);
        long wss = stats.workingSetBytes();
        long meanSize = Math.max(1, wss / stats.uniqueKeys());
        System.out.printf(Locale.ROOT, "%,d requests, %,d objects, working set %,d bytes, warm-up %,d requests%n",
                n, stats.uniqueKeys(), wss, warmup);

        int[] next = NextAccess.compute(trace);
        long[] distance = StackDistance.compute(trace);

        List<SimResult> all = new ArrayList<>();
        long metadataBytes = 0;
        for (double fraction : sizeFractions) {
            long capacity = Math.max(1, (long) (wss * fraction));
            HistorySizing sizing = HistorySizing.forCache(capacity, meanSize, ghostFactor);

            List<AdmissionPolicy> policies = List.of(
                    AdmissionPolicy.always(),
                    AdmissionPolicy.secondHit(),
                    AdmissionPolicy.sketchThreshold(2),
                    new Adaptive(AdmissionPolicy.sketchThreshold(2), capacity, meanSize, false),
                    AdmissionPolicy.oracle(distance, capacity));

            System.out.printf(Locale.ROOT, "%ncache = %s%% of working set (%,d bytes)%n",
                    java.math.BigDecimal.valueOf(fraction * 100).stripTrailingZeros().toPlainString(), capacity);
            System.out.printf("  %-20s %10s %10s %10s %12s%n", "policy", "obj hit", "byte hit", "admitted", "evictions");
            for (AdmissionPolicy policy : policies) {
                FeatureExtractor features = sizing.newExtractor();
                metadataBytes = features.memoryBytes();
                SimResult r = new LruSimulator(capacity).run(trace, policy, features, warmup);
                print(r);
                all.add(r);
                if (policy.name().equals("lru")) {
                    SimResult lfu = new SampledLfuSimulator(capacity, 10, 42).run(trace, warmup);
                    print(lfu);
                    all.add(lfu);
                }
            }
            SimResult belady = BeladySimulator.run(trace, next, capacity, warmup);
            print(belady);
            all.add(belady);
            System.out.printf(Locale.ROOT, "  history kept outside the cache: %,d bytes (%.1f%% of cache)%n",
                    metadataBytes, 100.0 * metadataBytes / capacity);
        }

        if (csv != null) {
            try (PrintWriter out = new PrintWriter(Files.newBufferedWriter(csv))) {
                out.println("policy,capacity_bytes,requests,object_hit_ratio,byte_hit_ratio,admit_ratio,evictions");
                for (SimResult r : all) {
                    out.printf(Locale.ROOT, "%s,%d,%d,%.6f,%.6f,%.6f,%d%n", r.policy(), r.capacityBytes(),
                            r.requests(), r.objectHitRatio(), r.byteHitRatio(), r.admitRatio(), r.evictions());
                }
            }
            System.out.println("\nwrote " + csv);
        }
    }

    private static void print(SimResult r) {
        System.out.printf(Locale.ROOT, "  %-20s %9.2f%% %9.2f%% %9.1f%% %,12d%n", r.policy(),
                100 * r.objectHitRatio(), 100 * r.byteHitRatio(), 100 * r.admitRatio(), r.evictions());
    }
}
