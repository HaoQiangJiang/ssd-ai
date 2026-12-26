package com.example.businessapplication;

import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.idempotency.IdempotencyGuard;
import com.example.businessapplication.idempotency.IdempotencyProbe;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import com.example.businessapplication.service.ApplicationSubmitService;
import com.example.businessapplication.service.ApplicationSubmitTxService;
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
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Task 8.2: fault-injection scenarios over MockMvc with the real coordinator, real MySQL
 * and real Redis guard; only the inner {@code REQUIRES_NEW} writer (and for the pure
 * DB-only branch the Redis probe) is spied to inject controlled failures.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@TestPropertySource(properties = "idem.db-only.wait-limit=80") // 80 x 50ms = 4s convergence budget
class BusinessApplicationFaultScenarioIntegrationTest extends IntegrationTestBase {

    private static final String URL = "/api/v1/business-applications";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    BusinessApplicationRepository repository;

    @Autowired
    StringRedisTemplate redisTemplate;

    @Autowired
    ObjectMapper objectMapper;

    @MockitoSpyBean
    ApplicationSubmitTxService txService;

    @MockitoSpyBean
    IdempotencyGuard guard;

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
                .content(body)
                .with(httpBasic(username, "secret"));
        if (keyHeader != null) {
            request = request.header("Idempotency-Key", keyHeader);
        }
        return mockMvc.perform(request).andReturn();
    }

    private JsonNode body(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private void insertRow(String appNo, long userId, String amount, String key) {
        BigDecimal bd = new BigDecimal(amount);
        repository.saveAndFlush(new BusinessApplication(appNo, userId, bd,
                ApplicationStatus.PENDING, key, ApplicationSubmitService.fingerprintOf(bd)));
    }

    @Test
    @DisplayName("失败后以相同幂等键重试成功")
    void retryWithSameKeyAfterFailureSucceeds() throws Exception {
        long userId = 10001L;
        String key = "fault-retry-key";
        doThrow(new DataIntegrityViolationException("simulated write failure"))
                .doCallRealMethod()
                .when(txService).submitInNewTransaction(eq(userId), any(BigDecimal.class),
                        eq(key), anyString());

        MvcResult failed = postJson("10001", key, "{\"amount\":100.00}");
        assertThat(failed.getResponse().getStatus()).isEqualTo(500);
        assertThat(body(failed).get("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(repository.findByUserIdAndIdempotencyKey(userId, key)).isEmpty();
        assertThat(guard.read(userId, key)).isEmpty();

        MvcResult retry = postJson("10001", key, "{\"amount\":100.00}");
        assertThat(retry.getResponse().getStatus()).isEqualTo(201);
        String appNo = body(retry).get("applicationNo").asText();
        assertThat(repository.findByUserIdAndIdempotencyKey(userId, key)).isPresent()
                .get().extracting(BusinessApplication::getApplicationNo).isEqualTo(appNo);
        assertThat(guard.read(userId, key).orElseThrow().isDone()).isTrue();
    }

    @Test
    @DisplayName("回滚后释放幂等占位")
    void rollbackReleasesPlaceholder() throws Exception {
        long userId = 10001L;
        String key = "rollback-release-key";
        doThrow(new DataIntegrityViolationException("simulated rollback"))
                .doCallRealMethod()
                .when(txService).submitInNewTransaction(eq(userId), any(BigDecimal.class),
                        eq(key), anyString());

        MvcResult failed = postJson("10001", key, "{\"amount\":88.00}");
        assertThat(failed.getResponse().getStatus()).isEqualTo(500);
        // Transaction rolled back and placeholder released (owner-token guarded Lua delete).
        assertThat(repository.findByUserIdAndIdempotencyKey(userId, key)).isEmpty();
        assertThat(guard.rawValue(IdempotencyGuard.key(userId, key)).isEmpty()
                || guard.read(userId, key).isEmpty()).isTrue();
        assertThat(guard.read(userId, key)).isEmpty();

        // Same key immediately acquirable and insertable again.
        MvcResult second = postJson("10001", key, "{\"amount\":88.00}");
        assertThat(second.getResponse().getStatus()).isEqualTo(201);
        assertThat(repository.count()).isEqualTo(1);
        assertThat(guard.read(userId, key).orElseThrow().isDone()).isTrue();
    }

    @Test
    @DisplayName("数据库异常不返回成功")
    void databaseExceptionDoesNotReturnSuccess() throws Exception {
        long userId = 10001L;
        String key = "db-error-key";
        doThrow(new DataIntegrityViolationException("simulated non-unique db failure"))
                .when(txService).submitInNewTransaction(eq(userId), any(BigDecimal.class),
                        eq(key), anyString());

        MvcResult res = postJson("10001", key, "{\"amount\":100.00}");
        assertThat(res.getResponse().getStatus()).isBetween(500, 599);
        JsonNode json = body(res);
        assertThat(json.get("code").asText()).isEqualTo("INTERNAL_ERROR");
        assertThat(json.get("message").asText())
                .doesNotContain("simulated")
                .doesNotContain("SQL")
                .isEqualTo("Internal server error");
        assertThat(repository.count()).isZero();
        assertThat(guard.read(userId, key)).isEmpty();
    }

    @Test
    @DisplayName("DB-only 并发冲突收敛到原结果")
    void dbOnlyConcurrentConflictConverges() throws Exception {
        // Simulate Redis unreachable (non-strict degrade -> UNAVAILABLE DB-only path) and an
        // INSERT losing the race on uk_user_idem for all three branches.
        doReturn(IdempotencyProbe.unavailable()).when(guard)
                .tryAcquire(anyLong(), anyString(), anyString());
        doThrow(new DuplicateKeyException(
                "Duplicate entry for key 'business_application.uk_user_idem'"))
                .when(txService).submitInNewTransaction(anyLong(), any(BigDecimal.class),
                        anyString(), anyString());

        // Branch 1: winner commits slightly later with the SAME fingerprint -> 201 replay.
        long userA = 10001L;
        String key1 = "dbonly-replay-key";
        AtomicReference<Throwable> writer1Error = new AtomicReference<>();
        Thread winner1 = new Thread(() -> {
            try {
                Thread.sleep(250);
                insertRow("BA-20261226-111111111111", userA, "100.00", key1);
            } catch (Throwable t) {
                writer1Error.set(t);
            }
        }, "dbonly-winner-1");
        winner1.setDaemon(true);
        winner1.start();

        MvcResult replay = postJson("10001", key1, "{\"amount\":100.00}");
        winner1.join(5000);
        assertThat(writer1Error.get()).isNull();
        assertThat(replay.getResponse().getStatus()).isEqualTo(201);
        assertThat(body(replay).get("applicationNo").asText())
                .isEqualTo("BA-20261226-111111111111");
        assertThat(repository.findAll()).filteredOn(r -> r.getIdempotencyKey().equals(key1))
                .hasSize(1);

        // Branch 2: winner commits with a DIFFERENT fingerprint -> 409 MISMATCH, not 500.
        String key2 = "dbonly-mismatch-key";
        AtomicReference<Throwable> writer2Error = new AtomicReference<>();
        Thread winner2 = new Thread(() -> {
            try {
                Thread.sleep(200);
                insertRow("BA-20261226-222222222222", userA, "200.00", key2);
            } catch (Throwable t) {
                writer2Error.set(t);
            }
        }, "dbonly-winner-2");
        winner2.setDaemon(true);
        winner2.start();

        MvcResult mismatch = postJson("10001", key2, "{\"amount\":100.00}");
        winner2.join(5000);
        assertThat(writer2Error.get()).isNull();
        assertThat(mismatch.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(mismatch).get("code").asText())
                .isEqualTo("IDEMPOTENCY_PAYLOAD_MISMATCH");
        assertThat(repository.findAll()).filteredOn(r -> r.getIdempotencyKey().equals(key2))
                .hasSize(1);

        // Branch 3: winner never commits within the bounded wait -> 409 IN_PROGRESS + Retry-After.
        String key3 = "dbonly-timeout-key";
        MvcResult timeout = postJson("10001", key3, "{\"amount\":100.00}");
        assertThat(timeout.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(timeout).get("code").asText()).isEqualTo("IDEMPOTENCY_IN_PROGRESS");
        assertThat(timeout.getResponse().getHeader("Retry-After")).isEqualTo("1");
        assertThat(repository.findByUserIdAndIdempotencyKey(userA, key3)).isEmpty();
    }

    @TestConfiguration
    static class FaultUsersConfig {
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
