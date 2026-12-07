package io.velocache.tools;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.LockSupport;

/**
 * The synthetic shop workload for the prefetching experiment.
 *
 * Real cache traces carry no sessions, so there is nothing to learn "what comes next"
 * from. This generator stands in: each session walks through user, order list, order,
 * tracking and catalogue pages with fixed probabilities, including sessions that stop
 * early and steps that go somewhere a predictor cannot guess (an older order, a random
 * catalogue item). A model trained on these journeys has learned this generator, so the
 * experiment shows that the mechanism works and what it costs, not how predictable real
 * users are.
 *
 * {@link #train} writes the journey model the proxy loads; {@link #run} plays sessions
 * against the proxy and reports latency per step.
 */
final class JourneyCommand {

    private JourneyCommand() {}

    private static final String[] ROUTES = {"user", "user_orders", "order", "tracking", "catalog"};
    private static final int USER = 0, USER_ORDERS = 1, ORDER = 2, TRACKING = 3, CATALOG = 4, END = 5, START = -1;

    // Must match origin-api's JourneyController.
    private static final int ORDERS_PER_USER = 5;
    private static final int CATALOG_SIZE = 500;
    private static final int USERS = 2_000_000;
    private static final int MAX_STEPS = 12;

    private record Step(int route, String path) {}

    /** One session's requests, in order. */
    private static List<Step> session(Random rng) {
        List<Step> steps = new ArrayList<>();
        long user = 1 + rng.nextInt(USERS);
        long order = user * 10 + ORDERS_PER_USER - 1;
        int previous2 = START, previous1 = START;
        while (steps.size() < MAX_STEPS) {
            double p = rng.nextDouble();
            int next;
            String path;
            switch (previous1) {
                case START -> next = p < 0.80 ? USER : CATALOG;
                case USER -> next = p < 0.85 ? USER_ORDERS : p < 0.90 ? CATALOG : END;
                case USER_ORDERS -> {
                    if (previous2 == USER) {
                        // First look at the list: usually the latest order, sometimes an older one.
                        next = p < 0.85 ? ORDER : END;
                        order = user * 10 + (p < 0.75 ? ORDERS_PER_USER - 1 : rng.nextInt(ORDERS_PER_USER - 1));
                    } else {
                        // Back at the list after an order: most people are done.
                        next = p < 0.40 ? ORDER : END;
                        order = user * 10 + rng.nextInt(ORDERS_PER_USER - 1);
                    }
                }
                case ORDER -> next = p < 0.80 ? TRACKING : p < 0.88 ? CATALOG : p < 0.92 ? USER_ORDERS : END;
                case TRACKING -> next = p < 0.25 ? USER_ORDERS : p < 0.50 ? CATALOG : END;
                default -> next = p < (previous2 == START ? 0.50 : 0.30) ? CATALOG : END;
            }
            if (next == END) {
                break;
            }
            path = switch (next) {
                case USER -> "/users/" + user;
                case USER_ORDERS -> "/users/" + user + "/orders";
                case ORDER -> "/orders/" + order;
                case TRACKING -> "/orders/" + order + "/tracking";
                default -> "/catalog/" + (previous1 == ORDER || previous1 == TRACKING
                        ? order * 31 % CATALOG_SIZE // the item in the order just viewed
                        : rng.nextInt(CATALOG_SIZE));
            };
            steps.add(new Step(next, path));
            previous2 = previous1;
            previous1 = next;
        }
        return steps;
    }

    private static String name(int route) {
        return route == START ? "start" : route == END ? "end" : ROUTES[route];
    }

    /** Counts what followed what over generated sessions and writes the model file. */
    static void train(int sessions, long seed, Path out) throws IOException {
        Random rng = new Random(seed);
        Map<String, Long> one = new TreeMap<>();
        Map<String, Long> two = new TreeMap<>();
        long requests = 0;
        for (int s = 0; s < sessions; s++) {
            List<Step> steps = session(rng);
            requests += steps.size();
            int previous2 = START, previous1 = START;
            for (int i = 0; i <= steps.size(); i++) {
                int next = i == steps.size() ? END : steps.get(i).route();
                one.merge(name(previous1) + " " + name(next), 1L, Long::sum);
                if (i > 0) {
                    two.merge(name(previous2) + " " + name(previous1) + " " + name(next), 1L, Long::sum);
                }
                previous2 = previous1;
                previous1 = next;
            }
        }
        StringBuilder text = new StringBuilder();
        text.append("# Journey model: ").append(sessions).append(" synthetic sessions, seed ").append(seed).append('\n');
        text.append("route user /users/{user}\n");
        text.append("route user_orders /users/{user}/orders\n");
        text.append("capture user_orders order \"latestOrderId\":(\\d+)\n");
        text.append("route order /orders/{order}\n");
        text.append("capture order sku \"sku\":(\\d+)\n");
        text.append("route tracking /orders/{order}/tracking\n");
        text.append("route catalog /catalog/{sku}\n");
        text.append("min-count 20\n");
        one.forEach((k, v) -> text.append("t1 ").append(k).append(' ').append(v).append('\n'));
        two.forEach((k, v) -> text.append("t2 ").append(k).append(' ').append(v).append('\n'));
        if (out.toAbsolutePath().getParent() != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
        }
        Files.writeString(out, text);
        System.out.printf(Locale.ROOT, "%,d sessions, %,d requests (%.2f per session); wrote %s%n",
                sessions, requests, (double) requests / sessions, out);
    }

