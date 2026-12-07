package io.velocache.tools;

import io.velocache.core.admission.AdmissionContext;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.core.admission.HistorySizing;
import io.velocache.core.sim.NextAccess;
import io.velocache.core.sim.StackDistance;
import io.velocache.core.trace.TraceBuffer;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;

/**
 * Writes the training set: one row per request with the features the proxy would compute
 * at that moment and the byte stack distance to the key's next request (-1 if it never
 * comes back). The trainer turns the distance into a label by comparing it with the cache
 * size, so one file serves any choice of boundary. {@code future_hits} is the number of
 * further requests for the key within the next sketch window, capped at 15: what a cache
 * that keeps the object would earn from it.
 */
final class FeaturizeCommand {

    static final String HEADER =
            "seq,cms_freq,decayed_freq,delta1,delta2,delta3,log2_size,seen_before,"
                    + "type_1,type_2,type_3,type_4,type_5,type_6,type_7,type_8,type_9,"
                    + "route_class,size,fwd_distance,future_hits";

    private FeaturizeCommand() {}

    /** @param cacheBytes cache size in bytes; 0 to use {@code cacheFraction} of the working set */
    static void run(TraceSlice.Loaded loaded, double cacheFraction, long cacheBytes, int ghostFactor, Path out)
            throws IOException {
        TraceBuffer trace = loaded.trace();
        long capacity = cacheBytes > 0 ? cacheBytes : Math.max(1, (long) (loaded.workingSetBytes() * cacheFraction));
        long meanSize = loaded.meanObjectBytes();
        HistorySizing sizing = HistorySizing.forCache(capacity, meanSize, ghostFactor);
        FeatureExtractor features = sizing.newExtractor();
        long[] distance = StackDistance.compute(trace);
        int[] next = NextAccess.compute(trace);
        int horizon = sizing.sketchWindow();

        AdmissionContext c = new AdmissionContext();
        float[] v = new float[AdmissionContext.FEATURE_COUNT];
        StringBuilder row = new StringBuilder(128);
        long reusedWithinCache = 0;
        try (BufferedWriter w = new BufferedWriter(new OutputStreamWriter(
                new GZIPOutputStream(Files.newOutputStream(out), 1 << 16), StandardCharsets.US_ASCII), 1 << 16)) {
            w.write(HEADER);
            w.write('\n');
            for (int i = 0; i < trace.length(); i++) {
                features.observe(i, trace.key(i), trace.size(i), trace.routeClass(i), c);
                c.toFeatures(v);
                row.setLength(0);
                row.append(i).append(',')
                        .append(c.cmsFreq).append(',')
                        .append(v[1]).append(',')
                        .append(c.delta1).append(',')
                        .append(c.delta2).append(',')
                        .append(c.delta3).append(',')
                        .append(v[5]).append(',')
                        .append(c.seenBefore ? 1 : 0).append(',');
                // The content-type columns exactly as the model will receive them.
                for (int slot = AdmissionContext.BASE_FEATURES; slot < AdmissionContext.FEATURE_COUNT; slot++) {
                    row.append(v[slot] == 0f ? '0' : '1').append(',');
                }
                row.append(c.routeClass).append(',')
                        .append(c.size).append(',')
                        .append(distance[i] == StackDistance.NEVER ? -1 : distance[i]).append(',')
                        .append(futureHits(next, i, horizon)).append('\n');
                w.append(row);
                if (distance[i] <= capacity) {
                    reusedWithinCache++;
                }
            }
        }
        System.out.printf(Locale.ROOT, "wrote %,d rows to %s%n", trace.length(), out);
        System.out.printf(Locale.ROOT, "cache_bytes=%d  (%.2f%% of working set)%n", capacity,
                100.0 * capacity / loaded.workingSetBytes());
        System.out.printf(Locale.ROOT, "mean_object_bytes=%d%n", meanSize);
        System.out.printf(Locale.ROOT, "history: sketch width %,d (window %,d), ghost %,d keys, half-life %,d requests, %,d bytes%n",
                sizing.sketchWidth(), sizing.sketchWindow(), sizing.ghostCapacity(), sizing.halfLifeRequests(), features.memoryBytes());
        System.out.printf(Locale.ROOT, "future_hits horizon: %,d requests%n", horizon);
        System.out.printf(Locale.ROOT, "positive rows at this cache size: %.1f%%%n",
                100.0 * reusedWithinCache / trace.length());
    }

    /** Requests for the same key in the {@code horizon} requests after {@code i}, capped at 15. */
    private static int futureHits(int[] next, int i, int horizon) {
        int hits = 0;
        for (int j = next[i]; j != NextAccess.NEVER && j - i <= horizon && hits < 15; j = next[j]) {
            hits++;
        }
        return hits;
    }
}
