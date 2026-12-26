package com.example.businessapplication.service;

import java.math.BigDecimal;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.example.businessapplication.IntegrationTestBase;
import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.exception.IdempotencyPayloadMismatchException;
import com.example.businessapplication.idempotency.IdemProperties;
import com.example.businessapplication.idempotency.IdempotencyGuard;
import com.example.businessapplication.idempotency.IdempotencyProbe;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.StringRedisTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

/**
 * Task 5.4 — the submission flow end-to-end against real MySQL + Redis
 * (Testcontainers via {@link IntegrationTestBase}), cases ①–④ of the task spec:
 *
 * <ol>
 *   <li>first submit → PENDING row, {@code BA-yyyyMMdd-12hex} number, Redis placeholder
 *       backfilled to DONE with the applicationNo in the JSON</li>
 *   <li>same (userId, key), same amount ({@code 100.0} ≡ {@code 100.00} fingerprint) →
 *       replay: same applicationNo, still one row</li>
 *   <li>same (userId, key), different amount →
 *       {@link IdempotencyPayloadMismatchException}, still one row</li>
 *   <li>two users sharing one key → both succeed independently, different applicationNos,
 *       two rows</li>
 * </ol>
 *
 * <p>The inner {@code REQUIRES_NEW} transaction commits on its own connection, so rows
 * survive any test-managed rollback — and a {@code @Transactional} test method would pin a
 * REPEATABLE READ snapshot that hides those commits. The test therefore runs <b>without</b>
 * a test transaction: {@code @BeforeEach} scrubs the table and all {@code idem:*} keys
 * (same pattern as {@code IdempotencyGuardIntegrationTest}), and each test's assertions
 * run against the committed state.
 */
class ApplicationSubmitServiceIntegrationTest extends IntegrationTestBase {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ApplicationSubmitService submitService;
    private final BusinessApplicationRepository repository;
    private final IdempotencyGuard guard;
    private final StringRedisTemplate redisTemplate;

    ApplicationSubmitServiceIntegrationTest(ApplicationSubmitService submitService,
                                             BusinessApplicationRepository repository,
                                             IdempotencyGuard guard,
                                             StringRedisTemplate redisTemplate) {
        this.submitService = submitService;
        this.repository = repository;
        this.guard = guard;
        this.redisTemplate = redisTemplate;
    }

