package com.example.businessapplication.repository;

import com.example.businessapplication.IntegrationTestBase;
import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tasks 3.1/3.2 verification against the real Testcontainers MySQL schema:
 * JPA mapping matches the V1 DDL (ddl-auto=validate on boot), {@code save} works,
 * {@code findByUserIdAndIdempotencyKey} hits per (user, key) scope, fingerprint
 * comparison decides replay vs. mismatch, and {@code existsByApplicationNo} behaves.
 */
@Transactional
class BusinessApplicationRepositoryTest extends IntegrationTestBase {

    private final BusinessApplicationRepository repository;
    private final EntityManager entityManager;

    BusinessApplicationRepositoryTest(BusinessApplicationRepository repository, EntityManager entityManager) {
        this.repository = repository;
        this.entityManager = entityManager;
    }

    private BusinessApplication newApplication(String applicationNo,
                                               long userId,
                                               String idempotencyKey,
                                               String fingerprint) {
        return new BusinessApplication(
                applicationNo,
                userId,
                new BigDecimal("1000.00"),
                ApplicationStatus.PENDING,
                idempotencyKey,
                fingerprint);
    }

    @Test
    void savePersistsEntityMappedToV1Columns() {
        BusinessApplication saved = repository.save(
                newApplication("BA-20261225-aaaaaaaaaaaa", 1001L, "key-save", "fp-save"));

        assertThat(saved.getId()).isNotNull();
        assertThat(saved.getApplicationNo()).isEqualTo("BA-20261225-aaaaaaaaaaaa");
        assertThat(saved.getUserId()).isEqualTo(1001L);
        assertThat(saved.getAmount()).isEqualByComparingTo("1000.00");
        assertThat(saved.getStatus()).isEqualTo(ApplicationStatus.PENDING);
        assertThat(saved.getIdempotencyKey()).isEqualTo("key-save");
        assertThat(saved.getRequestFingerprint()).isEqualTo("fp-save");
        // Timestamps maintained application-side at DATETIME(3) precision
        assertThat(saved.getCreatedAt()).isNotNull();
        assertThat(saved.getUpdatedAt()).isNotNull();

        BusinessApplication loaded = repository.findById(saved.getId()).orElseThrow();
        assertThat(loaded.getApplicationNo()).isEqualTo("BA-20261225-aaaaaaaaaaaa");
        assertThat(loaded.getAmount()).isEqualByComparingTo("1000.00");
        assertThat(loaded.getStatus()).isEqualTo(ApplicationStatus.PENDING);
    }

    @Test
    void findByUserIdAndIdempotencyKeyHitsOnlyWithinUserScope() {
        repository.save(newApplication("BA-20261225-bbbbbbbbbbbb", 2001L, "shared-key", "fp-a"));
        repository.save(newApplication("BA-20261225-cccccccccccc", 2002L, "shared-key", "fp-b"));

        assertThat(repository.findByUserIdAndIdempotencyKey(2001L, "shared-key"))
                .get()
                .extracting(BusinessApplication::getApplicationNo)
                .isEqualTo("BA-20261225-bbbbbbbbbbbb");
        assertThat(repository.findByUserIdAndIdempotencyKey(2002L, "shared-key"))
                .get()
                .extracting(BusinessApplication::getApplicationNo)
                .isEqualTo("BA-20261225-cccccccccccc");
        assertThat(repository.findByUserIdAndIdempotencyKey(2001L, "unknown-key")).isEmpty();
    }

    @Test
    void idempotencyHitMissWhenNoRecord() {
        IdempotencyHit hit = repository.findIdempotencyHit(3001L, "miss-key", "fp-x");

        assertThat(hit.isMiss()).isTrue();
        assertThat(hit.isFingerprintMatch()).isFalse();
        assertThat(hit.application()).isEmpty();
    }

    @Test
    void idempotencyHitReplayWhenFingerprintMatches() {
        repository.save(newApplication("BA-20261225-dddddddddddd", 3002L, "replay-key", "fp-same"));

        IdempotencyHit hit = repository.findIdempotencyHit(3002L, "replay-key", "fp-same");

        assertThat(hit.isMiss()).isFalse();
        assertThat(hit.isFingerprintMatch()).isTrue();
        assertThat(hit.applicationOrThrow().getApplicationNo()).isEqualTo("BA-20261225-dddddddddddd");
    }

    @Test
    void idempotencyHitMismatchWhenFingerprintDiffers() {
        repository.save(newApplication("BA-20261225-eeeeeeeeeeee", 3003L, "mismatch-key", "fp-old"));

        IdempotencyHit hit = repository.findIdempotencyHit(3003L, "mismatch-key", "fp-new");

        assertThat(hit.isMiss()).isFalse();
        assertThat(hit.isFingerprintMatch()).isFalse();
        // Original record is preserved for the upper layer to map to 409
        assertThat(hit.applicationOrThrow().getApplicationNo()).isEqualTo("BA-20261225-eeeeeeeeeeee");
        assertThat(hit.applicationOrThrow().getRequestFingerprint()).isEqualTo("fp-old");
    }

    @Test
    void existsByApplicationNoReflectsPersistence() {
        assertThat(repository.existsByApplicationNo("BA-20261225-ffffffffffff")).isFalse();

        repository.save(newApplication("BA-20261225-ffffffffffff", 4001L, "exists-key", "fp-exists"));

        assertThat(repository.existsByApplicationNo("BA-20261225-ffffffffffff")).isTrue();
        assertThat(repository.existsByApplicationNo("BA-20261225-000000000000")).isFalse();
    }

    @Test
    void uniqueConstraintsRejectDuplicateApplicationNoAndDuplicateUserIdem() {
        repository.saveAndFlush(newApplication("BA-20261225-111111111111", 5001L, "uk-key", "fp-1"));

        // uk_application_no
        assertThatThrownBy(() -> repository.saveAndFlush(
                newApplication("BA-20261225-111111111111", 5002L, "other-key", "fp-2")))
                .isInstanceOf(DataIntegrityViolationException.class);

        // uk_user_idem: same user, same idempotency key, different application number
        assertThatThrownBy(() -> repository.saveAndFlush(
                newApplication("BA-20261225-222222222222", 5001L, "uk-key", "fp-3")))
                .isInstanceOf(DataIntegrityViolationException.class);

        // The failed flushes leave managed entities in the persistence context, so clear
        // it before counting: count() then reflects committed rows (1), not session state.
        // (@Transactional rolls the test back, so rows don't leak between test methods.)
        entityManager.clear();
        assertThat(repository.count()).isEqualTo(1L);
    }
}
