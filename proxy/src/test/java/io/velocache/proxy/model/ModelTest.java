package io.velocache.proxy.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.velocache.core.admission.AdmissionContext;
import io.velocache.proxy.model.ModelRegistry.ModelLoadException;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * Uses two real models trained on the Wikimedia upload trace and committed as test
 * fixtures: {@code hits} (a regressor) and {@code reuse} (a classifier), each with the
 * 1,000 reference rows written at training time.
 */
class ModelTest {

    private static final Path MODELS = fixtureDirectory();

    private static Path fixtureDirectory() {
        try {
            return Path.of(ModelTest.class.getResource("/models/hits/golden.csv").toURI()).getParent().getParent();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    private static ModelRegistry registry() {
        return new ModelRegistry(MODELS, 1e-4, new ModelHolder());
    }

    private static AdmissionContext context(int cmsFreq, boolean seen, int size) {
        AdmissionContext c = new AdmissionContext();
        c.cmsFreq = cmsFreq;
        c.seenBefore = seen;
        c.decayedFreq = cmsFreq;
        c.delta1 = seen ? 100 : -1;
        c.delta2 = -1;
        c.delta3 = -1;
        c.size = size;
        c.routeClass = 2;
        return c;
    }

    @Test
    void javaReproducesTheScoresRecordedAtTrainingTime() throws Exception {
        for (String version : List.of("hits", "reuse")) {
            ModelRegistry registry = registry();
            ModelRegistry.Loaded loaded = registry.load(version);
            assertTrue(loaded.maxGoldenDifference() < 1e-4, version + ": " + loaded.maxGoldenDifference());
            assertEquals(version, registry.holder().version());
            registry.holder().close();
        }
    }

    @Test
    void aVersionIsANameNeverAPath() {
        ModelRegistry registry = registry();
        for (String bad : new String[] {"../hits", "hits/../reuse", "/etc", "C:\\x", "", "..", "a b"}) {
            assertThrows(ModelLoadException.class, () -> registry.load(bad), bad);
        }
        assertThrows(ModelLoadException.class, () -> registry.load(null));
        assertThrows(ModelLoadException.class, () -> registry.load("no-such-version"));
        assertFalse(registry.holder().loaded());
    }

    @Test
    void aModelThatFailsItsCheckDoesNotReplaceTheOneInUse() throws Exception {
        // A directory whose reference scores belong to the other model.
        Path dir = Files.createTempDirectory("velocache-models");
        Path mixed = Files.createDirectories(dir.resolve("mixed"));
        Files.copy(MODELS.resolve("hits/admission.onnx"), mixed.resolve("admission.onnx"));
        Files.copy(MODELS.resolve("reuse/golden.csv"), mixed.resolve("golden.csv"));
        Path good = Files.createDirectories(dir.resolve("good"));
        Files.copy(MODELS.resolve("hits/admission.onnx"), good.resolve("admission.onnx"));
        Files.copy(MODELS.resolve("hits/golden.csv"), good.resolve("golden.csv"));
        Path garbage = Files.createDirectories(dir.resolve("garbage"));
        Files.write(garbage.resolve("admission.onnx"), new byte[] {1, 2, 3});
        Files.copy(MODELS.resolve("hits/golden.csv"), garbage.resolve("golden.csv"));

        ModelRegistry registry = new ModelRegistry(dir, 1e-4, new ModelHolder());
        registry.load("good");
        assertThrows(ModelLoadException.class, () -> registry.load("mixed"));
        assertThrows(ModelLoadException.class, () -> registry.load("garbage"));
        assertEquals("good", registry.holder().version());
        assertEquals(1, registry.holder().swaps());
        registry.holder().close();
    }

    @Test
    void withoutAModelThePolicyDecidesBySecondHit() {
        ModelHolder holder = new ModelHolder();
        LearnedPolicy policy = new LearnedPolicy(holder, 1f, 0, 1000, 2_000_000);
        assertNull(holder.version());
        assertFalse(policy.admit(context(0, false, 1000)));
        assertTrue(policy.admit(context(1, true, 1000)));
        assertEquals(2, policy.fallbacks());
        assertEquals(0, policy.scored());
    }

    @Test
    void aScoreOverBudgetIsDiscardedAndCounted() throws Exception {
        ModelRegistry registry = registry();
        registry.load("hits");
        LearnedPolicy impossible = new LearnedPolicy(registry.holder(), 1f, 0, 1000, 0);
        assertTrue(impossible.admit(context(5, true, 1000)), "second-hit says yes for a remembered key");
        assertEquals(1, impossible.overBudget());
        assertEquals(1, impossible.fallbacks());
        registry.holder().close();
    }

    @Test
    void theModelPrefersFrequentKeysAndSizeWeightingPrefersSmallOnes() throws Exception {
        ModelRegistry registry = registry();
        registry.load("hits");
        float[] cold = new float[AdmissionContext.FEATURE_COUNT];
        float[] hot = new float[AdmissionContext.FEATURE_COUNT];
        context(0, false, 20_000).toFeatures(cold);
        context(12, true, 20_000).toFeatures(hot);
        float coldScore = registry.holder().score(cold);
        float hotScore = registry.holder().score(hot);
        assertTrue(hotScore > coldScore + 1, "expected future requests: hot " + hotScore + ", cold " + coldScore);

        // Threshold between the two scores: the hot key is stored, the cold one is not.
        LearnedPolicy plain = new LearnedPolicy(registry.holder(), (hotScore + coldScore) / 2, 0, 20_000, 50_000_000);
        assertTrue(plain.admit(context(12, true, 20_000)));
        assertFalse(plain.admit(context(0, false, 20_000)));

        // With alpha 1 the same hot key is refused when it is 100 times the mean size.
        LearnedPolicy weighted = new LearnedPolicy(registry.holder(), hotScore / 10, 1, 20_000, 50_000_000);
        assertTrue(weighted.admit(context(12, true, 20_000)));
        assertFalse(weighted.admit(context(12, true, 2_000_000)));
        registry.holder().close();
    }

    @Test
    void reloadingUnderLoadDropsNoRequestAndClosesEveryReplacedModel() throws Exception {
        ModelRegistry registry = registry();
        registry.load("hits");
        ModelHolder holder = registry.holder();
        AtomicBoolean running = new AtomicBoolean(true);
        AtomicLong scores = new AtomicLong();
        int threads = 8;
        int reloads = 40;

        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> workers = new ArrayList<>();
            for (int t = 0; t < threads; t++) {
                int seed = t;
                workers.add(pool.submit(() -> {
                    float[] features = new float[AdmissionContext.FEATURE_COUNT];
                    context(seed, true, 5_000 + seed).toFeatures(features);
                    while (running.get()) {
                        float score = holder.score(features); // any exception fails the test
                        if (Float.isNaN(score)) {
                            throw new IllegalStateException("NaN score");
                        }
                        scores.incrementAndGet();
                    }
                    return null;
                }));
            }
            for (int i = 0; i < reloads; i++) {
                registry.load(i % 2 == 0 ? "reuse" : "hits");
            }
            running.set(false);
            for (Future<?> worker : workers) {
                worker.get();
            }
        }
        assertTrue(scores.get() > 1_000, "scored during the reloads: " + scores.get());
        assertEquals(reloads + 1, holder.swaps());
        assertEquals(reloads, holder.closedModels(), "every replaced model was closed, none while in use");
        holder.close();
        assertEquals(reloads + 1, holder.closedModels());
    }

    /** Not a pass/fail benchmark; it records the scoring time and guards the 2 ms budget. */
    @Test
    void scoringTimeIsFarInsideTheBudget() throws Exception {
        ModelRegistry registry = registry();
        registry.load("hits");
        ModelHolder holder = registry.holder();
        float[][] inputs = new float[256][AdmissionContext.FEATURE_COUNT];
        for (int i = 0; i < inputs.length; i++) {
            context(i % 16, i % 3 != 0, 500 + i * 997).toFeatures(inputs[i]);
        }
        for (int i = 0; i < 50_000; i++) {
            holder.score(inputs[i & 255]);
        }
        int n = 200_000;
        long[] nanos = new long[n];
        for (int i = 0; i < n; i++) {
            long start = System.nanoTime();
            holder.score(inputs[i & 255]);
            nanos[i] = System.nanoTime() - start;
        }
        Arrays.sort(nanos);
        String report = String.format(Locale.ROOT,
                "model=hits, single thread, %d scores: p50 %.1f us, p99 %.1f us, p99.9 %.1f us, max %.1f us",
                n, nanos[n / 2] / 1e3, nanos[(int) (n * 0.99)] / 1e3, nanos[(int) (n * 0.999)] / 1e3, nanos[n - 1] / 1e3);
        System.out.println(report);
        Files.writeString(Path.of("build", "score-latency.txt"), report + System.lineSeparator());
        assertTrue(nanos[(int) (n * 0.99)] < 2_000_000, report);
        holder.close();
    }
}
