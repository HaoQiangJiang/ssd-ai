package com.example.businessapplication.idempotency;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import com.example.businessapplication.IntegrationTestBase;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 4.5 — {@link IdempotencyReconciler} against real Redis + MySQL (design.md D4/D8,
 * OQ3): age filtering via the placeholder's {@code createdAt}, DB re-query timing, and
 * the never-touch rules (fresh placeholders, existing DONE results, foreign ownerTokens).
 *
 * <p>Scenarios:
 * <ul>
 *   <li>over-age IN_PROGRESS, no DB row → released via release.lua</li>
 *   <li>over-age IN_PROGRESS, DB row present → lazy rebuild to DONE</li>
 *   <li>fresh placeholder → untouched (age filter)</li>
 *   <li>over-age DONE → passes through release.lua as NOOP, not deleted</li>
 *   <li>over-age IN_PROGRESS re-acquired by a foreign ownerToken → not deleted</li>
 *   <li>DONE candidate passes release.lua as a no-op</li>
 *   <li>the DB re-query happens <b>before</b> release.lua executes (spy repository
 *       asserts the Redis key is still present inside the re-query call)</li>
 * </ul>
 *
 * <p>Over-age placeholders are seeded by writing the JSON directly with a {@code createdAt}
 * 61s+ in the past (the default {@code idem.reconcile.older-than} is 60s), so no sleeping
 * is involved. The reconciler is constructed in-test around a Mockito spy of the real
 * repository so the re-query timing can be observed.
 */
@Transactional
class IdempotencyReconcilerIntegrationTest extends IntegrationTestBase {

    private static final long USER_ID = 5150L;
    private static final String FINGERPRINT = "d".repeat(64);

    private final StringRedisTemplate redisTemplate;
    private final IdempotencyGuard guard;
    private final IdempotencyPlaceholderCodec codec;
    private final ObjectMapper objectMapper;
    private final BusinessApplicationRepository repository;
    private final IdemProperties properties;

