package io.velocache.origin;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * A small shop API for the prefetching experiment: a user, their orders, one order, its
 * tracking, and a catalogue item. Everything is derived from the ids, so no database is
 * needed and any id is valid. Each response names the ids a client is likely to ask for
 * next ({@code latestOrderId}, {@code sku}); the proxy reads them to know what to warm.
 *
 * Every request waits {@code origin.latency-ms} first, like the object endpoint.
 */
@RestController
public class JourneyController {

    /** Orders per user; the last one is the latest. Shared knowledge with the journey generator. */
    static final int ORDERS_PER_USER = 5;
    static final int CATALOG_SIZE = 500;

    private final long latencyMillis;
    private final AtomicLong reads = new AtomicLong();

    public JourneyController(@Value("${origin.latency-ms:20}") long latencyMillis) {
        this.latencyMillis = latencyMillis;
    }

    private String respond(String json) throws InterruptedException {
        reads.incrementAndGet();
        Thread.sleep(latencyMillis);
        return json;
    }

    @GetMapping(value = "/users/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public String user(@PathVariable long id) throws InterruptedException {
        return respond("{\"id\":" + id + ",\"name\":\"user-" + id + "\"}");
    }

    @GetMapping(value = "/users/{id}/orders", produces = MediaType.APPLICATION_JSON_VALUE)
    public String orders(@PathVariable long id) throws InterruptedException {
        StringBuilder json = new StringBuilder("{\"userId\":").append(id)
                .append(",\"latestOrderId\":").append(id * 10 + ORDERS_PER_USER - 1).append(",\"orders\":[");
        for (int i = ORDERS_PER_USER - 1; i >= 0; i--) {
            json.append(id * 10 + i).append(i == 0 ? "" : ",");
        }
        return respond(json.append("]}").toString());
    }

    @GetMapping(value = "/orders/{id}", produces = MediaType.APPLICATION_JSON_VALUE)
    public String order(@PathVariable long id) throws InterruptedException {
        return respond("{\"id\":" + id + ",\"sku\":" + skuOf(id) + ",\"status\":\"shipped\"}");
    }

    @GetMapping(value = "/orders/{id}/tracking", produces = MediaType.APPLICATION_JSON_VALUE)
    public String tracking(@PathVariable long id) throws InterruptedException {
        return respond("{\"orderId\":" + id + ",\"carrier\":\"post\",\"stage\":" + id % 4 + "}");
    }

    @GetMapping(value = "/catalog/{sku}", produces = MediaType.APPLICATION_JSON_VALUE)
    public String catalog(@PathVariable long sku) throws InterruptedException {
        return respond("{\"sku\":" + sku + ",\"title\":\"item-" + sku + "\",\"price\":" + (5 + sku % 90) + "}");
    }

    /** The item an order contains. */
    static long skuOf(long orderId) {
        return orderId * 31 % CATALOG_SIZE;
    }

    @GetMapping("/admin/journey-stats")
    public Map<String, Long> stats() {
        return Map.of("reads", reads.get());
    }
}
