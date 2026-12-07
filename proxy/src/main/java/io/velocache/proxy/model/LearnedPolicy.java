package io.velocache.proxy.model;

import io.velocache.core.admission.AdmissionContext;
import io.velocache.core.admission.AdmissionPolicy;
import java.util.concurrent.atomic.LongAdder;

/**
 * Admission by the trained model: store a miss when
 * {@code score * (meanSize / size)^alpha >= threshold}, the same rule the simulator's
 * {@code densityScores} policy applies to precomputed scores.
 *
 * The model is an optimisation, never a dependency. With no model loaded, when scoring
 * fails, or when one score takes longer than the budget, the decision for that request
 * comes from the second-hit rule instead and the event is counted.
 */
public final class LearnedPolicy implements AdmissionPolicy {

    private final ModelHolder model;
    private final float threshold;
    private final double alpha;
    private final long meanSize;
    private final long budgetNanos;
    private final boolean redisCost;
    private final AdmissionPolicy fallback = AdmissionPolicy.secondHit();

    private final LongAdder scored = new LongAdder();
    private final LongAdder fallbacks = new LongAdder();
    private final LongAdder overBudget = new LongAdder();

    public LearnedPolicy(ModelHolder model, float threshold, double alpha, long meanSize, long budgetNanos) {
        this(model, threshold, alpha, meanSize, budgetNanos, false);
    }

    /** @param redisCost weigh by Redis memory cost instead of body size ({@code RedisMemory}) */
    public LearnedPolicy(ModelHolder model, float threshold, double alpha, long meanSize, long budgetNanos,
            boolean redisCost) {
        this.redisCost = redisCost;
        this.model = model;
        this.threshold = threshold;
        this.alpha = alpha;
        this.meanSize = meanSize;
        this.budgetNanos = budgetNanos;
    }

    @Override
    public boolean admit(AdmissionContext c) {
        if (!model.loaded()) {
            fallbacks.increment();
            return fallback.admit(c);
        }
        float[] features = new float[AdmissionContext.FEATURE_COUNT];
        c.toFeatures(features);
        float score;
        long start = System.nanoTime();
        try {
            score = model.score(features);
        } catch (Exception e) {
            fallbacks.increment();
            return fallback.admit(c);
        }
        if (System.nanoTime() - start > budgetNanos) {
            overBudget.increment();
            fallbacks.increment();
            return fallback.admit(c);
        }
        scored.increment();
        return score * AdmissionPolicy.sizeWeight(meanSize, c.size, alpha, redisCost) >= threshold;
    }

    @Override
    public String name() {
        return "learned a=" + alpha + " t=" + threshold + (redisCost ? " redis" : "");
    }

    public long scored() {
        return scored.sum();
    }

    /** Decisions made by the second-hit rule instead of the model, for any reason. */
    public long fallbacks() {
        return fallbacks.sum();
    }

    /** The subset of fallbacks caused by a score that took longer than the budget. */
    public long overBudget() {
        return overBudget.sum();
    }
}
