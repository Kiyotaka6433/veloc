package io.velocache.origin;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

class ObjectControllerTest {

    private final ObjectController origin = new ObjectController(0, 1 << 20);

    @Test
    void sameKeyAlwaysGivesTheSameBytes() throws Exception {
        byte[] first = origin.get("a", 1000, "png").getBody();
        byte[] second = origin.get("a", 1000, "png").getBody();
        assertEquals(1000, first.length);
        assertArrayEquals(first, second);
        assertFalse(Arrays.equals(first, origin.get("b", 1000, "png").getBody()));
    }

    @Test
    void aWriteChangesTheContent() throws Exception {
        byte[] before = origin.get("a", 64, "png").getBody();
        origin.put("a");
        ResponseEntity<byte[]> after = origin.get("a", 64, "png");
        assertFalse(Arrays.equals(before, after.getBody()));
        assertEquals("1", after.getHeaders().getFirst("X-Origin-Version"));
    }

    @Test
    void contentTypeFollowsTheTypeParameter() throws Exception {
        assertEquals("image/jpeg", origin.get("a", 8, "jpeg").getHeaders().getContentType().toString());
        assertEquals("application/octet-stream",
                origin.get("a", 8, "octet-stream").getHeaders().getContentType().toString());
    }

    @Test
    void oversizedRequestsAreRefused() throws Exception {
        assertEquals(400, origin.get("a", (1 << 20) + 1, "png").getStatusCode().value());
        assertEquals(2L, countReads());
    }

    private long countReads() throws Exception {
        origin.get("x", 1, "png");
        origin.get("y", 1, "png");
        return origin.stats().get("reads");
    }
}