    @BeforeEach
    void clearState() {
        List<String> keys = guard.scanKeys();
        if (!keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
        // REQUIRES_NEW commits escape any test rollback, so scrub the table directly.
        repository.deleteAll();
    }

    @Test
    @DisplayName("① first submit: PENDING row, BA- number format, Redis backfilled to DONE")
    void firstSubmitPersistsApplicationAndBackfillsRedis() throws Exception {
        BusinessApplication result = submitService.submit(
                1001L, new BigDecimal("100.00"), "key-int-1");

        // DB side
        assertThat(result.getApplicationNo())
                .matches("BA-\\d{8}-[0-9a-f]{12}");
        assertThat(result.getStatus()).isEqualTo(ApplicationStatus.PENDING);
        assertThat(result.getUserId()).isEqualTo(1001L);
        assertThat(result.getAmount()).isEqualByComparingTo("100.00");
        assertThat(repository.findByUserIdAndIdempotencyKey(1001L, "key-int-1"))
                .map(BusinessApplication::getApplicationNo)
                .contains(result.getApplicationNo());
        assertThat(repository.count()).isEqualTo(1);

        // Redis side: placeholder backfilled to DONE with the applicationNo
        String value = redisTemplate.opsForValue().get(IdempotencyGuard.key(1001L, "key-int-1"));
        assertThat(value).isNotNull();
        JsonNode json = MAPPER.readTree(value);
        assertThat(json.get("status").asText()).isEqualTo("DONE");
        assertThat(json.get("applicationNo").asText()).isEqualTo(result.getApplicationNo());
        assertThat(json.get("fingerprint").asText())
                .isEqualTo(ApplicationSubmitService.fingerprintOf(new BigDecimal("100.00")));
    }

    @Test
    @DisplayName("② replay: same user+key, 100.0 ≡ 100.00 → same applicationNo, one row")
    void sameUserAndKeyWithEquivalentAmountReplays() {
        BusinessApplication first = submitService.submit(
                1002L, new BigDecimal("100.00"), "key-int-2");
        BusinessApplication replay = submitService.submit(
                1002L, new BigDecimal("100.0"), "key-int-2");

        assertThat(replay.getApplicationNo()).isEqualTo(first.getApplicationNo());
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("③ mismatch: same user+key, different amount → PAYLOAD_MISMATCH, one row")
    void sameUserAndKeyWithDifferentAmountThrowsMismatch() {
        submitService.submit(1003L, new BigDecimal("100.00"), "key-int-3");

        // The replay may come from the Redis placeholder or the DB lookup depending on
        // backfill state, so assert the error code, not the message wording.
        assertThatThrownBy(() -> submitService.submit(
                1003L, new BigDecimal("250.00"), "key-int-3"))
                .isInstanceOf(IdempotencyPayloadMismatchException.class)
                .extracting(t -> ((IdempotencyPayloadMismatchException) t).getCode())
                .isEqualTo("IDEMPOTENCY_PAYLOAD_MISMATCH");

        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("④ two users sharing one key: both succeed, different numbers, two rows")
    void twoUsersSharingOneKeyAreIndependent() {
        BusinessApplication alice = submitService.submit(
                2001L, new BigDecimal("100.00"), "shared-key");
        BusinessApplication bob = submitService.submit(
                2002L, new BigDecimal("100.00"), "shared-key");

        assertThat(alice.getApplicationNo()).isNotEqualTo(bob.getApplicationNo());
        assertThat(repository.count()).isEqualTo(2);
        assertThat(repository.findByUserIdAndIdempotencyKey(2001L, "shared-key"))
                .map(BusinessApplication::getApplicationNo).contains(alice.getApplicationNo());
        assertThat(repository.findByUserIdAndIdempotencyKey(2002L, "shared-key"))
                .map(BusinessApplication::getApplicationNo).contains(bob.getApplicationNo());
    }

    @Autowired
    private ApplicationSubmitTxService realTxService;

    @Autowired
    private IdemProperties idemProperties;

    @Test
    @DisplayName("⑤ 5.2 DB-only convergence on REAL uk_user_idem unique constraint violation")
    void realUniqueConstraintConvergesToWinnerRow() {
        String key = "db-only-real-uk";
        Long userId = 1006L;
        BusinessApplication winner = repository.saveAndFlush(new BusinessApplication(
                "BA-20261226-aaaaaaaaaaaa", userId, new BigDecimal("100.00"),
                ApplicationStatus.PENDING, key,
                ApplicationSubmitService.fingerprintOf(new BigDecimal("100.00"))));

        // Simulate Redis being unreachable (strict=false degrade path)
        IdempotencyGuard downGuard = Mockito.mock(IdempotencyGuard.class);
        when(downGuard.tryAcquire(anyLong(), anyString(), anyString()))
                .thenReturn(IdempotencyProbe.unavailable());
        ApplicationSubmitService dbOnlyService =
                new ApplicationSubmitService(downGuard, realTxService, repository, idemProperties);

        BusinessApplication converged =
                dbOnlyService.submit(userId, new BigDecimal("100.0"), key);

        assertThat(converged.getApplicationNo()).isEqualTo(winner.getApplicationNo());
        assertThat(repository.count()).isEqualTo(1);

        // Same slot with a different payload → mismatch, still never a 500
        assertThatThrownBy(() ->
                dbOnlyService.submit(userId, new BigDecimal("200.00"), key))
                .isInstanceOf(IdempotencyPayloadMismatchException.class);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("⑥ 5.3 DB failure releases placeholder so same key retry succeeds")
    void dbFailureReleasesPlaceholderAndRetrySucceeds() {
        String key = "fail-retry-key";
        Long userId = 1007L;
        ApplicationSubmitTxService flakyTx = Mockito.mock(ApplicationSubmitTxService.class);
        when(flakyTx.submitInNewTransaction(eq(userId), Mockito.any(), eq(key), anyString()))
                .thenThrow(new DataIntegrityViolationException("simulated non-retryable DB error"))
                .thenAnswer(inv -> realTxService.submitInNewTransaction(
                        inv.getArgument(0), inv.getArgument(1),
                        inv.getArgument(2), inv.getArgument(3)));
        ApplicationSubmitService service =
                new ApplicationSubmitService(guard, flakyTx, repository, idemProperties);

        assertThatThrownBy(() ->
                service.submit(userId, new BigDecimal("88.00"), key))
                .isInstanceOf(DataIntegrityViolationException.class);

        // Placeholder must have been released by release.lua, not left IN_PROGRESS
        assertThat(redisTemplate.opsForValue().get(IdempotencyGuard.key(userId, key))).isNull();
        assertThat(repository.count()).isEqualTo(0);

        // Retrying with the same key succeeds (201 semantics)
        BusinessApplication retried = service.submit(userId, new BigDecimal("88.00"), key);
        assertThat(retried.getApplicationNo()).matches("BA-\\d{8}-[0-9a-f]{12}");
        assertThat(repository.count()).isEqualTo(1);
        assertThat(guard.read(userId, key)
                .map(p -> p.isDone() && p.applicationNo().orElse("").equals(retried.getApplicationNo()))
                .orElse(false)).isTrue();
    }

    @Test
    @DisplayName("⑦ 5.4 two concurrent threads with same key → one row, same applicationNo")
    void concurrentSubmitsWithSameKeyCreateSingleRecord() throws Exception {
        String key = "concurrent-key-5-4";
        Long userId = 1008L;
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch startGate = new CountDownLatch(1);
        try {
            Future<BusinessApplication> f1 = pool.submit(() -> {
                startGate.await(2, TimeUnit.SECONDS);
                return submitService.submit(userId, new BigDecimal("123.45"), key);
            });
            Future<BusinessApplication> f2 = pool.submit(() -> {
                startGate.await(2, TimeUnit.SECONDS);
                return submitService.submit(userId, new BigDecimal("123.45"), key);
            });
            startGate.countDown();

            BusinessApplication r1 = f1.get(15, TimeUnit.SECONDS);
            BusinessApplication r2 = f2.get(15, TimeUnit.SECONDS);

            assertThat(r1.getApplicationNo()).isEqualTo(r2.getApplicationNo());
            assertThat(repository.count()).isEqualTo(1);
            assertThat(repository.findByUserIdAndIdempotencyKey(userId, key))
                    .map(BusinessApplication::getApplicationNo)
                    .contains(r1.getApplicationNo());
        } finally {
            pool.shutdownNow();
        }
    }
}