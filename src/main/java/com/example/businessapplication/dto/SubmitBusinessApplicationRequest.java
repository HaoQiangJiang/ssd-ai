package com.example.businessapplication.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Digits;
import jakarta.validation.constraints.NotNull;

import java.math.BigDecimal;

/**
 * Request body of {@code POST /api/v1/business-applications} (design.md D1; tasks 6.1).
 *
 * <p>Carries business fields only: the idempotency key comes from the
 * {@code Idempotency-Key} header and the user from the SecurityContext (D1/D7). A body that
 * carries {@code userId} or {@code idempotencyKey} fields is accepted and silently ignored —
 * {@link JsonIgnoreProperties} keeps Jackson from failing on them.
 *
 * <p>Amount rules (D6/OQ1): not null, strictly positive, at most 2 decimal places — more
 * decimals are rejected with {@code AMOUNT_INVALID} rather than rounded.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class SubmitBusinessApplicationRequest {

    @NotNull(message = "amount is required")
    @DecimalMin(value = "0", inclusive = false, message = "amount must be positive")
    @Digits(integer = 16, fraction = 2, message = "amount scale must be <= 2")
    private BigDecimal amount;

    public SubmitBusinessApplicationRequest() {
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public void setAmount(BigDecimal amount) {
        this.amount = amount;
    }
}