package com.example.businessapplication.common;

/**
 * Masks the two PII-ish identifiers that appear in log statements:
 * {@code userId} and {@code idempotencyKey}.
 *
 * <p>Design decision D7 (design.md): logs keep the first few characters for
 * correlation purposes but never the full value.</p>
 */
public final class LogMasking {

    private LogMasking() {
    }

    /**
     * Masks a user id for logging: first {@code min(4, length)} characters
     * followed by {@code "***"}; {@code null} becomes {@code "***"}.
     */
    public static String maskUserId(Object userId) {
        if (userId == null) {
            return "***";
        }
        String s = String.valueOf(userId);
        int keep = Math.min(4, s.length());
        return s.substring(0, keep) + "***";
    }

    /**
     * Masks an idempotency key for logging: first 8 characters followed by
     * {@code "***"}; {@code null} becomes {@code "***"}.
     */
    public static String maskKey(String idempotencyKey) {
        if (idempotencyKey == null) {
            return "***";
        }
        int keep = Math.min(8, idempotencyKey.length());
        return idempotencyKey.substring(0, keep) + "***";
    }
}
