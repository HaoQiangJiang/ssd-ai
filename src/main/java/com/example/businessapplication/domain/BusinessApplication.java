package com.example.businessapplication.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.PrePersist;
import jakarta.persistence.PreUpdate;
import jakarta.persistence.Table;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * A submitted business application (design.md D2, table {@code business_application}).
 *
 * <p>Column layout mirrors the V1 Flyway migration:
 * {@code id BIGINT UNSIGNED AUTO_INCREMENT}, {@code application_no VARCHAR(24)},
 * {@code user_id BIGINT UNSIGNED}, {@code amount DECIMAL(18,2)},
 * {@code status VARCHAR(16) DEFAULT 'PENDING'}, {@code idempotency_key VARCHAR(64)},
 * {@code request_fingerprint CHAR(64)}, {@code created_at}/{@code updated_at} DATETIME(3).
 *
 * <p>Timestamps are maintained application-side ({@link PrePersist}/{@link PreUpdate});
 * the DDL defaults are the safety net for out-of-band writes.
 */
@Entity
@Table(name = "business_application")
public class BusinessApplication {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    @Column(name = "id")
    private Long id;

    /** {@code BA-<yyyyMMdd>-<12hex>}, globally unique via {@code uk_application_no}. */
    @Column(name = "application_no", nullable = false, length = 24)
    private String applicationNo;

    @Column(name = "user_id", nullable = false)
    private Long userId;

    @Column(name = "amount", nullable = false, precision = 18, scale = 2)
    private BigDecimal amount;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private ApplicationStatus status;

    /** Scoped with {@link #userId} by {@code uk_user_idem}. */
    @Column(name = "idempotency_key", nullable = false, length = 64)
    private String idempotencyKey;

    /** SHA-256 hex (64 chars) over the normalized request body (design.md D2). */
    @Column(name = "request_fingerprint", nullable = false, length = 64, columnDefinition = "char(64)")
    private String requestFingerprint;

    @Column(name = "created_at", nullable = false, updatable = false)
    private LocalDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private LocalDateTime updatedAt;

    protected BusinessApplication() {
        // JPA
    }

    public BusinessApplication(String applicationNo,
                               Long userId,
                               BigDecimal amount,
                               ApplicationStatus status,
                               String idempotencyKey,
                               String requestFingerprint) {
        this.applicationNo = applicationNo;
        this.userId = userId;
        this.amount = amount;
        this.status = status;
        this.idempotencyKey = idempotencyKey;
        this.requestFingerprint = requestFingerprint;
    }

    @PrePersist
    void onCreate() {
        LocalDateTime now = LocalDateTime.now();
        if (createdAt == null) {
            createdAt = now;
        }
        if (updatedAt == null) {
            updatedAt = now;
        }
        if (status == null) {
            status = ApplicationStatus.PENDING;
        }
    }

    @PreUpdate
    void onUpdate() {
        updatedAt = LocalDateTime.now();
    }

    public Long getId() {
        return id;
    }

    public String getApplicationNo() {
        return applicationNo;
    }

    public Long getUserId() {
        return userId;
    }

    public BigDecimal getAmount() {
        return amount;
    }

    public ApplicationStatus getStatus() {
        return status;
    }

    public String getIdempotencyKey() {
        return idempotencyKey;
    }

    public String getRequestFingerprint() {
        return requestFingerprint;
    }

    public LocalDateTime getCreatedAt() {
        return createdAt;
    }

    public LocalDateTime getUpdatedAt() {
        return updatedAt;
    }
}
