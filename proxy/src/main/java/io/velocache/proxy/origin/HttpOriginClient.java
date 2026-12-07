package io.velocache.proxy.origin;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

/** Origin access over the JDK HTTP client, one shared client with a connection pool. */
public final class HttpOriginClient implements OriginClient {

    private final HttpClient client;
    private final String baseUrl;
    private final Duration timeout;

    public HttpOriginClient(String baseUrl, Duration timeout) {
        this.baseUrl = baseUrl.endsWith("/") ? baseUrl.substring(0, baseUrl.length() - 1) : baseUrl;
        this.timeout = timeout;
        this.client = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(timeout)
                .build();
    }

    @Override
    public Response get(String pathAndQuery) {
        return exchange(request(pathAndQuery).GET().build());
    }

    @Override
    public Response send(String method, String pathAndQuery, String contentType, byte[] body) {
        HttpRequest.Builder builder = request(pathAndQuery).method(method,
                body == null || body.length == 0
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofByteArray(body));
        if (contentType != null && !contentType.isEmpty()) {
            builder.header("Content-Type", contentType);
        }
        return exchange(builder.build());
    }

    private HttpRequest.Builder request(String pathAndQuery) {
        return HttpRequest.newBuilder(URI.create(baseUrl + pathAndQuery)).timeout(timeout);
    }

    private Response exchange(HttpRequest request) {
        try {
            HttpResponse<byte[]> response = client.send(request, HttpResponse.BodyHandlers.ofByteArray());
            return new Response(response.statusCode(),
                    response.headers().firstValue("Content-Type").orElse(""), response.body());
        } catch (HttpTimeoutException e) {
            throw new OriginException(504, "origin timed out", e);
        } catch (IOException e) {
            throw new OriginException(502, "origin unreachable", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new OriginException(502, "interrupted while waiting for origin", e);
        }
    }
}
