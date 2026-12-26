package com.example.businessapplication.service;

import com.example.businessapplication.domain.ApplicationNoGenerator;
import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.exception.ApplicationNumberExhaustedException;
import com.example.businessapplication.exception.IdempotencyInProgressException;
import com.example.businessapplication.exception.IdempotencyPayloadMismatchException;
import com.example.businessapplication.idempotency.IdemProperties;
import com.example.businessapplication.idempotency.IdempotencyGuard;
import com.example.businessapplication.idempotency.IdempotencyPlaceholder;
import com.example.businessapplication.idempotency.IdempotencyProbe;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import com.example.businessapplication.repository.IdempotencyHit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;

import java.math.BigDecimal;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tasks 5.1–5.4 — the coordinator against pure Mockito doubles (no Spring context, no
 * containers): fingerprint normalization (D2), the three probe outcomes (D4), the exception
 * family routing and key-name discrimination (D5), and both bounded waits (D5/OQ4, D6).
 *
 * <p>{@link ApplicationSubmitTxService} is a mock, so "the retry loop lives in the coordinator"
 * is asserted directly: N {@code uk_application_no} collisions must produce exactly N
 * cross-bean calls, not an internal loop inside the TxService.
 *
 * <p>The wait timings are injected through the package-private constructor so the IN_PROGRESS
 * timeout case costs milliseconds instead of the production 3s.
 */
class ApplicationSubmitServiceTest {

    private static final long USER_ID = 42L;
    private static final String KEY = "key-abc";
    private static final String FINGERPRINT = ApplicationSubmitService.fingerprintOf(new BigDecimal("100.00"));
    private static final String OTHER_FINGERPRINT = ApplicationSubmitService.fingerprintOf(new BigDecimal("200.00"));
    private static final String OWNER_TOKEN = "a".repeat(32);
    private static final String APPLICATION_NO = "BA-20261226-a1b2c3d4e5f6";

    private IdempotencyGuard guard;
    private ApplicationSubmitTxService txService;
    private BusinessApplicationRepository repository;

    private IdemProperties properties() {
        return new IdemProperties(null, null, null, new IdemProperties.DbOnly(3));
    }

    private ApplicationSubmitService service() {
        return new ApplicationSubmitService(guard, txService, repository, properties());
    }

    /** Short-budget service so the IN_PROGRESS timeout case finishes in milliseconds. */
    private ApplicationSubmitService fastService() {
        return new ApplicationSubmitService(guard, txService, repository, properties(),
                10_000_000L, 2_000_000L, 4_000_000L, 2_000_000L);
    }

    @BeforeEach
    void setUp() {
        guard = mock(IdempotencyGuard.class);
        txService = mock(ApplicationSubmitTxService.class);
        repository = mock(BusinessApplicationRepository.class);
    }

    private BusinessApplication application(String applicationNo, String fingerprint) {
        return new BusinessApplication(applicationNo, USER_ID, new BigDecimal("100.00"),
                ApplicationStatus.PENDING, KEY, fingerprint);
    }

    private void stubAcquired() {
        when(guard.tryAcquire(USER_ID, KEY, FINGERPRINT))
                .thenReturn(IdempotencyProbe.acquired(OWNER_TOKEN));
    }

    private void stubExisting(IdempotencyPlaceholder placeholder) {
        when(guard.tryAcquire(USER_ID, KEY, FINGERPRINT))
                .thenReturn(IdempotencyProbe.existing(placeholder));
    }

    private void stubUnavailable() {
        when(guard.tryAcquire(USER_ID, KEY, FINGERPRINT))
                .thenReturn(IdempotencyProbe.unavailable());
    }

    private void stubHit(IdempotencyHit hit) {
        when(repository.findIdempotencyHit(USER_ID, KEY, FINGERPRINT)).thenReturn(hit);
    }

    private void stubInsert(BusinessApplication saved) {
        when(txService.submitInNewTransaction(eq(USER_ID), any(BigDecimal.class), eq(KEY), eq(FINGERPRINT)))
                .thenReturn(saved);
    }

    private static DuplicateKeyException duplicate(String constraint) {
        return new DuplicateKeyException("Duplicate entry 'x' for key '" + constraint + "'");
    }

    // ------------------------------------------------------------- ① fingerprint (D2)

    @Test
    @DisplayName("D2: 100 / 100.0 / 100.00 normalize to the same fingerprint, 100.01 differs")
    void fingerprintIsScaleEquivalent() {
        String from100 = ApplicationSubmitService.fingerprintOf(new BigDecimal("100"));
        String from1000 = ApplicationSubmitService.fingerprintOf(new BigDecimal("100.0"));
        String from10000 = ApplicationSubmitService.fingerprintOf(new BigDecimal("100.00"));

        assertThat(from100).isEqualTo(from1000).isEqualTo(from10000).isEqualTo(FINGERPRINT);
        assertThat(ApplicationSubmitService.fingerprintOf(new BigDecimal("100.01"))).isNotEqualTo(FINGERPRINT);
    }

