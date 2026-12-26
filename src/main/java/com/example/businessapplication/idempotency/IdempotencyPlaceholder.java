package com.example.businessapplication.idempotency;

import java.time.Instant;
import java.util.Objects;
import java.util.Optional;

/**
 * The JSON value stored at {@code idem:{userId}:{key}} (design.md D4, tasks 4.1). Two
 * states share one JSON shape:
 *
 * <ul>
 *   <li><b>IN_PROGRESS</b> — {@code {"status":"IN_PROGRESS","ownerToken":"<16-byte hex>",
 *       "fingerprint":"...","createdAt":"<ISO-8601>"}}</li>
 *   <li><b>DONE</b> — {@code {"status":"DONE","applicationNo":"...","fingerprint":"...",
 *       "createdAt":"<ISO-8601>"}} — <b>no ownerToken</b>; the absent token is what makes
 *       {@code backfill.lua}/{@code release.lua} skip a DONE value (NOOP) instead of
 *       overwriting/deleting it</li>
 * </ul>
 *
 * <p>Both states carry {@code createdAt} for reconciliation age checks (OQ3). Serialized
 * and parsed with Jackson ({@link IdempotencyPlaceholderCodec}); instances are immutable.
 */
public final class IdempotencyPlaceholder {

    public enum State {
        IN_PROGRESS,
        DONE
    }

    private final State state;
    /** 16-byte hex owner token; absent in the DONE state. */
    private final String ownerToken;
    private final String applicationNo;
    private final String fingerprint;
    private final Instant createdAt;

    private IdempotencyPlaceholder(State state, String ownerToken, String applicationNo,
                                   String fingerprint, Instant createdAt) {
        this.state = state;
        this.ownerToken = ownerToken;
        this.applicationNo = applicationNo;
        this.fingerprint = fingerprint;
        this.createdAt = createdAt;
    }

    /** IN_PROGRESS state: holder acquired the key but has not committed/backfilled yet. */
    public static IdempotencyPlaceholder inProgress(String ownerToken,
                                                    String fingerprint,
                                                    Instant createdAt) {
        return new IdempotencyPlaceholder(State.IN_PROGRESS, ownerToken, null, fingerprint, createdAt);
    }

    /** DONE state: backfilled result; no ownerToken by design. */
    public static IdempotencyPlaceholder done(String applicationNo,
                                              String fingerprint,
                                              Instant createdAt) {
        return new IdempotencyPlaceholder(State.DONE, null, applicationNo, fingerprint, createdAt);
    }

    public State state() {
        return state;
    }

    public boolean isInProgress() {
        return state == State.IN_PROGRESS;
    }

    public boolean isDone() {
        return state == State.DONE;
    }

    /** Owner token of an IN_PROGRESS placeholder; empty for DONE. */
    public Optional<String> ownerToken() {
        return Optional.ofNullable(ownerToken);
    }

    /** Application number of a DONE placeholder; empty for IN_PROGRESS. */
    public Optional<String> applicationNo() {
        return Optional.ofNullable(applicationNo);
    }

    public String fingerprint() {
        return fingerprint;
    }

    public Instant createdAt() {
        return createdAt;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof IdempotencyPlaceholder other)) {
            return false;
        }
        return state == other.state
                && Objects.equals(ownerToken, other.ownerToken)
                && Objects.equals(applicationNo, other.applicationNo)
                && Objects.equals(fingerprint, other.fingerprint)
                && Objects.equals(createdAt, other.createdAt);
    }

    @Override
    public int hashCode() {
        return Objects.hash(state, ownerToken, applicationNo, fingerprint, createdAt);
    }

    @Override
    public String toString() {
        return "IdempotencyPlaceholder[state=" + state
                + ", ownerToken=" + (ownerToken != null ? mask(ownerToken) : "null")
                + ", applicationNo=" + applicationNo
                + ", fingerprint=" + fingerprint
                + ", createdAt=" + createdAt + "]";
    }

    private static String mask(String value) {
        return value.length() > 8 ? value.substring(0, 8) + "***" : "***";
    }
}
