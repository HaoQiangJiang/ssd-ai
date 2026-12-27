package com.example.businessapplication.web;

import com.example.businessapplication.domain.ApplicationStatus;
import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.exception.ApplicationNumberExhaustedException;
import com.example.businessapplication.exception.IdempotencyInProgressException;
import com.example.businessapplication.exception.IdempotencyPayloadMismatchException;
import com.example.businessapplication.idempotency.IdempotencyStoreUnavailableException;
import com.example.businessapplication.service.ApplicationSubmitService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Tasks 6.1–6.4 — the API layer against the real advice: key validation (D1), the trusted
 * userId from the SecurityContext (D7), the D6 error contract, and the 201-same-body DONE
 * replay (tasks 6.4).
 *
 * <p>Spring Security is on the classpath, so the auto-configured filter chain is disabled by
 * a nested test {@code SecurityFilterChain} bean (permit-all, CSRF off) and the principal is
 * injected per request via {@link SecurityMockMvcRequestPostProcessors#user} with the
 * numeric name "12345" — which is what the controller parses. Real authentication stays
 * group 7.
 */
@WebMvcTest(BusinessApplicationController.class)
class BusinessApplicationControllerTest {

    private static final String URL = "/api/v1/business-applications";
    private static final String KEY = "Key_1:ABC";
    private static final String APPLICATION_NO = "BA-20261226-a1b2c3d4e5f6";
    private static final String FIRST_BODY =
            "{\"applicationNo\":\"" + APPLICATION_NO + "\",\"status\":\"PENDING\",\"amount\":1000.00}";

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private ApplicationSubmitService submitService;

    private BusinessApplication application;

    /** Disables the default Spring Security chain for this slice only (auth is group 7). */
    @org.springframework.boot.test.context.TestConfiguration
    static class SecurityConfig {

        @org.springframework.context.annotation.Bean
        org.springframework.security.web.SecurityFilterChain filterChain(HttpSecurity http) throws Exception {
            return http.csrf(AbstractHttpConfigurer::disable)
                    .authorizeHttpRequests(registry -> registry.anyRequest().permitAll())
                    .build();
        }
    }

    @BeforeEach
    void setUp() {
        application = new BusinessApplication(
                APPLICATION_NO, 12345L, new BigDecimal("1000.00"),
                ApplicationStatus.PENDING, KEY, "f".repeat(64));
    }

    private UserDetails principal() {
        return User.withUsername("12345")
                .password("")
                .authorities(AuthorityUtils.createAuthorityList("ROLE_USER"))
                .build();
    }

    // ------------------------------------------------------------------ 6.2/6.4 happy path + replay

    @Test
    @DisplayName("valid request → 201 with applicationNo/status/amount; userId=12345 from principal, key verbatim")
    void validRequestReturnsCreated() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY))).thenReturn(application);

        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isCreated())
                .andExpect(content().json(FIRST_BODY))
                .andExpect(jsonPath("$.applicationNo").value(APPLICATION_NO))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.amount").value(1000.00));

        verify(submitService).submit(eq(12345L), eq(new BigDecimal("1000")), eq(KEY));
    }

    @Test
    @DisplayName("body-carried userId/idempotencyKey are ignored: service still gets 12345L and the header key")
    void bodyCarriedUserIdAndKeyAreIgnored() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY))).thenReturn(application);

        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000,\"userId\":99999,\"idempotencyKey\":\"evil\"}"))
                .andExpect(status().isCreated())
                .andExpect(content().json(FIRST_BODY));

        verify(submitService).submit(eq(12345L), eq(new BigDecimal("1000")), eq(KEY));
    }

    @Test
    @DisplayName("DONE replay → 201 with the same body as the first submission (tasks 6.4)")
    void doneReplayReturnsSameBody() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY))).thenReturn(application);

        String first = mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isCreated())
                .andReturn().getResponse().getContentAsString();

        // Same key, same fingerprint: the service hands back the original application.
        String replay = mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isCreated())
                .andExpect(content().json(FIRST_BODY))
                .andReturn().getResponse().getContentAsString();

        org.assertj.core.api.Assertions.assertThat(replay).isEqualTo(first);
    }

    // ------------------------------------------------------------------ 6.2 key validation

    @Test
    @DisplayName("missing Idempotency-Key header → 400 IDEMPOTENCY_KEY_REQUIRED, service untouched")
    void missingKeyIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));

        verifyNoInteractions(submitService);
    }

    @Test
    @DisplayName("blank Idempotency-Key header → 400 IDEMPOTENCY_KEY_REQUIRED, service untouched")
    void blankKeyIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", "   ")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REQUIRED"));

        verifyNoInteractions(submitService);
    }

    @Test
    @DisplayName("key with space/special char → 400 IDEMPOTENCY_KEY_INVALID, service untouched")
    void malformedKeyIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", "bad key!")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_INVALID"));

        verifyNoInteractions(submitService);
    }

    @Test
    @DisplayName("65-character key → 400 IDEMPOTENCY_KEY_INVALID, service untouched")
    void overlongKeyIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", "a".repeat(65))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_INVALID"));

        verifyNoInteractions(submitService);
    }

    // ------------------------------------------------------------------ 6.1 amount validation

    @Test
    @DisplayName("null amount → 400 AMOUNT_INVALID, service untouched")
    void nullAmountIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_INVALID"));

        verifyNoInteractions(submitService);
    }

    @Test
    @DisplayName("zero amount → 400 AMOUNT_INVALID, service untouched")
    void zeroAmountIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_INVALID"));

        verifyNoInteractions(submitService);
    }

    @Test
    @DisplayName("negative amount → 400 AMOUNT_INVALID, service untouched")
    void negativeAmountIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":-1}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_INVALID"));

        verifyNoInteractions(submitService);
    }

    @Test
    @DisplayName("three-decimal amount 12.345 → 400 AMOUNT_INVALID, service untouched")
    void threeDecimalAmountIsRejected() throws Exception {
        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":12.345}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("AMOUNT_INVALID"));

        verifyNoInteractions(submitService);
    }

    // ------------------------------------------------------------------ 6.3 D6 error contract

    @Test
    @DisplayName("payload mismatch → 409 IDEMPOTENCY_PAYLOAD_MISMATCH")
    void payloadMismatchReturnsConflict() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY)))
                .thenThrow(new IdempotencyPayloadMismatchException(12345L, KEY));

        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_PAYLOAD_MISMATCH"));
    }

    @Test
    @DisplayName("in progress → 409 IDEMPOTENCY_IN_PROGRESS with Retry-After: 1")
    void inProgressReturnsConflictWithRetryAfter() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY)))
                .thenThrow(new IdempotencyInProgressException("busy"));

        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_IN_PROGRESS"))
                .andExpect(header().string("Retry-After", "1"));
    }

    @Test
    @DisplayName("store unavailable (strict) → 503 IDEMPOTENCY_STORE_UNAVAILABLE")
    void storeUnavailableReturnsServiceUnavailable() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY)))
                .thenThrow(new IdempotencyStoreUnavailableException("down"));

        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.code").value("IDEMPOTENCY_STORE_UNAVAILABLE"));
    }

    @Test
    @DisplayName("number exhaustion → 500 INTERNAL_ERROR")
    void numberExhaustedReturnsInternalError() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY)))
                .thenThrow(new ApplicationNumberExhaustedException(3));

        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"));
    }

    @Test
    @DisplayName("DataAccessException → 500 INTERNAL_ERROR without leaking SQL details")
    void dataAccessExceptionReturnsInternalErrorWithoutSqlLeak() throws Exception {
        when(submitService.submit(eq(12345L), any(BigDecimal.class), eq(KEY)))
                .thenThrow(new DataIntegrityViolationException("secret sql detail"));

        mockMvc.perform(post(URL)
                        .with(user(principal()))
                        .header("Idempotency-Key", KEY)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"amount\":1000}"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.code").value("INTERNAL_ERROR"))
                .andExpect(content().string(not(containsString("secret sql detail"))));
    }

    @Test
    @DisplayName("GET on the submit endpoint → 405 METHOD_NOT_ALLOWED (not 500)")
    void getMethodNotAllowedReturns405() throws Exception {
        mockMvc.perform(get(URL).with(user(principal())))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.code").value("METHOD_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value("Method not allowed"));
        verifyNoInteractions(submitService);
    }
}