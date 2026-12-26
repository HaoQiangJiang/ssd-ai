package com.example.businessapplication.idempotency;

/**
 * Raised when the idempotency store (Redis) is unreachable <b>and</b> strict mode is on
 * ({@code idem.redis.strict=true}) — design.md D4/D6, tasks 4.2.
 *
 * <p>The upper layer (coordinator / advice) maps this to 503
 * {@code IDEMPOTENCY_STORE_UNAVAILABLE}. In non-strict (default) mode the same
 * unreachable store degrades to the DB-only path instead: {@code uk_user_idem} keeps
 * correctness, only the Redis hit-rate suffers.
 *
 * <p>Thrown by {@link IdempotencyGuard} only; the {@code @RestControllerAdvice} mapping
 * lives in group 6 (tasks 6.3).
 */
public class IdempotencyStoreUnavailableException extends RuntimeException {

    public IdempotencyStoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }

    public IdempotencyStoreUnavailableException(String message) {
        super(message);
    }
}
