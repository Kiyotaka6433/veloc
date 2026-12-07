package io.velocache.proxy;

import io.velocache.proxy.model.ModelRegistry;
import io.velocache.proxy.model.ModelRegistry.ModelLoadException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Operator endpoints. Anything that changes state needs the admin token. */
@RestController
class AdminController {

    /** Exactly one of the two must be set. Both are request paths, e.g. {@code /obj/42?size=10}. */
    record PurgeRequest(String key, String prefix) {}

    record ReloadRequest(String version) {}

    private final ProxyService service;
    private final ModelRegistry models;
    private final byte[] adminToken;

    AdminController(ProxyService service, ModelRegistry models, ProxyProperties properties) {
        this.service = service;
        this.models = models;
        this.adminToken = properties.adminToken().getBytes(StandardCharsets.UTF_8);
    }

    /** Per-arm counters since start. */
    @GetMapping("/admin/stats")
    Map<String, Object> stats() {
        Map<String, Object> out = new LinkedHashMap<>();
        service.arms().forEach(arm -> out.put(arm.name(), arm.stats()));
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("version", models.holder().version());
        model.put("swaps", models.holder().swaps());
        out.put("_model", model);
        return out;
    }

    /**
     * A page that reads {@code /admin/stats} once a second and draws the arms side by side.
     * Read-only, one file, no scripts or fonts from anywhere else.
     */
    @GetMapping(value = "/admin/dashboard", produces = MediaType.TEXT_HTML_VALUE)
    ResponseEntity<byte[]> dashboard() throws IOException {
        try (InputStream page = AdminController.class.getResourceAsStream("/dashboard.html")) {
            return ResponseEntity.ok()
                    .header("Cache-Control", "no-cache")
                    .contentType(new MediaType("text", "html", StandardCharsets.UTF_8))
                    .body(page.readAllBytes());
        }
    }

    /**
     * Puts another model version into use without a restart. The version is checked
     * against its reference scores first; if that fails, the current model stays.
     */
    @PostMapping("/admin/models/reload")
    ResponseEntity<Map<String, Object>> reload(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestBody ReloadRequest request) {
        if (!authorized(token)) {
            return ResponseEntity.status(403).body(Map.of("error", "admin token missing or wrong"));
        }
        try {
            ModelRegistry.Loaded loaded = models.load(request.version());
            return ResponseEntity.ok(Map.of("version", loaded.version(),
                    "maxGoldenDifference", loaded.maxGoldenDifference()));
        } catch (ModelLoadException e) {
            return ResponseEntity.status(422).body(Map.of("error", e.getMessage()));
        }
    }

    @PostMapping("/admin/purge")
    ResponseEntity<Map<String, Object>> purge(
            @RequestHeader(value = "X-Admin-Token", required = false) String token,
            @RequestBody PurgeRequest request) {
        if (!authorized(token)) {
            return ResponseEntity.status(403).body(Map.of("error", "admin token missing or wrong"));
        }
        boolean hasKey = request.key() != null && !request.key().isEmpty();
        boolean hasPrefix = request.prefix() != null && !request.prefix().isEmpty();
        if (hasKey == hasPrefix) {
            return ResponseEntity.badRequest().body(Map.of("error", "give exactly one of key or prefix"));
        }
        if (hasKey) {
            int q = request.key().indexOf('?');
            String path = q < 0 ? request.key() : request.key().substring(0, q);
            String query = q < 0 ? null : request.key().substring(q + 1);
            return service.purgeKey(path, query)
                    ? ResponseEntity.ok(Map.of("purged", "key"))
                    : ResponseEntity.status(503).body(Map.of("error", "a cache could not be reached"));
        }
        long removed = service.purgePrefix(request.prefix());
        return removed >= 0
                ? ResponseEntity.ok(Map.of("purged", "prefix", "removed", removed))
                : ResponseEntity.status(503).body(Map.of("error", "a cache could not be reached"));
    }

    /** With no token configured, admin writes are off. The comparison takes the same time for any input. */
    private boolean authorized(String token) {
        return adminToken.length > 0 && token != null
                && MessageDigest.isEqual(adminToken, token.getBytes(StandardCharsets.UTF_8));
    }
}