    @Test
    @DisplayName("D2: fingerprint is 64 lowercase hex chars over \"v1:\" + scale-2 amount")
    void fingerprintIsGoldenSha256OfV1Prefix() {
        // SHA-256 of the UTF-8 bytes of "v1:100.00"
        assertThat(FINGERPRINT)
                .hasSize(64)
                .matches("[0-9a-f]{64}")
                .isEqualTo("8067caafd9e59ff3c4a63eff15dabfe97318cc8424ba3b01fb75a67b70c2fe71");
    }

    // ------------------------------------------------------------- ② DONE placeholder

    @Test
    @DisplayName("D4: DONE with the same fingerprint replays the original application")
    void donePlaceholderReplays() {
        BusinessApplication original = application(APPLICATION_NO, FINGERPRINT);
        stubExisting(IdempotencyPlaceholder.done(APPLICATION_NO, FINGERPRINT, Instant.now()));
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        BusinessApplication result = service().submit(USER_ID, new BigDecimal("100.00"), KEY);

        assertThat(result).isSameAs(original);
        assertThat(result.getApplicationNo()).isEqualTo(APPLICATION_NO);
        verify(txService, never()).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
        verify(guard, never()).backfill(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("D2: DONE placeholder with a different fingerprint → 409 mismatch")
    void donePlaceholderWithDifferentFingerprintIsMismatch() {
        stubExisting(IdempotencyPlaceholder.done(APPLICATION_NO, OTHER_FINGERPRINT, Instant.now()));

        assertThatThrownBy(() -> service().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(IdempotencyPayloadMismatchException.class)
                .extracting(t -> ((IdempotencyPayloadMismatchException) t).getCode())
                .isEqualTo(IdempotencyPayloadMismatchException.CODE);
        verify(txService, never()).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("D2: DB record found under a DONE placeholder but with another fingerprint → mismatch")
    void donePlaceholderButDbRecordDiffers() {
        BusinessApplication original = application(APPLICATION_NO, OTHER_FINGERPRINT);
        stubExisting(IdempotencyPlaceholder.done(APPLICATION_NO, FINGERPRINT, Instant.now()));
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        assertThatThrownBy(() -> service().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(IdempotencyPayloadMismatchException.class);
    }

    // ------------------------------------------------------------- ③ IN_PROGRESS wait

    @Test
    @DisplayName("D4/D6: IN_PROGRESS placeholder, record appears while polling → replay")
    void inProgressWaitFindsRecord() {
        stubExisting(IdempotencyPlaceholder.inProgress("b".repeat(32), FINGERPRINT, Instant.now()));
        BusinessApplication original = application(APPLICATION_NO, FINGERPRINT);
        when(repository.findIdempotencyHit(USER_ID, KEY, FINGERPRINT))
                .thenReturn(IdempotencyHit.miss())
                .thenReturn(IdempotencyHit.of(original, FINGERPRINT));

        BusinessApplication result = service().submit(USER_ID, new BigDecimal("100.00"), KEY);

        assertThat(result).isSameAs(original);
        verify(repository, times(2)).findIdempotencyHit(USER_ID, KEY, FINGERPRINT);
    }

    @Test
    @DisplayName("D6: IN_PROGRESS wait expires → 409 IDEMPOTENCY_IN_PROGRESS with Retry-After 1")
    void inProgressWaitTimesOut() {
        stubExisting(IdempotencyPlaceholder.inProgress("b".repeat(32), FINGERPRINT, Instant.now()));
        stubHit(IdempotencyHit.miss());

        long startedAt = System.nanoTime();
        assertThatThrownBy(() -> fastService().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(IdempotencyInProgressException.class)
                .extracting(t -> ((IdempotencyInProgressException) t).getRetryAfterSeconds())
                .isEqualTo(1);

        assertThat((System.nanoTime() - startedAt) / 1_000_000L).isLessThan(1_000L);
        verify(txService, never()).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
    }

    // ------------------------------------------------------------- ④ ACQUIRED happy path

    @Test
    @DisplayName("D4/D5: ACQUIRED → one insert round, then backfill DONE, no release")
    void acquiredInsertsAndBackfills() {
        BusinessApplication saved = application(APPLICATION_NO, FINGERPRINT);
        stubAcquired();
        stubInsert(saved);
        when(guard.doneJson(APPLICATION_NO, FINGERPRINT)).thenReturn("{\"status\":\"DONE\"}");
        when(guard.backfill(USER_ID, KEY, OWNER_TOKEN, "{\"status\":\"DONE\"}")).thenReturn("OK");

        BusinessApplication result = service().submit(USER_ID, new BigDecimal("100.00"), KEY);

        assertThat(result).isSameAs(saved);
        verify(txService, times(1)).submitInNewTransaction(USER_ID, new BigDecimal("100.00"), KEY, FINGERPRINT);
        verify(guard, times(1)).backfill(USER_ID, KEY, OWNER_TOKEN, "{\"status\":\"DONE\"}");
        verify(guard, never()).release(anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("OQ2: backfill returning null only logs — the response is still the saved entity")
    void backfillFailureDoesNotAffectResponse() {
        BusinessApplication saved = application(APPLICATION_NO, FINGERPRINT);
        stubAcquired();
        stubInsert(saved);
        when(guard.doneJson(APPLICATION_NO, FINGERPRINT)).thenReturn("{\"status\":\"DONE\"}");
        when(guard.backfill(USER_ID, KEY, OWNER_TOKEN, "{\"status\":\"DONE\"}")).thenReturn(null);

        assertThat(service().submit(USER_ID, new BigDecimal("100.00"), KEY)).isSameAs(saved);
        verify(guard, never()).release(anyLong(), anyString(), anyString());
    }

    // ------------------------------------------------------------- ⑤ number retry loop

    @Test
    @DisplayName("D3/OQ5: two uk_application_no collisions then success → 3 rounds, backfill once")
    void numberRetrySucceedsOnThirdAttempt() {
        BusinessApplication saved = application(APPLICATION_NO, FINGERPRINT);
        stubAcquired();
        when(txService.submitInNewTransaction(eq(USER_ID), any(BigDecimal.class), eq(KEY), eq(FINGERPRINT)))
                .thenThrow(duplicate("uk_application_no"))
                .thenThrow(duplicate("uk_application_no"))
                .thenReturn(saved);
        when(guard.doneJson(APPLICATION_NO, FINGERPRINT)).thenReturn("{}");
        when(guard.backfill(eq(USER_ID), eq(KEY), eq(OWNER_TOKEN), anyString())).thenReturn("OK");

        assertThat(service().submit(USER_ID, new BigDecimal("100.00"), KEY)).isSameAs(saved);
        verify(txService, times(3)).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
        verify(guard, times(1)).backfill(eq(USER_ID), eq(KEY), eq(OWNER_TOKEN), anyString());
        verify(guard, never()).release(anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("OQ5: three uk_application_no collisions → 500 INTERNAL_ERROR, 3 rounds, released not backfilled")
    void numberRetryExhausts() {
        stubAcquired();
        when(txService.submitInNewTransaction(anyLong(), any(), anyString(), anyString()))
                .thenThrow(duplicate("uk_application_no"));

        assertThatThrownBy(() -> service().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(ApplicationNumberExhaustedException.class)
                .extracting(t -> ((ApplicationNumberExhaustedException) t).getCode())
                .isEqualTo(ApplicationNumberExhaustedException.CODE);

        verify(txService, times(ApplicationNoGenerator.MAX_ATTEMPTS))
                .submitInNewTransaction(anyLong(), any(), anyString(), anyString());
        verify(guard, times(1)).release(USER_ID, KEY, OWNER_TOKEN);
        verify(guard, never()).backfill(anyLong(), anyString(), anyString(), anyString());
    }

    // ------------------------------------------------------------- ⑥ uk_user_idem routing

    @Test
    @DisplayName("D5: uk_user_idem conflict converges without burning a number → replay")
    void userIdemConflictConvergesToReplay() {
        BusinessApplication original = application(APPLICATION_NO, FINGERPRINT);
        stubAcquired();
        when(txService.submitInNewTransaction(anyLong(), any(), anyString(), anyString()))
                .thenThrow(duplicate("uk_user_idem"));
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        assertThat(service().submit(USER_ID, new BigDecimal("100.00"), KEY)).isSameAs(original);
        verify(txService, times(1)).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("D5: uk_user_idem conflict, stored record has another fingerprint → mismatch")
    void userIdemConflictConvergesToMismatch() {
        BusinessApplication original = application(APPLICATION_NO, OTHER_FINGERPRINT);
        stubAcquired();
        when(txService.submitInNewTransaction(anyLong(), any(), anyString(), anyString()))
                .thenThrow(duplicate("uk_user_idem"));
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        assertThatThrownBy(() -> service().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(IdempotencyPayloadMismatchException.class);
    }

    @Test
    @DisplayName("OQ4: uk_user_idem conflict, record never appears → 409 IN_PROGRESS, never a 500")
    void userIdemConflictWaitTimesOut() {
        stubAcquired();
        when(txService.submitInNewTransaction(anyLong(), any(), anyString(), anyString()))
                .thenThrow(duplicate("uk_user_idem"));
        stubHit(IdempotencyHit.miss());

        assertThatThrownBy(() -> service().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(IdempotencyInProgressException.class)
                .extracting(t -> ((IdempotencyInProgressException) t).getRetryAfterSeconds())
                .isEqualTo(1);
        // 1 immediate recheck + 3 bounded waits from idem.db-only.wait-limit
        verify(repository, times(4)).findIdempotencyHit(USER_ID, KEY, FINGERPRINT);
    }

    // ------------------------------------------------------------- ⑦ other families

    @Test
    @DisplayName("D5: DataAccessException outside the four families is rethrown and the placeholder released")
    void nonFamilyDataAccessExceptionIsRethrown() {
        stubAcquired();
        when(txService.submitInNewTransaction(anyLong(), any(), anyString(), anyString()))
                .thenThrow(new DataIntegrityViolationException("not null"));

        assertThatThrownBy(() -> service().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("not null");
        verify(txService, times(1)).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
        verify(guard, times(1)).release(USER_ID, KEY, OWNER_TOKEN);
        verify(guard, never()).backfill(anyLong(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("D5: CannotAcquireLockException (1205) with no key name → convergence, not a 500")
    void lockTimeoutFamilyConverges() {
        BusinessApplication original = application(APPLICATION_NO, FINGERPRINT);
        stubAcquired();
        when(txService.submitInNewTransaction(anyLong(), any(), anyString(), anyString()))
                .thenThrow(new CannotAcquireLockException("Lock wait timeout exceeded"));
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        assertThat(service().submit(USER_ID, new BigDecimal("100.00"), KEY)).isSameAs(original);
        verify(txService, times(1)).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
    }

    // ------------------------------------------------------------- ⑧ Redis unavailable

    @Test
    @DisplayName("D4: UNAVAILABLE → DB-only insert, no backfill and no release")
    void unavailableInsertsViaDbOnly() {
        BusinessApplication saved = application(APPLICATION_NO, FINGERPRINT);
        stubUnavailable();
        stubHit(IdempotencyHit.miss());
        stubInsert(saved);

        assertThat(service().submit(USER_ID, new BigDecimal("100.00"), KEY)).isSameAs(saved);
        verify(txService, times(1)).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
        verify(guard, never()).backfill(anyLong(), anyString(), anyString(), anyString());
        verify(guard, never()).release(anyLong(), anyString(), anyString());
    }

    @Test
    @DisplayName("D4: UNAVAILABLE but the DB already holds the record → replay without inserting")
    void unavailableReplaysExistingRecord() {
        BusinessApplication original = application(APPLICATION_NO, FINGERPRINT);
        stubUnavailable();
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        assertThat(service().submit(USER_ID, new BigDecimal("100.00"), KEY)).isSameAs(original);
        verify(txService, never()).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("D4: UNAVAILABLE, DB record with another fingerprint → mismatch")
    void unavailableReplaysMismatch() {
        BusinessApplication original = application(APPLICATION_NO, OTHER_FINGERPRINT);
        stubUnavailable();
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        assertThatThrownBy(() -> service().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(IdempotencyPayloadMismatchException.class);
        verify(txService, never()).submitInNewTransaction(anyLong(), any(), anyString(), anyString());
    }

    @Test
    @DisplayName("D5: DONE placeholder whose DB record vanished falls back to the bounded wait")
    void donePlaceholderWithoutDbRecordWaits() {
        stubExisting(IdempotencyPlaceholder.done(APPLICATION_NO, FINGERPRINT, Instant.now()));
        stubHit(IdempotencyHit.miss());

        assertThatThrownBy(() -> fastService().submit(USER_ID, new BigDecimal("100.00"), KEY))
                .isInstanceOf(IdempotencyInProgressException.class);
    }

    @Test
    @DisplayName("D5: guard placeholder is read through the probe, not a second Redis read")
    void probePlaceholderIsUsedWithoutExtraRead() {
        BusinessApplication original = application(APPLICATION_NO, FINGERPRINT);
        stubExisting(IdempotencyPlaceholder.done(APPLICATION_NO, FINGERPRINT, Instant.now()));
        stubHit(IdempotencyHit.of(original, FINGERPRINT));

        service().submit(USER_ID, new BigDecimal("100.00"), KEY);

        verify(guard, never()).read(anyLong(), anyString());
    }
}
