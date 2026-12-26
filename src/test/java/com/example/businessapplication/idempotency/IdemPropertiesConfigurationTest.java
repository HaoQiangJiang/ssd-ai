package com.example.businessapplication.idempotency;

import java.time.Duration;
import java.util.Map;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.ConfigurationPropertySources;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Task 4.3 — the five {@code idem.*} configuration items bind correctly and the D5
 * startup invariant holds (design.md D4/D5, tasks 4.3):
 *
 * <ul>
 *   <li>defaults: {@code ttl=24h}, {@code strict=false}, {@code retry-limit=5},
 *       {@code older-than=60s}, {@code wait-limit=10}</li>
 *   <li>overrides bind under the {@code idem} prefix</li>
 *   <li>{@code idem.reconcile.older-than=30s} violates the D5 invariant
 *       ({@code >= 2 × TX_SERVICE_TIMEOUT_SECONDS = 60s}) → startup fails with a
 *       message naming the D5 invariant</li>
 *   <li>{@link IdemProperties#TX_SERVICE_TIMEOUT_SECONDS} is the hardcoded 30s (D5: an
 *       annotation-level constant, deliberately not a config item)</li>
 * </ul>
 */
class IdemPropertiesConfigurationTest {

    private static Map<String, Object> asObjectMap(Map<String, String> values) {
        return new java.util.HashMap<>(values);
    }

    private static IdemProperties bind(Map<String, String> values) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().addFirst(new MapPropertySource("test-idem", asObjectMap(values)));
        ConfigurationPropertySources.attach(environment);
        return Binder.get(environment).bind("idem", IdemProperties.class)
                .orElseThrow(() -> new IllegalStateException("binding failed"));
    }

    private static AnnotationConfigApplicationContext startContext(Map<String, String> values) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(
                new MapPropertySource("test-idem", asObjectMap(values)));
        ConfigurationPropertySources.attach(context.getEnvironment());
        context.register(PropertiesBeanConfig.class);
        context.refresh();
        return context;
    }

    @Configuration(proxyBeanMethods = false)
    static class PropertiesBeanConfig {

        @Bean
        IdemProperties idemProperties(Environment environment) {
            return Binder.get(environment).bind("idem", IdemProperties.class)
                    .orElseThrow(() -> new IllegalStateException("binding failed"));
        }
    }

    @Test
    @DisplayName("4.3 omitted configuration items fall back to their defaults")
    void defaultsBind() {
        // Omit 4 of the 5 items (prefix non-empty so Binder constructs IdemProperties)
        IdemProperties props = bind(Map.of("idem.redis.ttl", "24h"));
        assertThat(props.getRedis().getTtl()).isEqualTo(Duration.ofHours(24));
        assertThat(props.getRedis().isStrict()).isFalse();
        assertThat(props.getBackfill().getRetryLimit()).isEqualTo(5);
        assertThat(props.getReconcile().getOlderThan()).isEqualTo(Duration.ofSeconds(60));
        assertThat(props.getDbOnly().getWaitLimit()).isEqualTo(10);

        // Omit ttl as well, present only strict → ttl still defaults to 24h
        IdemProperties ttlDefault = bind(Map.of("idem.redis.strict", "false"));
        assertThat(ttlDefault.getRedis().getTtl()).isEqualTo(Duration.ofHours(24));
    }

    @Test
    @DisplayName("4.3 configured values override the defaults")
    void overridesBind() {
        IdemProperties props = bind(Map.of(
                "idem.redis.ttl", "48h",
                "idem.redis.strict", "true",
                "idem.backfill.retry-limit", "9",
                "idem.reconcile.older-than", "120s",
                "idem.db-only.wait-limit", "20"));

        assertThat(props.getRedis().getTtl()).isEqualTo(Duration.ofHours(48));
        assertThat(props.getRedis().isStrict()).isTrue();
        assertThat(props.getBackfill().getRetryLimit()).isEqualTo(9);
        assertThat(props.getReconcile().getOlderThan()).isEqualTo(Duration.ofSeconds(120));
        assertThat(props.getDbOnly().getWaitLimit()).isEqualTo(20);
    }

    @Test
    @DisplayName("4.3/D5 older-than=60s (the default floor) starts up cleanly")
    void sixtySecondOlderThanStartsUp() {
        try (AnnotationConfigApplicationContext context =
                     startContext(Map.of("idem.reconcile.older-than", "60s"))) {
            IdemProperties props = context.getBean(IdemProperties.class);
            assertThat(props.getReconcile().getOlderThan()).isEqualTo(Duration.ofSeconds(60));
        }
    }

    @Test
    @DisplayName("4.3/D5 older-than=30s violates the D5 invariant and fails startup")
    void olderThanBelowTwoTimesTxTimeoutFailsStartup() {
        assertThatThrownBy(() ->
                startContext(Map.of("idem.reconcile.older-than", "30s")))
                .hasStackTraceContaining("D5")
                .hasStackTraceContaining("60")
                .hasRootCauseInstanceOf(IllegalStateException.class);
    }

    @Test
    @DisplayName("4.3/D5 the TxService timeout constant is the hardcoded 30s")
    void txServiceTimeoutConstantIsThirtySeconds() {
        assertThat(IdemProperties.TX_SERVICE_TIMEOUT_SECONDS).isEqualTo(30);
        assertThat(IdemProperties.MIN_RECONCILE_OLDER_THAN).isEqualTo(Duration.ofSeconds(60));
    }
}
