package com.example.businessapplication.service;

import com.example.businessapplication.common.LogMasking;
import com.example.businessapplication.domain.ApplicationNoGenerator;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.exception.ApplicationNumberExhaustedException;
import com.example.businessapplication.exception.IdempotencyInProgressException;
import com.example.businessapplication.exception.IdempotencyPayloadMismatchException;
import com.example.businessapplication.idempotency.IdemProperties;
import com.example.businessapplication.idempotency.IdempotencyGuard;
import com.example.businessapplication.idempotency.IdempotencyPlaceholder;
import com.example.businessapplication.idempotency.IdempotencyProbe;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Submission coordinator (design.md D4/D5/D6; tasks 5.1–5.4).
 *
 * <p><b>No {@code @Transactional} on this class or on {@link #submit}</b> — that is the whole
 * point of splitting the flow in two beans: the coordinator orchestrates (Redis placeholder →
 * insert rounds → backfill/release) while {@link ApplicationSubmitTxService} owns the
 * transaction. The coordinator calls the TxService across the bean boundary so each retry
 * round gets its own {@code REQUIRES_NEW} transaction.
 *
 * <p>Flow:
 * <ol>
 *   <li>normalize the amount into a fingerprint (D2)</li>
 *   <li>{@link IdempotencyGuard#tryAcquire} probes the Redis placeholder:
 *       <ul>
 *         <li><b>ACQUIRED</b> → run the insert flow, then {@code backfill.lua} the DONE
 *             result; on failure {@code release.lua} the placeholder</li>
 *         <li><b>EXISTING</b> → DONE: replay on equal fingerprint, 409 mismatch otherwise
 *             (falling back to the bounded wait when the DB has no record); IN_PROGRESS:
 *             bounded wait polling the DB (D4/D6)</li>
 *         <li><b>UNAVAILABLE</b> → Redis is down and strict mode is off: DB-only path,
 *             correctness kept by {@code uk_user_idem} (no placeholder to fill or release)</li>
 *       </ul>
 *   </li>
 * </ol>
 *
 * <h2>Insert flow: exception family routing (D5)</h2>
 *
 * <p>Four families mean "a concurrent writer touched this key slot" and are routed instead of
 * falling through to the global 500 handler: {@link DuplicateKeyException} (1062),
 * {@link CannotAcquireLockException} (1205/3572), {@link DeadlockLoserDataAccessException}
 * (1213) and {@link QueryTimeoutException} (1317 — the TxService statement timeout firing
 * first). A concurrent submitter racing an <i>uncommitted</i> winner can surface as any of the
 * last three rather than an immediate 1062, because the uniqueness check's shared-lock wait
 * blocks. Any other {@code DataAccessException} (e.g. a non-unique
 * {@code DataIntegrityViolationException}) is rethrown for the global handler.
 *
 * <p>Key-name discrimination:
 * <ul>
 *   <li>{@code uk_application_no} → next number round, at most
 *       {@value ApplicationNoGenerator#MAX_ATTEMPTS} attempts including the first (OQ5);
 *       exhausted → {@link ApplicationNumberExhaustedException} (500)</li>
 *   <li>{@code uk_user_idem} → DB-only convergence, <b>not</b> a number retry</li>
 *   <li>the lock/timeout families carry no key name → treated as convergence as well: per D5
 *       their recheck result is the deciding evidence, and convergence is the safe reading
 *       because the winner may simply not have committed yet. The single rule keeps the
 *       routing readable: <b>only a {@code DuplicateKeyException} whose message names
 *       {@code uk_application_no} enters the number-retry loop</b>; every other family member
 *       goes to convergence. The cost of that simplification is that a genuinely
 *       key-name-less duplicate is converged rather than retried with a new number, which
 *       D5 explicitly blesses ("后三族无键名时以重查结果为准") and which still terminates in a
 *       legitimate 201/409 instead of a 500.</li>
 * </ul>
 *
 * <p>Convergence (OQ4) runs <b>outside</b> the TxService transaction, on the primary: a recheck
 * inside the transaction would be blinded to the winner's freshly committed row by snapshot
 * isolation. Found with the same fingerprint → replay (201, same body); found with another →
 * 409 mismatch; not found → bounded wait of {@code idem.db-only.wait-limit} × 50ms, then
 * 409 {@code IDEMPOTENCY_IN_PROGRESS}. It never lands on 500. When a placeholder is held, a
 * converged replay is returned as-is: the record already exists, so nothing is backfilled and
 * nothing is released — {@code release.lua} only deletes a placeholder <i>we</i> own, and here
 * there is nothing to clean up.
 */
@Service
public class ApplicationSubmitService {

    private static final Logger log = LoggerFactory.getLogger(ApplicationSubmitService.class);

    /** Unique-key names of the V1 migration (design.md D2). */
    static final String UK_APPLICATION_NO = "uk_application_no";
    static final String UK_USER_IDEM = "uk_user_idem";

    /** Fingerprint version prefix — guards against algorithm drift (D2). */
    private static final String FINGERPRINT_PREFIX = "v1:";

    /** DECIMAL(18,2) scale of the normalized amount (D2/OQ1). */
    private static final int AMOUNT_SCALE = 2;

    /** Default total budget of the Redis IN_PROGRESS wait (D4/D6: ~3s). */
    static final long DEFAULT_WAIT_BUDGET_NANOS = 3_000_000_000L;

    /** Default first backoff step of the IN_PROGRESS wait (50ms, then 100/200ms + jitter). */
    static final long DEFAULT_WAIT_STEP_NANOS = 50_000_000L;

    /** Backoff ceiling of the IN_PROGRESS wait (200ms). */
    static final long DEFAULT_WAIT_MAX_STEP_NANOS = 200_000_000L;

    /** Poll interval of the shorter DB-only convergence wait (OQ4: 50ms per attempt). */
    static final long DB_ONLY_POLL_NANOS = 50_000_000L;

    private final IdempotencyGuard guard;
    private final ApplicationSubmitTxService txService;
    private final BusinessApplicationRepository repository;
    private final IdemProperties properties;

    /** Wait tuning; package-private constructor keeps the unit tests under a second. */
    private final long waitBudgetNanos;
    private final long waitStepNanos;
    private final long waitMaxStepNanos;
    private final long dbOnlyPollNanos;

    @Autowired
    public ApplicationSubmitService(IdempotencyGuard guard,
                                    ApplicationSubmitTxService txService,
                                    BusinessApplicationRepository repository,
                                    IdemProperties properties) {
        this(guard, txService, repository, properties,
                DEFAULT_WAIT_BUDGET_NANOS, DEFAULT_WAIT_STEP_NANOS,
                DEFAULT_WAIT_MAX_STEP_NANOS, DB_ONLY_POLL_NANOS);
    }

    ApplicationSubmitService(IdempotencyGuard guard,
                             ApplicationSubmitTxService txService,
                             BusinessApplicationRepository repository,
                             IdemProperties properties,
                             long waitBudgetNanos,
                             long waitStepNanos,
                             long waitMaxStepNanos,
                             long dbOnlyPollNanos) {
        this.guard = guard;
        this.txService = txService;
        this.repository = repository;
        this.properties = properties;
        this.waitBudgetNanos = waitBudgetNanos;
        this.waitStepNanos = waitStepNanos;
        this.waitMaxStepNanos = waitMaxStepNanos;
        this.dbOnlyPollNanos = dbOnlyPollNanos;
    }

    // ------------------------------------------------------------------ public API

    /**
     * Submits an application under the given idempotency key.
     *
     * @return the created application, or the original one on a replay
     * @throws IdempotencyPayloadMismatchException same key, different fingerprint (409)
     * @throws IdempotencyInProgressException      holder still in flight after the bounded wait (409)
     * @throws ApplicationNumberExhaustedException all number attempts collided (500)
     */
    public BusinessApplication submit(Long userId, BigDecimal amount, String idempotencyKey) {
        String fingerprint = fingerprintOf(amount);
        IdempotencyProbe probe = guard.tryAcquire(userId, idempotencyKey, fingerprint);

        if (probe.isExisting()) {
            return submitOnExistingPlaceholder(userId, amount, idempotencyKey, fingerprint,
                    probe.placeholderOrThrow());
        }
        if (probe.isUnavailable()) {
            // Degrade mode: no placeholder, so nothing to backfill or release — correctness
            // rests on uk_user_idem alone (D4).
            log.debug("Idempotency store unavailable, degrading to DB-only path for user={} key={}",
                    LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey));
            return submitWithDbFirstCheck(userId, amount, idempotencyKey, fingerprint, null);
        }
        String ownerToken = probe.ownerToken().orElseThrow(
                () -> new IllegalStateException("ACQUIRED probe without an ownerToken"));
        return submitWithPlaceholder(userId, amount, idempotencyKey, fingerprint, ownerToken);
    }

    /**
     * Normalizes an amount into the request fingerprint: SHA-256 over the UTF-8 bytes of
     * {@code "v1:" + amount.setScale(2)}, hex-encoded to 64 lowercase characters (D2/OQ1).
     * The version prefix guards against algorithm drift; {@code userId} and
     * {@code idempotencyKey} are scope keys, not payload, so they stay out.
     *
     * <p>{@code 100}, {@code 100.0} and {@code 100.00} all normalize to {@code "100.00"} and
     * therefore share a fingerprint. Amounts with more than two decimals are <b>not</b>
     * rounded here — the validation layer rejects them with {@code AMOUNT_INVALID} (D6).
     *
     * @throws IllegalArgumentException when the amount has more than two decimal places
     */
    public static String fingerprintOf(BigDecimal amount) {
        String normalized = FINGERPRINT_PREFIX + amount.setScale(AMOUNT_SCALE, RoundingMode.UNNECESSARY)
                .toPlainString();
        return sha256Hex(normalized);
    }

    // --------------------------------------------------------- EXISTING placeholder path

    private BusinessApplication submitOnExistingPlaceholder(Long userId,
                                                            BigDecimal amount,
                                                            String idempotencyKey,
                                                            String fingerprint,
                                                            IdempotencyPlaceholder placeholder) {
        if (!fingerprint.equals(placeholder.fingerprint())) {
            // Same key, different payload: the new amount would otherwise vanish silently (D2).
            throw new IdempotencyPayloadMismatchException(userId, idempotencyKey);
        }
        if (placeholder.isDone()) {
            var hit = repository.findIdempotencyHit(userId, idempotencyKey, fingerprint);
            if (!hit.isMiss()) {
                return fingerprintMatchOrThrow(hit);
            }
            // Placeholder says DONE but the DB has no record (evicted row, out-of-band delete):
            // treat the placeholder as stale and fall back to the bounded wait rather than
            // trusting a result we cannot prove exists.
            log.warn("DONE placeholder without a DB record for user={} key={}",
                    LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey));
        }
        return awaitInProgressRecord(userId, idempotencyKey, fingerprint);
    }

    // --------------------------------------------------------- ACQUIRED / UNAVAILABLE paths

    private BusinessApplication submitWithPlaceholder(Long userId,
                                                      BigDecimal amount,
                                                      String idempotencyKey,
                                                      String fingerprint,
                                                      String ownerToken) {
        try {
            BusinessApplication saved = insertWithRetry(userId, amount, idempotencyKey, fingerprint);
            backfill(userId, idempotencyKey, ownerToken, saved);
            return saved;
        } catch (RuntimeException e) {
            // release.lua verifies the ownerToken, so a late release cannot delete a placeholder
            // somebody else already took (or that was already backfilled to DONE).
            release(userId, idempotencyKey, ownerToken);
            throw e;
        }
    }

    private BusinessApplication submitWithDbFirstCheck(Long userId,
                                                       BigDecimal amount,
                                                       String idempotencyKey,
                                                       String fingerprint,
                                                       String ownerToken) {
        var hit = repository.findIdempotencyHit(userId, idempotencyKey, fingerprint);
        if (!hit.isMiss()) {
            return fingerprintMatchOrThrow(hit);
        }
        return insertWithRetry(userId, amount, idempotencyKey, fingerprint);
    }

    /**
     * Backfills the DONE result strictly <b>after</b> the TxService returned (so strictly after
     * its commit — explicit coordinator-side call rather than an afterCommit callback, D5).
     * A backfill that returns OK/NOOP/MISMATCH/null only ever affects the Redis hit rate: the
     * DB is the truth source, so the response stays 201 regardless (OQ2).
     */
    private void backfill(Long userId, String idempotencyKey, String ownerToken, BusinessApplication saved) {
        String result = guard.backfill(userId, idempotencyKey, ownerToken,
                guard.doneJson(saved.getApplicationNo(), saved.getRequestFingerprint()));
        if (result == null) {
            log.warn("Backfill of idempotency key user={} key={} returned no result (bounded in-process "
                    + "retries exhausted); response is unaffected",
                    LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey));
        } else {
            log.debug("Backfilled idempotency key user={} key={} -> {}",
                    LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey), result);
        }
    }

    private void release(Long userId, String idempotencyKey, String ownerToken) {
        try {
            String result = guard.release(userId, idempotencyKey, ownerToken);
            log.debug("Released idempotency key user={} key={} -> {}",
                    LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey), result);
        } catch (RuntimeException e) {
            // The insert already failed; a release hiccup must not mask the original exception.
            log.warn("Release of idempotency key user={} key={} failed",
                    LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey), e);
        }
    }

    // --------------------------------------------------------- insert + family routing

    /**
     * Runs the insert rounds, routing {@code DataAccessException} by family and key name
     * (D5). At most {@value ApplicationNoGenerator#MAX_ATTEMPTS} rounds including the first;
     * each round is a separate TxService transaction.
     */
    private BusinessApplication insertWithRetry(Long userId,
                                                BigDecimal amount,
                                                String idempotencyKey,
                                                String fingerprint) {
        for (int attempt = 1; attempt <= ApplicationNoGenerator.MAX_ATTEMPTS; attempt++) {
            try {
                return txService.submitInNewTransaction(userId, amount, idempotencyKey, fingerprint);
            } catch (DataAccessException e) {
                BusinessApplication converged = route(userId, idempotencyKey, fingerprint, e, attempt);
                if (converged != null) {
                    return converged;
                }
                // null means "consume this failure and try the next number round".
            }
        }
        throw new ApplicationNumberExhaustedException(ApplicationNoGenerator.MAX_ATTEMPTS);
    }

    /**
     * Routes one insert failure.
     *
     * @return the original application when convergence produced a replay, or
     *         {@code null} when the caller should spend another number round
     * @throws IdempotencyPayloadMismatchException same key, different fingerprint
     * @throws IdempotencyInProgressException      still not visible after the bounded wait
     * @throws ApplicationNumberExhaustedException the last round collided on
     *         {@code uk_application_no}
     */
    private BusinessApplication route(Long userId,
                                      String idempotencyKey,
                                      String fingerprint,
                                      DataAccessException e,
                                      int attempt) {
        if (isDuplicateKeyViolation(e)) {
            String message = causeChainMessage(e);
            if (contains(message, UK_USER_IDEM)) {
                // Idempotency slot taken by a concurrent writer: converge, do not burn a number.
                log.debug("uk_user_idem conflict for user={} key={} on attempt {}; converging",
                        LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey), attempt);
                return convergeDbOnly(userId, idempotencyKey, fingerprint);
            }
            if (contains(message, UK_APPLICATION_NO)) {
                return nextNumberRound(userId, idempotencyKey, fingerprint, e, attempt);
            }
            // 1062 without a recognizable key name: the winner may not have committed yet, so
            // convergence (recheck → bounded wait) is the safe reading.
            log.debug("DuplicateKeyException without a known key name for user={} key={}; converging",
                    LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey));
            return convergeDbOnly(userId, idempotencyKey, fingerprint);
        }
        if (e instanceof CannotAcquireLockException
                || e instanceof DeadlockLoserDataAccessException
                || e instanceof QueryTimeoutException) {
            // Lock-wait / deadlock / statement-timeout families: no key name in the message, so
            // the recheck decides (D5).
            log.debug("{} conflict for user={} key={} on attempt {}; converging",
                    e.getClass().getSimpleName(), LogMasking.maskUserId(userId),
                    LogMasking.maskKey(idempotencyKey), attempt);
            return convergeDbOnly(userId, idempotencyKey, fingerprint);
        }
        // Outside the four families (e.g. a non-unique DataIntegrityViolationException): the
        // global handler owns it.
        throw e;
    }

    /** Spends one number round, or reports exhaustion once the bound is reached. */
    private BusinessApplication nextNumberRound(Long userId,
                                                String idempotencyKey,
                                                String fingerprint,
                                                DataAccessException e,
                                                int attempt) {
        if (attempt >= ApplicationNoGenerator.MAX_ATTEMPTS) {
            log.warn("uk_application_no collision {} times in a row for user={} key={}",
                    attempt, LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey));
            throw new ApplicationNumberExhaustedException(ApplicationNoGenerator.MAX_ATTEMPTS);
        }
        log.debug("uk_application_no collision for user={} key={} on attempt {}; retrying with a new number",
                LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey), attempt, e);
        return null;
    }

    /**
     * DB-only convergence for the {@code uk_user_idem} slot (OQ4), executed outside the TxService
     * transaction on the primary. Immediate recheck first; if the winner has not committed yet,
     * poll {@code idem.db-only.wait-limit} times at 50ms each (≈500ms by default).
     */
    private BusinessApplication convergeDbOnly(Long userId, String idempotencyKey, String fingerprint) {
        var hit = repository.findIdempotencyHit(userId, idempotencyKey, fingerprint);
        if (!hit.isMiss()) {
            return fingerprintMatchOrThrow(hit);
        }
        int waitLimit = properties.getDbOnly().getWaitLimit();
        for (int i = 1; i <= waitLimit; i++) {
            if (!sleepQuietly(dbOnlyPollNanos)) {
                break; // interrupted: stop waiting and report IN_PROGRESS
            }
            hit = repository.findIdempotencyHit(userId, idempotencyKey, fingerprint);
            if (!hit.isMiss()) {
                return fingerprintMatchOrThrow(hit);
            }
        }
        // Never a 500: the holder is either still committing or died, and the client retries with
        // the same key to converge either way (D5/OQ4).
        throw new IdempotencyInProgressException("No record for idempotency key user=" + userId
                + " key=" + idempotencyKey + " after " + waitLimit + " DB-only wait attempts");
    }

    /**
     * Resolves a non-miss {@link com.example.businessapplication.repository.IdempotencyHit}:
     * matching fingerprint → the original application (replay); different fingerprint →
     * throws {@link IdempotencyPayloadMismatchException} (409, upper layer maps the outcome).
     */
    private BusinessApplication fingerprintMatchOrThrow(
            com.example.businessapplication.repository.IdempotencyHit hit) {
        if (hit.isFingerprintMatch()) {
            return hit.applicationOrThrow();
        }
        throw new IdempotencyPayloadMismatchException(hit.applicationOrThrow().getApplicationNo());
    }

    // --------------------------------------------------------- IN_PROGRESS bounded wait

    /**
     * Bounded wait for the Redis {@code IN_PROGRESS} path (D4/D6, tasks 5.4): poll the DB with a
     * 50/100/200ms backoff plus jitter until the winner's record appears, within a ~3s budget.
     * This is the <b>longer</b> of the two waits — the DB-only convergence wait above is the
     * shorter, separately configured one.
     */
    private BusinessApplication awaitInProgressRecord(Long userId, String idempotencyKey, String fingerprint) {
        long deadline = System.nanoTime() + waitBudgetNanos;
        long step = waitStepNanos;
        int poll = 0;
        while (true) {
            var hit = repository.findIdempotencyHit(userId, idempotencyKey, fingerprint);
            if (!hit.isMiss()) {
                return fingerprintMatchOrThrow(hit);
            }
            long now = System.nanoTime();
            if (now >= deadline) {
                break;
            }
            long sleepNanos = Math.min(step, waitMaxStepNanos);
            step = Math.min(step * 2, waitMaxStepNanos);
            if (!sleepQuietly(Math.min(sleepNanos + jitter(sleepNanos), Math.max(0, deadline - now)))) {
                break; // interrupted
            }
            poll++;
        }
        log.debug("IN_PROGRESS wait expired for user={} key={} after {} polls",
                LogMasking.maskUserId(userId), LogMasking.maskKey(idempotencyKey), poll);
        throw new IdempotencyInProgressException("No record for idempotency key user=" + userId
                + " key=" + idempotencyKey + " within the bounded IN_PROGRESS wait");
    }

    /** Adds up to 25% jitter to spread out concurrent waiters. */
    private long jitter(long nanos) {
        return ThreadLocalRandom.current().nextLong(nanos / 4 + 1);
    }

    /**
     * Sleeps, restoring the interrupt flag when interrupted.
     *
     * @return {@code true} to keep polling, {@code false} when interrupted
     */
    private boolean sleepQuietly(long nanos) {
        if (nanos <= 0) {
            return true;
        }
        try {
            Thread.sleep(Math.max(1L, nanos / 1_000_000L), (int) (nanos % 1_000_000L));
            return true;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
    }

    // --------------------------------------------------------- helpers

    /** Flattens the whole cause chain, so a wrapped SQLIntegrityConstraintViolationException still shows its constraint name. */
    private static String causeChainMessage(Throwable t) {
        StringBuilder sb = new StringBuilder();
        for (Throwable current = t; current != null && current != current.getCause(); current = current.getCause()) {
            if (current.getMessage() != null) {
                sb.append(current.getMessage()).append(' ');
            }
        }
        return sb.toString();
    }

    private static boolean contains(String message, String needle) {
        return message != null && message.contains(needle);
    }

    /**
     * True for Spring's {@link DuplicateKeyException} and for a JPA duplicate-key failure.
     * {@code JpaRepository#saveAndFlush} converts Hibernate's {@code ConstraintViolationException}
     * via {@code HibernateJpaDialect} into a plain {@code DataIntegrityViolationException}
     * (bypassing the 1062 {@code DuplicateKeyException} mapping), so we also recognise MySQL
     * error 1062 on the cause chain or the "Duplicate entry" text. Non-duplicate integrity
     * violations (e.g. not-null) still return {@code false} and fall through to 500.
     */
    private static boolean isDuplicateKeyViolation(DataAccessException e) {
        if (e instanceof DuplicateKeyException) {
            return true;
        }
        if (!(e instanceof org.springframework.dao.DataIntegrityViolationException)) {
            return false;
        }
        for (Throwable current = e; current != null && current != current.getCause();
             current = current.getCause()) {
            if (current instanceof java.sql.SQLIntegrityConstraintViolationException sqlEx
                    && sqlEx.getErrorCode() == 1062) {
                return true;
            }
            String msg = current.getMessage();
            if (msg != null && msg.contains("Duplicate entry")) {
                return true;
            }
        }
        return false;
    }

    private static String sha256Hex(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is required by the JDK", e);
        }
    }
}
