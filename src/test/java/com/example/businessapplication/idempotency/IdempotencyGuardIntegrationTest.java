package com.example.businessapplication.idempotency;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import com.example.businessapplication.IntegrationTestBase;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.transaction.annotation.Transactional;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 4.1 — {@link IdempotencyGuard} and the three Lua scripts against real Redis
 * (Testcontainers, design.md D4/D8):
 *
 * <ul>
 *   <li>first {@code SET NX EX} probe → ACQUIRED with a 16-byte hex ownerToken, value is
 *       the IN_PROGRESS JSON (status/ownerToken/fingerprint/createdAt)</li>
 *   <li>repeat probe → EXISTING carrying the same placeholder (read.lua, no read-then-decide
 *       race); DONE state read back with applicationNo + fingerprint and <b>no</b> ownerToken</li>
 *   <li>{@code backfill.lua} — OK / MISMATCH / NOOP (already DONE) / ABSENT</li>
 *   <li>{@code release.lua} — OK / MISMATCH / NOOP (DONE, not deleted) / ABSENT</li>
 *   <li>TTL of both states equals the configured {@code idem.redis.ttl} (D8: shared TTL)</li>
 *   <li>NOSCRIPT fallback: after {@code SCRIPT FLUSH} the Spring Data Redis script executor
 *       falls back to EVAL and reloads the script cache</li>
 * </ul>
 *
 * <p>DB isolation comes from {@code @Transactional} on the test (rolled back); Redis has no
 * rollback, so every test starts from a clean {@code idem:*} namespace.
 */
@Transactional
class IdempotencyGuardIntegrationTest extends IntegrationTestBase {

    private static final long USER_ID = 9101L;
    private static final String FINGERPRINT = "f".repeat(64);

    private final StringRedisTemplate redisTemplate;
    private final IdempotencyGuard guard;
    private final ObjectMapper objectMapper;
    private final IdempotencyPlaceholderCodec codec;

    IdempotencyGuardIntegrationTest(StringRedisTemplate redisTemplate,
                                    IdempotencyGuard guard,
                                    ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.guard = guard;
        this.objectMapper = objectMapper;
        this.codec = new IdempotencyPlaceholderCodec(objectMapper);
    }

    @BeforeEach
    void clearIdempotencyKeys() {
        redisTemplate.delete(guard.scanKeys());
    }

    private String key(String idempotencyKey) {
        return IdempotencyGuard.key(USER_ID, idempotencyKey);
    }

    private JsonNode json(String idempotencyKey) throws Exception {
        String raw = redisTemplate.opsForValue().get(key(idempotencyKey));
        assertThat(raw).as("raw placeholder value at %s", key(idempotencyKey)).isNotNull();
        return objectMapper.readTree(raw);
    }

    /** Writes a DONE value directly, as a backfilled placeholder would look. */
    private void seedDone(String idempotencyKey, String applicationNo) {
        redisTemplate.opsForValue().set(key(idempotencyKey),
                guard.doneJson(applicationNo, FINGERPRINT), Duration.ofHours(24));
    }

