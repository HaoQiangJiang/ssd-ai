package com.example.businessapplication.exception;

/**
 * Another holder owns the {@code (userId, idempotencyKey)} slot and its record has not
 * become visible within the bounded wait, so the caller is told to retry with the same key
 * (design.md D4/D5/D6; tasks 5.2/5.4).
 *
 * <p>Two paths raise it: the Redis {@code IN_PROGRESS} placeholder wait (~3s budget) and the
 * DB-only {@code uk_user_idem} convergence wait ({@code idem.db-only.wait-limit} × 50ms).
 * Neither is a 500 — the exception family routing plus the three convergence branches exhaust
 * every legitimate terminal state of that key slot.
 *
 * <p>The web layer maps it to 409 {@code IDEMPOTENCY_IN_PROGRESS} with a
 * {@code Retry-After: 1} header.
 */
public class IdempotencyInProgressException extends RuntimeException {

    /** Contract code (design.md D6 error table). */
    public static final String CODE = "IDEMPOTENCY_IN_PROGRESS";

    /** Value of the {@code Retry-After} response header (design.md D6). */
    public static final int RETRY_AFTER_SECONDS = 1;

    public IdempotencyInProgressException(String message) {
        super(message);
    }

    public String getCode() {
        return CODE;
    }

    /** {@code Retry-After} header value advertised alongside the 409 (tasks 6.x). */
    public int getRetryAfterSeconds() {
        return RETRY_AFTER_SECONDS;
    }
}
