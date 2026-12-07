package io.velocache.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.velocache.proxy.Fakes.MemoryStore;
import io.velocache.proxy.ProxyConfiguration.CacheStoreFactory;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The whole proxy over real HTTP: a real web server, the real origin client, and a tiny
 * HTTP origin started for the test. Only Redis is replaced, by an in-memory store.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "velocache.admin-token=test-token",
    "velocache.default-arm=lru",
})
class ProxyHttpTest {

    private static final AtomicInteger ORIGIN_GETS = new AtomicInteger();
    private static final AtomicInteger ORIGIN_VERSION = new AtomicInteger();
    private static final HttpServer ORIGIN = startOrigin();

    private static HttpServer startOrigin() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                byte[] body;
                if (exchange.getRequestMethod().equals("GET")) {
                    ORIGIN_GETS.incrementAndGet();
                    body = (exchange.getRequestURI() + " v" + ORIGIN_VERSION.get()).getBytes();
                    exchange.getResponseHeaders().add("Content-Type", "image/png");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                } else {
                    exchange.getRequestBody().readAllBytes();
                    ORIGIN_VERSION.incrementAndGet();
                    exchange.sendResponseHeaders(204, -1);
                }
                exchange.close();
            });
            server.start();
            return server;
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @AfterAll
    static void stopOrigin() {
        ORIGIN.stop(0);
    }

    @DynamicPropertySource
    static void originAddress(DynamicPropertyRegistry registry) {
        registry.add("velocache.origin-base-url", () -> "http://127.0.0.1:" + ORIGIN.getAddress().getPort());
        registry.add("velocache.model-dir", () -> {
            try {
                return java.nio.file.Path.of(ProxyHttpTest.class.getResource("/models/hits/golden.csv").toURI())
                        .getParent().getParent().toString();
            } catch (java.net.URISyntaxException e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @TestConfiguration
    static class InMemoryStores {
        @Bean
        @Primary
        CacheStoreFactory inMemoryStores() {
            return (name, arm) -> new MemoryStore();
        }
    }

    @Value("${local.server.port}")
    private int port;

    private final HttpClient client = HttpClient.newHttpClient();

    private HttpResponse<String> send(String method, String path, String body, String... headers) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body));
        for (int i = 0; i < headers.length; i += 2) {
            request.header(headers[i], headers[i + 1]);
        }
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void missThenHitThenInvalidatedByAWrite() throws Exception {
        int before = ORIGIN_GETS.get();
        HttpResponse<String> first = send("GET", "/obj/http-1?size=5&type=png", null);
        HttpResponse<String> second = send("GET", "/obj/http-1?type=png&size=5", null);

        assertEquals(200, first.statusCode());
        assertEquals("MISS", first.headers().firstValue("X-Velo-Cache").orElse(null));
        assertEquals("HIT", second.headers().firstValue("X-Velo-Cache").orElse(null));
        assertEquals("lru", second.headers().firstValue("X-Velo-Arm").orElse(null));
        assertEquals("image/png", second.headers().firstValue("Content-Type").orElse(null));
        assertEquals(first.body(), second.body());
        assertEquals(before + 1, ORIGIN_GETS.get());

        assertEquals(204, send("PUT", "/obj/http-1?size=5&type=png", "new").statusCode());
        HttpResponse<String> third = send("GET", "/obj/http-1?size=5&type=png", null);
        assertEquals("MISS", third.headers().firstValue("X-Velo-Cache").orElse(null));
        assertTrue(!third.body().equals(first.body()), "content from after the write");
    }

    @Test
    void theArmHeaderSelectsTheArm() throws Exception {
        HttpResponse<String> velo = send("GET", "/obj/http-2", null, "X-Velo-Arm", "velo");
        assertEquals("velo", velo.headers().firstValue("X-Velo-Arm").orElse(null));
        assertEquals(400, send("GET", "/obj/http-2", null, "X-Velo-Arm", "nope").statusCode());
    }

    @Test
    void purgeNeedsTheAdminToken() throws Exception {
        send("GET", "/obj/http-3", null);
        String body = "{\"prefix\":\"/obj/http-3\"}";
        assertEquals(403, send("POST", "/admin/purge", body, "Content-Type", "application/json").statusCode());
        assertEquals(403, send("POST", "/admin/purge", body, "Content-Type", "application/json",
                "X-Admin-Token", "wrong").statusCode());

        HttpResponse<String> ok = send("POST", "/admin/purge", body, "Content-Type", "application/json",
                "X-Admin-Token", "test-token");
        assertEquals(200, ok.statusCode());
        assertTrue(ok.body().contains("\"removed\":1"), ok.body());
        assertEquals("MISS", send("GET", "/obj/http-3", null).headers().firstValue("X-Velo-Cache").orElse(null));

        assertEquals(400, send("POST", "/admin/purge", "{}", "Content-Type", "application/json",
                "X-Admin-Token", "test-token").statusCode());
    }

    @Test
    void aModelCanBeLoadedOverHttpWithTheAdminToken() throws Exception {
        String json = "Content-Type";
        assertEquals(403, send("POST", "/admin/models/reload", "{\"version\":\"hits\"}",
                json, "application/json").statusCode());
        assertEquals(422, send("POST", "/admin/models/reload", "{\"version\":\"../hits\"}",
                json, "application/json", "X-Admin-Token", "test-token").statusCode());

        HttpResponse<String> ok = send("POST", "/admin/models/reload", "{\"version\":\"hits\"}",
                json, "application/json", "X-Admin-Token", "test-token");
        assertEquals(200, ok.statusCode(), ok.body());
        assertTrue(send("GET", "/admin/stats", null).body().contains("\"version\":\"hits\""));
    }

    @Test
    void theDashboardIsServedByTheProxyItself() throws Exception {
        int before = ORIGIN_GETS.get();
        HttpResponse<String> page = send("GET", "/admin/dashboard", null);
        assertEquals(200, page.statusCode());
        assertTrue(page.headers().firstValue("Content-Type").orElse("").startsWith("text/html"));
        assertTrue(page.body().contains("VeloCache live"));
        assertEquals(before, ORIGIN_GETS.get());
    }

    @Test
    void adminAndHealthPathsAreNotProxied() throws Exception {
        int before = ORIGIN_GETS.get();
        HttpResponse<String> stats = send("GET", "/admin/stats", null);
        assertEquals(200, stats.statusCode());
        assertTrue(stats.body().contains("\"lru\"") && stats.body().contains("\"velo\""), stats.body());
        assertEquals(200, send("GET", "/actuator/health", null).statusCode());
        assertEquals(before, ORIGIN_GETS.get());
    }
}
