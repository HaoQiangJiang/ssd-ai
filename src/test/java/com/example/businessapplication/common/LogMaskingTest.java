package com.example.businessapplication.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Task 7.2 (design.md D7): pure unit tests for the log-masking helpers.
 *
 * <p>Plus a source-level guard: every {@code log.} statement in
 * {@code ApplicationSubmitService} that mentions {@code user=} or {@code key=}
 * must pass its arguments through a {@link LogMasking} call, so a future log
 * line cannot leak a full id by accident.</p>
 */
class LogMaskingTest {

    @Test
    @DisplayName("maskUserId keeps the first 4 characters")
    void maskUserIdKeepsFirstFour() {
        assertThat(LogMasking.maskUserId(12345678L)).isEqualTo("1234***");
    }

    @Test
    @DisplayName("maskKey keeps the first 8 characters")
    void maskKeyKeepsFirstEight() {
        assertThat(LogMasking.maskKey("Key_1234567890")).isEqualTo("Key_1234***");
    }

    @Test
    @DisplayName("short values are kept whole, then masked")
    void shortValues() {
        assertThat(LogMasking.maskUserId(12L)).isEqualTo("12***");
        assertThat(LogMasking.maskKey("abc")).isEqualTo("abc***");
    }

    @Test
    @DisplayName("null becomes *** and does not throw")
    void nullsBecomeMask() {
        assertThat(LogMasking.maskUserId(null)).isEqualTo("***");
        assertThat(LogMasking.maskKey(null)).isEqualTo("***");
    }

    @Test
    @DisplayName("every user=/key= log statement in ApplicationSubmitService masks its arguments")
    void everyLogStatementMasksItsArguments() throws Exception {
        var source = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/com/example/businessapplication/service/"
                        + "ApplicationSubmitService.java"));

        // Scan for log.(debug|warn|info|error)( ... ) statements with a tiny
        // quote-aware scanner: a ");" inside a string literal (e.g. the backfill
        // warn's "... exhausted); response ...") must not end the statement.
        var start = java.util.regex.Pattern.compile("log\\.(debug|warn|info|error)\\(");
        int checked = 0;
        var matcher = start.matcher(source);
        while (matcher.find()) {
            int i = matcher.end(); // just after the opening "("
            int depth = 1;
            boolean inString = false;
            boolean inChar = false;
            while (i < source.length() && depth > 0) {
                char c = source.charAt(i);
                if (inString) {
                    if (c == '\\') {
                        i++;
                    } else if (c == '"') {
                        inString = false;
                    }
                } else if (inChar) {
                    if (c == '\\') {
                        i++;
                    } else if (c == '\'') {
                        inChar = false;
                    }
                } else if (c == '"') {
                    inString = true;
                } else if (c == '\'') {
                    inChar = true;
                } else if (c == '(') {
                    depth++;
                } else if (c == ')') {
                    depth--;
                }
                i++;
            }
            String statement = source.substring(matcher.end(), i - 1);
            boolean mentionsUserId = statement.contains("user=");
            boolean mentionsKey = statement.contains("key=");
            if (!mentionsUserId && !mentionsKey) {
                continue; // no identifiers in the message → nothing to mask
            }
            // The message template itself contains user=/key=; strip the quoted
            // template and check the remaining (argument) part for mask calls.
            String withoutTemplate = statement.replaceAll("\"(?:[^\"\\\\]|\\\\.)*\"", "");
            assertThat(withoutTemplate)
                    .as("log statement should mask its arguments: %s", statement.strip())
                    .contains("LogMasking.mask");
            checked++;
        }
        assertThat(checked).isGreaterThanOrEqualTo(11);
    }

    @Test
    @DisplayName("runtime log output never contains full userId or idempotencyKey")
    void runtimeLogsMaskIdentifiers() {
        ch.qos.logback.classic.Logger logger = (ch.qos.logback.classic.Logger)
                org.slf4j.LoggerFactory.getLogger(
                        com.example.businessapplication.service.ApplicationSubmitService.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.read.ListAppender<>();
        appender.setContext(logger.getLoggerContext());
        appender.start();
        logger.addAppender(appender);
        var previousLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.DEBUG);
        try {
            var guard = org.mockito.Mockito.mock(
                    com.example.businessapplication.idempotency.IdempotencyGuard.class);
            var txService = org.mockito.Mockito.mock(
                    com.example.businessapplication.service.ApplicationSubmitTxService.class);
            var repository = org.mockito.Mockito.mock(
                    com.example.businessapplication.repository.BusinessApplicationRepository.class);

            long userId = 123456789L;
            String fullKey = "SensitiveKey-abcdef1234567890";
            String fp = com.example.businessapplication.service.ApplicationSubmitService
                    .fingerprintOf(new java.math.BigDecimal("100.00"));
            org.mockito.Mockito.when(guard.tryAcquire(userId, fullKey, fp))
                    .thenReturn(com.example.businessapplication.idempotency.IdempotencyProbe
                            .acquired("a".repeat(32)));
            org.mockito.Mockito.when(txService.submitInNewTransaction(
                            org.mockito.ArgumentMatchers.eq(userId),
                            org.mockito.ArgumentMatchers.any(),
                            org.mockito.ArgumentMatchers.eq(fullKey),
                            org.mockito.ArgumentMatchers.eq(fp)))
                    .thenThrow(new org.springframework.dao.DuplicateKeyException(
                            "Duplicate entry for key 'uk_application_no'"));

            var service = new com.example.businessapplication.service.ApplicationSubmitService(
                    guard, txService, repository,
                    new com.example.businessapplication.idempotency.IdemProperties(null, null, null, null));
            try {
                service.submit(userId, new java.math.BigDecimal("100.00"), fullKey);
            } catch (RuntimeException expected) {
                // collision exhaustion / release path — we only assert its log output here
            }

            String allLogs = appender.list.stream()
                    .map(ch.qos.logback.classic.spi.ILoggingEvent::getFormattedMessage)
                    .collect(java.util.stream.Collectors.joining("\n"));
            assertThat(allLogs).contains("1234***").contains("Sensitiv***");
            assertThat(allLogs).doesNotContain(fullKey).doesNotContain(String.valueOf(userId));
        } finally {
            logger.detachAppender(appender);
            appender.stop();
            logger.setLevel(previousLevel);
        }
    }
}
