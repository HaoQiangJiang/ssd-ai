package com.example.businessapplication.exception;

/**
 * Same {@code idempotencyKey} (scoped by {@code userId}) but a different request
 * fingerprint: the client reused the key with another amount (design.md D2/D6).
 *
 * <p>Returning the original application silently would make the new amount vanish, so the
 * coordinator raises this instead and the web layer maps it to 409
 * {@code IDEMPOTENCY_PAYLOAD_MISMATCH} (tasks 6.x).
 */
public class IdempotencyPayloadMismatchException extends RuntimeException {

    /** Contract code (design.md D6 error table). */
    public static final String CODE = "IDEMPOTENCY_PAYLOAD_MISMATCH";

    private final String applicationNo;

    public IdempotencyPayloadMismatchException(String applicationNo) {
        super("Idempotency key '" + applicationNo + "' was reused with a different request fingerprint");
        this.applicationNo = applicationNo;
    }

    public IdempotencyPayloadMismatchException(long userId, String idempotencyKey) {
        super("Idempotency key '" + idempotencyKey + "' of user " + userId
                + " was reused with a different request fingerprint");
        this.applicationNo = null;
    }

    public String getCode() {
        return CODE;
    }

    /** Application number of the already-stored record, when it was known. */
    public String getApplicationNo() {
        return applicationNo;
    }
}
