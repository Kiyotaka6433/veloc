package io.velocache.proxy.model;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Threads;
import org.openjdk.jmh.annotations.Warmup;

/**
 * What one admission decision costs the request path: a single-row ONNX call on the
 * shipped model, inputs taken in turn from the model's own golden rows so the trees see
 * realistic, varied inputs. {@code SampleTime} gives the latency distribution the 2 ms
 * budget is judged against; the four-thread variant shows what happens when several
 * request threads score at once.
 */
@State(Scope.Benchmark)
@BenchmarkMode(Mode.SampleTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 3)
@Fork(value = 2, jvmArgsAppend = "--enable-native-access=ALL-UNNAMED")
public class ScoreBenchmark {

    @Param({"upload-scaled-hits", "exp-t30-d3"})
    public String version;

    private OnnxModel model;
    private float[][] rows;

    @Setup(Level.Trial)
    public void load() throws Exception {
        Path dir = Path.of("ml/models", version);
        model = OnnxModel.load(version, dir.resolve("admission.onnx"));
        rows = golden(Path.of("ml/models/upload-scaled-hits/golden.csv"));
    }

    @TearDown(Level.Trial)
    public void close() {
        model.close();
    }

    @State(Scope.Thread)
    public static class Cursor {
        int next;
    }

    @Benchmark
    @Threads(1)
    public float oneThread(Cursor cursor) throws Exception {
        return score(cursor);
    }

    @Benchmark
    @Threads(4)
    public float fourThreads(Cursor cursor) throws Exception {
        return score(cursor);
    }

    private float score(Cursor cursor) throws Exception {
        float[] row = rows[cursor.next];
        cursor.next = (cursor.next + 1) % rows.length;
        return model.score(row.clone());
    }

    private static float[][] golden(Path csv) throws IOException {
        List<String> lines = Files.readAllLines(csv);
        return lines.stream().skip(1).filter(l -> !l.isBlank()).map(l -> {
            String[] cells = l.split(",");
            float[] f = new float[cells.length - 1];
            for (int i = 0; i < f.length; i++) {
                f[i] = Float.parseFloat(cells[i]);
            }
            return f;
        }).toArray(float[][]::new);
    }
}
