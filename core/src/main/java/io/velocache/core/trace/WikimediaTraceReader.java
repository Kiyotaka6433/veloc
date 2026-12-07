package io.velocache.core.trace;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Reads the Wikimedia 2019 caching dataset (tab-separated, optionally gzipped).
 *
 * <pre>
 * text:   relative_unix  hashed_host_path_query  response_size  time_firstbyte
 * upload: relative_unix  hashed_path_query  image_type  response_size  time_firstbyte
 * </pre>
 *
 * The two layouts are told apart by column count. Rows that do not parse (a header, a
 * missing size, a zero-byte response) are skipped and counted.
 */
public final class WikimediaTraceReader {

    /** What a read produced besides the rows handed to the sink. */
    public record Result(long accepted, long skipped, List<String> routeClasses) {}

    /**
     * The image types of the upload trace, in the order every tool and the proxy number
     * them (1, 2, 3, ...). Fixed here so that any two files agree.
     */
    public static final List<String> UPLOAD_CONTENT_TYPES =
            List.of("png", "jpeg", "gif", "x-icon", "svg+xml", "tiff", "vnd.djvu", "webp", "x-xcf");

    private WikimediaTraceReader() {}

    /**
     * @param limit stop after this many accepted rows; 0 or less means no limit
     */
    public static Result read(Path file, long limit, RequestSink sink) throws IOException {
        return read(file, limit, List.of(), sink);
    }

    /**
     * @param limit        stop after this many accepted rows; 0 or less means no limit
     * @param knownClasses content types that get the numbers 1, 2, 3, ... in this order,
     *                     whether or not the file contains them. Types not listed are
     *                     numbered after these in order of first appearance. Without this,
     *                     two files number the same type differently, and a model trained
     *                     on one would misread the other.
     */
    public static Result read(Path file, long limit, List<String> knownClasses, RequestSink sink)
            throws IOException {
        Map<String, Integer> routeIds = new HashMap<>();
        List<String> routeNames = new ArrayList<>();
        routeNames.add("(none)");
        for (String known : knownClasses) {
            if (routeIds.putIfAbsent(known, routeNames.size()) == null) {
                routeNames.add(known);
            }
        }

        long accepted = 0;
        long skipped = 0;
        try (BufferedReader in = open(file)) {
            String line;
            while ((line = in.readLine()) != null) {
                if (limit > 0 && accepted >= limit) {
                    break;
                }
                String[] f = line.split("\t", -1);
                if (f.length != 4 && f.length != 5) {
                    skipped++;
                    continue;
                }
                boolean upload = f.length == 5;
                long ts;
                long key;
                int size;
                try {
                    ts = Long.parseLong(f[0]);
                    key = Long.parseLong(f[1]);
                    size = Integer.parseInt(f[upload ? 3 : 2]);
                } catch (NumberFormatException e) {
                    skipped++;
                    continue;
                }
                if (size <= 0) {
                    skipped++;
                    continue;
                }
                int routeClass = 0;
                if (upload) {
                    Integer id = routeIds.get(f[2]);
                    if (id == null) {
                        id = routeNames.size();
                        routeIds.put(f[2], id);
                        routeNames.add(f[2]);
                    }
                    routeClass = id;
                }
                sink.accept(accepted, ts, key, size, routeClass);
                accepted++;
            }
        }
        return new Result(accepted, skipped, List.copyOf(routeNames));
    }

    private static BufferedReader open(Path file) throws IOException {
        InputStream raw = Files.newInputStream(file);
        try {
            InputStream in = file.getFileName().toString().endsWith(".gz")
                    ? new GZIPInputStream(raw, 1 << 16)
                    : raw;
            return new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII), 1 << 16);
        } catch (IOException e) {
            raw.close();
            throw e;
        }
    }
}
