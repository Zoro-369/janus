package in.mob_369.gatekeeper.gateway.service;

import in.mob_369.gatekeeper.gateway.dto.responseDto.CompiledRoute;
import in.mob_369.gatekeeper.gateway.dto.responseDto.GatewayRoute;
import in.mob_369.gatekeeper.gateway.dto.responseDto.HeaderRule;
import in.mob_369.gatekeeper.gateway.exception.GatewayPolicyException;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

@Service
public class UpstreamProxyService {

    private static final Logger log = LoggerFactory.getLogger(UpstreamProxyService.class);

    // Hop-by-hop headers belong to one connection and must not be relayed.
    // Host / Content-Length / Expect are set by the HTTP client itself (and it refuses
    // to let us set them). Same list is used for request and response headers.
    private static final Set<String> SKIPPED_HEADERS = Set.of(
            "connection", "keep-alive", "proxy-authenticate", "proxy-authorization",
            "te", "trailer", "transfer-encoding", "upgrade",
            "host", "content-length", "expect", "http2-settings");

    // RFC 7230 "token": the characters allowed in a header name
    private static final Pattern HEADER_NAME = Pattern.compile("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$");

    private static final int MAX_REQUEST_BODY_BYTES = 10 * 1024 * 1024;   // 10 MB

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

        // 1. work out where the request goes (cheap, and fails fast on a bad route config)
        HttpRequest.Builder upstreamRequest;
        try {
            URI target = UpstreamUrlBuilder.build(request.getRequestURI(),
                    request.getQueryString(),
                    compiledRoute.getSourcePathPrefix(),
                    route.getTargetBaseUrl(),
                    route.getTargetPathPrefix());

            upstreamRequest = HttpRequest.newBuilder(target)
                    .timeout(Duration.ofMillis(route.getResponseTimeoutMs()));
        } catch (IllegalArgumentException e) {
            throw new GatewayPolicyException(HttpStatus.BAD_GATEWAY,
                    "Could not build the upstream URL for route '" + route.getRouteId() + "'",
                    "BAD_TARGET_URL");
        }

        // 2. read the client's body (capped) and attach method + body
        byte[] body = readBody(request);
        try {
            applyMethod(upstreamRequest, request.getMethod(), body);
        } catch (IllegalArgumentException e) {
            throw new GatewayPolicyException(HttpStatus.NOT_IMPLEMENTED,
                    "Requests with method " + request.getMethod() + " cannot be forwarded",
                    "METHOD_NOT_FORWARDABLE");
        }

        // 3. headers: client's headers (minus REMOVE rules) + forwarding headers + ADD rules
        List<HeaderRule> requestRules = rulesFor(route, "REQUEST");
        copyRequestHeaders(request, upstreamRequest, namesToRemove(requestRules));
        addForwardingHeaders(request, upstreamRequest, correlationId);
        applyAddRules(requestRules, upstreamRequest);

