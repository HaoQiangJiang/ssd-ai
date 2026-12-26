package com.example.businessapplication.repository;

import com.example.businessapplication.domain.BusinessApplication;

import java.util.Optional;

/**
 * Outcome of an idempotency lookup on {@code (userId, idempotencyKey)} (design.md D2).
 *
 * <p>The repository is the DB truth source for the idempotency branch: the upper layer
 * (coordinator / service) maps the outcome to the HTTP contract:
 *
 * <ul>
 *   <li>{@link #miss()} — no record for the key; caller creates a new application</li>
 *   <li>{@link #replay(BusinessApplication)} — record found with the <b>same</b>
 *       {@code requestFingerprint}; caller returns the original application (201 replay)</li>
 *   <li>{@link #mismatch(BusinessApplication)} — record found with a <b>different</b>
 *       {@code requestFingerprint}; caller maps to 409 {@code IDEMPOTENCY_PAYLOAD_MISMATCH}</li>
 * </ul>
 */
public final class IdempotencyHit {

    private final BusinessApplication application;
    private final boolean fingerprintMatches;

    private IdempotencyHit(BusinessApplication application, boolean fingerprintMatches) {
        this.application = application;
        this.fingerprintMatches = fingerprintMatches;
    }

    /** No record exists for {@code (userId, idempotencyKey)}. */
    public static IdempotencyHit miss() {
        return new IdempotencyHit(null, false);
    }

    /** Record found; fingerprint equality decides replay vs. mismatch. */
    public static IdempotencyHit of(BusinessApplication application, String expectedFingerprint) {
        boolean matches = application.getRequestFingerprint().equals(expectedFingerprint);
        return new IdempotencyHit(application, matches);
    }

    public boolean isMiss() {
        return application == null;
    }

    /** True when the stored record's fingerprint equals the expected one (replay branch). */
    public boolean isFingerprintMatch() {
        return fingerprintMatches;
    }

    /** The original application; present unless {@link #isMiss()}. */
    public Optional<BusinessApplication> application() {
        return Optional.ofNullable(application);
    }

    public BusinessApplication applicationOrThrow() {
        if (application == null) {
            throw new IllegalStateException("IdempotencyHit is a miss but application was requested");
        }
        return application;
    }
}
