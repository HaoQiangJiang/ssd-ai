package com.example.businessapplication.idempotency;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * Reconciliation of Redis placeholders against the DB (design.md D4/D8, tasks 4.5).
 *
 * <p>Runs at low frequency ({@code @Scheduled}, fixed 1h) and is manually callable
 * ({@link #reconcile()}) for tests. It scans {@code idem:*} and, per candidate:
 *
 * <ol>
 *   <li><b>Age filter</b> — parses {@code createdAt} from the placeholder JSON and keeps
 *       only candidates older than {@code idem.reconcile.older-than} (default 60s, ≥ 2×
 *       the 30s TxService timeout, D5). Fresh placeholders are never touched.</li>
 *   <li><b>IN_PROGRESS, over-age</b> — candidate for release, but only after a <b>per-
 *       candidate DB re-query</b> of (userId, key) immediately before release.lua, plus a
 *       re-confirmation that the Redis value is still the same IN_PROGRESS (ownerToken
 *       match). A DB row means the holder committed but the backfill was lost → lazy
 *       rebuild to DONE. No DB row → release.lua (which re-checks ownerToken atomically,
 *       so a key re-acquired by someone else in between is not wrongly deleted).</li>
 *   <li><b>DB has record but Redis missing</b> — cannot be found by SCAN; covered by the
 *       DB-only convergence path (tasks 5.x/6.x) which lazy-rebuilds the DONE
 *       placeholder. Reconciliation additionally rebuilds DONE for over-age IN_PROGRESS
 *       candidates whose DB row exists.</li>
 *   <li><b>DONE</b> — passes through release.lua as NOOP (no ownerToken): never deleted,
 *       never rewritten.</li>
 * </ol>
 *
 * <p>The scan is bounded to the last {@code idem.reconcile.window} (default 48h = 2×
 * TTL, D8): older placeholders have expired by TTL anyway.
 */
@Component
public class IdempotencyReconciler {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyReconciler.class);

    private final IdempotencyGuard guard;
    private final IdempotencyPlaceholderCodec codec;
    private final BusinessApplicationRepository repository;
    private final IdemProperties properties;

    public IdempotencyReconciler(IdempotencyGuard guard,
                                 IdempotencyPlaceholderCodec codec,
                                 BusinessApplicationRepository repository,
                                 IdemProperties properties) {
        this.guard = guard;
        this.codec = codec;
        this.repository = repository;
        this.properties = properties;
    }

    /** Low-frequency scheduled pass (design.md D8: hourly). */
    @Scheduled(fixedDelayString = "PT1H", initialDelayString = "PT1M")
    public void scheduled() {
        reconcile();
    }

    /**
     * Core reconciliation pass — manually callable for tests (tasks 4.5).
     *
     * @return summary of what happened, for assertions/logging
     */
    public Summary reconcile() {
        Summary summary = new Summary();
        for (String fullKey : guard.scanKeys()) {
            reconcileKey(fullKey, summary);
        }
        if (summary.total > 0) {
            log.info("Reconciliation pass over {} placeholder(s): released={}, rebuiltDone={}, "
                            + "noop={}, fresh={}, absent={}, unparsed={}",
                    summary.total, summary.released, summary.rebuiltDone, summary.noop,
                    summary.fresh, summary.absent, summary.unparsed);
        }
        return summary;
    }

    private void reconcileKey(String fullKey, Summary summary) {
        summary.total++;
        Optional<IdempotencyPlaceholder> parsed = parsePlaceholder(fullKey);
        if (parsed.isEmpty()) {
            summary.unparsed++;
            log.warn("Reconciliation: unparseable placeholder at {} (left untouched)", fullKey);
            return;
        }
        IdempotencyPlaceholder placeholder = parsed.get();

        // Age filter (OQ3): only over-age candidates are considered; fresh ones are left
        // alone so an in-flight holder is never disturbed.
        if (!java.time.Duration.between(placeholder.createdAt(), Instant.now())
                .isNegative()
                && java.time.Duration.between(placeholder.createdAt(), Instant.now())
                .compareTo(properties.getReconcile().getOlderThan()) >= 0) {
            summary.overAge++;
        } else {
            summary.fresh++;
            return;
        }

        // DONE candidates pass through release.lua as NOOP (no ownerToken): the script
        // protects the backfilled result, so we still call it (and count the NOOP).
        if (placeholder.isDone()) {
            String result = guard.releaseByKey(fullKey, placeholder.ownerToken().orElse(""));
            summary.noop++;
            log.debug("Reconciliation: DONE candidate {} -> release.lua {}", fullKey, result);
            return;
        }

        String ownerToken = placeholder.ownerToken().orElse(null);
        if (ownerToken == null) {
            // IN_PROGRESS without ownerToken: corrupted value, leave untouched.
            summary.unparsed++;
            log.warn("Reconciliation: IN_PROGRESS without ownerToken at {} (left untouched)", fullKey);
            return;
        }

        // Per-candidate DB re-query immediately before release (tasks 4.5): the holder may
        // have committed between the scan and now; a DB row means the backfill was lost.
        Optional<long[]> keyParts = IdempotencyGuard.parseKey(fullKey);
        if (keyParts.isEmpty()) {
            summary.unparsed++;
            return;
        }
        long userId = keyParts.get()[0];
        String idempotencyKey = fullKey.substring(IdempotencyGuard.key(userId, "").length());

        Optional<BusinessApplication> entity =
                repository.findByUserIdAndIdempotencyKey(userId, idempotencyKey);
        if (entity.isPresent()) {
            // DB has the row but Redis still shows IN_PROGRESS: rebuild DONE lazily.
            String applicationNo = entity.get().getApplicationNo();
            guard.rebuildDone(fullKey, guard.doneJson(applicationNo, placeholder.fingerprint()));
            summary.rebuiltDone++;
            log.info("Reconciliation: {} had a DB row but Redis IN_PROGRESS; rebuilt DONE "
                    + "({})", fullKey, applicationNo);
            return;
        }

        // Re-confirm the Redis value is unchanged (ownerToken match) right before the
        // release, so a key re-acquired by someone else in between is not wrongly deleted.
        Optional<String> current = guard.rawValue(fullKey);
        if (current.isEmpty()) {
            summary.absent++;
            return;
        }
        IdempotencyPlaceholder reconfirmed;
        try {
            reconfirmed = codec.deserialize(current.get());
        } catch (IllegalArgumentException e) {
            summary.unparsed++;
            return;
        }
        if (!reconfirmed.isInProgress()
                || !ownerToken.equals(reconfirmed.ownerToken().orElse(null))) {
            // Someone re-acquired (or backfilled) in between: release.lua would no-op on
            // MISMATCH/NOOP anyway, but skip the call for clarity.
            summary.noop++;
            return;
        }

        String result = guard.releaseByKey(fullKey, ownerToken);
        if ("OK".equals(result)) {
            summary.released++;
            log.info("Reconciliation: released over-age IN_PROGRESS {} (ownerToken {}***)",
                    fullKey, ownerToken.substring(0, 8));
        } else {
            summary.noop++;
            log.debug("Reconciliation: release of {} -> {} (not OK)", fullKey, result);
        }
    }

    private Optional<IdempotencyPlaceholder> parsePlaceholder(String fullKey) {
        return guard.rawValue(fullKey).flatMap(json -> {
            try {
                return Optional.of(codec.deserialize(json));
            } catch (IllegalArgumentException e) {
                return Optional.empty();
            }
        });
    }

    /** Counters for one reconciliation pass. */
    public static final class Summary {
        int total;
        int overAge;
        int fresh;
        int released;
        int rebuiltDone;
        int noop;
        int absent;
        int unparsed;

        public int total() {
            return total;
        }

        public int overAge() {
            return overAge;
        }

        public int fresh() {
            return fresh;
        }

        public int released() {
            return released;
        }

        public int rebuiltDone() {
            return rebuiltDone;
        }

        public int noop() {
            return noop;
        }

        public int absent() {
            return absent;
        }

        public int unparsed() {
            return unparsed;
        }
    }
}