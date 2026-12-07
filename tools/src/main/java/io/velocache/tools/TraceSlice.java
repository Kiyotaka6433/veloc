package io.velocache.tools;

import io.velocache.core.trace.TraceBuffer;
import io.velocache.core.trace.TraceStats;
import io.velocache.core.trace.WikimediaTraceReader;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * A run of consecutive requests from a trace file, optionally with every object size
 * multiplied by a fixed factor and capped.
 *
 * Skipping lets one part of a trace be used for tuning and a later part for testing.
 * Requests are renumbered from 0, so a slice behaves like a trace of its own: nothing
 * about the skipped requests carries over.
 */
final class TraceSlice {

    private TraceSlice() {}

    record Loaded(TraceBuffer trace, TraceStats stats, List<String> routeClasses) {

        long workingSetBytes() {
            return stats.workingSetBytes();
        }

        long meanObjectBytes() {
            return Math.max(1, stats.workingSetBytes() / stats.uniqueKeys());
        }
    }

    /**
     * @param skip           requests to drop from the start of the file
     * @param limit          requests to keep after that; 0 for all
     * @param sizeScale      factor applied to every size; 1 leaves sizes untouched
     * @param maxObjectBytes sizes above this are cut to it
     */
    static Loaded load(Path file, long skip, long limit, double sizeScale, int maxObjectBytes) throws IOException {
        return load(file, skip, limit, sizeScale, maxObjectBytes, List.of());
    }

    /**
     * @param routeClasses content types in the order they are to be numbered; see
     *                     {@link WikimediaTraceReader#read(Path, long, List, io.velocache.core.trace.RequestSink)}
     */
    static Loaded load(Path file, long skip, long limit, double sizeScale, int maxObjectBytes,
            List<String> routeClasses) throws IOException {
        TraceBuffer trace = new TraceBuffer();
        TraceStats stats = new TraceStats();
        boolean resize = sizeScale != 1.0 || maxObjectBytes != Integer.MAX_VALUE;
        long[] seen = new long[1];
        WikimediaTraceReader.Result result = WikimediaTraceReader.read(file, limit == 0 ? 0 : skip + limit, routeClasses,
                (seq, ts, key, size, route) -> {
                    long index = seen[0]++ - skip;
                    if (index < 0) {
                        return;
                    }
                    int scaled = resize
                            ? (int) Math.max(1, Math.min(maxObjectBytes, Math.round(size * sizeScale)))
                            : size;
                    trace.accept(index, ts, key, scaled, route);
                    stats.accept(index, ts, key, scaled, route);
                });
        if (trace.length() == 0) {
            System.err.println("trace is empty");
            System.exit(2);
        }
        return new Loaded(trace, stats, result.routeClasses());
    }
}