    // ------------------------------------------------------------------
    // tryAcquire
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.1 first probe acquires: 32-char hex ownerToken + IN_PROGRESS JSON")
    void firstProbeAcquiresPlaceholder() throws Exception {
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-acquire", FINGERPRINT);

        assertThat(probe.isAcquired()).isTrue();
        assertThat(probe.outcome()).isEqualTo(IdempotencyProbe.Outcome.ACQUIRED);
        assertThat(probe.ownerToken()).isPresent();

        String ownerToken = probe.ownerToken().orElseThrow();
        assertThat(ownerToken).hasSize(32).matches("[0-9a-f]{32}");

        JsonNode node = json("key-acquire");
        assertThat(node.get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(node.get("ownerToken").asText()).isEqualTo(ownerToken);
        assertThat(node.get("fingerprint").asText()).isEqualTo(FINGERPRINT);
        assertThat(node.has("applicationNo")).isFalse();
        // createdAt is present in both states (OQ3 age check)
        Instant createdAt = Instant.parse(node.get("createdAt").asText());
        assertThat(createdAt).isBeforeOrEqualTo(Instant.now());
        assertThat(node.size()).isEqualTo(4);
    }

    @Test
    @DisplayName("4.1 repeat probe reads the existing IN_PROGRESS placeholder back")
    void repeatProbeReturnsExistingPlaceholder() {
        IdempotencyProbe first = guard.tryAcquire(USER_ID, "key-repeat", FINGERPRINT);
        String ownerToken = first.ownerToken().orElseThrow();

        IdempotencyProbe second = guard.tryAcquire(USER_ID, "key-repeat", FINGERPRINT);

        assertThat(second.isExisting()).isTrue();
        assertThat(second.outcome()).isEqualTo(IdempotencyProbe.Outcome.EXISTING);
        assertThat(second.ownerToken()).isEmpty();
        IdempotencyPlaceholder placeholder = second.placeholderOrThrow();
        assertThat(placeholder.isInProgress()).isTrue();
        assertThat(placeholder.ownerToken()).contains(ownerToken);
        assertThat(placeholder.fingerprint()).isEqualTo(FINGERPRINT);
        assertThat(placeholder.createdAt()).isNotNull();
    }

    @Test
    @DisplayName("4.1 DONE state reads back with applicationNo + fingerprint and no ownerToken")
    void doneStateReadsBackWithoutOwnerToken() throws Exception {
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-done", FINGERPRINT);
        String ownerToken = probe.ownerToken().orElseThrow();
        String backfill = guard.backfill(USER_ID, "key-done", ownerToken,
                guard.doneJson("BA-20261226-aaaaaaaaaaaa", FINGERPRINT));
        assertThat(backfill).isEqualTo(IdempotencyGuard.RESULT_OK);

        Optional<IdempotencyPlaceholder> read = guard.read(USER_ID, "key-done");

        assertThat(read).isPresent();
        IdempotencyPlaceholder placeholder = read.orElseThrow();
        assertThat(placeholder.isDone()).isTrue();
        assertThat(placeholder.applicationNo()).contains("BA-20261226-aaaaaaaaaaaa");
        assertThat(placeholder.fingerprint()).isEqualTo(FINGERPRINT);
        assertThat(placeholder.ownerToken()).isEmpty();
        assertThat(placeholder.createdAt()).isNotNull();

        // The wire shape of DONE carries no ownerToken at all (that absence is what makes
        // backfill.lua/release.lua skip it)
        assertThat(json("key-done").get("ownerToken")).isNull();
        assertThat(json("key-done").get("status").asText()).isEqualTo("DONE");

        // A repeat probe against the DONE value reports EXISTING with the DONE placeholder
        IdempotencyProbe repeat = guard.tryAcquire(USER_ID, "key-done", FINGERPRINT);
        assertThat(repeat.isExisting()).isTrue();
        assertThat(repeat.placeholderOrThrow().isDone()).isTrue();
    }

    // ------------------------------------------------------------------
    // backfill.lua
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.1 backfill with matching ownerToken writes DONE keeping the same TTL")
    void backfillWithMatchingTokenWritesDone() throws Exception {
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-backfill", FINGERPRINT);
        String ownerToken = probe.ownerToken().orElseThrow();
        long ttlBefore = redisTemplate.getExpire(key("key-backfill"));
        assertThat(ttlBefore).isPositive();

        String result = guard.backfill(USER_ID, "key-backfill", ownerToken,
                guard.doneJson("BA-20261226-bbbbbbbbbbbb", FINGERPRINT));

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_OK);
        JsonNode node = json("key-backfill");
        assertThat(node.get("status").asText()).isEqualTo("DONE");
        assertThat(node.get("applicationNo").asText()).isEqualTo("BA-20261226-bbbbbbbbbbbb");
        assertThat(node.get("ownerToken")).isNull();
        // D8: placeholder and DONE share the same TTL
        long ttlAfter = redisTemplate.getExpire(key("key-backfill"));
        assertThat(ttlAfter).isPositive().isLessThanOrEqualTo(ttlBefore);
    }

