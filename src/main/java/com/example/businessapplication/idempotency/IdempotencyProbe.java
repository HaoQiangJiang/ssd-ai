package com.example.businessapplication.idempotency;

import java.util.Optional;

/**
 * Outcome of an {@link IdempotencyGuard#tryAcquire} probe (design.md D4, tasks 4.1/4.2).
 *
 * <p>The guard never throws for a mere "not acquired" — the coordinator maps the outcome:
 *
 * <ul>
 *   <li>{@link #acquired(String)} — SET NX EX succeeded: first submission, proceed to
 *       create; carries the ownerToken for later backfill/release</li>
 *   <li>{@link #existing(IdempotencyPlaceholder)} — key already present: DONE → replay /
 *       mismatch decision; IN_PROGRESS → bounded wait (tasks 5.1/5.4)</li>
 *   <li>{@link #unavailable()} — Redis unreachable and strict mode is off: degrade to the
 *       DB-only path (WARN logged by the guard); correctness is kept by
 *       {@code uk_user_idem}. In strict mode the same condition instead raises
 *       {@link IdempotencyStoreUnavailableException} (503), so this variant only surfaces
 *       in degrade mode</li>
 * </ul>
 */
public final class IdempotencyProbe {

    private final Outcome outcome;
    private final String ownerToken;
    private final IdempotencyPlaceholder placeholder;

    private IdempotencyProbe(Outcome outcome, String ownerToken, IdempotencyPlaceholder placeholder) {
        this.outcome = outcome;
        this.ownerToken = ownerToken;
        this.placeholder = placeholder;
    }

    public enum Outcome {
        ACQUIRED,
        EXISTING,
        UNAVAILABLE
    }

    public static IdempotencyProbe acquired(String ownerToken) {
        return new IdempotencyProbe(Outcome.ACQUIRED, ownerToken, null);
    }

    public static IdempotencyProbe existing(IdempotencyPlaceholder placeholder) {
        return new IdempotencyProbe(Outcome.EXISTING, null, placeholder);
    }

    /** Degrade-mode outcome: Redis unreachable, {@code strict=false}; caller falls back to DB-only. */
    public static IdempotencyProbe unavailable() {
        return new IdempotencyProbe(Outcome.UNAVAILABLE, null, null);
    }

    public Outcome outcome() {
        return outcome;
    }

    public boolean isAcquired() {
        return outcome == Outcome.ACQUIRED;
    }

    public boolean isExisting() {
        return outcome == Outcome.EXISTING;
    }

    public boolean isUnavailable() {
        return outcome == Outcome.UNAVAILABLE;
    }

    /** Owner token of a freshly acquired placeholder. */
    public Optional<String> ownerToken() {
        return Optional.ofNullable(ownerToken);
    }

    /** Placeholder read via {@code read.lua} when the key already existed. */
    public Optional<IdempotencyPlaceholder> placeholder() {
        return Optional.ofNullable(placeholder);
    }

    public IdempotencyPlaceholder placeholderOrThrow() {
        if (placeholder == null) {
            throw new IllegalStateException("Probe outcome is not EXISTING");
        }
        return placeholder;
    }

    @Override
    public String toString() {
        return "IdempotencyProbe[outcome=" + outcome
                + ", ownerToken=" + (ownerToken != null ? ownerToken.substring(0, 8) + "***" : "null")
                + ", placeholder=" + placeholder + "]";
    }
}
