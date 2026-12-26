package com.example.businessapplication;

import com.example.businessapplication.idempotency.IdempotencyGuard;
import com.example.businessapplication.idempotency.IdempotencyStoreUnavailableException;
import com.example.businessapplication.repository.BusinessApplicationRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/**
 * Task 8.2: scenario "strict 模式 Redis 不可达返回 503" with {@code idem.redis.strict=true}.
 * The shared Testcontainers Redis instance is left running for other test classes;
 * unavailability of the guard is simulated at the {@link IdempotencyGuard} bean boundary
 * (guard-level strict connection failure behaviour itself is covered in group 4 tests).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.MOCK)
@AutoConfigureMockMvc
@TestPropertySource(properties = "idem.redis.strict=true")
class StrictModeRedisUnavailableScenarioIntegrationTest extends IntegrationTestBase {

    private static final String URL = "/api/v1/business-applications";

    @Autowired
    MockMvc mockMvc;

    @Autowired
    BusinessApplicationRepository repository;

    @Autowired
    ObjectMapper objectMapper;

    @MockitoBean
    IdempotencyGuard guard;

    @BeforeEach
    void cleanDb() {
        repository.deleteAll();
    }

    @Test
    @DisplayName("strict 模式 Redis 不可达返回 503")
    void strictModeRedisUnavailableReturns503() throws Exception {
        when(guard.tryAcquire(anyLong(), anyString(), anyString()))
                .thenThrow(new IdempotencyStoreUnavailableException("Redis unreachable"));

        var result = mockMvc.perform(post(URL)
                        .with(httpBasic("10001", "secret"))
                        .header("Idempotency-Key", "strict-503-key")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100.00}"))
                .andReturn();

        assertThat(result.getResponse().getStatus()).isEqualTo(503);
        var body = objectMapper.readTree(result.getResponse().getContentAsString());
        assertThat(body.get("code").asText()).isEqualTo("IDEMPOTENCY_STORE_UNAVAILABLE");
        assertThat(repository.count()).isZero();
    }

    @TestConfiguration
    static class StrictUsersConfig {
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
