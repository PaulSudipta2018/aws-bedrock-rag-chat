package com.sudiptapaul.bedrock.exception;

import com.sudiptapaul.bedrock.model.ErrorResponse;
import lombok.extern.slf4j.Slf4j;
import org.slf4j.MDC;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

@Slf4j
@RestControllerAdvice
public class GlobalExceptionHandler {

    /**
     * Handles Bedrock Knowledge Base retrieval failures.
     *
     * <p>Typically caused by the circuit breaker exhausting all retries, the KB
     * being unavailable, or an AWS SDK error after the guardrail pipeline passes.
     * Clients should treat this as a temporary condition and retry after a delay.
     */
    @ExceptionHandler(RagServiceException.class)
    public ResponseEntity<ErrorResponse> handleRagServiceException(RagServiceException ex) {
        log.error("RAG service failure. traceId={}", traceId(), ex);
        return ResponseEntity
                .status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(ErrorResponse.of(
                        traceId(),
                        "Knowledge base service is temporarily unavailable.",
                        HttpStatus.SERVICE_UNAVAILABLE.value()));
    }

    /**
     * Handles Bedrock Guardrail API failures.
     *
     * <p>Unlike RAG retrieval, guardrail failures are hard failures — the request
     * cannot proceed without a safety check. 502 signals that an upstream dependency
     * (the guardrail service) failed, not the application itself.
     */
    @ExceptionHandler(GuardrailServiceException.class)
    public ResponseEntity<ErrorResponse> handleGuardrailServiceException(GuardrailServiceException ex) {
        log.error("Guardrail service failure. traceId={}", traceId(), ex);
        return ResponseEntity
                .status(HttpStatus.BAD_GATEWAY)
                .body(ErrorResponse.of(
                        traceId(),
                        "Content safety check failed. Please try rephrasing your request.",
                        HttpStatus.BAD_GATEWAY.value()));
    }

    /**
     * Handles rate limit breaches thrown from the service layer.
     *
     * <p>The {@code Retry-After} header tells well-behaved clients exactly how
     * long to wait before retrying. The {@link com.sudiptapaul.bedrock.filter.RateLimitFilter}
     * handles most rate limiting at the filter level; this handler covers any
     * programmatic rate-limit checks in the service layer.
     */
    @ExceptionHandler(RateLimitExceededException.class)
    public ResponseEntity<ErrorResponse> handleRateLimitExceededException(RateLimitExceededException ex) {
        log.warn("Rate limit exceeded. traceId={}, reason={}", traceId(), ex.getMessage());
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.RETRY_AFTER, "60");
        return ResponseEntity
                .status(HttpStatus.TOO_MANY_REQUESTS)
                .headers(headers)
                .body(ErrorResponse.of(
                        traceId(),
                        "Too many requests. Please slow down.",
                        HttpStatus.TOO_MANY_REQUESTS.value()));
    }

    /**
     * Catch-all handler for any unhandled exception.
     *
     * <p>The actual exception message is deliberately suppressed from the response
     * body to prevent leaking internal implementation details, stack traces, or
     * sensitive data to the client. The traceId allows the client to report the
     * issue while the full stack trace is captured in server logs.
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> handleGenericException(Exception ex) {
        log.error("Unhandled exception. traceId={}", traceId(), ex);
        return ResponseEntity
                .status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ErrorResponse.of(
                        traceId(),
                        "An unexpected error occurred. Please try again later.",
                        HttpStatus.INTERNAL_SERVER_ERROR.value()));
    }

    /**
     * Safely retrieves the traceId from MDC.
     * Returns {@code "unknown"} if called outside a traced request context.
     */
    private String traceId() {
        String traceId = MDC.get("traceId");
        return traceId != null ? traceId : "unknown";
    }
}
