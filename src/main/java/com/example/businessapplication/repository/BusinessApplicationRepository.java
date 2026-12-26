package com.example.businessapplication.repository;

import com.example.businessapplication.domain.BusinessApplication;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Optional;

/**
 * Persistence for {@link BusinessApplication} (design.md D2; tasks 3.2).
 *
 * <p>{@code save} is inherited from {@link JpaRepository}. The two queries back the
 * idempotency branch:
 *
 * <ul>
 *   <li>{@link #findIdempotencyHit(Long, String, String)} — idempotency lookup on
 *       {@code (userId, idempotencyKey)} with {@code requestFingerprint} comparison:
 *       same fingerprint → replay (201), different fingerprint → 409
 *       {@code IDEMPOTENCY_PAYLOAD_MISMATCH} (upper layer maps the outcome)</li>
 *   <li>{@link #existsByApplicationNo(String)} — used by the application-number
 *       collision path to re-check a generated number before insert</li>
 * </ul>
 */
public interface BusinessApplicationRepository extends JpaRepository<BusinessApplication, Long> {

    Optional<BusinessApplication> findByUserIdAndIdempotencyKey(Long userId, String idempotencyKey);

    boolean existsByApplicationNo(String applicationNo);

    /**
     * Idempotency lookup with fingerprint comparison (design.md D2). A derived query
     * cannot express the fingerprint decision, so the default method loads the record
     * and builds the {@link IdempotencyHit} outcome.
     */
    default IdempotencyHit findIdempotencyHit(Long userId, String idempotencyKey, String expectedFingerprint) {
        return findByUserIdAndIdempotencyKey(userId, idempotencyKey)
                .map(existing -> IdempotencyHit.of(existing, expectedFingerprint))
                .orElseGet(IdempotencyHit::miss);
    }
}
