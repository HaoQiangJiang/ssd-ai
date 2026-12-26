package com.example.businessapplication.idempotency;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ThreadLocalRandom;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

/**
 * Redis-side idempotency guard (design.md D4, tasks 4.1–4.4).
 *
 * <p>Single-key operations on {@code idem:{userId}:{key}} via three Lua scripts loaded
 * from the classpath ({@code scripts/read.lua}, {@code scripts/backfill.lua},
 * {@code scripts/release.lua}) and executed through
 * {@link org.springframework.data.redis.core.script.RedisTemplate#execute} — the Spring
 * Data Redis script executor falls back to EVAL automatically when the server answers
 * NOSCRIPT.
 *
 * <p>Two entry points:
 *
 * <ul>
 *   <li>{@link #tryAcquire(long, String, String)} — SET NX EX probe. Never throws for a
 *       mere "not acquired": Redis failure degrades to
 *       {@link IdempotencyProbe#unavailable()} (WARN) or raises
 *       {@link IdempotencyStoreUnavailableException} in strict mode (tasks 4.2).</li>
 *   <li>{@link #backfill(long, String, String, String)} / {@link #release(long, String, String)} —
 *       post-commit ownerToken-checked transitions. Redis failure is retried in-process
 *       with a bounded short backoff ({@code idem.backfill.retry-limit}) and never throws
 *       to the caller (tasks 4.4): correctness lives in {@code uk_user_idem} and the
 *       reconciliation task.</li>
 * </ul>
 */
