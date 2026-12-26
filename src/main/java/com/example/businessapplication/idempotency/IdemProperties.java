package com.example.businessapplication.idempotency;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import jakarta.annotation.PostConstruct;
import jakarta.validation.constraints.NotNull;

/**
 * Idempotency-layer configuration (design.md D4/D5/D8; tasks 4.3) — the five
 * {@code idem.*} items, bound under prefix {@code idem}:
 *
 * <ul>
 *   <li>{@code idem.redis.ttl} — TTL of both the IN_PROGRESS placeholder and the DONE
 *       result (they share the same TTL, D8); default 24h</li>
 *   <li>{@code idem.redis.strict} — strict mode: Redis unreachable → 503
 *       {@code IDEMPOTENCY_STORE_UNAVAILABLE} instead of DB-only degrade; default false</li>
 *   <li>{@code idem.backfill.retry-limit} — bound for the in-process backfill retry
 *       (OQ2); default 5</li>
 *   <li>{@code idem.reconcile.older-than} — reconciliation age threshold (OQ3); default 60s;
 *       must be ≥ 2× the TxService transaction timeout of 30s (D5 invariant, asserted at
 *       startup)</li>
 *   <li>{@code idem.db-only.wait-limit} — bounded wait attempts for the DB-only
 *       {@code uk_user_idem} conflict path (OQ4); default 10</li>
 * </ul>
 *
 * <p>The TxService {@code timeout = 30} is an annotation-level hardcode (D5), deliberately
 * <b>not</b> a config item — these five are the whole set.
 */
@ConfigurationProperties(prefix = "idem")
@Validated
public class IdemProperties {

    /**
     * Hardcoded TxService transaction timeout (design.md D5): the D5 invariant is
     * {@code reconcile.olderThan >= 2 * TX_SERVICE_TIMEOUT_SECONDS}. It is intentionally
     * not configurable.
     */
    public static final int TX_SERVICE_TIMEOUT_SECONDS = 30;

    /** D5 invariant floor: 2 × 30s = 60s. */
    public static final Duration MIN_RECONCILE_OLDER_THAN =
            Duration.ofSeconds(2L * TX_SERVICE_TIMEOUT_SECONDS);

    @NotNull
    private final Redis redis;

    @NotNull
    private final Backfill backfill;

    @NotNull
    private final Reconcile reconcile;

    @NotNull
    private final DbOnly dbOnly;

    public IdemProperties(Redis redis,
                          Backfill backfill,
                          Reconcile reconcile,
                          DbOnly dbOnly) {
        this.redis = redis != null ? redis : new Redis(Duration.ofHours(24), false);
        this.backfill = backfill != null ? backfill : new Backfill(5);
        this.reconcile = reconcile != null ? reconcile : new Reconcile(Duration.ofSeconds(60));
        this.dbOnly = dbOnly != null ? dbOnly : new DbOnly(10);
    }

    /**
     * D5 startup assertion (tasks 4.3): the reconciliation age threshold must leave at
     * least 2× headroom over the TxService transaction timeout, so a still-running
     * holder (bounded by its 30s statement timeout) is never misjudged as over-age.
     * Structural margin, not a mathematical proof (design.md D5).
     */
    @PostConstruct
    void assertD5Invariant() {
        if (reconcile.getOlderThan().compareTo(MIN_RECONCILE_OLDER_THAN) < 0) {
            throw new IllegalStateException(
                    "Invalid idempotency configuration (D5 invariant): idem.reconcile.older-than="
                            + reconcile.getOlderThan()
                            + " must be >= 2x the TxService transaction timeout of "
                            + TX_SERVICE_TIMEOUT_SECONDS + "s (i.e. >= " + MIN_RECONCILE_OLDER_THAN
                            + "), so reconciliation age-checking leaves 2x headroom over the"
                            + " transaction bound (design.md D5)");
        }
    }

    public Redis getRedis() {
        return redis;
    }

    public Backfill getBackfill() {
        return backfill;
    }

    public Reconcile getReconcile() {
        return reconcile;
    }

    public DbOnly getDbOnly() {
        return dbOnly;
    }

    public static class Redis {

        private final Duration ttl;
        private final boolean strict;

        public Redis(@DefaultValue("24h") Duration ttl,
                     @DefaultValue("false") boolean strict) {
            this.ttl = ttl;
            this.strict = strict;
        }

        /** TTL shared by the IN_PROGRESS placeholder and the DONE result (D8). */
        public Duration getTtl() {
            return ttl;
        }

        /** Strict mode: Redis unreachable → 503 instead of DB-only degrade (D4). */
        public boolean isStrict() {
            return strict;
        }
    }

    public static class Backfill {

        private final int retryLimit;

        public Backfill(@DefaultValue("5") int retryLimit) {
            this.retryLimit = retryLimit;
        }

        /** Bound for in-process backfill retries (OQ2). */
        public int getRetryLimit() {
            return retryLimit;
        }
    }

    public static class Reconcile {

        private final Duration olderThan;

        public Reconcile(@DefaultValue("60s") Duration olderThan) {
            this.olderThan = olderThan;
        }

        /** Age threshold for reconciliation candidates (OQ3; D5 invariant ≥ 60s). */
        public Duration getOlderThan() {
            return olderThan;
        }
    }

    public static class DbOnly {

        private final int waitLimit;

        public DbOnly(@DefaultValue("10") int waitLimit) {
            this.waitLimit = waitLimit;
        }

        /** Bounded-wait attempt count for the DB-only conflict path (OQ4). */
        public int getWaitLimit() {
            return waitLimit;
        }
    }
}
