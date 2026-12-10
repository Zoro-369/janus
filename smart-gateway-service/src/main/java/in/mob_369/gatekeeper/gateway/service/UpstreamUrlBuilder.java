package in.mob_369.gatekeeper.gateway.service;

import java.net.URI;

/**
 * Builds the URL a request should be forwarded to.
 *
 * Example:
 *   route pathPattern      = /acme/orders/**   (sourcePathPrefix = /acme/orders)
 *   route targetBaseUrl    = https://httpbin.org
 *   route targetPathPrefix = /anything
 *   incoming request       = /acme/orders/1/items?status=open
 *   result                 = https://httpbin.org/anything/1/items?status=open
 */
public final class UpstreamUrlBuilder {

    private UpstreamUrlBuilder() {
    }

    public static URI build(String requestPath, String rawQuery, String sourcePathPrefix,
                            String targetBaseUrl, String targetPathPrefix) {

        if (!requestPath.startsWith(sourcePathPrefix)) {
            throw new IllegalArgumentException(
                    "Request path '" + requestPath + "' does not start with route prefix '" + sourcePathPrefix + "'");
        }

        // whatever comes after the route's own prefix, e.g. "/1/items" (still URL-encoded)
        String remainder = requestPath.substring(sourcePathPrefix.length());

        String url = trimTrailingSlashes(targetBaseUrl) + normalizePrefix(targetPathPrefix) + remainder;

        // pass the query string through exactly as the client sent it (still encoded)
        if (rawQuery != null && !rawQuery.isEmpty()) {
            url = url + "?" + rawQuery;
        }
        return URI.create(url);
    }

    private static String normalizePrefix(String prefix) {
        String normalized = prefix.trim();
        if (!normalized.startsWith("/")) {
            normalized = "/" + normalized;
        }
        return trimTrailingSlashes(normalized);   // "/" becomes ""
    }

    private static String trimTrailingSlashes(String value) {
        int end = value.length();
        while (end > 0 && value.charAt(end - 1) == '/') {
            end--;
        }
        return value.substring(0, end);
    }
}