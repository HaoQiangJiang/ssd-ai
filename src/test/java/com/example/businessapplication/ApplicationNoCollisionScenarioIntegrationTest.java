package com.example.businessapplication;

import com.example.businessapplication.domain.ApplicationNoGenerator;
import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.idempotency.IdempotencyGuard;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import java.math.BigDecimal;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Task 8.2: scenario "并发冲突时重试" — real MySQL {@code uk_application_no} collisions
 * driven by a controlled {@link ApplicationNoGenerator} bean.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
class ApplicationNoCollisionScenarioIntegrationTest extends IntegrationTestBase {

    private static final String URL = "/api/v1/business-applications";
    private static final String OCCUPIED_NO = "BA-20261226-aaaaaaaaaaaa";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    BusinessApplicationRepository repository;

    @Autowired
    IdempotencyGuard guard;

    @Autowired
    StringRedisTemplate redisTemplate;

    @Autowired
    ObjectMapper objectMapper;

    @MockitoBean
    ApplicationNoGenerator generator;

    @BeforeEach
    void cleanState() {
        repository.deleteAll();
        Set<String> keys = redisTemplate.keys("idem:*");
        if (keys != null && !keys.isEmpty()) {
            redisTemplate.delete(keys);
        }
    }

    private MvcResult postAs(String username, String key) throws Exception {
        return mockMvc.perform(post(URL)
                        .with(httpBasic(username, "secret"))
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100.00}"))
                .andReturn();
    }

    @Test
    @DisplayName("并发冲突时重试")
    void collisionRetryAndThreeAttemptExhaustion() throws Exception {
        // Pre-insert a row occupying OCCUPIED_NO so a real uk_application_no violation happens.
        repository.saveAndFlush(new BusinessApplication(OCCUPIED_NO, 99999L,
                new BigDecimal("50.00"), ApplicationStatus.PENDING, "occupying-key",
                "0".repeat(64)));

        // Part 1: first request collides once on attempt 1 and succeeds on attempt 2;
        // second request also succeeds with a different number.
        when(generator.generate()).thenReturn(
                OCCUPIED_NO,
                "BA-20261226-bbbbbbbbbbbb",
                "BA-20261226-cccccccccccc");

        MvcResult first = postAs("10001", "coll-key-1");
        MvcResult second = postAs("10002", "coll-key-2");
        assertThat(first.getResponse().getStatus()).isEqualTo(201);
        assertThat(second.getResponse().getStatus()).isEqualTo(201);
        String firstNo = objectMapper.readTree(first.getResponse().getContentAsString())
                .get("applicationNo").asText();
        String secondNo = objectMapper.readTree(second.getResponse().getContentAsString())
                .get("applicationNo").asText();
        assertThat(firstNo).isEqualTo("BA-20261226-bbbbbbbbbbbb");
        assertThat(secondNo).isEqualTo("BA-20261226-cccccccccccc");
        assertThat(firstNo).isNotEqualTo(secondNo);
        assertThat(repository.count()).isEqualTo(3);
        assertThat(guard.read(10001L, "coll-key-1").orElseThrow().isDone()).isTrue();

        // Part 2 (tasks 8.2 OQ5): 3 consecutive collisions -> exactly 3 attempts (incl. first)
        // then HTTP 500 INTERNAL_ERROR and the Redis placeholder is released.
        Mockito.reset(generator);
        when(generator.generate()).thenReturn(OCCUPIED_NO);

        MvcResult exhausted = postAs("10001", "coll-key-3");
        assertThat(exhausted.getResponse().getStatus()).isEqualTo(500);
        var errorBody = objectMapper.readTree(exhausted.getResponse().getContentAsString());
        assertThat(errorBody.get("code").asText()).isEqualTo("INTERNAL_ERROR");
        verify(generator, times(3)).generate();
        assertThat(repository.count()).isEqualTo(3);
        assertThat(guard.read(10001L, "coll-key-3")).isEmpty();
    }

    @TestConfiguration
    static class CollisionUsersConfig {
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
