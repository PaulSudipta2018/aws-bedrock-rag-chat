package com.sudiptapaul.bedrock.filter;

import io.github.bucket4j.Bandwidth;
import io.github.bucket4j.Bucket;
import io.github.bucket4j.ConsumptionProbe;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 1)
public class RateLimitFilter implements Filter {

    private static final String SESSION_ID_HEADER = "X-Session-Id";
    private static final int    REQUESTS_PER_MIN  = 10;

    private final ConcurrentHashMap<String, Bucket> rateLimitBuckets;

    public RateLimitFilter(ConcurrentHashMap<String, Bucket> rateLimitBuckets) {
        this.rateLimitBuckets = rateLimitBuckets;
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {

        HttpServletRequest  httpRequest  = (HttpServletRequest)  request;
        HttpServletResponse httpResponse = (HttpServletResponse) response;

        // Only rate-limit /api/ paths
        if (!httpRequest.getRequestURI().startsWith("/api/")) {
            chain.doFilter(request, response);
            return;
        }

        String key    = resolveKey(httpRequest);
        Bucket bucket = rateLimitBuckets.computeIfAbsent(key, k -> newBucket());

        ConsumptionProbe probe = bucket.tryConsumeAndReturnRemaining(1);

        if (probe.isConsumed()) {
            chain.doFilter(request, response);
            return;
        }

        long retryAfterSeconds = TimeUnit.NANOSECONDS.toSeconds(probe.getNanosToWaitForRefill()) + 1;

        log.warn("Rate limit exceeded for key: {}", key);

        httpResponse.setStatus(429);
        httpResponse.setHeader("Retry-After", String.valueOf(retryAfterSeconds));
        httpResponse.setContentType("application/json");

        String traceId = MDC.get("traceId");
        String body = String.format(
                "{\"traceId\":\"%s\",\"message\":\"Too many requests. Retry after %d seconds.\","
                + "\"statusCode\":429,\"timestamp\":\"%s\"}",
                traceId != null ? traceId : "unknown",
                retryAfterSeconds,
                Instant.now().toString());

        httpResponse.getWriter().write(body);
    }

    /**
     * Resolves the rate-limit key from the request.
     * Prefers the X-Session-Id header for per-session limiting;
     * falls back to remote IP for unauthenticated callers.
     */
    private String resolveKey(HttpServletRequest request) {
        String sessionId = request.getHeader(SESSION_ID_HEADER);
        return (sessionId != null && !sessionId.isBlank())
                ? sessionId
                : request.getRemoteAddr();
    }

    /**
     * Creates a new Bucket with a greedy refill of {@value REQUESTS_PER_MIN}
     * tokens per minute.
     *
     * <p>Note: Bucket4j 8.x removed {@code Bandwidth.simple()} in favour of
     * the builder API. The equivalent greedy refill is:
     * {@code Bandwidth.builder().capacity(n).refillGreedy(n, period).build()}.
     */
    private Bucket newBucket() {
        Bandwidth limit = Bandwidth.builder()
                .capacity(REQUESTS_PER_MIN)
                .refillGreedy(REQUESTS_PER_MIN, Duration.ofMinutes(1))
                .build();
        return Bucket.builder()
                .addLimit(limit)
                .build();
    }
}
