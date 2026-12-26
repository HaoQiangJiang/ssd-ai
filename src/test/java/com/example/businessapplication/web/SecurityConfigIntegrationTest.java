package com.example.businessapplication.web;

import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.service.ApplicationSubmitService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tasks 7.1 (design.md D7): the submit endpoint requires authentication and
 * {@code userId} comes from the principal, never the body.
 *
 * <p>Uses the default filter chain (no {@code addFilters = false}) so the real
 * {@link SecurityConfig} filter chain is exercised: unauthenticated POST → 401
 * with no redirect, Basic auth → 201 with the principal's user id. Flat class
 * on purpose: a single shared context, and the {@code @MockitoBean} reset is
 * then unambiguous between cases.</p>
 */
@WebMvcTest(BusinessApplicationController.class)
@Import(SecurityConfig.class)
class SecurityConfigIntegrationTest {

    private static final String URL = "/api/v1/business-applications";

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @MockitoBean
    private ApplicationSubmitService submitService;

    // ------------------------------------------------------------- ① unauthenticated

    @Test
    @DisplayName("① unauthenticated POST → 401, no Location header, service never called")
    void unauthenticatedPostReturns401() throws Exception {
        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "Key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100.00}"))
                .andExpect(status().isUnauthorized())
                .andExpect(header().doesNotExist("Location"));

        verify(submitService, never()).submit(any(), any(), any());
    }

    // ------------------------------------------------------------- ② Basic auth

    @Test
    @DisplayName("② Basic auth → 201; body userId is ignored, principal wins")
    void basicAuthResolvesUserIdFromPrincipal() throws Exception {
        when(submitService.submit(eq(10001L), any(), eq("Key-1")))
                .thenReturn(application(10001L, "BA-20261226-aaaaaaaaaaaa"));

        mockMvc.perform(post(URL)
                        .with(httpBasic("10001", "secret"))
                        .header("Idempotency-Key", "Key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100.00,\"userId\":99999}"))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.applicationNo").value("BA-20261226-aaaaaaaaaaaa"))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.amount").value(100.00));

        verify(submitService).submit(eq(10001L), any(), eq("Key-1"));
    }

    @Test
    @DisplayName("② second user with the same key is resolved from its own principal")
    void secondUserSameKeyResolvesFromItsPrincipal() throws Exception {
        when(submitService.submit(eq(10002L), any(), eq("Key-1")))
                .thenReturn(application(10002L, "BA-20261226-bbbbbbbbbbbb"));

        mockMvc.perform(post(URL)
                        .with(httpBasic("10002", "secret"))
                        .header("Idempotency-Key", "Key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100.00}"))
                .andExpect(status().isCreated());

        verify(submitService).submit(eq(10002L), any(), eq("Key-1"));
    }

    // ------------------------------------------------------------- ③ bad credentials

    @Test
    @DisplayName("③ wrong password → 401, no service call")
    void wrongPasswordReturns401() throws Exception {
        mockMvc.perform(post(URL)
                        .with(httpBasic("10001", "bad"))
                        .header("Idempotency-Key", "Key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100.00}"))
                .andExpect(status().isUnauthorized());

        verify(submitService, never()).submit(any(), any(), any());
    }

    // ------------------------------------------------------------- ④ SecurityContext principal

    @Test
    @WithMockUser(username = "10001")
    @DisplayName("④ @WithMockUser username is resolved as the user id")
    void mockUserResolvesUserId() throws Exception {
        when(submitService.submit(eq(10001L), any(), eq("Key-1")))
                .thenReturn(application(10001L, "BA-20261226-cccccccccccc"));

        mockMvc.perform(post(URL)
                        .header("Idempotency-Key", "Key-1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":100.00}"))
                .andExpect(status().isCreated());

        verify(submitService).submit(eq(10001L), any(), eq("Key-1"));
    }

    // ------------------------------------------------------------- helpers

    private BusinessApplication application(long userId, String applicationNo) {
        return new BusinessApplication(applicationNo, userId, new BigDecimal("100.00"),
                ApplicationStatus.PENDING, "Key-1", "v1:fingerprint");
    }

    /**
     * In-memory users for the Basic-auth cases. The {@link PasswordEncoder} bean
     * comes from the imported {@link SecurityConfig} (BCrypt); passwords are
     * encoded with it so no plaintext credentials live in production config.
     */
    @TestConfiguration
    static class UserDetailsServiceConfig {

        @Bean
        UserDetailsService userDetailsService(PasswordEncoder passwordEncoder) {
            List<UserDetails> users = List.of(
                    User.withUsername("10001").password(passwordEncoder.encode("secret")).roles("USER").build(),
                    User.withUsername("10002").password(passwordEncoder.encode("secret")).roles("USER").build());
            return new InMemoryUserDetailsManager(users);
        }
    }
}
