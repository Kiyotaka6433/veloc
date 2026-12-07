package io.velocache.proxy.prefetch;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What the prefetcher knows: the routes it understands, and how often each route has
 * followed each other route (or pair of routes) in recorded sessions.
 *
 * The file is line-based; {@code tools journey-train} writes it:
 * <pre>
 * route user_orders /users/{user}/orders
 * capture user_orders order "latestOrderId":(\d+)
 * min-count 20
 * t1 user user_orders 850            after "user", "user_orders" came next 850 times
 * t2 user user_orders order 720      after "user" then "user_orders", "order" came next 720 times
 * </pre>
 * {@code start} stands for "nothing before" and {@code end} for "the session stopped".
 * A {@code capture} reads an id out of a response body, for routes whose next URL needs
 * an id that is not in the current one.
 *
 * Prediction uses the two-step context when it has been seen at least {@code min-count}
 * times and falls back to the one-step context otherwise. Immutable after loading.
 */
public final class JourneyModel {

    public static final int START = -1;

    /** A predicted next route and how likely it is. */
    public record Prediction(int route, double probability) {}

    /** A path recognised as a route, with the ids found in it. */
    public record Match(int route, Map<String, String> variables) {}

    private record Route(String name, String[] segments, Map<String, Pattern> captures) {}

    private final List<Route> routes = new ArrayList<>();
    private final Map<String, Integer> routeIndex = new HashMap<>();
    private final Map<Long, long[]> counts = new HashMap<>(); // context -> count per next route, last slot = end
    private int minCount = 20;

    public static JourneyModel load(Path file) throws IOException {
        return parse(Files.readAllLines(file));
    }

    public static JourneyModel parse(List<String> lines) {
        JourneyModel model = new JourneyModel();
        List<String[]> transitions = new ArrayList<>();
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] f = line.split("\\s+", line.startsWith("capture") ? 4 : -1);
            switch (f[0]) {
                case "route" -> {
                    model.routeIndex.put(f[1], model.routes.size());
                    model.routes.add(new Route(f[1], f[2].substring(1).split("/"), new LinkedHashMap<>()));
                }
                case "capture" -> model.routes.get(model.index(f[1])).captures().put(f[2], Pattern.compile(f[3]));
                case "min-count" -> model.minCount = Integer.parseInt(f[1]);
                case "t1", "t2" -> transitions.add(f);
                default -> throw new IllegalArgumentException("journey model: unknown line '" + line + "'");
            }
        }
        for (String[] f : transitions) {
            boolean two = f[0].equals("t2");
            long context = context(two ? model.index(f[1]) : Integer.MIN_VALUE, model.index(f[two ? 2 : 1]));
            int next = f[two ? 3 : 2].equals("end") ? model.routes.size() : model.index(f[two ? 3 : 2]);
            model.counts.computeIfAbsent(context, c -> new long[model.routes.size() + 1])[next] +=
                    Long.parseLong(f[two ? 4 : 3]);
        }
        return model;
    }

    private int index(String name) {
        if (name.equals("start")) {
            return START;
        }
        Integer i = routeIndex.get(name);
        if (i == null) {
            throw new IllegalArgumentException("journey model: unknown route '" + name + "'");
        }
        return i;
    }

    /** {@code previous2 == Integer.MIN_VALUE} marks a one-step context. */
    private static long context(int previous2, int previous1) {
        return ((long) previous2 << 32) | (previous1 & 0xffffffffL);
    }

    public int routeCount() {
        return routes.size();
    }

    public String routeName(int route) {
        return routes.get(route).name();
    }

    /** The route a path belongs to, or null if it is none of them. */
    public Match match(String path) {
        if (path == null || path.isEmpty() || path.charAt(0) != '/') {
            return null;
        }
        String[] parts = path.substring(1).split("/", -1);
        next:
        for (int r = 0; r < routes.size(); r++) {
            String[] segments = routes.get(r).segments();
            if (segments.length != parts.length) {
                continue;
            }
            Map<String, String> variables = new HashMap<>();
            for (int i = 0; i < segments.length; i++) {
                if (segments[i].startsWith("{")) {
                    if (parts[i].isEmpty()) {
                        continue next;
                    }
                    variables.put(segments[i].substring(1, segments[i].length() - 1), parts[i]);
                } else if (!segments[i].equals(parts[i])) {
                    continue next;
                }
            }
            return new Match(r, variables);
        }
        return null;
    }

    public boolean hasCaptures(int route) {
        return !routes.get(route).captures().isEmpty();
    }

    /** Adds the ids this route's capture rules find in a response body. */
    public void capture(int route, String body, Map<String, String> into) {
        routes.get(route).captures().forEach((variable, pattern) -> {
            Matcher m = pattern.matcher(body);
            if (m.find()) {
                into.put(variable, m.group(1));
            }
        });
    }

    /**
     * The most likely next route after {@code previous2} then {@code previous1}
     * ({@link #START} where there was nothing), or null if this context was never seen.
     * The probability counts sessions that ended there, so it is the chance the request
     * actually arrives.
     */
    public Prediction predict(int previous2, int previous1) {
        long[] row = counts.get(context(previous2, previous1));
        if (row == null || total(row) < minCount) {
            row = counts.get(context(Integer.MIN_VALUE, previous1));
        }
        if (row == null) {
            return null;
        }
        int best = 0;
        for (int i = 1; i < routes.size(); i++) {
            if (row[i] > row[best]) {
                best = i;
            }
        }
        long total = total(row);
        return total == 0 || row[best] == 0 ? null : new Prediction(best, (double) row[best] / total);
    }

    private static long total(long[] row) {
        long sum = 0;
        for (long c : row) {
            sum += c;
        }
        return sum;
    }

    /** The concrete path of a route, or null if an id it needs is not known. */
    public String bind(int route, Map<String, String> variables) {
        StringBuilder path = new StringBuilder();
        for (String segment : routes.get(route).segments()) {
            path.append('/');
            if (segment.startsWith("{")) {
                String value = variables.get(segment.substring(1, segment.length() - 1));
                if (value == null) {
                    return null;
                }
                path.append(value);
            } else {
                path.append(segment);
            }
        }
        return path.toString();
    }
}
