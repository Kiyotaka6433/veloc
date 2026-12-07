package io.velocache.proxy.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.admission.HistorySizing;
import io.velocache.core.sim.LruSimulator;
import io.velocache.core.sim.SimResult;
import io.velocache.core.sim.SyntheticTrace;
import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.trace.TraceStats;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * The regression gate for the learned rule: the committed model, scored through ONNX
 * Runtime exactly as the proxy scores it, deciding admission in the simulator on a fixed
 * generated trace. Fails if the hit ratio drops more than one point below the baseline in
 * {@code learned-hit-ratio-baseline.properties}.
 *
 * This catches a change to feature order or meaning, to the scoring path, or to the
 * decision rule. The model was trained on Wikimedia images, not on this trace, so the
 * number says nothing about how good the model is; only that it has not changed.
 */
class LearnedRegressionTest {

    @Test
    void learnedHitRatioHasNotDroppedBelowTheBaseline() throws Exception {
        TraceBuffer trace = SyntheticTrace.generate(2026, 200_000);
        TraceStats stats = new TraceStats();
        for (int i = 0; i < trace.length(); i++) {
            stats.accept(i, trace.timestamp(i), trace.key(i), trace.size(i), trace.routeClass(i));
        }
        long capacity = (long) (stats.workingSetBytes() * 0.05);
        long meanSize = stats.workingSetBytes() / stats.uniqueKeys();
        HistorySizing sizing = HistorySizing.forCache(capacity, meanSize, HistorySizing.DEFAULT_GHOST_FACTOR);

        Path onnx = Path.of(getClass().getResource("/models/hits/admission.onnx").toURI());
        ModelHolder holder = new ModelHolder();
        holder.swap(OnnxModel.load("hits", onnx));
        try {
            // No time budget: a slow build machine must not turn scores into fallbacks.
            LearnedPolicy policy = new LearnedPolicy(holder, 1f, 0.75, meanSize, Long.MAX_VALUE);
            SimResult result = new LruSimulator(capacity).run(trace, policy, sizing.newExtractor(), trace.length() / 5);

            Properties baseline = new Properties();
            try (InputStream in = getClass().getResourceAsStream("/learned-hit-ratio-baseline.properties")) {
                baseline.load(in);
            }
            double expected = Double.parseDouble(baseline.getProperty("learned"));
            System.out.printf(Locale.ROOT, "learned=%.4f (baseline %.4f), admitted %.1f%% of misses%n",
                    result.objectHitRatio(), expected, 100 * result.admitRatio());
            assertEquals(0, policy.fallbacks(), "every decision must come from the model");
            assertTrue(result.objectHitRatio() >= expected - 0.01, String.format(Locale.ROOT,
                    "learned object hit ratio %.4f dropped more than one point below %.4f",
                    result.objectHitRatio(), expected));
        } finally {
            holder.close();
        }
    }
}
