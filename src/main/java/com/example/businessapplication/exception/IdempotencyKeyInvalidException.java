package com.example.businessapplication.exception;

/**
 * The {@code Idempotency-Key} header violated the D1 charset/length rule: not 1–64 characters
 * or containing characters outside {@code [A-Za-z0-9._:-]} (design.md D1/D6; tasks 6.2).
 *
 * <p>Mapped to 400 {@code IDEMPOTENCY_KEY_INVALID} by the global advice. The key is used
 * verbatim — no trim, no case folding — so {@code ABC} and {@code abc} are different keys.
 */
public class IdempotencyKeyInvalidException extends RuntimeException {

    /** Contract code (design.md D6 error table). */
    public static final String CODE = "IDEMPOTENCY_KEY_INVALID";

    public IdempotencyKeyInvalidException(String message) {
        super(message);
    }

    public String getCode() {
        return CODE;
    }
}