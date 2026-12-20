package io.velocache.tools;

import io.velocache.core.admission.HistorySizing;
import io.velocache.core.trace.TraceStats;
import io.velocache.core.trace.WikimediaTraceReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/** Command-line entry point for the offline tools. */
public final class Main {

    private Main() {}

    public static void main(String[] args) throws IOException {
        RedisFlags.read(args);
        if (args.length >= 2 && args[0].equals("stats")) {
            stats(Path.of(args[1]), Long.parseLong(option(args, "--limit", "0")));
            return;
        }
        if (args.length >= 2 && args[0].equals("simulate")) {
            String[] parts = option(args, "--sizes", "0.01,0.05,0.10").split(",");
            double[] fractions = new double[parts.length];
            for (int i = 0; i < parts.length; i++) {
                fractions[i] = Double.parseDouble(parts[i]);
            }
            String csv = option(args, "--csv", null);
            SimulateCommand.run(Path.of(args[1]), Long.parseLong(option(args, "--limit", "0")), fractions,
                    Double.parseDouble(option(args, "--warmup", "0.2")), ghostFactor(args),
                    csv == null ? null : Path.of(csv));
            return;
        }
        if (args.length >= 2 && args[0].equals("featurize")) {
            String out = option(args, "--out", null);
            if (out == null) {
                System.err.println("featurize needs --out <file.csv.gz>");
                System.exit(2);
            }
            FeaturizeCommand.run(slice(args, Integer.MAX_VALUE), Double.parseDouble(option(args, "--cache", "0.01")),
                    Long.parseLong(option(args, "--cache-bytes", "0")), ghostFactor(args), Path.of(out));
            return;
        }
        if (args.length >= 2 && args[0].equals("evaluate")) {
            String scores = option(args, "--scores", null);
            if (scores == null) {
                System.err.println("evaluate needs --scores <scores.f32[,more.f32]>");
                System.exit(2);
            }
            float[] thresholds = floats(option(args, "--thresholds", "0.05,0.1,0.15,0.2,0.25,0.3,0.4,0.5,0.7"));
            float[] alphaValues = floats(option(args, "--alphas", "0"));
            double[] alphas = new double[alphaValues.length];
            for (int i = 0; i < alphas.length; i++) {
                alphas[i] = alphaValues[i];
            }
            java.util.List<Path> scoreFiles = new java.util.ArrayList<>();
            for (String part : scores.split(",")) {
                scoreFiles.add(Path.of(part));
            }
            EvaluateCommand.run(slice(args, Integer.MAX_VALUE), scoreFiles,
                    Double.parseDouble(option(args, "--cache", "0.01")),
                    Long.parseLong(option(args, "--cache-bytes", "0")), ghostFactor(args), thresholds, alphas);
            return;
        }
        if (args.length >= 2 && (args[0].equals("replay-plan") || args[0].equals("replay"))) {
            TraceSlice.Loaded loaded = slice(args, 8388608);
            double warmup = Double.parseDouble(option(args, "--warmup", "0.2"));
            if (args[0].equals("replay-plan")) {
                String scores = option(args, "--scores", null);
                ReplayCommand.plan(loaded, Double.parseDouble(option(args, "--cache", "0.01")),
                        Long.parseLong(option(args, "--cache-bytes", "0")), warmup, Float.parseFloat(option(args, "--threshold", "3")),
                        Double.parseDouble(option(args, "--alpha", "0.5")),
                        scores == null ? null : Path.of(scores),
                        Float.parseFloat(option(args, "--learned-threshold", "0.3")),
                        Double.parseDouble(option(args, "--learned-alpha", "0")),
                        java.util.Arrays.asList(args).contains("--fill-freely"),
                        java.util.Arrays.asList(args).contains("--adaptive"));
                return;
            }
            String out = option(args, "--out", null);
            try {
                ReplayCommand.run(loaded, option(args, "--url", "http://127.0.0.1:8080"),
                        option(args, "--arm", "velo"), Integer.parseInt(option(args, "--rate", "1000")), warmup,
                        Integer.parseInt(option(args, "--max-in-flight", "1000")), out == null ? null : Path.of(out));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        if (args.length >= 1 && args[0].equals("journey-train")) {
            String out = journeyOption(args, "--out", "deploy/journeys.txt");
            JourneyCommand.train(Integer.parseInt(journeyOption(args, "--sessions", "50000")),
                    Long.parseLong(journeyOption(args, "--seed", "1")), Path.of(out));
            return;
        }
        if (args.length >= 2 && args[0].equals("demo")) {
            try {
                DemoCommand.run(args[1], option(args, "--url", "http://127.0.0.1:8080"),
                        option(args, "--arms", "lru,lfu,velo").split(","),
                        Integer.parseInt(option(args, "--rate", "100")),
                        Integer.parseInt(option(args, "--seconds", "180")),
                        Long.parseLong(option(args, "--seed", "7")));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        if (args.length >= 1 && args[0].equals("journey")) {
            String out = journeyOption(args, "--out", null);
            try {
                JourneyCommand.run(journeyOption(args, "--url", "http://127.0.0.1:8080"),
                        journeyOption(args, "--arm", "velo"), Integer.parseInt(journeyOption(args, "--sessions", "5000")),
                        Integer.parseInt(journeyOption(args, "--warmup-sessions", "400")),
                        Double.parseDouble(journeyOption(args, "--rate", "40")),
                        Long.parseLong(journeyOption(args, "--seed", "2")),
                        Integer.parseInt(journeyOption(args, "--think-ms", "300")), out == null ? null : Path.of(out));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return;
        }
        System.err.println("""
                usage:
                  tools stats     <trace.gz> [--limit N]
                  tools simulate  <trace.gz> [--limit N] [--sizes 0.01,0.05,0.10] [--warmup 0.2]
                                             [--ghost-factor 4] [--csv out.csv]
                  tools featurize <trace.gz> --out <file.csv.gz> [--limit N] [--cache 0.01 | --cache-bytes B]
                                             [--ghost-factor 4]
                  tools evaluate  <trace.gz> --scores <a.f32[,b.f32]> [--limit N] [--cache 0.01 | --cache-bytes B]
                                             [--ghost-factor 4] [--thresholds 0.1,0.2,0.3] [--alphas 0,0.5,1]
                  tools replay-plan <trace.gz> [--limit N] [--cache 0.01 | --cache-bytes B] [--warmup 0.2] [--threshold 3] [--alpha 0.5]
                                             [--scores s.f32 --learned-threshold 0.3 --learned-alpha 0]
                                             [--fill-freely]  (also: admit every miss until the cache is first full)
                                             [--adaptive]     (also: each rule, used only while it beats storing everything)
                  tools replay    <trace.gz> [--limit N] [--url http://127.0.0.1:8080] [--arm velo] [--rate 1000]
                                             [--warmup 0.2] [--out result.json]
                  tools journey-train [--sessions 50000] [--seed 1] [--out deploy/journeys.txt]
                  tools journey   [--url http://127.0.0.1:8080] [--arm velo] [--sessions 5000] [--warmup-sessions 400] [--rate 40]
                                             [--seed 2] [--think-ms 300] [--out result.json]
                  tools demo      <scan|flash> [--url http://127.0.0.1:8080] [--arms lru,lfu,velo] [--rate 100]
                                             [--seconds 180] [--seed 7]    (load for /admin/dashboard)
                featurize, evaluate, replay-plan and replay also take
                  --skip N            drop the first N requests of the file (--limit counts what follows)
                  --size-scale F      multiply every object size by F
                  --max-object BYTES  cut scaled sizes to this (replay and replay-plan default to 8388608)
                  --route-classes a,b number content types in this order (default: the upload trace's nine
                                      image types), so that two trace files agree
                evaluate and replay-plan also take
                  --redis-memory      charge each object what it costs in Redis memory (per-key
                                      bookkeeping, allocator rounding) against the cache size
                  --redis-cost        size-weighted rules weigh objects by that cost, not body size""");
        System.exit(2);
    }

    private static TraceSlice.Loaded slice(String[] args, int defaultMaxObject) throws IOException {
        return TraceSlice.load(Path.of(args[1]), Long.parseLong(option(args, "--skip", "0")),
                Long.parseLong(option(args, "--limit", "0")), Double.parseDouble(option(args, "--size-scale", "1")),
                Integer.parseInt(option(args, "--max-object", String.valueOf(defaultMaxObject))),
                routeClasses(args));
    }

    private static float[] floats(String list) {
        String[] parts = list.split(",");
        float[] values = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            values[i] = Float.parseFloat(parts[i]);
        }
        return values;
    }

    private static java.util.List<String> routeClasses(String[] args) {
        String list = option(args, "--route-classes", String.join(",", WikimediaTraceReader.UPLOAD_CONTENT_TYPES));
        return list.isEmpty() ? java.util.List.of() : java.util.List.of(list.split(","));
    }

    private static int ghostFactor(String[] args) {
        return Integer.parseInt(option(args, "--ghost-factor", String.valueOf(HistorySizing.DEFAULT_GHOST_FACTOR)));
    }

    /** Like {@link #option}, for commands that take no trace file. */
    private static String journeyOption(String[] args, String name, String fallback) {
        for (int i = 1; i < args.length - 1; i++) {
            if (args[i].equals(name)) {
                return args[i + 1];
            }
        }
        return fallback;
    }

    private static String option(String[] args, String name, String fallback) {
        for (int i = 2; i < args.length - 1; i++) {
            if (args[i].equals(name)) {
                return args[i + 1];
            }
        }
        return fallback;
    }

    private static void stats(Path file, long limit) throws IOException {
        if (!Files.isRegularFile(file)) {
            System.err.println("not a file: " + file);
            System.exit(2);
        }
        TraceStats s = new TraceStats();
        long start = System.nanoTime();
        WikimediaTraceReader.Result r = WikimediaTraceReader.read(file, limit, s);
        double seconds = (System.nanoTime() - start) / 1e9;

        long unique = s.uniqueKeys();
        long oneHit = s.oneHitKeys();
        System.out.printf(Locale.ROOT, "trace                 %s%n", file.getFileName());
        System.out.printf(Locale.ROOT, "requests              %,d  (%,d rows skipped)%n", r.accepted(), r.skipped());
        System.out.printf(Locale.ROOT, "trace duration        %,d s%n", s.durationSeconds());
        System.out.printf(Locale.ROOT, "unique objects        %,d%n", unique);
        System.out.printf(Locale.ROOT, "one-hit wonders       %,d  (%.1f%% of objects, %.1f%% of requests)%n",
                oneHit, pct(oneHit, unique), pct(oneHit, s.requests()));
        System.out.printf(Locale.ROOT, "max object hit ratio  %.1f%%  (infinite cache)%n", 100 * s.maxObjectHitRatio());
        System.out.printf(Locale.ROOT, "working set           %s%n", bytes(s.workingSetBytes()));
        System.out.printf(Locale.ROOT, "bytes requested       %s%n", bytes(s.requestBytes()));
        System.out.printf(Locale.ROOT, "mean object size      %s%n", bytes(unique == 0 ? 0 : s.workingSetBytes() / unique));
        System.out.printf(Locale.ROOT, "cache at 1/5/10%% WSS  %s / %s / %s%n",
                bytes(s.workingSetBytes() / 100), bytes(s.workingSetBytes() / 20), bytes(s.workingSetBytes() / 10));
        if (r.routeClasses().size() > 1) {
            System.out.printf(Locale.ROOT, "route classes         %s%n", r.routeClasses().subList(1, r.routeClasses().size()));
        }

        System.out.println("object size distribution");
        long[] h = s.sizeHistogram();
        for (int i = 0; i < h.length; i++) {
            if (h[i] > 0) {
                System.out.printf(Locale.ROOT, "  %9s - %-9s %,12d  (%.1f%%)%n",
                        bytes(1L << i), bytes((1L << (i + 1)) - 1), h[i], pct(h[i], unique));
            }
        }
        System.out.printf(Locale.ROOT, "read in %.1f s%n", seconds);
    }

    private static double pct(long part, long whole) {
        return whole == 0 ? 0 : 100.0 * part / whole;
    }

    private static String bytes(long n) {
        if (n < 1024) {
            return n + " B";
        }
        String[] units = {"KB", "MB", "GB", "TB"};
        double v = n;
        int u = -1;
        do {
            v /= 1024;
            u++;
        } while (v >= 1024 && u < units.length - 1);
        return String.format(Locale.ROOT, "%.1f %s", v, units[u]);
    }
}
