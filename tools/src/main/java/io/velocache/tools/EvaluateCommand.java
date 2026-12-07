package io.velocache.tools;

import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.HistorySizing;
import io.velocache.core.sim.LruSimulator;
import io.velocache.core.sim.SimResult;
import io.velocache.core.sim.StackDistance;
import io.velocache.core.trace.TraceBuffer;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.stream.IntStream;

/**
 * Scores trained models the way they will be judged: by simulated hit ratio, not by AUC.
 *
 * Models were trained on the first 60 % of the trace. For each model and each size
 * weighting, the admission threshold is chosen on the next 20 % (validation), and the
 * comparison with the baselines is read off the last 20 % (test), which neither training
 * nor threshold selection has seen.
 */
final class EvaluateCommand {

    private EvaluateCommand() {}

    /** @param cacheBytes cache size in bytes; 0 to use {@code cacheFraction} of the working set */
    static void run(TraceSlice.Loaded loaded, List<Path> scoreFiles, double cacheFraction, long cacheBytes,
            int ghostFactor, float[] thresholds, double[] alphas) throws IOException {
        TraceBuffer trace = loaded.trace();
        int n = trace.length();
        long capacity = cacheBytes > 0 ? cacheBytes : Math.max(1, (long) (loaded.workingSetBytes() * cacheFraction));
        long meanSize = loaded.meanObjectBytes();
        HistorySizing sizing = HistorySizing.forCache(capacity, meanSize, ghostFactor);
        long[] distance = StackDistance.compute(trace);
        int valStart = (int) (n * 0.6);
        int testStart = (int) (n * 0.8);

        System.out.printf(Locale.ROOT, "%,d requests, cache %,d bytes, history %,d keys%n%n",
                n, capacity, sizing.ghostCapacity());
        System.out.printf("  %-34s | %8s | %9s %9s %9s%n", "policy", "val obj", "test obj", "test byte", "admitted");

        List<AdmissionPolicy> baselines = List.of(
                AdmissionPolicy.always(),
                AdmissionPolicy.secondHit(),
                AdmissionPolicy.sketchThreshold(2),
                AdmissionPolicy.oracleSeenOnly(distance, capacity),
                AdmissionPolicy.oracle(distance, capacity));
        SimResult[][] baselineResults = new SimResult[baselines.size()][];
        IntStream.range(0, baselines.size()).parallel().forEach(i -> baselineResults[i] = new SimResult[] {
            RedisFlags.lru(capacity).run(trace, baselines.get(i), sizing.newExtractor(), valStart, testStart),
            RedisFlags.lru(capacity).run(trace, baselines.get(i), sizing.newExtractor(), testStart, n)});
        for (int i = 0; i < baselines.size(); i++) {
            print(baselines.get(i).name(), baselineResults[i][0], baselineResults[i][1]);
        }

        // The heuristic gets the same size weighting and the same validation-based tuning.
        // The grid runs well past the sketch's maximum count of 15 because size weighting
        // multiplies the count for small objects.
        float[] sketchThresholds = {0.5f, 1f, 1.5f, 2f, 3f, 4f, 6f, 8f, 12f, 16f, 24f, 32f};
        System.out.printf("%n  size-weighted sketch rule%n");
        for (double alpha : alphas) {
            List<AdmissionPolicy> candidates = new ArrayList<>();
            for (float threshold : sketchThresholds) {
                candidates.add(AdmissionPolicy.sketchDensity(threshold, alpha, meanSize, RedisFlags.redisCost));
            }
            printBest(trace, candidates, capacity, sizing, valStart, testStart, n);
        }

        for (Path scoreFile : scoreFiles) {
            float[] scores = readScores(scoreFile, n);
            String label = scoreFile.getParent() == null ? scoreFile.toString() : scoreFile.getParent().getFileName().toString();
            System.out.printf("%n  %s%n", label);
            for (double alpha : alphas) {
                List<AdmissionPolicy> candidates = new ArrayList<>();
                for (float threshold : thresholds) {
                    candidates.add(AdmissionPolicy.densityScores(scores, threshold, alpha, meanSize, RedisFlags.redisCost));
                }
                printBest(trace, candidates, capacity, sizing, valStart, testStart, n);
            }
        }
    }

    /** Chooses among candidates on the validation window only, then reports that one on test. */
    private static void printBest(TraceBuffer trace, List<AdmissionPolicy> candidates, long capacity,
            HistorySizing sizing, int valStart, int testStart, int n) {
        SimResult[] val = new SimResult[candidates.size()];
        IntStream.range(0, candidates.size()).parallel().forEach(i -> val[i] = RedisFlags.lru(capacity)
                .run(trace, candidates.get(i), sizing.newExtractor(), valStart, testStart));
        int best = 0;
        for (int i = 1; i < val.length; i++) {
            if (val[i].objectHitRatio() > val[best].objectHitRatio()) {
                best = i;
            }
        }
        SimResult test = RedisFlags.lru(capacity).run(trace, candidates.get(best), sizing.newExtractor(), testStart, n);
        print(candidates.get(best).name(), val[best], test);
    }

    private static void print(String name, SimResult val, SimResult test) {
        System.out.printf(Locale.ROOT, "  %-34s | %7.2f%% | %8.2f%% %8.2f%% %8.1f%%%n", name,
                100 * val.objectHitRatio(), 100 * test.objectHitRatio(), 100 * test.byteHitRatio(),
                100 * test.admitRatio());
    }

    static float[] readScores(Path file, int expected) throws IOException {
        try (FileChannel channel = FileChannel.open(file)) {
            if (channel.size() != 4L * expected) {
                throw new IOException("scores file has " + channel.size() / 4 + " entries, trace has " + expected);
            }
            ByteBuffer buffer = ByteBuffer.allocate((int) Math.min(channel.size(), 1 << 22)).order(ByteOrder.LITTLE_ENDIAN);
            float[] scores = new float[expected];
            int i = 0;
            while (i < expected) {
                buffer.clear();
                while (buffer.hasRemaining() && channel.read(buffer) > 0) {
                    // fill the buffer
                }
                buffer.flip();
                while (buffer.remaining() >= 4) {
                    scores[i++] = buffer.getFloat();
                }
            }
            return scores;
        }
    }
}