@Component
public class IdempotencyGuard {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyGuard.class);

    private static final String KEY_PREFIX = "idem:";
    private static final String SCRIPT_READ = "scripts/read.lua";
    private static final String SCRIPT_BACKFILL = "scripts/backfill.lua";
    private static final String SCRIPT_RELEASE = "scripts/release.lua";

    /** Script result codes (design.md D4). */
    static final String RESULT_OK = "OK";
    static final String RESULT_NOOP = "NOOP";
    static final String RESULT_MISMATCH = "MISMATCH";
    static final String RESULT_ABSENT = "ABSENT";
    private static final String READ_OK_PREFIX = "OK:";

    /** Short in-process backoff base for backfill retries (tasks 4.4, OQ2). */
    private static final long RETRY_BACKOFF_MILLIS = 50L;

    private final StringRedisTemplate redisTemplate;
    private final IdempotencyPlaceholderCodec codec;
    private final IdemProperties properties;
    private final SecureRandom random = new SecureRandom();

    private final DefaultRedisScript<String> readScript;
    private final DefaultRedisScript<String> backfillScript;
    private final DefaultRedisScript<String> releaseScript;

    public IdempotencyGuard(StringRedisTemplate redisTemplate,
                            IdempotencyPlaceholderCodec codec,
                            IdemProperties properties) {
        this.redisTemplate = redisTemplate;
        this.codec = codec;
        this.properties = properties;
        this.readScript = loadScript(SCRIPT_READ);
        this.backfillScript = loadScript(SCRIPT_BACKFILL);
        this.releaseScript = loadScript(SCRIPT_RELEASE);
    }

    private static DefaultRedisScript<String> loadScript(String path) {
        DefaultRedisScript<String> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource(path));
        script.setResultType(String.class);
        return script;
    }

    // ------------------------------------------------------------------
    // Key layout
    // ------------------------------------------------------------------

    /** Key layout {@code idem:{userId}:{key}} (design.md D4). */
    public static String key(long userId, String idempotencyKey) {
        return KEY_PREFIX + userId + ":" + idempotencyKey;
    }

    /** Placeholder key parsed back from a SCAN hit (reconciliation, tasks 4.5). */
    public static Optional<long[]> parseKey(String fullKey) {
        if (fullKey == null || !fullKey.startsWith(KEY_PREFIX)) {
            return Optional.empty();
        }
        int colon = fullKey.indexOf(':', KEY_PREFIX.length());
        if (colon < 0 || colon == KEY_PREFIX.length()) {
            return Optional.empty();
        }
        String userIdPart = fullKey.substring(KEY_PREFIX.length(), colon);
        try {
            long userId = Long.parseLong(userIdPart);
            if (userId <= 0) {
                return Optional.empty();
            }
            return Optional.of(new long[]{userId});
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    // ------------------------------------------------------------------
    // Tasks 4.1/4.2: acquire probe
    // ------------------------------------------------------------------

    /**
     * Attempts to acquire the placeholder with SET NX EX ttl.
     *
     * <p>Never throws for a mere "not acquired":
     * <ul>
     *   <li>acquired → {@link IdempotencyProbe#acquired(String)} with the fresh ownerToken</li>
     *   <li>key present → {@link IdempotencyProbe#existing} with the parsed placeholder
     *       (read via read.lua, so no read-then-decide race with a concurrent backfill)</li>
     *   <li>Redis unreachable, {@code strict=false} → {@link IdempotencyProbe#unavailable()}
     *       (WARN); the caller degrades to the DB-only path</li>
     *   <li>Redis unreachable, {@code strict=true} →
     *       {@link IdempotencyStoreUnavailableException} (503, tasks 4.2)</li>
     * </ul>
     */
    public IdempotencyProbe tryAcquire(long userId, String idempotencyKey, String fingerprint) {
        String key = key(userId, idempotencyKey);
        String ownerToken = newOwnerToken();
        String json = codec.serialize(IdempotencyPlaceholder.inProgress(
                ownerToken, fingerprint, Instant.now()));
        try {
            Boolean acquired = redisTemplate.opsForValue()
                    .setIfAbsent(key, json, ttl());
            if (Boolean.TRUE.equals(acquired)) {
                return IdempotencyProbe.acquired(ownerToken);
            }
            // Key present: read it atomically (read.lua) so a concurrent backfill cannot
            // interleave between the NX probe and the evaluation.
            return readExisting(key);
        } catch (RuntimeException e) {
            return onStoreUnavailable("tryAcquire", userId, idempotencyKey, e);
        }
    }

    private IdempotencyProbe readExisting(String key) {
        String result = redisTemplate.execute(readScript, List.of(key));
        if (result == null || RESULT_ABSENT.equals(result)) {
            // Vanished between NX and read (TTL expiry / eviction / concurrent release):
            // treat as not-acquired; the caller's DB path still converges via uk_user_idem.
            return IdempotencyProbe.unavailable();
        }
        if (!result.startsWith(READ_OK_PREFIX)) {
            return IdempotencyProbe.unavailable();
        }
        return IdempotencyProbe.existing(codec.deserialize(result.substring(READ_OK_PREFIX.length())));
    }

    private IdempotencyProbe onStoreUnavailable(String op, long userId, String idempotencyKey,
                                                RuntimeException cause) {
        if (properties.getRedis().isStrict()) {
            throw new IdempotencyStoreUnavailableException(
                    "Idempotency store unavailable during " + op
                            + " for idem:" + userId + ":" + idempotencyKey
                            + " and idem.redis.strict=true", cause);
        }
        log.warn("Idempotency store unavailable during {} for idem:{}:{}; degrading to DB-only "
                        + "(uk_user_idem keeps correctness) [cause: {}]",
                op, userId, idempotencyKey, cause.toString());
        return IdempotencyProbe.unavailable();
    }

    // ------------------------------------------------------------------
    // Tasks 4.1/4.4: post-commit backfill (bounded in-process retry)
    // ------------------------------------------------------------------

    /**
     * Backfills the DONE placeholder after commit (ownerToken-checked via backfill.lua).
     *
     * <p>Retry semantics (tasks 4.4): Redis <b>exception</b> → WARN + bounded retry with a
     * short backoff (up to {@code idem.backfill.retry-limit} attempts total, final WARN +
     * give up), never throwing to the caller. Business NOOP/MISMATCH/ABSENT results are
     * <b>not</b> exceptions and are not retried:
     * <ul>
     *   <li>OK — ownerToken matched, DONE written</li>
     *   <li>NOOP — already DONE (no ownerToken)</li>
     *   <li>MISMATCH — another holder acquired in between</li>
     *   <li>ABSENT — key gone (TTL/eviction); reconciliation or DB branch covers it</li>
     * </ul>
     *
     * @return the final script result code, or {@code null} when every attempt failed on
     *         a Redis exception and the retry budget was exhausted
     */
    public String backfill(long userId, String idempotencyKey, String ownerToken, String doneJson) {
        return withRetry("backfill", userId, idempotencyKey, () -> {
            String result = redisTemplate.execute(backfillScript, List.of(key(userId, idempotencyKey)),
                    ownerToken, doneJson, String.valueOf(ttlSeconds()));
            return result != null ? result : RESULT_ABSENT;
        });
    }

    /**
     * Builds the DONE JSON for a committed application (convenience for the caller that
     * already has the entity; the codec stays the single source of the wire shape).
     */
    public String doneJson(String applicationNo, String fingerprint) {
        return codec.serialize(IdempotencyPlaceholder.done(applicationNo, fingerprint, Instant.now()));
    }

    // ------------------------------------------------------------------
    // Tasks 4.1/4.4: release (bounded in-process retry)
    // ------------------------------------------------------------------

    /**
     * Releases an IN_PROGRESS placeholder (ownerToken-checked via release.lua) — used by
     * the coordinator on the failure path and by reconciliation for over-age candidates.
     * Same retry semantics as {@link #backfill}.
     */
    public String release(long userId, String idempotencyKey, String ownerToken) {
        return withRetry("release", userId, idempotencyKey, () -> {
            String result = redisTemplate.execute(releaseScript, List.of(key(userId, idempotencyKey)),
                    ownerToken);
            return result != null ? result : RESULT_ABSENT;
        });
    }

    /**
     * Release by raw key (reconciliation path, tasks 4.5): the candidate's full key was
     * discovered via SCAN, and the ownerToken was re-confirmed immediately before the
     * release, so the script's own match is the last line of defense.
     */
    public String releaseByKey(String fullKey, String ownerToken) {
        return withRetryForKey("release", fullKey, () -> {
            String result = redisTemplate.execute(releaseScript, List.of(fullKey), ownerToken);
            return result != null ? result : RESULT_ABSENT;
        });
    }

    // ------------------------------------------------------------------
    // Task 4.4: bounded in-process retry
    // ------------------------------------------------------------------

    /**
     * Runs one script attempt, retrying only on Redis exceptions with a short backoff up
     * to {@code idem.backfill.retry-limit} attempts total. Business result codes are
     * returned as-is (no retry). The final give-up logs WARN and returns {@code null};
     * nothing propagates to the caller.
     */
    private String withRetry(String op, long userId, String idempotencyKey,
                             ScriptAttempt attempt) {
        int limit = Math.max(1, properties.getBackfill().getRetryLimit());
        RuntimeException last = null;
        for (int attemptNo = 1; attemptNo <= limit; attemptNo++) {
            try {
                String result = attempt.run();
                if (!RESULT_OK.equals(result)) {
                    log.debug("{} {} idem:{}:{} -> {} (not retried)", op, idempotencyKey,
                            userId, idempotencyKey, result);
                }
                return result;
            } catch (RuntimeException e) {
                last = e;
                log.warn("{} attempt {}/{} failed for idem:{}:{} [cause: {}]",
                        op, attemptNo, limit, userId, idempotencyKey, e.toString());
                if (attemptNo < limit) {
                    sleepBackoff(attemptNo);
                }
            }
        }
        log.warn("{} gave up after {} attempt(s) for idem:{}:{}; correctness is kept by "
                        + "uk_user_idem and reconciliation [cause: {}]",
                op, limit, userId, idempotencyKey, last == null ? "?" : last.toString());
        return null;
    }

    /**
     * Raw-key variant of the retry loop (reconciliation): identical semantics, logged by
     * the full key string instead of (userId, key).
     */
    private String withRetryForKey(String op, String fullKey, ScriptAttempt attempt) {
        int limit = Math.max(1, properties.getBackfill().getRetryLimit());
        RuntimeException last = null;
        for (int attemptNo = 1; attemptNo <= limit; attemptNo++) {
            try {
                return attempt.run();
            } catch (RuntimeException e) {
                last = e;
                log.warn("{} attempt {}/{} failed for {} [cause: {}]",
                        op, attemptNo, limit, fullKey, e.toString());
                if (attemptNo < limit) {
                    sleepBackoff(attemptNo);
                }
            }
        }
        log.warn("{} gave up after {} attempt(s) for {}; correctness is kept by "
                        + "uk_user_idem and reconciliation [cause: {}]",
                op, limit, fullKey, last == null ? "?" : last.toString());
        return null;
    }

    private void sleepBackoff(int attemptNo) {
        try {
            // Short linear backoff with a touch of jitter; the budget is small (OQ2), so
            // this must not block the caller for long.
            Thread.sleep(RETRY_BACKOFF_MILLIS * attemptNo
                    + ThreadLocalRandom.current().nextLong(RETRY_BACKOFF_MILLIS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @FunctionalInterface
    private interface ScriptAttempt {
        String run();
    }

    // ------------------------------------------------------------------
    // Task 4.1: raw read (tests + reconciliation re-confirmation)
    // ------------------------------------------------------------------

    /**
     * Reads the current placeholder value via read.lua.
     *
     * @return the parsed placeholder, or empty when absent
     */
    public Optional<IdempotencyPlaceholder> read(long userId, String idempotencyKey) {
        String result = redisTemplate.execute(readScript, List.of(key(userId, idempotencyKey)));
        if (result == null || RESULT_ABSENT.equals(result) || !result.startsWith(READ_OK_PREFIX)) {
            return Optional.empty();
        }
        return Optional.of(codec.deserialize(result.substring(READ_OK_PREFIX.length())));
    }

    /** Raw JSON value (re-confirmation path: compare ownerToken before release). */
    public Optional<String> rawValue(String fullKey) {
        String result = redisTemplate.execute(readScript, List.of(fullKey));
        if (result == null || RESULT_ABSENT.equals(result) || !result.startsWith(READ_OK_PREFIX)) {
            return Optional.empty();
        }
        return Optional.of(result.substring(READ_OK_PREFIX.length()));
    }

    /**
     * Lazy rebuild of a DONE placeholder (tasks 4.5): "DB has record but Redis missing" →
     * plain {@code SET key json EX ttl}, overwriting whatever is there. Used by the
     * DB-only convergence path (Redis missing) and by reconciliation for over-age
     * IN_PROGRESS candidates whose DB row exists (D4: the DB row is the source of truth,
     * so the stale IN_PROGRESS value must be replaced — not skipped as with NX).
     */
    public void rebuildDone(String fullKey, String doneJson) {
        redisTemplate.opsForValue().set(fullKey, doneJson, ttl());
    }

    // ------------------------------------------------------------------
    // Internals
    // ------------------------------------------------------------------

    private Duration ttl() {
        return properties.getRedis().getTtl();
    }

    private long ttlSeconds() {
        return properties.getRedis().getTtl().toSeconds();
    }

    /** 16-byte hex owner token (design.md D4). */
    private String newOwnerToken() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b & 0xF, 16));
        }
        return sb.toString();
    }

    /**
     * SCAN over {@code idem:*} (design.md D8: the window is bounded to the last 2× TTL =
     * 48h; older placeholders have expired by TTL anyway). Used by reconciliation
     * (tasks 4.5).
     */
    public List<String> scanKeys() {
        try (Cursor<String> cursor = redisTemplate.scan(ScanOptions.scanOptions()
                .match(KEY_PREFIX + "*")
                .count(500)
                .build())) {
            List<String> keys = new ArrayList<>();
            cursor.forEachRemaining(keys::add);
            return keys;
        }
    }

    /** SHA1 of each script, for tests that preload after SCRIPT FLUSH (tasks 4.1). */
    public List<String> scriptShas() {
        return List.of(readScript.getSha1(), backfillScript.getSha1(), releaseScript.getSha1());
    }
}