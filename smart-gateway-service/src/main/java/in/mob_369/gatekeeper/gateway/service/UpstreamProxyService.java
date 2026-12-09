package in.mob_369.gatekeeper.gateway.service;

import in.mob_369.gatekeeper.gateway.dto.responseDto.CompiledRoute;
import in.mob_369.gatekeeper.gateway.dto.responseDto.GatewayRoute;
import in.mob_369.gatekeeper.gateway.exception.GatewayPolicyException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.Enumeration;
import java.util.Locale;
import java.util.Set;

@Service
public class UpstreamProxyService {

    // Hop-by-hop headers belong to one connection and must not be relayed.
    // Host / Content-Length / Expect are set by the HTTP client itself (and it refuses
    // to let us set them). Same list is used for request and response headers.
    private static final Set<String> SKIPPED_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade",
            "host", "content-length", "expect", "http2-settings");

    private final HttpClient httpClient = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NEVER)   // pass 3xx through, don't follow them
            .connectTimeout(Duration.ofSeconds(3))
            .build();

    /**
     * @param headers the headers already collected (rate-limit headers); the upstream's
     *                headers are added to these and the result is sent to the client.
     */
    public ResponseEntity<byte[]> forward(HttpServletRequest request, CompiledRoute compiledRoute,
                                          String correlationId, HttpHeaders headers) {

        GatewayRoute route = compiledRoute.getGatewayRoute();

        // Day 2 scope: GET only. Other methods arrive on Day 3.
        if (!"GET".equalsIgnoreCase(request.getMethod())) {
            throw new GatewayPolicyException(HttpStatus.NOT_IMPLEMENTED,
                    "Forwarding " + request.getMethod() + " requests is not implemented yet",
                    "METHOD_NOT_FORWARDED_YET");
        }

        HttpRequest.Builder upstreamRequest;
        try {
            URI target = UpstreamUrlBuilder.build(request.getRequestURI(),
                    compiledRoute.getSourcePathPrefix(),
                    route.getTargetBaseUrl(),
                    route.getTargetPathPrefix());

            upstreamRequest = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMillis(route.getResponseTimeoutMs()))
                    .GET();
        } catch (IllegalArgumentException e) {
            throw new GatewayPolicyException(HttpStatus.BAD_GATEWAY,
                    "Could not build the upstream URL for route '" + route.getRouteId() + "'",
                    "BAD_TARGET_URL");
        }

        copyRequestHeaders(request, upstreamRequest);

        try {
            HttpResponse<byte[]> upstream =
                    httpClient.send(upstreamRequest.build(), HttpResponse.BodyHandlers.ofByteArray());
            return toResponse(upstream, correlationId, headers);

        } catch (HttpTimeoutException e) {          // must come before IOException (it is a subclass)
            throw new GatewayPolicyException(HttpStatus.GATEWAY_TIMEOUT,
                    "Upstream did not respond within " + route.getResponseTimeoutMs() + " ms",
                    "UPSTREAM_TIMEOUT");
        } catch (IOException e) {
            throw new GatewayPolicyException(HttpStatus.BAD_GATEWAY,
                    "Could not reach the upstream for route '" + route.getRouteId() + "'",
                    "UPSTREAM_UNREACHABLE");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();     // restore the flag, don't swallow it
            throw new GatewayPolicyException(HttpStatus.BAD_GATEWAY,
                    "The request to the upstream was interrupted",
                    "UPSTREAM_INTERRUPTED");
        }
    }

    private void copyRequestHeaders(HttpServletRequest request, HttpRequest.Builder builder) {
        Enumeration<String> names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (SKIPPED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                continue;
            }
            Enumeration<String> values = request.getHeaders(name);
            while (values.hasMoreElements()) {
                builder.header(name, values.nextElement());
            }
        }
    }

    private ResponseEntity<byte[]> toResponse(HttpResponse<byte[]> upstream,
                                              String correlationId, HttpHeaders headers) {
        upstream.headers().map().forEach((name, values) -> {
            if (!SKIPPED_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                values.forEach(value -> headers.add(name, value));
            }
        });
        headers.set("X-Correlation-Id", correlationId);

        return ResponseEntity.status(upstream.statusCode())
                .headers(headers)
                .body(upstream.body());
    }
}