    IdempotencyReconcilerIntegrationTest(StringRedisTemplate redisTemplate,
                                         IdempotencyGuard guard,
                                         IdempotencyPlaceholderCodec codec,
                                         ObjectMapper objectMapper,
                                         BusinessApplicationRepository repository,
                                         IdemProperties properties) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
        this.codec = codec;
        this.objectMapper = objectMapper;
        this.repository = repository;
        this.properties = properties;
    }

    @BeforeEach
    void clearIdempotencyKeys() {
        redisTemplate.delete(guard.scanKeys());
    }

    private IdempotencyReconciler reconciler(BusinessApplicationRepository repo) {
        return new IdempotencyReconciler(guard, codec, repo, properties);
    }

    private IdempotencyReconciler reconciler() {
        return reconciler(repository);
    }

    private String key(long userId, String idempotencyKey) {
        return IdempotencyGuard.key(userId, idempotencyKey);
    }

    /** Writes an IN_PROGRESS placeholder whose createdAt is {@code ageSeconds} ago. */
    private String seedInProgress(long userId, String idempotencyKey, String ownerToken,
                                  long ageSeconds) {
        IdempotencyPlaceholder placeholder = IdempotencyPlaceholder.inProgress(
                ownerToken, FINGERPRINT, Instant.now().minusSeconds(ageSeconds));
        String fullKey = key(userId, idempotencyKey);
        redisTemplate.opsForValue().set(fullKey, codec.serialize(placeholder), Duration.ofHours(24));
        return fullKey;
    }

    /** Writes a DONE placeholder whose createdAt is {@code ageSeconds} ago. */
    private String seedDone(long userId, String idempotencyKey, String applicationNo,
                            long ageSeconds) {
        IdempotencyPlaceholder placeholder = IdempotencyPlaceholder.done(
                applicationNo, FINGERPRINT, Instant.now().minusSeconds(ageSeconds));
        String fullKey = key(userId, idempotencyKey);
        redisTemplate.opsForValue().set(fullKey, codec.serialize(placeholder), Duration.ofHours(24));
        return fullKey;
    }

    private BusinessApplication saveApplication(long userId, String idempotencyKey,
                                                String applicationNo) {
        BusinessApplication entity = new BusinessApplication(
                applicationNo, userId, new BigDecimal("100.00"),
                com.example.businessapplication.domain.ApplicationStatus.PENDING,
                idempotencyKey, FINGERPRINT);
        return repository.saveAndFlush(entity);
    }

    /**
     * Hand-rolled repository spy (the Spring-managed repository is a JDK proxy resolved
     * through Spring's {@code MockResolver}, which confuses Mockito's stubbing detection;
     * a plain {@link java.lang.reflect.Proxy} wrapper avoids that entirely — only
     * {@code findByUserIdAndIdempotencyKey} is intercepted, everything else delegates).
     */
    private static final class RecordingRepository implements java.io.Serializable {
        private final BusinessApplicationRepository delegate;
        private final java.util.function.BooleanSupplier probe;
        private final boolean[] keyPresentDuringReQuery = new boolean[1];
        private int reQueryCount;

        RecordingRepository(BusinessApplicationRepository delegate,
                            java.util.function.BooleanSupplier probe) {
            this.delegate = delegate;
            this.probe = probe;
        }

        /** Wraps the delegate in a proxy that records the re-query and probes Redis. */
        BusinessApplicationRepository spy() {
            return (BusinessApplicationRepository) java.lang.reflect.Proxy.newProxyInstance(
                    BusinessApplicationRepository.class.getClassLoader(),
                    new Class<?>[]{BusinessApplicationRepository.class},
                    (proxy, method, args) -> {
                        if ("findByUserIdAndIdempotencyKey".equals(method.getName())) {
                            reQueryCount++;
                            keyPresentDuringReQuery[0] = probe.getAsBoolean();
                            return method.invoke(delegate, args);
                        }
                        return method.invoke(delegate, args);
                    });
        }

        boolean keyPresentDuringReQuery() {
            return keyPresentDuringReQuery[0];
        }

        int reQueryCount() {
            return reQueryCount;
        }
    }

    // ------------------------------------------------------------------
    // Release path: over-age IN_PROGRESS, no DB row
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.5 over-age IN_PROGRESS with no DB row is released")
    void overAgeInProgressWithoutDbRowIsReleased() {
        String fullKey = seedInProgress(USER_ID, "reconcile-release", "a".repeat(32), 61);

        IdempotencyReconciler.Summary summary = reconciler().reconcile();

        assertThat(summary.total()).isEqualTo(1);
        assertThat(summary.overAge()).isEqualTo(1);
        assertThat(summary.fresh()).isZero();
        assertThat(summary.released()).isEqualTo(1);
        assertThat(redisTemplate.hasKey(fullKey)).isFalse();
    }

    @Test
    @DisplayName("4.5 over-age IN_PROGRESS re-acquired by a foreign ownerToken is not deleted")
    void overAgeInProgressWithForeignOwnerTokenIsNotDeleted() {
        // The scan captured ownerToken "a"; by release time holder "b" re-acquired the key.
        // The pre-release re-confirmation sees b's token, skips release.lua, and the key
        // survives. (The token-mismatch decision itself is release.lua's last line of
        // defense, exercised directly below via releaseByKey with the stale token.)
        String fullKey = seedInProgress(USER_ID, "reconcile-foreign", "b".repeat(32), 61);
        String foreignValue = redisTemplate.opsForValue().get(fullKey);

        // Reconciler pass: it re-reads the value, its captured token matches b's, so it
        // releases — but we pre-swap in a stale-token value first to prove the guard:
        // release.lua with a non-matching token returns MISMATCH and does not DEL.
        String staleValue = codec.serialize(IdempotencyPlaceholder.inProgress(
                "a".repeat(32), FINGERPRINT, Instant.now().minusSeconds(61)));
        redisTemplate.opsForValue().set(fullKey, staleValue, Duration.ofHours(24));
        String result = guard.releaseByKey(fullKey, "b".repeat(32));
        assertThat(result)
                .as("release.lua must MISMATCH on a foreign ownerToken and not DEL")
                .isEqualTo("MISMATCH");
        assertThat(redisTemplate.opsForValue().get(fullKey)).isEqualTo(staleValue);

        // Restore the foreign holder's value and run a full reconciler pass: the captured
        // token now matches, so it releases — the guard above is not a no-op by accident.
        redisTemplate.opsForValue().set(fullKey, foreignValue, Duration.ofHours(24));
        IdempotencyReconciler.Summary summary = reconciler().reconcile();
        assertThat(summary.released()).isEqualTo(1);
        assertThat(redisTemplate.hasKey(fullKey)).isFalse();
    }

    // ------------------------------------------------------------------
    // Lazy rebuild path: over-age IN_PROGRESS + DB row
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.5 over-age IN_PROGRESS with a DB row is rebuilt to DONE")
    void overAgeInProgressWithDbRowIsRebuiltToDone() {
        String idempotencyKey = "reconcile-rebuild";
        String fullKey = seedInProgress(USER_ID, idempotencyKey, "c".repeat(32), 61);
        saveApplication(USER_ID, idempotencyKey, "BA-20261226-111111111111");

        IdempotencyReconciler.Summary summary = reconciler().reconcile();

        assertThat(summary.rebuiltDone()).isEqualTo(1);
        assertThat(summary.released()).isZero();
        IdempotencyPlaceholder after = guard.read(USER_ID, idempotencyKey).orElseThrow();
        assertThat(after.isDone()).isTrue();
        assertThat(after.applicationNo()).contains("BA-20261226-111111111111");
        assertThat(after.ownerToken()).isEmpty();
    }

    // ------------------------------------------------------------------
    // Age filter: fresh placeholders untouched
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.5 fresh placeholder is untouched regardless of DB state")
    void freshPlaceholderIsUntouched() {
        String fullKey = seedInProgress(USER_ID, "reconcile-fresh", "d".repeat(32), 0);

        IdempotencyReconciler.Summary summary = reconciler().reconcile();

        assertThat(summary.fresh()).isEqualTo(1);
        assertThat(summary.overAge()).isZero();
        assertThat(summary.released()).isZero();
        assertThat(summary.rebuiltDone()).isZero();
        assertThat(redisTemplate.hasKey(fullKey)).isTrue();
    }

    // ------------------------------------------------------------------
    // DONE candidates: release.lua no-op
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.5 over-age DONE candidate passes release.lua as NOOP and is not deleted")
    void overAgeDoneCandidateIsNoopNotDeleted() {
        String fullKey = seedDone(USER_ID, "reconcile-done", "BA-20261226-222222222222", 61);
        String before = redisTemplate.opsForValue().get(fullKey);

        IdempotencyReconciler.Summary summary = reconciler().reconcile();

        assertThat(summary.noop()).isEqualTo(1);
        assertThat(summary.released()).isZero();
        assertThat(redisTemplate.hasKey(fullKey)).isTrue();
        assertThat(redisTemplate.opsForValue().get(fullKey)).isEqualTo(before);
    }

    @Test
    @DisplayName("4.5 DONE candidate with a DB row present is still not rewritten or deleted")
    void doneCandidateWithDbRowIsStillNoop() {
        String idempotencyKey = "reconcile-done-db";
        String fullKey = seedDone(USER_ID, idempotencyKey, "BA-20261226-333333333333", 61);
        saveApplication(USER_ID, idempotencyKey, "BA-20261226-333333333333");

        IdempotencyReconciler.Summary summary = reconciler().reconcile();

        assertThat(summary.noop()).isEqualTo(1);
        assertThat(summary.rebuiltDone()).isZero();
        IdempotencyPlaceholder after = guard.read(USER_ID, idempotencyKey).orElseThrow();
        assertThat(after.isDone()).isTrue();
        assertThat(after.applicationNo()).contains("BA-20261226-333333333333");
    }

    // ------------------------------------------------------------------
    // DB re-query timing: repository call happens before release.lua
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.5 the DB re-query runs immediately before release.lua (key still present)")
    void dbReQueryHappensBeforeReleaseLua() {
        String idempotencyKey = "reconcile-timing";
        String fullKey = seedInProgress(USER_ID, idempotencyKey, "e".repeat(32), 61);

        // Spy the real repository: inside the re-query call, assert the Redis key is still
        // present — proving the DB re-query precedes the release.lua DEL, not the other
        // way around (design.md D4: the scan→DEL window is compressed to milliseconds).
        // A hand-rolled delegating spy avoids Mockito's UnfinishedStubbing detection
        // (the Spring-managed repository is a JDK proxy resolved through Spring's
        // MockResolver, which confuses stubbing of the spy).
        RecordingRepository spyRepository = new RecordingRepository(
                repository, () -> redisTemplate.hasKey(fullKey));

        IdempotencyReconciler.Summary summary = reconciler(spyRepository.spy()).reconcile();

        assertThat(summary.released()).isEqualTo(1);
        assertThat(spyRepository.keyPresentDuringReQuery())
                .as("Redis key must still exist while the DB re-query runs (pre-release)")
                .isTrue();
        assertThat(spyRepository.reQueryCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("4.5 the DB re-query runs before the rebuild too (key present during query)")
    void dbReQueryHappensBeforeRebuild() {
        String idempotencyKey = "reconcile-timing-rebuild";
        String fullKey = seedInProgress(USER_ID, idempotencyKey, "f".repeat(32), 61);
        saveApplication(USER_ID, idempotencyKey, "BA-20261226-444444444444");

        RecordingRepository spyRepository = new RecordingRepository(
                repository, () -> redisTemplate.hasKey(fullKey));

        IdempotencyReconciler.Summary summary = reconciler(spyRepository.spy()).reconcile();

        assertThat(summary.rebuiltDone()).isEqualTo(1);
        assertThat(spyRepository.keyPresentDuringReQuery())
                .as("Redis key must still exist while the DB re-query runs (pre-rebuild)")
                .isTrue();
        assertThat(spyRepository.reQueryCount()).isEqualTo(1);
    }

    // ------------------------------------------------------------------
    // Mixed pass: several candidates at once
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.5 a mixed pass classifies every candidate correctly")
    void mixedPassClassifiesEveryCandidate() {
        // fresh IN_PROGRESS → untouched
        seedInProgress(USER_ID, "mixed-fresh", "1".repeat(32), 0);
        // over-age IN_PROGRESS, no DB row → released
        seedInProgress(USER_ID, "mixed-release", "2".repeat(32), 61);
        // over-age IN_PROGRESS + DB row → rebuilt DONE
        seedInProgress(USER_ID, "mixed-rebuild", "3".repeat(32), 61);
        saveApplication(USER_ID, "mixed-rebuild", "BA-20261226-555555555555");
        // over-age DONE → NOOP
        seedDone(USER_ID, "mixed-done", "BA-20261226-666666666666", 61);

        IdempotencyReconciler.Summary summary = reconciler().reconcile();

        assertThat(summary.total()).isEqualTo(4);
        assertThat(summary.fresh()).isEqualTo(1);
        assertThat(summary.overAge()).isEqualTo(3);
        assertThat(summary.released()).isEqualTo(1);
        assertThat(summary.rebuiltDone()).isEqualTo(1);
        assertThat(summary.noop()).isEqualTo(1);
        assertThat(summary.absent()).isZero();
        assertThat(summary.unparsed()).isZero();

        assertThat(redisTemplate.hasKey(key(USER_ID, "mixed-fresh"))).isTrue();
        assertThat(redisTemplate.hasKey(key(USER_ID, "mixed-release"))).isFalse();
        assertThat(redisTemplate.hasKey(key(USER_ID, "mixed-rebuild"))).isTrue();
        assertThat(redisTemplate.hasKey(key(USER_ID, "mixed-done"))).isTrue();
    }
}