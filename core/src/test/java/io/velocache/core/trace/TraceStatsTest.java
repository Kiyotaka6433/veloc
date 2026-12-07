package io.velocache.core.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.zip.GZIPOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TraceStatsTest {

    @TempDir
    Path dir;

    @Test
    void countsUniqueKeysOneHitWondersAndWorkingSet() throws IOException {
        Path trace = dir.resolve("text.tsv");
        Files.writeString(trace, String.join("\n",
                "0\t111\t100\t0.01",
                "1\t222\t300\t0.01",
                "2\t111\t100\t0.01",
                "5\t-333\t50\t0.01",
                "9\t111\t100\t0.01") + "\n");

        TraceStats stats = new TraceStats();
        WikimediaTraceReader.Result result = WikimediaTraceReader.read(trace, 0, stats);

        assertEquals(5, result.accepted());
        assertEquals(0, result.skipped());
        assertEquals(5, stats.requests());
        assertEquals(3, stats.uniqueKeys());
        assertEquals(2, stats.oneHitKeys());
        assertEquals(650, stats.requestBytes());
        assertEquals(450, stats.workingSetBytes());
        assertEquals(9, stats.durationSeconds());
        assertEquals(0.4, stats.maxObjectHitRatio(), 1e-9);
    }

    @Test
    void readsGzippedUploadLayoutAndAssignsRouteClasses() throws IOException {
        Path trace = dir.resolve("upload.tsv.gz");
        String body = String.join("\n",
                "0\t1\timage/jpeg\t2048\t0.02",
                "1\t2\timage/png\t4096\t0.02",
                "2\t3\timage/jpeg\t1024\t0.02") + "\n";
        try (OutputStream out = new GZIPOutputStream(Files.newOutputStream(trace))) {
            out.write(body.getBytes(StandardCharsets.US_ASCII));
        }

        int[] classes = new int[3];
        WikimediaTraceReader.Result result = WikimediaTraceReader.read(
                trace, 0, (seq, ts, key, size, routeClass) -> classes[(int) seq] = routeClass);

        assertEquals(List.of("(none)", "image/jpeg", "image/png"), result.routeClasses());
        assertEquals(1, classes[0]);
        assertEquals(2, classes[1]);
        assertEquals(1, classes[2]);
    }

    @Test
    void skipsHeaderAndBadRowsAndHonoursLimit() throws IOException {
        Path trace = dir.resolve("messy.tsv");
        Files.writeString(trace, String.join("\n",
                "relative_unix\thashed_host_path_query\tresponse_size\ttime_firstbyte",
                "0\t1\t0\t0.01",
                "0\t1\t-\t0.01",
                "garbage",
                "1\t1\t10\t0.01",
                "2\t2\t10\t0.01",
                "3\t3\t10\t0.01") + "\n");

        TraceStats stats = new TraceStats();
        WikimediaTraceReader.Result result = WikimediaTraceReader.read(trace, 2, stats);

        assertEquals(2, result.accepted());
        assertEquals(4, result.skipped());
        assertEquals(2, stats.uniqueKeys());
    }

    @Test
    void survivesTableGrowth() {
        TraceStats stats = new TraceStats();
        int n = 200_000;
        for (int i = 0; i < n; i++) {
            stats.accept(i, i, i, 8, 0);
        }
        for (int i = 0; i < n; i += 2) {
            stats.accept(n + i, n + i, i, 8, 0);
        }
        assertEquals(n, stats.uniqueKeys());
        assertEquals(n / 2, stats.oneHitKeys());
        assertEquals(8L * n, stats.workingSetBytes());
    }
}
