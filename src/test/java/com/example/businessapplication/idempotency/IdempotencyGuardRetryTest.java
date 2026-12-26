package com.example.businessapplication.idempotency;

import com.fasterxml.jackson.databind.json.JsonMapper;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Tasks 4.2 + 4.4 — degrade/strict mode and the bounded in-process retry, as pure
 * Mockito unit tests (no Spring context, no Testcontainers): the {@link StringRedisTemplate}
 * is mocked per test so a fresh {@link IdempotencyGuard} can be built around it without
 * touching any shared bean.
 *
 * <ul>
 *   <li><b>4.2 degrade mode</b> ({@code strict=false}): Redis exception during
 *       {@code tryAcquire} → {@link IdempotencyProbe#unavailable()} instead of a throw —
 *       the caller keeps going down the DB-only path</li>
 *   <li><b>4.2 strict mode</b> ({@code strict=true}): the same exception surfaces as
 *       {@link IdempotencyStoreUnavailableException} (mapped to 503 upper up)</li>
 *   <li><b>4.4 bounded retry</b>: a constant Redis failure on {@code backfill} is retried
 *       exactly {@code idem.backfill.retry-limit} times and then gives up with {@code null}
 *       (final WARN, nothing propagates); a failure followed by success stops early;
 *       business result codes (NOOP/MISMATCH) are <b>not</b> retried</li>
 * </ul>
 *
 * <p>Retry counting uses an {@link AtomicInteger} inside a Mockito {@code Answer} on the
 * varargs overload {@code execute(RedisScript, List, Object...)} — the same overload the
 * guard calls — which sidesteps Mockito's varargs matching quirks.
 */
class IdempotencyGuardRetryTest {

    private static final long USER_ID = 4242L;
    private static final String IDEM_KEY = "key-retry";
    private static final String FULL_KEY = "idem:4242:key-retry";
    private static final String FINGERPRINT = "e".repeat(64);
    private static final String OWNER_TOKEN = "a".repeat(32);
    private static final int RETRY_LIMIT = 5;

    private StringRedisTemplate redisTemplate;
    private IdemProperties properties;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        properties = properties(
                /* strict */ false,
                /* retryLimit */ RETRY_LIMIT,
                /* ttlSeconds */ 86400L,
                /* olderThanSeconds */ 60L);
    }

    private IdempotencyGuard guard() {
        IdempotencyPlaceholderCodec codec =
                new IdempotencyPlaceholderCodec(new JsonMapper().findAndRegisterModules());
        return new IdempotencyGuard(redisTemplate, codec, properties);
    }

    private IdemProperties properties(boolean strict, int retryLimit, long ttlSeconds,
                                      long olderThanSeconds) {
        return new IdemProperties(
                new IdemProperties.Redis(java.time.Duration.ofSeconds(ttlSeconds), strict),
                new IdemProperties.Backfill(retryLimit),
                new IdemProperties.Reconcile(java.time.Duration.ofSeconds(olderThanSeconds)),
                new IdemProperties.DbOnly(10));
    }

    /** Stubs the varargs script-execute overload with a counting answer. */
    @SuppressWarnings("unchecked")
    private AtomicInteger stubExecute(Answer answer) {
        AtomicInteger calls = new AtomicInteger();
        doAnswer(invocation -> {
            calls.incrementAndGet();
            return answer.answer(invocation);
        }).when(redisTemplate).execute(any(RedisScript.class), anyList(), any(Object[].class));
        return calls;
    }

    @FunctionalInterface
    private interface Answer {
        Object answer(org.mockito.invocation.InvocationOnMock invocation) throws Throwable;
    }

    // ------------------------------------------------------------------
    // Task 4.2: degrade vs strict mode on Redis failure during tryAcquire
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("4.2 degrade vs strict mode")
    class DegradeAndStrict {

        @Test
        @DisplayName("4.2 degrade mode: Redis failure degrades to UNAVAILABLE probe (DB-only path)")
        @SuppressWarnings("unchecked")
        void degradeModeReturnsUnavailableProbe() {
            ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
            when(valueOps.setIfAbsent(eq(FULL_KEY), any(String.class), any(java.time.Duration.class)))
                    .thenThrow(new RuntimeException("Connection refused"));

            IdempotencyProbe probe = guard().tryAcquire(USER_ID, IDEM_KEY, FINGERPRINT);

            assertThat(probe.isUnavailable()).isTrue();
            assertThat(probe.outcome()).isEqualTo(IdempotencyProbe.Outcome.UNAVAILABLE);
            assertThat(probe.ownerToken()).isEmpty();
            assertThat(probe.placeholder()).isEmpty();
        }

        @Test
        @DisplayName("4.2 strict mode: Redis failure raises IdempotencyStoreUnavailableException (503)")
        @SuppressWarnings("unchecked")
        void strictModeThrowsStoreUnavailable() {
            properties = properties(
                    /* strict */ true, RETRY_LIMIT, 86400L, 60L);
            ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
            RuntimeException redisFailure = new RuntimeException("Connection refused");
            when(valueOps.setIfAbsent(eq(FULL_KEY), any(String.class), any(java.time.Duration.class)))
                    .thenThrow(redisFailure);

            assertThatThrownBy(() -> guard().tryAcquire(USER_ID, IDEM_KEY, FINGERPRINT))
                    .isInstanceOf(IdempotencyStoreUnavailableException.class)
                    .hasMessageContaining("strict=true")
                    .hasCause(redisFailure);
        }

        @Test
        @DisplayName("4.2 strict mode: successful probe is unaffected by the flag")
        @SuppressWarnings("unchecked")
        void strictModeDoesNotAffectSuccessPath() {
            properties = properties(
                    /* strict */ true, RETRY_LIMIT, 86400L, 60L);
            ValueOperations<String, String> valueOps = redisTemplate.opsForValue();
            when(valueOps.setIfAbsent(eq(FULL_KEY), any(String.class), any(java.time.Duration.class)))
                    .thenReturn(Boolean.TRUE);

            IdempotencyProbe probe = guard().tryAcquire(USER_ID, IDEM_KEY, FINGERPRINT);

            assertThat(probe.isAcquired()).isTrue();
            assertThat(probe.ownerToken()).isPresent();
        }
    }

    // ------------------------------------------------------------------
    // Task 4.4: bounded in-process retry on backfill
    // ------------------------------------------------------------------

    @Nested
    @DisplayName("4.4 bounded in-process retry")
    class BoundedRetry {

        @Test
        @DisplayName("4.4 constant Redis failure: exactly retry-limit attempts, then give up with null")
        void constantFailureRetriesUpToLimitThenGivesUp() {
            AtomicInteger calls = stubExecute(invocation -> {
                throw new RuntimeException("Redis connection reset");
            });

            String result = guard().backfill(USER_ID, IDEM_KEY, OWNER_TOKEN,
                    guard().doneJson("BA-20261226-555555555555", FINGERPRINT));

            assertThat(result).isNull();
            assertThat(calls).hasValue(RETRY_LIMIT);
            verify(redisTemplate, times(RETRY_LIMIT))
                    .execute(any(RedisScript.class), anyList(), any(Object[].class));
        }

        @Test
        @DisplayName("4.4 failure then success: retries stop early, result is the script code")
        void failureThenSuccessStopsEarly() {
            AtomicInteger calls = new AtomicInteger();
            stubExecute(invocation -> {
                if (calls.incrementAndGet() < 2) {
                    throw new RuntimeException("Redis connection reset");
                }
                return IdempotencyGuard.RESULT_OK;
            });

            String result = guard().backfill(USER_ID, IDEM_KEY, OWNER_TOKEN,
                    guard().doneJson("BA-20261226-666666666666", FINGERPRINT));

            assertThat(result).isEqualTo(IdempotencyGuard.RESULT_OK);
            assertThat(calls).hasValue(2);
        }

        @Test
        @DisplayName("4.4 two failures then NOOP: business result is returned without further retries")
        void twoFailuresThenNoopStopsEarly() {
            AtomicInteger calls = new AtomicInteger();
            stubExecute(invocation -> {
                if (calls.incrementAndGet() < 3) {
                    throw new RuntimeException("Redis connection reset");
                }
                return IdempotencyGuard.RESULT_NOOP;
            });

            String result = guard().backfill(USER_ID, IDEM_KEY, OWNER_TOKEN,
                    guard().doneJson("BA-20261226-777777777777", FINGERPRINT));

            assertThat(result).isEqualTo(IdempotencyGuard.RESULT_NOOP);
            assertThat(calls).hasValue(3);
        }

        @Test
        @DisplayName("4.4 business NOOP on first attempt: no retry at all (count == 1)")
        void businessNoopIsNotRetried() {
            AtomicInteger calls = stubExecute(invocation -> IdempotencyGuard.RESULT_NOOP);

            String result = guard().backfill(USER_ID, IDEM_KEY, OWNER_TOKEN,
                    guard().doneJson("BA-20261226-888888888888", FINGERPRINT));

            assertThat(result).isEqualTo(IdempotencyGuard.RESULT_NOOP);
            assertThat(calls).hasValue(1);
        }

        @Test
        @DisplayName("4.4 business MISMATCH on first attempt: no retry at all (count == 1)")
        void businessMismatchIsNotRetried() {
            AtomicInteger calls = stubExecute(invocation -> IdempotencyGuard.RESULT_MISMATCH);

            String result = guard().backfill(USER_ID, IDEM_KEY, OWNER_TOKEN,
                    guard().doneJson("BA-20261226-999999999999", FINGERPRINT));

            assertThat(result).isEqualTo(IdempotencyGuard.RESULT_MISMATCH);
            assertThat(calls).hasValue(1);
        }

        @Test
        @DisplayName("4.4 release shares the same bounded retry semantics")
        void releaseSharesBoundedRetry() {
            AtomicInteger calls = stubExecute(invocation -> {
                throw new RuntimeException("Redis connection reset");
            });

            String result = guard().release(USER_ID, IDEM_KEY, OWNER_TOKEN);

            assertThat(result).isNull();
            assertThat(calls).hasValue(RETRY_LIMIT);
        }

        @Test
        @DisplayName("4.4 retryLimit=1: a single failure gives up immediately")
        void retryLimitOneGivesUpImmediately() {
            properties = properties(
                    /* strict */ false, /* retryLimit */ 1, 86400L, 60L);
            AtomicInteger calls = stubExecute(invocation -> {
                throw new RuntimeException("Redis connection reset");
            });

            String result = guard().backfill(USER_ID, IDEM_KEY, OWNER_TOKEN,
                    guard().doneJson("BA-20261226-aaaaaaaaaaaa", FINGERPRINT));

            assertThat(result).isNull();
            assertThat(calls).hasValue(1);
        }
    }
}