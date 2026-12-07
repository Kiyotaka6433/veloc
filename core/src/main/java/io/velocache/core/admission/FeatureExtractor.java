package io.velocache.core.admission;

import io.velocache.core.meta.FrequencySketch;
import io.velocache.core.meta.GhostTable;

/**
 * Turns the request stream into per-request features and keeps the history they are
 * computed from. The proxy and the offline tools both use this class, so the features a
 * model is trained on are the features it is served.
 *
 * Call {@link #observe} for every request, hit or miss, in order. Not thread-safe.
 */
public final class FeatureExtractor {

    private final FrequencySketch sketch;
    private final GhostTable ghost;
    private final double lambda;

    /**
     * @param sketchWidth     counters per sketch row
     * @param sketchWindow    requests after which sketch counters are halved
     * @param ghostCapacity   keys remembered
     * @param halfLifeRequests requests after which a key's decayed frequency halves
     */
    public FeatureExtractor(int sketchWidth, int sketchWindow, int ghostCapacity, long halfLifeRequests) {
        this.sketch = new FrequencySketch(sketchWidth, sketchWindow);
        this.ghost = new GhostTable(ghostCapacity);
        this.lambda = Math.log(2) / halfLifeRequests;
    }

    /** Fills {@code c} from history as it stood before this request, then records it. */
    public void observe(long seq, long key, int size, int routeClass, AdmissionContext c) {
        c.seq = seq;
        c.key = key;
        c.size = size;
        c.routeClass = routeClass;
        c.cmsFreq = sketch.estimate(key);

        int slot = ghost.find(key);
        if (slot < 0) {
            c.seenBefore = false;
            c.delta1 = -1;
            c.delta2 = -1;
            c.delta3 = -1;
            c.decayedFreq = 0;
        } else {
            long t1 = ghost.t1(slot);
            long t2 = ghost.t2(slot);
            long t3 = ghost.t3(slot);
            c.seenBefore = true;
            c.delta1 = seq - t1;
            c.delta2 = t2 < 0 ? -1 : t1 - t2;
            c.delta3 = t3 < 0 ? -1 : t2 - t3;
            c.decayedFreq = (float) (ghost.freq(slot) * Math.exp(-lambda * c.delta1));
        }

        sketch.increment(key);
        ghost.record(key, seq, 1 + c.decayedFreq);
    }

    /** Memory held outside the cache budget; reported next to every result. */
    public long memoryBytes() {
        return sketch.memoryBytes() + ghost.memoryBytes();
    }
}
