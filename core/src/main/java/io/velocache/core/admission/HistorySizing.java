package io.velocache.core.admission;

/**
 * How much request history to keep for a cache of a given size. One rule, used by the
 * simulator, the training-data generator and the proxy, so features mean the same thing
 * everywhere.
 *
 * @param sketchWidth      counters per sketch row
 * @param sketchWindow     requests after which all sketch counters are halved
 * @param ghostCapacity    keys whose recent accesses are remembered
 * @param halfLifeRequests requests after which a key's decayed frequency halves
 */
public record HistorySizing(int sketchWidth, int sketchWindow, int ghostCapacity, long halfLifeRequests) {

    /** Remembered keys per cached object when nothing else is specified. */
    public static final int DEFAULT_GHOST_FACTOR = 4;

    /**
     * @param capacityBytes   cache size
     * @param meanObjectBytes average object size in the workload
     * @param ghostFactor     remembered keys per cached object
     */
    public static HistorySizing forCache(long capacityBytes, long meanObjectBytes, int ghostFactor) {
        long cachedObjects = Math.clamp(capacityBytes / Math.max(1, meanObjectBytes), 1024L, 1L << 24);
        // The sketch sees every distinct key, not just cached ones, so it gets a floor of
        // one million counters per row (2 MB in total); a sketch sized only to a small
        // cache saturates and stops telling keys apart.
        int sketchWidth = (int) Math.clamp(cachedObjects * 16, 1L << 20, 1L << 24);
        // Frequencies should describe roughly the period an object could stay cached, so
        // counters are halved every 16 cache-fulls of requests.
        int sketchWindow = (int) Math.max(100_000, cachedObjects * 16);
        int ghostCapacity = (int) Math.min(1L << 26, cachedObjects * ghostFactor);
        long halfLife = Math.max(1000, cachedObjects * 8);
        return new HistorySizing(sketchWidth, sketchWindow, ghostCapacity, halfLife);
    }

    public FeatureExtractor newExtractor() {
        return new FeatureExtractor(sketchWidth, sketchWindow, ghostCapacity, halfLifeRequests);
    }
}
