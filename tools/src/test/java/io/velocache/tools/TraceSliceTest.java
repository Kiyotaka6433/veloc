package io.velocache.tools;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TraceSliceTest {

    /** Ten upload-format rows: sizes 1000, 2000, ... 10000; key 104 appears twice in a row. */
    private static Path trace(Path dir) throws IOException {
        StringBuilder rows = new StringBuilder();
        long[] keys = {100, 101, 102, 103, 104, 104, 106, 107, 108, 109};
        for (int i = 0; i < keys.length; i++) {
            rows.append(i).append('\t').append(keys[i]).append('\t').append(i % 2 == 0 ? "png" : "jpeg").append('\t')
                    .append(1000 * (i + 1)).append('\t').append("0.01").append('\n');
        }
        Path file = dir.resolve("trace.tsv");
        Files.writeString(file, rows);
        return file;
    }

    @Test
    void skipAndLimitSelectConsecutiveRequestsNumberedFromZero(@TempDir Path dir) throws IOException {
        TraceSlice.Loaded slice = TraceSlice.load(trace(dir), 3, 4, 1.0, Integer.MAX_VALUE);
        assertEquals(4, slice.trace().length());
        assertEquals(103, slice.trace().key(0));
        assertEquals(106, slice.trace().key(3));
        assertEquals(4000, slice.trace().size(0));
        // Keys 103, 104, 106: the repeated key counts once.
        assertEquals(3, slice.stats().uniqueKeys());
    }

    @Test
    void limitZeroKeepsEverythingAfterTheSkip(@TempDir Path dir) throws IOException {
        TraceSlice.Loaded slice = TraceSlice.load(trace(dir), 8, 0, 1.0, Integer.MAX_VALUE);
        assertEquals(2, slice.trace().length());
        assertEquals(108, slice.trace().key(0));
    }

    @Test
    void sizesAreScaledThenCappedAndNeverBelowOneByte(@TempDir Path dir) throws IOException {
        TraceSlice.Loaded slice = TraceSlice.load(trace(dir), 0, 0, 0.5, 3000);
        assertEquals(500, slice.trace().size(0));
        assertEquals(2500, slice.trace().size(4));
        assertEquals(3000, slice.trace().size(9));

        TraceSlice.Loaded tiny = TraceSlice.load(trace(dir), 0, 1, 0.0001, 3000);
        assertEquals(1, tiny.trace().size(0));
    }

    @Test
    void contentTypesAreNumberedInTheGivenOrderNotInOrderOfAppearance(@TempDir Path dir) throws IOException {
        // The file starts with png then jpeg, so unaided png is 1 and jpeg is 2.
        TraceSlice.Loaded plain = TraceSlice.load(trace(dir), 0, 0, 1.0, Integer.MAX_VALUE);
        assertEquals(1, plain.trace().routeClass(0));
        assertEquals(2, plain.trace().routeClass(1));

        TraceSlice.Loaded fixed = TraceSlice.load(trace(dir), 0, 0, 1.0, Integer.MAX_VALUE,
                java.util.List.of("gif", "jpeg", "png"));
        assertEquals(3, fixed.trace().routeClass(0));
        assertEquals(2, fixed.trace().routeClass(1));
        assertEquals(java.util.List.of("(none)", "gif", "jpeg", "png"), fixed.routeClasses());
    }

    @Test
    void workingSetAndMeanUseTheScaledSizes(@TempDir Path dir) throws IOException {
        TraceSlice.Loaded slice = TraceSlice.load(trace(dir), 0, 2, 0.5, Integer.MAX_VALUE);
        assertEquals(1500, slice.workingSetBytes());
        assertEquals(750, slice.meanObjectBytes());
    }
}
