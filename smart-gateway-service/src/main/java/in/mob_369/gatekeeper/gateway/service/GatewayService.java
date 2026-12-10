package in.mob_369.gatekeeper.gateway.service;

import in.mob_369.gatekeeper.gateway.dto.responseDto.CompiledRoute;
import in.mob_369.gatekeeper.gateway.dto.responseDto.GatewayErrorResponse;
import in.mob_369.gatekeeper.gateway.dto.responseDto.GatewayRoute;
import in.mob_369.gatekeeper.gateway.dto.responseDto.RateLimitResult;
import in.mob_369.gatekeeper.gateway.exception.GatewayPolicyException;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
@Service
public class GatewayService {
    private static final Logger log = LoggerFactory.getLogger(GatewayService.class);
    private final RouteRegistry routeRegistry;
    private final ObjectMapper objectMapper;
    private final RateLimitingService rateLimitingService;
    private final UpstreamProxyService upstreamProxyService;

    public GatewayService(RouteRegistry routeRegistry, ObjectMapper objectMapper, RateLimitingService rateLimitingService, UpstreamProxyService upstreamProxyService) {
        this.routeRegistry = routeRegistry;
        this.objectMapper = objectMapper;
        this.rateLimitingService = rateLimitingService;
        this.upstreamProxyService = upstreamProxyService;
    }
    public ResponseEntity<byte[]> handle(HttpServletRequest request) {
        String correlationId = correlationId(request);
        try {
            return process(request, correlationId);
        } catch (GatewayPolicyException e) {
            // e.g. the rate limiter couldn't reach Redis (503)
            return error(e.getStatus(), e.getMessage(), correlationId, null);
        } catch (Exception e) {
            log.error("Unhandled gateway error, correlationId={}", correlationId, e);
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "Internal gateway error", correlationId, null);
        }
    }
    public ResponseEntity<byte[]>   process(HttpServletRequest request,String correlationId){

        long startedAt = System.nanoTime();

        String outcome = "TARGET_ERROR";
        int statusCode = HttpStatus.INTERNAL_SERVER_ERROR.value();
        boolean rateLimited = false;
        HttpHeaders policyHeaders = new HttpHeaders();



        Optional<CompiledRoute> matchedRoute = routeRegistry.find(request.getRequestURI());

        if(!matchedRoute.isPresent()){
            outcome = "ROUTE_NOT_FOUND";
            statusCode = HttpStatus.NOT_FOUND.value();

            return error(HttpStatus.NOT_FOUND, "No route found for path: " + request.getRequestURI(),correlationId,null);
        }

        CompiledRoute compiledRoute = matchedRoute.get();
        GatewayRoute route = compiledRoute.getGatewayRoute();

        if(!route.getAllowedMethods().contains(request.getMethod())){
            outcome = "METHOD_NOT_ALLOWED";
            statusCode = HttpStatus.METHOD_NOT_ALLOWED.value();
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.ALLOW,String.join(",", route.getAllowedMethods()));
            return error(HttpStatus.METHOD_NOT_ALLOWED, "Method not allowed for path: " + request.getRequestURI(),correlationId,headers);
        }


        // check rate limiting
        RateLimitResult rateLimit = rateLimitingService.check(route, request.getRemoteAddr());

        policyHeaders = rateLimitHeaders(rateLimit);

        if(!rateLimit.isAllowed()){{
            rateLimited = true;
            outcome = "RATE_LIMITED";
            statusCode = HttpStatus.TOO_MANY_REQUESTS.value();
            policyHeaders.set(HttpHeaders.RETRY_AFTER,String.valueOf(rateLimit.getRetryAfterSeconds()));
            return error(HttpStatus.TOO_MANY_REQUESTS, "Rate limit exceeded for path:" + request.getRequestURI(),correlationId,policyHeaders);
        }}

        // TODO (Week 3): idempotency check goes here.

        try {
            return upstreamProxyService.forward(request, compiledRoute, correlationId, policyHeaders);
        } catch (GatewayPolicyException e) {
            outcome = e.getOutcome();
            statusCode = e.getStatus().value();
            return error(e.getStatus(), e.getMessage(), correlationId, policyHeaders);
        }
    }

    private String correlationId(HttpServletRequest request){
        String correlationId = request.getHeader("X-Correlation-Id");
        if(correlationId == null || correlationId.isEmpty()){
            correlationId = java.util.UUID.randomUUID().toString();
        }
        return correlationId;
    }

    private HttpHeaders rateLimitHeaders(RateLimitResult result){
        HttpHeaders headers = new HttpHeaders();
        if(result.getLimit() > 0){
            headers.set("X-RateLimit-Limit", String.valueOf(result.getLimit()));
            headers.set("X-RateLimit-Remaining", String.valueOf(result.getRemaining()));
        }
        return headers;
    }
    private ResponseEntity<byte[]> error(HttpStatus status, String message, String correlationId, HttpHeaders additionalHeaders){

        GatewayErrorResponse response = new GatewayErrorResponse(status.value(), message, correlationId, LocalDateTime.now());
        HttpHeaders headers  = additionalHeaders == null ? new HttpHeaders() : additionalHeaders;
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("X-Correlation-Id", correlationId);
        return ResponseEntity.status(status).headers(headers).body(
                objectMapper.writeValueAsString(response).getBytes(StandardCharsets.UTF_8)
        );
    }
}
