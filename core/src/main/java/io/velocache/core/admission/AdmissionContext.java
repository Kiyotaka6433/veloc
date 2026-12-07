package io.velocache.core.admission;

/**
 * Everything an admission policy may look at for one request. Mutable and reused across
 * requests to avoid allocation. All history fields describe the state <em>before</em> this
 * request. Time is the logical clock (request sequence number), never wall time, so the
 * values are the same at any replay speed.
 */
public final class AdmissionContext {

    /**
     * Content types the model can tell apart: route classes 1 to this number each get a
     * column of their own. Class 0 (no type) and any class above it set none of them.
     */
    public static final int ROUTE_CLASS_SLOTS = 9;

    /** History and size inputs, before the content-type columns. */
    public static final int BASE_FEATURES = 7;

    public static final int FEATURE_COUNT = BASE_FEATURES + ROUTE_CLASS_SLOTS;

    public long seq;
    public long key;
    public int size;
    public int routeClass;

    /** Sketch estimate of earlier requests for this key, 0 to 15. */
    public int cmsFreq;
    /** Whether the ghost table remembers this key. */
    public boolean seenBefore;
    /** Requests since the previous access; -1 if unknown. */
    public long delta1;
    /** Gap between the previous two accesses; -1 if unknown. */
    public long delta2;
    /** Gap between the second and third previous accesses; -1 if unknown. */
    public long delta3;
    /** Exponentially decayed access count, decayed to now; 0 if unknown. */
    public float decayedFreq;

    /**
     * Writes the model's input vector. The order is the contract with the trained model.
     *
     * Content type is written as one 0/1 column per type, not as its number. A number
     * would tell the model that type 3 lies between types 2 and 4, which means nothing,
     * and would make its decisions depend on how the types happened to be numbered.
     */
    public void toFeatures(float[] out) {
        out[0] = cmsFreq;
        out[1] = decayedFreq;
        out[2] = delta1;
        out[3] = delta2;
        out[4] = delta3;
        out[5] = (float) (Math.log(size) / Math.log(2));
        out[6] = seenBefore ? 1f : 0f;
        for (int slot = 0; slot < ROUTE_CLASS_SLOTS; slot++) {
            out[BASE_FEATURES + slot] = routeClass == slot + 1 ? 1f : 0f;
        }
    }
}
