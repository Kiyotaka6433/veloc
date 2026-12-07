package io.velocache.core.sim;

import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.HistorySizing;
import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.trace.TraceStats;
import java.io.IOException;
import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * The regression gate. Replays a fixed generated trace through each admission rule and
 * fails if a hit ratio has dropped more than one point below the recorded baseline in
 * {@code hit-ratio-baseline.properties}.
 *
 * A change to the sketch, the ghost table, the sizing rule or the simulator that makes
 * caching worse fails the build here, without needing a trace file. If a change moves a
 * number on purpose, update the baseline file in the same commit and say why.
 */
class HitRatioRegressionTest {

    static final long SEED = 2026;
    static final int REQUESTS = 200_000;
    static final double CACHE_FRACTION = 0.05;
    static final double TOLERANCE = 0.01;

    @Test
    void hitRatiosHaveNotDroppedBelowTheBaseline() throws IOException {
        TraceBuffer trace = SyntheticTrace.generate(SEED, REQUESTS);
        TraceStats stats = new TraceStats();
        for (int i = 0; i < trace.length(); i++) {
            stats.accept(i, trace.timestamp(i), trace.key(i), trace.size(i), trace.routeClass(i));
        }
        long capacity = (long) (stats.workingSetBytes() * CACHE_FRACTION);
        long meanSize = stats.workingSetBytes() / stats.uniqueKeys();
        HistorySizing sizing = HistorySizing.forCache(capacity, meanSize, HistorySizing.DEFAULT_GHOST_FACTOR);
        int warmup = REQUESTS / 5;

        Map<String, AdmissionPolicy> policies = new LinkedHashMap<>();
        policies.put("lru", AdmissionPolicy.always());
        policies.put("second-hit", AdmissionPolicy.secondHit());
        policies.put("sketch", AdmissionPolicy.sketchThreshold(2));
        policies.put("sketch-size-weighted", AdmissionPolicy.sketchDensity(1f, 0.75, meanSize));

        Properties baseline = new Properties();
        try (InputStream in = getClass().getResourceAsStream("/hit-ratio-baseline.properties")) {
            baseline.load(in);
        }

        StringBuilder failures = new StringBuilder();
        for (Map.Entry<String, AdmissionPolicy> entry : policies.entrySet()) {
            SimResult result = new LruSimulator(capacity).run(trace, entry.getValue(), sizing.newExtractor(), warmup);
            double measured = result.objectHitRatio();
            double expected = Double.parseDouble(baseline.getProperty(entry.getKey()));
            System.out.printf(Locale.ROOT, "%s=%.4f (baseline %.4f)%n", entry.getKey(), measured, expected);
            if (measured < expected - TOLERANCE) {
                failures.append(String.format(Locale.ROOT, "%s: %.4f, baseline %.4f%n",
                        entry.getKey(), measured, expected));
            }
        }
        assertTrue(failures.isEmpty(), "object hit ratio dropped more than one point:\n" + failures);
    }
}
