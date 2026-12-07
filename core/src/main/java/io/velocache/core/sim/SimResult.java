package io.velocache.core.sim;

/**
 * Outcome of one simulated run. Counters cover only the measured part of the trace, after
 * warm-up.
 */
public record SimResult(
        String policy,
        long capacityBytes,
        long requests,
        long hits,
        long requestBytes,
        long hitBytes,
        long admitted,
        long rejected,
        long evictions) {

    public double objectHitRatio() {
        return requests == 0 ? 0 : (double) hits / requests;
    }

    public double byteHitRatio() {
        return requestBytes == 0 ? 0 : (double) hitBytes / requestBytes;
    }

    /** Share of misses that were written to the cache. */
    public double admitRatio() {
        long misses = admitted + rejected;
        return misses == 0 ? 0 : (double) admitted / misses;
    }
}