        // 4. call the upstream
        try {
            HttpResponse<byte[]> upstream =
                    httpClient.send(upstreamRequest.build(), HttpResponse.BodyHandlers.ofByteArray());
            return toResponse(upstream, route, correlationId, headers);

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

    // ---------------------------------------------------------------- body / method

    private byte[] readBody(HttpServletRequest request) {
        // cheap check first: the client told us up front that the body is too big
        if (request.getContentLengthLong() > MAX_REQUEST_BODY_BYTES) {
            throw tooLarge();
        }
        try {
            // +1 so we can tell "exactly at the limit" from "over the limit" (chunked uploads
            // have no declared length, so this is the only way to catch them)
            byte[] body = request.getInputStream().readNBytes(MAX_REQUEST_BODY_BYTES + 1);
            if (body.length > MAX_REQUEST_BODY_BYTES) {
                throw tooLarge();
            }
            return body;
        } catch (IOException e) {
            throw new GatewayPolicyException(HttpStatus.BAD_REQUEST,
                    "Could not read the request body", "BAD_REQUEST_BODY");
        }
    }

    private GatewayPolicyException tooLarge() {
        return new GatewayPolicyException(HttpStatus.CONTENT_TOO_LARGE,
                "Request body is larger than " + (MAX_REQUEST_BODY_BYTES / (1024 * 1024)) + " MB",
                "REQUEST_TOO_LARGE");
    }

    private void applyMethod(HttpRequest.Builder builder, String method, byte[] body) {
        if (body.length > 0) {
            builder.method(method, HttpRequest.BodyPublishers.ofByteArray(body));
            return;
        }
        // No body: use the dedicated builders for GET/DELETE/HEAD so no "Content-Length: 0"
        // is sent for them. POST/PUT/PATCH with an empty body correctly send Content-Length: 0.
        switch (method) {
            case "GET" -> builder.GET();
            case "DELETE" -> builder.DELETE();
            case "HEAD" -> builder.HEAD();
            default -> builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
    }

    // ---------------------------------------------------------------- request headers

    private void copyRequestHeaders(HttpServletRequest request, HttpRequest.Builder builder,
                                    Set<String> removedByRules) {
        Enumeration<String> names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            String lowerName = name.toLowerCase(Locale.ROOT);
            if (SKIPPED_HEADERS.contains(lowerName) || removedByRules.contains(lowerName)) {
                continue;
            }
            Enumeration<String> values = request.getHeaders(name);
            while (values.hasMoreElements()) {
                builder.header(name, values.nextElement());
            }
        }
    }

    private void addForwardingHeaders(HttpServletRequest request, HttpRequest.Builder builder,
                                      String correlationId) {
        // X-Forwarded-For is appended to (standard proxy behaviour), the rest are replaced:
        // the gateway is the edge, so any client-supplied value for them can't be trusted.
        String existing = String.join(", ", Collections.list(request.getHeaders("X-Forwarded-For")));
        String forwardedFor = existing.isBlank()
                ? request.getRemoteAddr()
                : existing + ", " + request.getRemoteAddr();

        builder.setHeader("X-Forwarded-For", forwardedFor);
        builder.setHeader("X-Forwarded-Proto", request.getScheme());
        builder.setHeader("X-Forwarded-Port", String.valueOf(request.getServerPort()));

        String originalHost = request.getHeader("Host");   // we don't forward Host itself
        if (originalHost != null) {
            builder.setHeader("X-Forwarded-Host", originalHost);
        }
        builder.setHeader("X-Correlation-Id", correlationId);
    }

    // ---------------------------------------------------------------- response

    private ResponseEntity<byte[]> toResponse(HttpResponse<byte[]> upstream, GatewayRoute route,
                                              String correlationId, HttpHeaders headers) {

        List<HeaderRule> responseRules = rulesFor(route, "RESPONSE");
        Set<String> removedByRules = namesToRemove(responseRules);

        upstream.headers().map().forEach((name, values) -> {
            String lowerName = name.toLowerCase(Locale.ROOT);
            if (!SKIPPED_HEADERS.contains(lowerName) && !removedByRules.contains(lowerName)) {
                values.forEach(value -> headers.add(name, value));
            }
        });

        for (HeaderRule rule : responseRules) {
            if (isAddRule(rule)) {
                headers.set(rule.getHeaderName(), rule.getHeaderValue());
            }
        }
        headers.set("X-Correlation-Id", correlationId);

        return ResponseEntity.status(upstream.statusCode())
                .headers(headers)
                .body(upstream.body());
    }

    // ---------------------------------------------------------------- header rules
    //
    // direction REQUEST  -> applied to the request sent to the upstream
    // direction RESPONSE -> applied to the response sent back to the client
    // action    REMOVE   -> drop that header (response: only headers coming from the upstream)
    // action    ADD      -> set that header, replacing any existing value
    // REMOVE rules are applied first, then ADD rules.

    private List<HeaderRule> rulesFor(GatewayRoute route, String direction) {
        List<HeaderRule> rules = new ArrayList<>();
        for (HeaderRule rule : route.getHeaderRules()) {
            if (!direction.equalsIgnoreCase(rule.getDirection())) {
                continue;
            }
            if (!isUsable(rule)) {
                log.warn("Ignoring unusable header rule on route '{}': {} {} '{}'",
                        route.getRouteId(), rule.getDirection(), rule.getAction(), rule.getHeaderName());
                continue;
            }
            rules.add(rule);
        }
        return rules;
    }

    private Set<String> namesToRemove(List<HeaderRule> rules) {
        Set<String> names = new HashSet<>();
        for (HeaderRule rule : rules) {
            if ("REMOVE".equalsIgnoreCase(rule.getAction())) {
                names.add(rule.getHeaderName().toLowerCase(Locale.ROOT));
            }
        }
        return names;
    }

    private void applyAddRules(List<HeaderRule> rules, HttpRequest.Builder builder) {
        for (HeaderRule rule : rules) {
            if (isAddRule(rule)) {
                builder.setHeader(rule.getHeaderName(), rule.getHeaderValue());
            }
        }
    }

    private boolean isAddRule(HeaderRule rule) {
        return "ADD".equalsIgnoreCase(rule.getAction())
                && rule.getHeaderValue() != null
                && !rule.getHeaderValue().isBlank();
    }

    // Tenants configure these rules, so they are treated as untrusted input.
    private boolean isUsable(HeaderRule rule) {
        String name = rule.getHeaderName();
        if (name == null || !HEADER_NAME.matcher(name).matches()) {
            return false;                                   // not a legal header name
        }
        String lowerName = name.toLowerCase(Locale.ROOT);
        if (SKIPPED_HEADERS.contains(lowerName) || lowerName.equals("x-correlation-id")) {
            return false;                                   // connection-level or gateway-owned
        }
        String value = rule.getHeaderValue();
        return value == null || (value.indexOf('\r') < 0 && value.indexOf('\n') < 0);   // no header injection
    }
}