package com.example.businessapplication.web;

import com.example.businessapplication.dto.ErrorResponse;
import com.example.businessapplication.exception.AmountInvalidException;
import com.example.businessapplication.exception.ApplicationNumberExhaustedException;
import com.example.businessapplication.exception.IdempotencyInProgressException;
import com.example.businessapplication.exception.IdempotencyKeyInvalidException;
import com.example.businessapplication.exception.IdempotencyKeyRequiredException;
import com.example.businessapplication.exception.IdempotencyPayloadMismatchException;
import com.example.businessapplication.idempotency.IdempotencyStoreUnavailableException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.BindException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * Global error mapping for the web layer (design.md D6 contract table; tasks 6.3).
 *
 * <p>Every response body is an {@link ErrorResponse} carrying the contract {@code code} and a
 * fixed message — never a stack trace or raw SQL. The 500 handlers (exhausted numbers and the
 * catch-alls) keep the details server-side in the log.
 *
 * <p>Scope notes:
 * <ul>
 *   <li>{@code DuplicateKeyException} is <b>not</b> handled here — the coordinator digests it
 *       (D5); a stray one would fall through to {@link DataAccessException} → 500 anyway.</li>
 *   <li>{@code MethodArgumentNotValidException} and {@link BindException} both mean a bad
 *       request body (amount rules, D6/OQ1) → 400 {@code AMOUNT_INVALID}.</li>
 *   <li>401 is owned by the security filter chain (group 7), not by this advice.</li>
 * </ul>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String INTERNAL_ERROR_MESSAGE = "Internal server error";
    private static final String AMOUNT_INVALID_MESSAGE = "Invalid amount";
    private static final String KEY_REQUIRED_MESSAGE = "Idempotency-Key header is required";
    private static final String KEY_INVALID_MESSAGE =
            "Idempotency-Key header must be 1-64 characters of [A-Za-z0-9._:-]";

    // ------------------------------------------------------------------ 400 amount

    @ExceptionHandler(MethodArgumentNotValidException.class)
    public ResponseEntity<ErrorResponse> onMethodArgumentNotValid(MethodArgumentNotValidException e) {
        log.debug("Amount validation failed: {}", e.getMessage());
        return badRequest(AmountInvalidException.CODE, AMOUNT_INVALID_MESSAGE);
    }

    @ExceptionHandler(BindException.class)
    public ResponseEntity<ErrorResponse> onBind(BindException e) {
        log.debug("Bind validation failed: {}", e.getMessage());
        return badRequest(AmountInvalidException.CODE, AMOUNT_INVALID_MESSAGE);
    }

    @ExceptionHandler(AmountInvalidException.class)
    public ResponseEntity<ErrorResponse> onAmountInvalid(AmountInvalidException e) {
        return badRequest(e.getCode(), AMOUNT_INVALID_MESSAGE);
    }

    // ------------------------------------------------------------------ 400 idempotency key

    @ExceptionHandler(IdempotencyKeyRequiredException.class)
    public ResponseEntity<ErrorResponse> onKeyRequired(IdempotencyKeyRequiredException e) {
        return badRequest(e.getCode(), KEY_REQUIRED_MESSAGE);
    }

    @ExceptionHandler(IdempotencyKeyInvalidException.class)
    public ResponseEntity<ErrorResponse> onKeyInvalid(IdempotencyKeyInvalidException e) {
        return badRequest(e.getCode(), KEY_INVALID_MESSAGE);
    }

    // ------------------------------------------------------------------ 409 idempotency conflicts

    @ExceptionHandler(IdempotencyInProgressException.class)
    public ResponseEntity<ErrorResponse> onInProgress(IdempotencyInProgressException e) {
        log.debug("Idempotency key in progress: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .header("Retry-After", String.valueOf(e.getRetryAfterSeconds()))
                .body(new ErrorResponse(e.getCode(), "Idempotency key is still in progress"));
    }

    @ExceptionHandler(IdempotencyPayloadMismatchException.class)
    public ResponseEntity<ErrorResponse> onPayloadMismatch(IdempotencyPayloadMismatchException e) {
        log.debug("Idempotency payload mismatch: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(new ErrorResponse(e.getCode(),
                        "Idempotency key was reused with a different request fingerprint"));
    }

    // ------------------------------------------------------------------ 503 idempotency store

    @ExceptionHandler(IdempotencyStoreUnavailableException.class)
    public ResponseEntity<ErrorResponse> onStoreUnavailable(IdempotencyStoreUnavailableException e) {
        log.warn("Idempotency store unavailable in strict mode: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .body(new ErrorResponse("IDEMPOTENCY_STORE_UNAVAILABLE",
                        "Idempotency store is unavailable"));
    }

    // ------------------------------------------------------------------ 405 method not allowed

    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<ErrorResponse> onMethodNotSupported(HttpRequestMethodNotSupportedException e) {
        log.debug("Method not allowed: {}", e.getMessage());
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .body(new ErrorResponse("METHOD_NOT_ALLOWED", "Method not allowed"));
    }

    // ------------------------------------------------------------------ 500 catch-alls

    @ExceptionHandler(ApplicationNumberExhaustedException.class)
    public ResponseEntity<ErrorResponse> onNumberExhausted(ApplicationNumberExhaustedException e) {
        log.error("Application number generation exhausted after {} attempts", e.getAttempts(), e);
        return internalError(e.getCode());
    }

    @ExceptionHandler(DataAccessException.class)
    public ResponseEntity<ErrorResponse> onDataAccess(DataAccessException e) {
        // Includes a stray DuplicateKeyException (D5 digests it in the coordinator) and any
        // DataIntegrityViolationException: the SQL details stay in the log, not the body.
        log.error("Data access failure", e);
        return internalError("INTERNAL_ERROR");
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ErrorResponse> onException(Exception e) {
        log.error("Unhandled exception", e);
        return internalError("INTERNAL_ERROR");
    }

    // ------------------------------------------------------------------ helpers

    private static ResponseEntity<ErrorResponse> badRequest(String code, String message) {
        return ResponseEntity.badRequest().body(new ErrorResponse(code, message));
    }

    private static ResponseEntity<ErrorResponse> internalError(String code) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(new ErrorResponse(code, INTERNAL_ERROR_MESSAGE));
    }
}