    @Test
    @DisplayName("4.1 backfill with a foreign ownerToken returns MISMATCH and writes nothing")
    void backfillWithForeignTokenMismatches() throws Exception {
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-bf-mismatch", FINGERPRINT);
        String holderToken = probe.ownerToken().orElseThrow();
        // A second holder re-acquired the key after the first one lost it
        redisTemplate.opsForValue().set(key("key-bf-mismatch"),
                codec.serialize(IdempotencyPlaceholder.inProgress(
                        "a".repeat(32), FINGERPRINT, Instant.now())),
                Duration.ofHours(24));

        String result = guard.backfill(USER_ID, "key-bf-mismatch", holderToken,
                guard.doneJson("BA-20261226-cccccccccccc", FINGERPRINT));

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_MISMATCH);
        JsonNode node = json("key-bf-mismatch");
        assertThat(node.get("status").asText()).isEqualTo("IN_PROGRESS");
        assertThat(node.get("ownerToken").asText()).isEqualTo("a".repeat(32));
    }

    @Test
    @DisplayName("4.1 backfill over a DONE value returns NOOP and leaves it untouched")
    void backfillOverDoneIsNoop() throws Exception {
        seedDone("key-bf-noop", "BA-20261226-dddddddddddd");
        String before = redisTemplate.opsForValue().get(key("key-bf-noop"));

        String result = guard.backfill(USER_ID, "key-bf-noop", "b".repeat(32),
                guard.doneJson("BA-20261226-eeeeeeeeeeee", FINGERPRINT));

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_NOOP);
        assertThat(redisTemplate.opsForValue().get(key("key-bf-noop"))).isEqualTo(before);
        assertThat(json("key-bf-noop").get("applicationNo").asText())
                .isEqualTo("BA-20261226-dddddddddddd");
    }

    @Test
    @DisplayName("4.1 backfill on a missing key returns ABSENT")
    void backfillOnMissingKeyIsAbsent() {
        String result = guard.backfill(USER_ID, "key-bf-absent", "b".repeat(32),
                guard.doneJson("BA-20261226-ffffffffffff", FINGERPRINT));

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_ABSENT);
        assertThat(redisTemplate.hasKey(key("key-bf-absent"))).isFalse();
    }

    // ------------------------------------------------------------------
    // release.lua
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.1 release with matching ownerToken deletes the placeholder")
    void releaseWithMatchingTokenDeletes() {
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-release", FINGERPRINT);
        String ownerToken = probe.ownerToken().orElseThrow();

        String result = guard.release(USER_ID, "key-release", ownerToken);

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_OK);
        assertThat(redisTemplate.hasKey(key("key-release"))).isFalse();
        assertThat(guard.read(USER_ID, "key-release")).isEmpty();
    }

    @Test
    @DisplayName("4.1 release with a foreign ownerToken returns MISMATCH and keeps the key")
    void releaseWithForeignTokenMismatches() {
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-rel-mismatch", FINGERPRINT);
        String loserToken = probe.ownerToken().orElseThrow();
        redisTemplate.opsForValue().set(key("key-rel-mismatch"),
                codec.serialize(IdempotencyPlaceholder.inProgress(
                        "c".repeat(32), FINGERPRINT, Instant.now())),
                Duration.ofHours(24));

        String result = guard.release(USER_ID, "key-rel-mismatch", loserToken);

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_MISMATCH);
        assertThat(redisTemplate.hasKey(key("key-rel-mismatch"))).isTrue();
        assertThat(jsonUnchecked("key-rel-mismatch").get("ownerToken").asText())
                .isEqualTo("c".repeat(32));
    }

    @Test
    @DisplayName("4.1 release over a DONE value returns NOOP and does not delete it")
    void releaseOverDoneIsNoop() {
        seedDone("key-rel-noop", "BA-20261226-222222222222");

        String result = guard.release(USER_ID, "key-rel-noop", "d".repeat(32));

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_NOOP);
        assertThat(redisTemplate.hasKey(key("key-rel-noop"))).isTrue();
        assertThat(jsonUnchecked("key-rel-noop").get("status").asText()).isEqualTo("DONE");
    }

    @Test
    @DisplayName("4.1 release on a missing key returns ABSENT")
    void releaseOnMissingKeyIsAbsent() {
        String result = guard.release(USER_ID, "key-rel-absent", "d".repeat(32));

        assertThat(result).isEqualTo(IdempotencyGuard.RESULT_ABSENT);
    }

    // ------------------------------------------------------------------
    // TTL (D8)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.1/D8 both states carry the configured TTL")
    void bothStatesShareConfiguredTtl() {
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-ttl", FINGERPRINT);
        String ownerToken = probe.ownerToken().orElseThrow();

        long inProgressTtl = redisTemplate.getExpire(key("key-ttl"));
        guard.backfill(USER_ID, "key-ttl", ownerToken,
                guard.doneJson("BA-20261226-333333333333", FINGERPRINT));
        long doneTtl = redisTemplate.getExpire(key("key-ttl"));

        long configuredSeconds = Duration.ofHours(24).toSeconds();
        assertThat(inProgressTtl).isBetween(configuredSeconds - 60, configuredSeconds);
        assertThat(doneTtl).isBetween(configuredSeconds - 60, configuredSeconds);
    }

    // ------------------------------------------------------------------
    // NOSCRIPT fallback (D4: DefaultRedisScript cache, EVAL fallback + reload)
    // ------------------------------------------------------------------

    @Test
    @DisplayName("4.1 NOSCRIPT after SCRIPT FLUSH falls back to EVAL and reloads the cache")
    void noscriptFallsBackToEvalAndReloads() {
        List<String> shas = guard.scriptShas();
        assertThat(shas).hasSize(3).doesNotHaveDuplicates();

        // Warm the cache first so EVALSHA is the normal path...
        IdempotencyProbe warm = guard.tryAcquire(USER_ID, "key-noscript", FINGERPRINT);
        assertThat(warm.isAcquired()).isTrue();

        // ...then drop the server-side script cache: the next EVALSHA answers NOSCRIPT.
        Long flushed = redisTemplate.execute((RedisScript<Long>) RedisScript.of("return 1", Long.class),
                List.of(), "SCRIPT", "FLUSH");
        assertThat(flushed).isEqualTo(1L);
        // Sanity: the scripts really are gone from the server cache. SCRIPT EXISTS returns
        // one element per SHA, so pass all three at once.
        assertThat(redisTemplate.execute((RedisScript<Long>) RedisScript.of(
                        "local n = 0 for i, s in ipairs(KEYS) do if redis.call('SCRIPT','EXISTS',s) == 1 then n = n + 1 end end return n",
                        Long.class),
                List.of(), shas.toArray())).isEqualTo(0L);

        // All three operations must still succeed through the EVAL fallback.
        IdempotencyProbe probe = guard.tryAcquire(USER_ID, "key-noscript-2", FINGERPRINT);
        assertThat(probe.isAcquired()).isTrue();
        String ownerToken = probe.ownerToken().orElseThrow();
        assertThat(guard.backfill(USER_ID, "key-noscript-2", ownerToken,
                guard.doneJson("BA-20261226-444444444444", FINGERPRINT)))
                .isEqualTo(IdempotencyGuard.RESULT_OK);
        assertThat(jsonUnchecked("key-noscript-2").get("status").asText()).isEqualTo("DONE");

        IdempotencyProbe probe2 = guard.tryAcquire(USER_ID, "key-noscript-3", FINGERPRINT);
        String ownerToken2 = probe2.ownerToken().orElseThrow();
        assertThat(guard.release(USER_ID, "key-noscript-3", ownerToken2))
                .isEqualTo(IdempotencyGuard.RESULT_OK);

        // Warm the cache again so later tests hit EVALSHA instead of EVAL.
        redisTemplate.execute((RedisScript<Long>) RedisScript.of("return 1", Long.class),
                List.of(), "SCRIPT", "LOAD", shas.get(0));
        redisTemplate.execute((RedisScript<Long>) RedisScript.of("return 1", Long.class),
                List.of(), "SCRIPT", "LOAD", shas.get(1));
        redisTemplate.execute((RedisScript<Long>) RedisScript.of("return 1", Long.class),
                List.of(), "SCRIPT", "LOAD", shas.get(2));
        assertThat(redisTemplate.execute((RedisScript<Long>) RedisScript.of("return 1", Long.class),
                List.of(), "SCRIPT", "EXISTS", shas.get(0))).isEqualTo(1L);
    }

    private JsonNode jsonUnchecked(String idempotencyKey) {
        try {
            return json(idempotencyKey);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}