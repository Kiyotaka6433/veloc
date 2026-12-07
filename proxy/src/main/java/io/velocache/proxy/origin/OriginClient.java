package io.velocache.proxy.origin;

/** The backend the proxy fetches from. */
public interface OriginClient {

    /** @param contentType never null; empty if the origin sent none */
    record Response(int status, String contentType, byte[] body) {}

    /** Thrown when the origin cannot be reached or does not answer in time. */
    final class OriginException extends RuntimeException {
        private final int status;

        public OriginException(int status, String message, Throwable cause) {
            super(message, cause);
            this.status = status;
        }

        /** The status the proxy should answer with: 502 or 504. */
        public int status() {
            return status;
        }
    }

    /** @param pathAndQuery starts with {@code /} */
    Response get(String pathAndQuery);

    /** Forwards a write (POST, PUT, PATCH, DELETE). */
    Response send(String method, String pathAndQuery, String contentType, byte[] body);
}