    private record Sample(int route, long nanos, boolean hit, boolean error) {}

    /**
     * Starts sessions at a fixed rate; inside a session each request waits for the
     * previous answer and then a think time, as a person would.
     *
     * The first {@code warmupSessions} sessions run at a quarter of the rate and are not
     * measured: a just-started proxy is slow until its connections are open and its hot
     * code is compiled, and that is not what is being compared.
     */
    static void run(String baseUrl, String arm, int sessions, int warmupSessions, double sessionsPerSecond,
            long seed, int thinkMillis, Path out) throws IOException, InterruptedException {
        Random rng = new Random(seed);
        List<List<Step>> plans = new ArrayList<>();
        for (int s = 0; s < warmupSessions + sessions; s++) {
            plans.add(session(rng));
        }
        List<Sample> samples = java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.concurrent.atomic.AtomicReference<String> firstError = new java.util.concurrent.atomic.AtomicReference<>();
        long intervalNanos = (long) (1e9 / sessionsPerSecond);
        System.out.printf(Locale.ROOT, "%,d sessions (after %,d warm-up) to %s arm=%s at %.1f sessions/s, "
                + "think time about %d ms%n", sessions, warmupSessions, baseUrl, arm, sessionsPerSecond, thinkMillis);

        long start = System.nanoTime();
        // Declared in this order so the sessions finish (workers close first) before the client closes.
        try (HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(5)).build();
                ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int s = 0; s < warmupSessions + sessions; s++) {
                long due = s < warmupSessions
                        ? start + s * intervalNanos * 4
                        : start + warmupSessions * intervalNanos * 4 + (s - warmupSessions) * intervalNanos;
                boolean measured = s >= warmupSessions;
                long wait;
                while ((wait = due - System.nanoTime()) > 0) {
                    LockSupport.parkNanos(wait);
                }
                List<Step> plan = plans.get(s);
                String sessionId = "s" + seed + "-" + s;
                Random think = new Random(seed * 31 + s);
                workers.execute(() -> {
                    for (Step step : plan) {
                        long sent = System.nanoTime();
                        boolean hit = false, error = false;
                        try {
                            HttpResponse<byte[]> response = client.send(
                                    HttpRequest.newBuilder(URI.create(baseUrl + step.path()))
                                            .timeout(Duration.ofSeconds(30))
                                            .header("X-Velo-Arm", arm).header("X-Session-Id", sessionId).build(),
                                    HttpResponse.BodyHandlers.ofByteArray());
                            error = response.statusCode() != 200;
                            if (error) {
                                firstError.compareAndSet(null, step.path() + " -> status " + response.statusCode());
                            }
                            hit = response.headers().firstValue("X-Velo-Cache").orElse("").equals("HIT");
                        } catch (IOException e) {
                            error = true;
                            firstError.compareAndSet(null, step.path() + " -> " + e);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            return;
                        }
                        if (measured) {
                            samples.add(new Sample(step.route(), System.nanoTime() - sent, hit, error));
                        }
                        LockSupport.parkNanos((long) (thinkMillis * (0.5 + think.nextDouble())) * 1_000_000L);
                    }
                });
            }
        } // closing the executor waits for every session to finish
        double seconds = (System.nanoTime() - start) / 1e9;

        StringBuilder json = new StringBuilder();
        json.append(String.format(Locale.ROOT, "{%n  \"arm\": \"%s\",%n  \"sessions\": %d,%n  \"requests\": %d,%n"
                + "  \"seconds\": %.1f,%n  \"errors\": %d,%n  \"steps\": {%n", arm, sessions, samples.size(), seconds,
                samples.stream().filter(Sample::error).count()));
        for (int route = -1; route < ROUTES.length; route++) {
            int r = route;
            long[] latency = samples.stream().filter(x -> r < 0 || x.route() == r).mapToLong(Sample::nanos).sorted()
                    .toArray();
            long hits = samples.stream().filter(x -> (r < 0 || x.route() == r) && x.hit()).count();
            json.append(String.format(Locale.ROOT,
                    "    \"%s\": {\"requests\": %d, \"hit_ratio\": %.4f, \"p50_ms\": %.2f, \"p95_ms\": %.2f, "
                            + "\"p99_ms\": %.2f}%s%n",
                    r < 0 ? "all" : ROUTES[r], latency.length, latency.length == 0 ? 0 : (double) hits / latency.length,
                    ms(latency, 0.50), ms(latency, 0.95), ms(latency, 0.99), r == ROUTES.length - 1 ? "" : ","));
        }
        json.append("  }\n}\n");
        System.out.print(json);
        if (firstError.get() != null) {
            System.out.println("first error: " + firstError.get());
        }
        if (out != null) {
            Files.createDirectories(out.toAbsolutePath().getParent());
            Files.writeString(out, json);
        }
    }

    private static double ms(long[] sorted, double quantile) {
        if (sorted.length == 0) {
            return 0;
        }
        return sorted[(int) Math.min(sorted.length - 1, (long) (sorted.length * quantile))] / 1e6;
    }
}
