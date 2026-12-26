package com.example.businessapplication.web;

import com.example.businessapplication.domain.BusinessApplication;
import com.example.businessapplication.dto.SubmitBusinessApplicationRequest;
import com.example.businessapplication.dto.SubmitBusinessApplicationResponse;
import com.example.businessapplication.exception.IdempotencyKeyInvalidException;
import com.example.businessapplication.exception.IdempotencyKeyRequiredException;
import com.example.businessapplication.service.ApplicationSubmitService;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.regex.Pattern;

/**
 * Submission endpoint (design.md D1/D7; tasks 6.2/6.4).
 *
 * <p>Input channels are deliberately split: the amount comes from the body, the idempotency
 * key only from the {@code Idempotency-Key} header (D1), and the userId only from the
 * SecurityContext principal (D7) — a body-carried {@code userId}/{@code idempotencyKey} is
 * ignored by the DTO. The controller reads the Authentication and passes the userId to the
 * service explicitly; the service never touches {@code SecurityContextHolder}.
 *
 * <p>Key validation (D1): length 1–64 over {@code [A-Za-z0-9._:-]}, case-sensitive and used
 * verbatim (no trim, no lowercase). Missing/blank → {@code IDEMPOTENCY_KEY_REQUIRED};
 * malformed → {@code IDEMPOTENCY_KEY_INVALID}; both map to 400 in the advice.
 *
 * <p>Both first submission and DONE replay return 201 with the same body (D6; tasks 6.4).
 */
@RestController
@RequestMapping("/api/v1/business-applications")
public class BusinessApplicationController {

    /** D1 charset/length rule; {@code matches} anchors the whole region. */
    private static final Pattern IDEMPOTENCY_KEY_PATTERN = Pattern.compile("[A-Za-z0-9._:-]{1,64}");

    private final ApplicationSubmitService submitService;

    public BusinessApplicationController(ApplicationSubmitService submitService) {
        this.submitService = submitService;
    }

    @PostMapping
    public ResponseEntity<SubmitBusinessApplicationResponse> submit(
            @Valid @RequestBody SubmitBusinessApplicationRequest request,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            Authentication authentication) {

        String key = requireValidKey(idempotencyKey);
        long userId = userIdOf(authentication);

        BusinessApplication application =
                submitService.submit(userId, request.getAmount(), key);
        return ResponseEntity.status(HttpStatus.CREATED)
                .body(SubmitBusinessApplicationResponse.from(application));
    }

    /**
     * Validates the header per D1: null/blank → required, charset/length violation → invalid.
     * The key is returned verbatim (case-sensitive).
     */
    private static String requireValidKey(String idempotencyKey) {
        if (idempotencyKey == null || idempotencyKey.isBlank()) {
            throw new IdempotencyKeyRequiredException(
                    "Idempotency-Key header is missing or blank");
        }
        if (!IDEMPOTENCY_KEY_PATTERN.matcher(idempotencyKey).matches()) {
            throw new IdempotencyKeyInvalidException(
                    "Idempotency-Key header must be 1-64 characters of [A-Za-z0-9._:-]");
        }
        return idempotencyKey;
    }

    /**
     * Resolves the trusted userId from the SecurityContext principal (D7): a numeric principal
     * is used directly, anything else is parsed from its name (test tokens use a numeric name).
     */
    private static long userIdOf(Authentication authentication) {
        Object principal = authentication.getPrincipal();
        if (principal instanceof Number number) {
            return number.longValue();
        }
        return Long.parseLong(authentication.getName());
    }
}