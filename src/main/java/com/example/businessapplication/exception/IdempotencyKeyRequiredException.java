package com.example.businessapplication.exception;

/**
 * The {@code Idempotency-Key} header was absent or blank (design.md D1/D6; tasks 6.2).
 *
 * <p>Mapped to 400 {@code IDEMPOTENCY_KEY_REQUIRED} by the global advice.
 */
public class IdempotencyKeyRequiredException extends RuntimeException {

    /** Contract code (design.md D6 error table). */
    public static final String CODE = "IDEMPOTENCY_KEY_REQUIRED";

    public IdempotencyKeyRequiredException(String message) {
        super(message);
    }

    public String getCode() {
        return CODE;
    }
}