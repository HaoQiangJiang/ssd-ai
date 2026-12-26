package com.example.businessapplication.domain;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.HexFormat;

/**
 * Generates application numbers of the form {@code BA-<yyyyMMdd>-<12hex>}
 * (design.md D3; tasks 3.3).
 *
 * <ul>
 *   <li>Random segment: 6 bytes from a {@link SecureRandom} (48-bit space), hex encoded
 *       to 12 lowercase characters — total length 24, exactly filling VARCHAR(24)</li>
 *   <li>The {@link SecureRandom} is constructor-injectable so tests can force
 *       deterministic (colliding) random segments</li>
 * </ul>
 *
 * <p><b>Collision retry semantics (OQ5/D3):</b> uniqueness is ultimately adjudicated by
 * the {@code uk_application_no} constraint at INSERT time inside the caller's transaction.
 * This generator therefore exposes:
 *
 * <ul>
 *   <li>{@link #generate()} — a single fresh number, no retry</li>
 *   <li>{@link #generateWithRetry(UniqueNumberChecker)} — generates and checks against the
 *       store, retrying on collision <b>at most 3 attempts including the first</b>;
 *       throws {@link ApplicationNoExhaustedException} when all 3 attempts collide</li>
 * </ul>
 *
 * <p>The service layer may equally drive the retry loop itself (each attempt runs in its
 * own transaction per D5) using {@link #generate()} plus
 * {@code repository.existsByApplicationNo(...)}; {@link #MAX_ATTEMPTS} is the shared bound.
 */
public class ApplicationNoGenerator {

    /** Total attempts including the first (OQ5/D3: at most 3). */
    public static final int MAX_ATTEMPTS = 3;

    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final int RANDOM_BYTES = 6; // 6 bytes -> 12 hex chars

    private final SecureRandom random;

    public ApplicationNoGenerator() {
        this(new SecureRandom());
    }

    public ApplicationNoGenerator(SecureRandom random) {
        this.random = random;
    }

    /** Generates a single fresh application number for the current date. */
    public String generate() {
        return "BA-" + DATE_FORMAT.format(LocalDate.now()) + "-" + randomHex();
    }

    /**
     * Generates a number that passes {@code checker}, retrying on collision at most
     * {@value #MAX_ATTEMPTS} times including the first attempt.
     *
     * @throws ApplicationNoExhaustedException when every attempt collided
     */
    public String generateWithRetry(UniqueNumberChecker checker) {
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            String candidate = generate();
            if (!checker.exists(candidate)) {
                return candidate;
            }
        }
        throw new ApplicationNoExhaustedException(MAX_ATTEMPTS);
    }

    private String randomHex() {
        byte[] bytes = new byte[RANDOM_BYTES];
        random.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * Store-side uniqueness probe used by {@link #generateWithRetry(UniqueNumberChecker)};
     * wired to {@code BusinessApplicationRepository::existsByApplicationNo} by the caller.
     */
    @FunctionalInterface
    public interface UniqueNumberChecker {
        boolean exists(String applicationNo);
    }

    /** Raised when all {@value ApplicationNoGenerator#MAX_ATTEMPTS} attempts collided (OQ5 → 500 INTERNAL_ERROR). */
    public static class ApplicationNoExhaustedException extends RuntimeException {

        private final int attempts;

        public ApplicationNoExhaustedException(int attempts) {
            super("Application number generation exhausted after " + attempts + " attempts (all collided)");
            this.attempts = attempts;
        }

        public int getAttempts() {
            return attempts;
        }
    }
}
