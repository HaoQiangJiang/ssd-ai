package com.example.businessapplication.idempotency;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the idempotency components (tasks 4.1–4.5).
 *
 * <ul>
 *   <li>{@link IdemProperties} — bound via {@code @EnableConfigurationProperties};
 *       {@code @Validated} on the class triggers JSR-380 at bind time and the
 *       {@code @PostConstruct} D5 assertion runs at startup</li>
 *   <li>{@link IdempotencyPlaceholderCodec} — the placeholder JSON codec, backed by the
 *       Boot-managed {@link ObjectMapper}</li>
 * </ul>
 *
 * <p>{@link IdempotencyGuard} and {@link IdempotencyReconciler} are {@code @Component}s
 * picked up by component scan.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IdemProperties.class)
public class IdempotencyConfiguration {

    @Bean
    IdempotencyPlaceholderCodec idempotencyPlaceholderCodec(ObjectMapper objectMapper) {
        return new IdempotencyPlaceholderCodec(objectMapper);
    }
}