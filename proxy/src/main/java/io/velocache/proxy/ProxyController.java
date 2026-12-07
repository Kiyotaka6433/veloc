package io.velocache.proxy;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

/** Everything that is not an admin or actuator path is proxied. */
@RestController
class ProxyController {

    static final String ARM_HEADER = "X-Velo-Arm";
    static final String SESSION_HEADER = "X-Session-Id";

    private final ProxyService service;

    ProxyController(ProxyService service) {
        this.service = service;
    }

    @GetMapping("/**")
    ResponseEntity<byte[]> get(HttpServletRequest request,
            @RequestHeader(value = ARM_HEADER, required = false) String armName,
            @RequestHeader(value = SESSION_HEADER, required = false) String sessionId) {
        Arm arm = service.arm(armName);
        if (arm == null) {
            return ResponseEntity.badRequest().body(("unknown arm: " + armName).getBytes());
        }
        return respond(service.get(arm, request.getRequestURI(), request.getQueryString(), sessionId));
    }

    @RequestMapping(value = "/**",
            method = {RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    ResponseEntity<byte[]> write(HttpServletRequest request) throws IOException {
        return respond(service.write(request.getMethod(), request.getRequestURI(), request.getQueryString(),
                request.getContentType(), request.getInputStream().readAllBytes()));
    }

    private static ResponseEntity<byte[]> respond(ProxyService.Result result) {
        ResponseEntity.BodyBuilder response = ResponseEntity.status(result.status());
        if (result.contentType() != null && !result.contentType().isEmpty()) {
            response.header("Content-Type", result.contentType());
        }
        if (result.arm() != null) {
            response.header(ARM_HEADER, result.arm());
        }
        if (result.source() != null) {
            response.header("X-Velo-Cache", result.source().name());
        }
        return response.body(result.body());
    }
}
