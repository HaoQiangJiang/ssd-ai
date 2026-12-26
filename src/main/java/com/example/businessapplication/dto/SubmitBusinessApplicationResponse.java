package com.example.businessapplication.dto;

import com.example.businessapplication.domain.BusinessApplication;

import java.math.BigDecimal;

/**
 * Response body of {@code POST /api/v1/business-applications} (design.md D1; tasks 6.1/6.4).
 *
 * <p>{@code status} is exposed as the enum's {@code name()} string ("PENDING"). The same
 * shape is returned on first submission and on a DONE replay (201 same body, tasks 6.4).
 */
public class SubmitBusinessApplicationResponse {

    private final String applicationNo;
    private final String status;
    private final BigDecimal amount;

    public SubmitBusinessApplicationResponse(String applicationNo, String status, BigDecimal amount) {
        this.applicationNo = applicationNo;
        this.status = status;
        this.amount = amount;
    }

    /** Builds the response from the persisted (or replayed) application. */
    public static SubmitBusinessApplicationResponse from(BusinessApplication application) {
        return new SubmitBusinessApplicationResponse(
                application.getApplicationNo(),
                application.getStatus().name(),
                application.getAmount());
    }

    public String getApplicationNo() {
        return applicationNo;
    }

    public String getStatus() {
        return status;
    }

    public BigDecimal getAmount() {
        return amount;
    }
}