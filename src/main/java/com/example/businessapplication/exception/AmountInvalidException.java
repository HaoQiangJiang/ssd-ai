package com.example.businessapplication.exception;

/**
 * The submitted amount failed validation: null, non-positive, or more than two decimal
 * places (design.md D6/OQ1; tasks 6.1/6.3).
 *
 * <p>Bean Validation covers the first three cases; this exception exists for any programmatic
 * amount check the web layer adds, and the advice maps it to 400 {@code AMOUNT_INVALID}
 * alongside {@code MethodArgumentNotValidException}.
 */
public class AmountInvalidException extends RuntimeException {

    /** Contract code (design.md D6 error table). */
    public static final String CODE = "AMOUNT_INVALID";

    public AmountInvalidException(String message) {
        super(message);
    }

    public String getCode() {
        return CODE;
    }
}