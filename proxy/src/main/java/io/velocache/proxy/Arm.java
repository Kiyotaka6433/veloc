package io.velocache.proxy;

import io.velocache.core.admission.Adaptive;
import io.velocache.core.admission.AdmissionContext;
import io.velocache.core.admission.AdmissionPolicy;
import io.velocache.core.admission.FeatureExtractor;
import io.velocache.proxy.cache.FailOpenStore;
import io.velocache.proxy.model.LearnedPolicy;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.concurrent.locks.ReentrantLock;

/**
 * One experiment arm: a cache, the rule that decides what is stored in it, and the
 * request history that rule looks at. Arms share nothing, so their results are comparable.
 */
public final class Arm {

    private final String name;
    private final FailOpenStore store;
    private final AdmissionPolicy policy;

    // The history (sketch and ghost table) is not thread-safe. Updating it takes well under
    // a microsecond, so one lock per arm is enough; no I/O ever happens while it is held.
    private final ReentrantLock historyLock = new ReentrantLock();
    private final FeatureExtractor history;
    private long sequence;

    /** Bumped by every write, so a fetch that overlapped a write is not stored. */
    private final AtomicLong writeEpoch = new AtomicLong();

    final LongAdder requests = new LongAdder();
    final LongAdder hits = new LongAdder();
    final LongAdder coalesced = new LongAdder();
    final LongAdder originFetches = new LongAdder();
    final LongAdder originErrors = new LongAdder();
    final LongAdder admitted = new LongAdder();
    final LongAdder rejected = new LongAdder();
    final LongAdder requestBytes = new LongAdder();
    final LongAdder hitBytes = new LongAdder();
    final LongAdder prefetchIssued = new LongAdder();
    final LongAdder prefetchUsed = new LongAdder();
    final LongAdder prefetchAlreadyCached = new LongAdder();
    final LongAdder prefetchSkipped = new LongAdder();
    final LongAdder prefetchFailed = new LongAdder();
    private final boolean prefetch;

    /** The most recent origin failure, for diagnosis; null if there has been none. */
    volatile String lastOriginError;

    public Arm(String name, FailOpenStore store, AdmissionPolicy policy, FeatureExtractor history) {
        this(name, store, policy, history, false);
    }

    /** @param prefetch whether sessions on this arm get their likely next response warmed */
    public Arm(String name, FailOpenStore store, AdmissionPolicy policy, FeatureExtractor history, boolean prefetch) {
        this.prefetch = prefetch;
        this.name = name;
        this.store = store;
        this.policy = policy;
        this.history = history;
    }

    public String name() {
        return name;
    }

    public FailOpenStore store() {
        return store;
    }

    public boolean prefetch() {
        return prefetch;
    }

    public AdmissionPolicy policy() {
        return policy;
    }

    /** Records a request that needs no decision (a hit, or a miss someone else is loading). */
    void observe(long keyHash, int size, int routeClass) {
        policy.observe(record(keyHash, size, routeClass));
    }

    /**
     * Records a miss and asks the policy whether the fetched object should be stored.
     * The history is read into a context of this call's own while the lock is held; the
     * policy then runs outside the lock, so a model that takes tens of microseconds to
     * score does not make other requests queue.
     */
    boolean observeAndDecide(long keyHash, int size, int routeClass) {
        AdmissionContext context = record(keyHash, size, routeClass);
        policy.observe(context);
        return policy.admit(context);
    }

    private AdmissionContext record(long keyHash, int size, int routeClass) {
        AdmissionContext context = new AdmissionContext();
        historyLock.lock();
        try {
            history.observe(sequence++, keyHash, Math.max(1, size), routeClass, context);
        } finally {
            historyLock.unlock();
        }
        return context;
    }

    long writeEpoch() {
        return writeEpoch.get();
    }

    void bumpWriteEpoch() {
        writeEpoch.incrementAndGet();
    }

    /** Counters since start, in a stable order. */
    public Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        long total = requests.sum();
        long hitCount = hits.sum();
        out.put("policy", policy.name());
        if (policy instanceof Adaptive adaptive) {
            out.put("ruleInCharge", adaptive.asking());
            out.put("ruleChanges", adaptive.changes());
        }
        if ((policy instanceof Adaptive a ? a.rule() : policy) instanceof LearnedPolicy learned) {
            out.put("modelScored", learned.scored());
            out.put("modelFallbacks", learned.fallbacks());
            out.put("modelOverBudget", learned.overBudget());
        }
        out.put("requests", total);
        out.put("hits", hitCount);
        out.put("coalesced", coalesced.sum());
        out.put("originFetches", originFetches.sum());
        out.put("originErrors", originErrors.sum());
        out.put("lastOriginError", lastOriginError);
        out.put("admitted", admitted.sum());
        out.put("rejected", rejected.sum());
        out.put("requestBytes", requestBytes.sum());
        out.put("hitBytes", hitBytes.sum());
        out.put("objectHitRatio", total == 0 ? 0.0 : (double) hitCount / total);
        out.put("cacheErrors", store.errors());
        out.put("cacheSkipped", store.skipped());
        out.put("cacheRefusedWrites", store.refused());
        out.put("cacheAvailable", store.available());
        out.put("historyBytes", history.memoryBytes());
        if (prefetch) {
            long issued = prefetchIssued.sum();
            long used = prefetchUsed.sum();
            out.put("prefetchIssued", issued);
            out.put("prefetchUsed", used);
            out.put("prefetchPrecision", issued == 0 ? 0.0 : (double) used / issued);
            out.put("prefetchAlreadyCached", prefetchAlreadyCached.sum());
            out.put("prefetchSkipped", prefetchSkipped.sum());
            out.put("prefetchFailed", prefetchFailed.sum());
        }
        return out;
    }
}
