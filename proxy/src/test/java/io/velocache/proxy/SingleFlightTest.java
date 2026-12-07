package io.velocache.proxy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class SingleFlightTest {

    @Test
    void differentKeysLoadIndependently() {
        SingleFlight<String, String> flight = new SingleFlight<>();
        assertEquals("A", flight.run("a", () -> "A").value());
        assertTrue(flight.run("b", () -> "B").owner());
        assertEquals(0, flight.inFlight());
    }

    @Test
    void aFailureReachesTheWaitersAndIsThenForgotten() throws Exception {
        SingleFlight<String, String> flight = new SingleFlight<>();
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger loads = new AtomicInteger();

        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> callers = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                callers.add(pool.submit(() -> flight.run("k", () -> {
                    loads.incrementAndGet();
                    started.countDown();
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    throw new IllegalStateException("boom");
                })));
            }
            started.await();
            Thread.sleep(50);
            release.countDown();
            for (Future<?> caller : callers) {
                Throwable cause = assertThrows(Exception.class, () -> caller.get(5, TimeUnit.SECONDS)).getCause();
                assertEquals("boom", cause.getMessage());
            }
        }
        assertEquals(1, loads.get());
        assertEquals(0, flight.inFlight(), "nothing left behind after a failure");
        assertEquals("ok", flight.run("k", () -> "ok").value(), "the next caller loads afresh");
    }
}
