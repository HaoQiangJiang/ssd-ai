package com.example.businessapplication.domain;

/**
 * Lifecycle status of a business application (design.md D2).
 *
 * <p>Mapped as {@code VARCHAR(16)} via {@code EnumType.STRING}. Only the initial
 * {@link #PENDING} state exists in this change; later states (approval, cancel, ...)
 * are out of scope.
 */
public enum ApplicationStatus {

    PENDING
}
