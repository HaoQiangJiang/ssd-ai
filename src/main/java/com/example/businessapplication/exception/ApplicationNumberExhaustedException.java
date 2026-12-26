package com.example.businessapplication.exception;

/**
 * All {@value com.example.businessapplication.domain.ApplicationNoGenerator#MAX_ATTEMPTS}
 * insert attempts collided on {@code uk_application_no} (design.md D3/D5, OQ5; tasks 5.2).
 *
 * <p>With a 48-bit random segment the expected collision rate is negligible, so exhausting
 * the bound means something is wrong (e.g. a saturated number space) rather than bad luck —
 * mapped to 500 {@code INTERNAL_ERROR} by the web layer, with the stack kept server-side.
 */
public class ApplicationNumberExhaustedException extends RuntimeException {

    /** Contract code (design.md D6 error table). */
    public static final String CODE = "INTERNAL_ERROR";

    private final int attempts;

    public ApplicationNumberExhaustedException(int attempts) {
        super("Application number generation exhausted after " + attempts
                + " attempts (all collided on uk_application_no)");
        this.attempts = attempts;
    }

    public String getCode() {
        return CODE;
    }

    /** Total attempts including the first one (OQ5 bound). */
    public int getAttempts() {
        return attempts;
    }
}
