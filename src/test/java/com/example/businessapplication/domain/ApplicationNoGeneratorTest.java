package com.example.businessapplication.domain;

import org.junit.jupiter.api.Test;

import java.security.SecureRandom;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tasks 3.3 verification (pure unit tests, no Spring context):
 * format regex, same-day uniqueness, injectable SecureRandom with controlled
 * collisions, and the at-most-3-attempts retry bound (OQ5/D3).
 */
class ApplicationNoGeneratorTest {

    private static final String FORMAT_REGEX = "^BA-\\d{8}-[0-9a-f]{12}$";

    /** SecureRandom stub returning a fixed 6-byte segment on every draw. */
    private static SecureRandom fixedRandom(byte[] segment) {
        return new SecureRandom() {
            @Override
            public void nextBytes(byte[] bytes) {
                System.arraycopy(segment, 0, bytes, 0, Math.min(segment.length, bytes.length));
            }
        };
    }

    @Test
    void generateMatchesFormatAndLength() {
        ApplicationNoGenerator generator = new ApplicationNoGenerator();

        String applicationNo = generator.generate();

        assertThat(applicationNo).matches(FORMAT_REGEX);
        assertThat(applicationNo).hasSize(24);
        // Date segment is today
        assertThat(applicationNo).startsWith("BA-" + LocalDate.now().format(
                DateTimeFormatter.ofPattern("yyyyMMdd")) + "-");
    }

    @Test
    void twoGenerationsOnSameDayDiffer() {
        ApplicationNoGenerator generator = new ApplicationNoGenerator();

        String first = generator.generate();
        String second = generator.generate();

        assertThat(first).isNotEqualTo(second);
    }

    @Test
    void generatedNumbersAreUniqueOverManyDraws() {
        ApplicationNoGenerator generator = new ApplicationNoGenerator();

        Set<String> numbers = new HashSet<>();
        for (int i = 0; i < 1000; i++) {
            numbers.add(generator.generate());
        }

        // 48-bit random space: 1000 draws must not collide
        assertThat(numbers).hasSize(1000);
    }

    @Test
    void injectedSecureRandomControlsTheRandomSegment() {
        // 6 bytes 0x01..0x06 -> hex "010203040506"
        ApplicationNoGenerator generator = new ApplicationNoGenerator(fixedRandom(
                new byte[] {0x01, 0x02, 0x03, 0x04, 0x05, 0x06}));

        String applicationNo = generator.generate();

        assertThat(applicationNo).endsWith("-010203040506");
        assertThat(applicationNo).matches(FORMAT_REGEX);
    }

    @Test
    void generateWithRetryReturnsImmediatelyWhenNoCollision() {
        ApplicationNoGenerator generator = new ApplicationNoGenerator();
        AtomicInteger calls = new AtomicInteger();

        String applicationNo = generator.generateWithRetry(candidate -> {
            calls.incrementAndGet();
            return false;
        });

        assertThat(applicationNo).matches(FORMAT_REGEX);
        assertThat(calls).hasValue(1);
    }

    @Test
    void generateWithRetryRetriesOnCollisionAndSucceedsOnThirdAttempt() {
        // Deterministic collision: every draw yields the same number
        ApplicationNoGenerator generator = new ApplicationNoGenerator(fixedRandom(
                new byte[] {(byte) 0xaa, (byte) 0xbb, (byte) 0xcc, (byte) 0xdd, (byte) 0xee, (byte) 0xff}));
        AtomicInteger calls = new AtomicInteger();

        String applicationNo = generator.generateWithRetry(candidate -> {
            // First two probes collide, third succeeds
            return calls.incrementAndGet() < 3;
        });

        assertThat(applicationNo).endsWith("-aabbccddeeff");
        assertThat(calls).hasValue(3);
    }

    @Test
    void generateWithRetryExhaustsAfterAtMostThreeAttemptsIncludingFirst() {
        ApplicationNoGenerator generator = new ApplicationNoGenerator();
        List<String> attempted = new ArrayList<>();

        assertThatThrownBy(() -> generator.generateWithRetry(candidate -> {
            attempted.add(candidate);
            return true; // every attempt collides
        }))
                .isInstanceOf(ApplicationNoGenerator.ApplicationNoExhaustedException.class)
                .satisfies(ex -> assertThat(((ApplicationNoGenerator.ApplicationNoExhaustedException) ex)
                        .getAttempts()).isEqualTo(ApplicationNoGenerator.MAX_ATTEMPTS));

        // OQ5: at most 3 attempts INCLUDING the first — not 1 + 3 retries
        assertThat(attempted).hasSize(ApplicationNoGenerator.MAX_ATTEMPTS);
        assertThat(attempted).doesNotHaveDuplicates();
        assertThat(attempted).allMatch(no -> no.matches(FORMAT_REGEX));
    }

    @Test
    void maxAttemptsIsThree() {
        assertThat(ApplicationNoGenerator.MAX_ATTEMPTS).isEqualTo(3);
    }
}
