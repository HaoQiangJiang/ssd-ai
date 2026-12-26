package com.example.businessapplication;

import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.idempotency.IdempotencyGuard;
import com.example.businessapplication.idempotency.IdempotencyProbe;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Task 8.1 / 8.2: pure end-to-end scenarios through MockMvc with the real Spring Security
 * filter chain, real MySQL (Flyway-migrated) and real Redis (Testcontainers singletons).
 *
 * <p>Non-transactional on purpose: inner {@code REQUIRES_NEW} transactions commit on their
 * own connection, so each test method cleans DB and Redis keys up front.</p>
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class BusinessApplicationScenarioIntegrationTest extends IntegrationTestBase {

    private static final String URL = "/api/v1/business-applications";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    BusinessApplicationRepository repository;

    @Autowired
    StringRedisTemplate redisTemplate;

    @Autowired
    IdempotencyGuard guard;

    @Autowired
    ObjectMapper objectMapper;

    @BeforeEach
    void cleanState() {
        repository.deleteAll();
        Set<String> keys = redisTemplate.keys("idem:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    private MvcResult postJson(String username, String keyHeader, String body) throws Exception {
        var request = post(URL)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body);
        if (username != null) {
            request = request.with(httpBasic(username, "secret"));
        }
        if (keyHeader != null) {
            request = request.header("Idempotency-Key", keyHeader);
        }
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private BusinessApplication saveRow(String appNo, long userId, String amount, String key) {
        BigDecimal bd = new BigDecimal(amount);
        return repository.saveAndFlush(new BusinessApplication(appNo, userId, bd,
                ApplicationStatus.PENDING, key, com.example.businessapplication.service
                .ApplicationSubmitService.fingerprintOf(bd)));
    }

    @Test
    @DisplayName("提交成功")
    void submitSuccess() throws Exception {
        MvcResult res = postJson("10001", "scen-01-key", "{\"amount\":100.00}");
        assertThat(res.getResponse().getStatus()).isEqualTo(201);
        JsonNode json = body(res);
        assertThat(json.get("applicationNo").asText()).isNotBlank();
        assertThat(json.get("status").asText()).isEqualTo("PENDING");
        assertThat(json.get("amount").decimalValue().compareTo(new BigDecimal("100.00"))).isZero();

        List<BusinessApplication> rows = repository.findAll();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getApplicationNo()).isEqualTo(json.get("applicationNo").asText());
        assertThat(rows.get(0).getUserId()).isEqualTo(10001L);
        assertThat(rows.get(0).getIdempotencyKey()).isEqualTo("scen-01-key");
    }

    @Test
    @DisplayName("未认证用户被拒绝")
    void unauthenticatedRejected() throws Exception {
        MvcResult res = postJson(null, "scen-02-key", "{\"amount\":100.00}");
        assertThat(res.getResponse().getStatus()).isEqualTo(401);
        assertThat(res.getResponse().getHeader("Location")).isNull();
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("幂等键缺失")
    void idempotencyKeyMissing() throws Exception {
        MvcResult missing = postJson("10001", null, "{\"amount\":100.00}");
        assertThat(missing.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(missing).get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");

        MvcResult blank = postJson("10001", "   ", "{\"amount\":100.00}");
        assertThat(blank.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(blank).get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("幂等键格式非法")
    void idempotencyKeyInvalid() throws Exception {
        for (String badKey : List.of("k".repeat(65), "bad key", "键-1", "key@1", "key/1")) {
            MvcResult res = postJson("10001", badKey, "{\"amount\":100.00}");
            assertThat(res.getResponse().getStatus()).as("key=%s", badKey).isEqualTo(400);
            assertThat(body(res).get("code").asText()).isEqualTo("IDEMPOTENCY_KEY_INVALID");
        }
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("金额缺失")
    void amountMissing() throws Exception {
        for (String badBody : List.of("{}", "{\"amount\":null}")) {
            MvcResult res = postJson("10001", "scen-05-key", badBody);
            assertThat(res.getResponse().getStatus()).isEqualTo(400);
            JsonNode json = body(res);
            assertThat(json.get("code").asText()).isEqualTo("AMOUNT_INVALID");
            assertThat(json.get("message").asText()).isNotBlank();
        }
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("金额为零")
    void amountZero() throws Exception {
        for (String zero : List.of("0", "0.00")) {
            MvcResult res = postJson("10001", "scen-06-key", "{\"amount\":" + zero + "}");
            assertThat(res.getResponse().getStatus()).isEqualTo(400);
            assertThat(body(res).get("code").asText()).isEqualTo("AMOUNT_INVALID");
        }
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("金额为负数")
    void amountNegative() throws Exception {
        MvcResult res = postJson("10001", "scen-07-key", "{\"amount\":-0.01}");
        assertThat(res.getResponse().getStatus()).isEqualTo(400);
        assertThat(body(res).get("code").asText()).isEqualTo("AMOUNT_INVALID");
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("金额超两位小数被拒绝")
    void amountScaleOrPrecisionExceeded() throws Exception {
        for (String amount : List.of("100.999", "10000000000000000.00")) {
            MvcResult res = postJson("10001", "scen-08-key", "{\"amount\":" + amount + "}");
            assertThat(res.getResponse().getStatus()).as("amount=%s", amount).isEqualTo(400);
            assertThat(body(res).get("code").asText()).isEqualTo("AMOUNT_INVALID");
        }
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("编号格式与唯一性")
    void numberFormatAndUniqueness() throws Exception {
        Set<String> numbers = new HashSet<>();
        for (int i = 0; i < 5; i++) {
            MvcResult res = postJson("10001", "scen-09-key-" + i, "{\"amount\":10.00}");
            assertThat(res.getResponse().getStatus()).isEqualTo(201);
            String appNo = body(res).get("applicationNo").asText();
            assertThat(appNo).matches("^BA-\\d{8}-[0-9a-f]{12}$").hasSize(24);
            assertThat(numbers.add(appNo)).as("unique applicationNo").isTrue();
        }
        assertThat(repository.count()).isEqualTo(5);
        assertThat(repository.findAll()).extracting(BusinessApplication::getApplicationNo)
                .containsExactlyInAnyOrderElementsOf(numbers);
    }

    @Test
    @DisplayName("重复提交返回原申请")
    void duplicateSubmitReturnsOriginal() throws Exception {
        MvcResult first = postJson("10001", "scen-10-key", "{\"amount\":100}");
        assertThat(first.getResponse().getStatus()).isEqualTo(201);

        // 100, 100.0 and 100.00 normalize to the same fingerprint (D2), so all replay.
        for (String amount : List.of("100", "100.0", "100.00")) {
            MvcResult again = postJson("10001", "scen-10-key", "{\"amount\":" + amount + "}");
            assertThat(again.getResponse().getStatus()).isEqualTo(201);
            JsonNode replayJson = body(again);
            assertThat(replayJson.get("applicationNo").asText())
                    .isEqualTo(body(first).get("applicationNo").asText());
            assertThat(replayJson.get("status").asText())
                    .isEqualTo(body(first).get("status").asText());
            assertThat(replayJson.get("amount").decimalValue()
                    .compareTo(body(first).get("amount").decimalValue())).isZero();
        }
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("不同幂等键创建不同申请")
    void differentKeysCreateDifferentApplications() throws Exception {
        MvcResult first = postJson("10001", "scen-11-key-a", "{\"amount\":100.00}");
        MvcResult second = postJson("10001", "scen-11-key-b", "{\"amount\":100.00}");
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        assertThat(second.getResponse().getStatus()).isEqualTo(201);
        assertThat(body(first).get("applicationNo").asText())
                .isNotEqualTo(body(second).get("applicationNo").asText());
        assertThat(repository.count()).isEqualTo(2);
    }

    @Test
    @DisplayName("并发重复提交只创建一条")
    void concurrentDuplicateCreatesOnlyOne() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<MvcResult>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    start.await(5, TimeUnit.SECONDS);
                    return postJson("10001", "scen-12-key", "{\"amount\":100.00}");
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            start.countDown();
            String firstNo = null;
            for (Future<MvcResult> future : futures) {
                MvcResult res = future.get(20, TimeUnit.SECONDS);
                assertThat(res.getResponse().getStatus()).isEqualTo(201);
                String no = body(res).get("applicationNo").asText();
                if (firstNo == null) {
                    firstNo = no;
                } else {
                    assertThat(no).isEqualTo(firstNo);
                }
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("同键不同金额返回 409")
    void sameKeyDifferentAmountConflict() throws Exception {
        MvcResult first = postJson("10001", "scen-13-key", "{\"amount\":100.00}");
        assertThat(first.getResponse().getStatus()).isEqualTo(201);

        MvcResult second = postJson("10001", "scen-13-key", "{\"amount\":200.00}");
        assertThat(second.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(second).get("code").asText()).isEqualTo("IDEMPOTENCY_PAYLOAD_MISMATCH");
        assertThat(repository.count()).isEqualTo(1);
        BusinessApplication original = repository.findAll().get(0);
        assertThat(original.getAmount().compareTo(new BigDecimal("100.00"))).isZero();
        assertThat(original.getApplicationNo()).isEqualTo(body(first).get("applicationNo").asText());
    }

    @Test
    @DisplayName("原记录处理中有界等待后返回原结果")
    void inProgressBoundedWaitReturnsOriginal() throws Exception {
        long userId = 10001L;
        String key = "scen-14-key";
        String amount = "100.00";
        String fp = com.example.businessapplication.service.ApplicationSubmitService
                .fingerprintOf(new BigDecimal(amount));

        IdempotencyProbe probe = guard.tryAcquire(userId, key, fp);
        assertThat(probe.ownerToken()).isPresent();
        assertThat(guard.read(userId, key).orElseThrow().isInProgress()).isTrue();

        String expectedNo = "BA-20261226-abcdef012345";
        AtomicReference<Throwable> writerError = new AtomicReference<>();
        Thread winner = new Thread(() -> {
            try {
                Thread.sleep(300);
                saveRow(expectedNo, userId, amount, key);
            } catch (Throwable t) {
                writerError.set(t);
            }
        });
        winner.setDaemon(true);
        winner.start();

        MvcResult res = postJson("10001", key, "{\"amount\":100.00}");
        winner.join(5000);
        assertThat(writerError.get()).isNull();
        assertThat(res.getResponse().getStatus()).isEqualTo(201);
        assertThat(body(res).get("applicationNo").asText()).isEqualTo(expectedNo);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("有界等待超时返回 409")
    void inProgressBoundedWaitTimeoutReturns409() throws Exception {
        long userId = 10001L;
        String key = "scen-15-key";
        String fp = com.example.businessapplication.service.ApplicationSubmitService
                .fingerprintOf(new BigDecimal("100.00"));
        assertThat(guard.tryAcquire(userId, key, fp).ownerToken()).isPresent();

        MvcResult res = postJson("10001", key, "{\"amount\":100.00}");
        assertThat(res.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(res).get("code").asText()).isEqualTo("IDEMPOTENCY_IN_PROGRESS");
        assertThat(res.getResponse().getHeader("Retry-After")).isEqualTo("1");
        assertThat(repository.count()).isZero();
    }

    @Test
    @DisplayName("TTL 过期后 DB 兜底")
    void ttlExpiredFallsBackToDb() throws Exception {
        String key = "scen-16-key";
        MvcResult first = postJson("10001", key, "{\"amount\":100.00}");
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        String originalNo = body(first).get("applicationNo").asText();
        assertThat(guard.read(10001L, key).orElseThrow().isDone()).isTrue();

        // Simulate Redis key expiry/eviction: DB uk_user_idem is the truth source.
        assertThat(redisTemplate.delete(IdempotencyGuard.key(10001L, key))).isTrue();

        MvcResult second = postJson("10001", key, "{\"amount\":100.00}");
        assertThat(second.getResponse().getStatus()).isEqualTo(201);
        assertThat(body(second).get("applicationNo").asText()).isEqualTo(originalNo);
        assertThat(repository.count()).isEqualTo(1);
    }

    @Test
    @DisplayName("请求参数篡改 userId 被忽略")
    void tamperedUserIdIgnored() throws Exception {
        MvcResult res = postJson("10001", "scen-17-key",
                "{\"amount\":100.00,\"userId\":10002,\"idempotencyKey\":\"evil-key\"}");
        assertThat(res.getResponse().getStatus()).isEqualTo(201);
        List<BusinessApplication> rows = repository.findAll();
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).getUserId()).isEqualTo(10001L);
        assertThat(rows.get(0).getIdempotencyKey()).isEqualTo("scen-17-key");
    }

    @Test
    @DisplayName("幂等键按用户隔离")
    void idempotencyKeyIsolatedPerUser() throws Exception {
        String sharedKey = "shared-key-18";
        MvcResult a = postJson("10001", sharedKey, "{\"amount\":100.00}");
        MvcResult b = postJson("10002", sharedKey, "{\"amount\":100.00}");
        assertThat(a.getResponse().getStatus()).isEqualTo(201);
        assertThat(b.getResponse().getStatus()).isEqualTo(201);
        assertThat(body(a).get("applicationNo").asText())
                .isNotEqualTo(body(b).get("applicationNo").asText());
        assertThat(repository.findByUserIdAndIdempotencyKey(10001L, sharedKey)).isPresent();
        assertThat(repository.findByUserIdAndIdempotencyKey(10002L, sharedKey)).isPresent();
        assertThat(repository.count()).isEqualTo(2);
    }

    @TestConfiguration
    static class ScenarioUsersConfig {
        @Bean
        UserDetailsService userDetailsService(PasswordEncoder passwordEncoder) {
            return new InMemoryUserDetailsManager(
                    User.withUsername("10001").password(passwordEncoder.encode("secret"))
                            .roles("USER").build(),
                    User.withUsername("10002").password(passwordEncoder.encode("secret"))
                            .roles("USER").build());
        }
    }
}
