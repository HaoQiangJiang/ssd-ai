package com.example.businessapplication.service;

import com.example.businessapplication.domain.ApplicationNoGenerator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * {@link ApplicationNoGenerator} is a plain domain class (no {@code @Component}) so that
 * tests can construct one with a deterministic {@link java.security.SecureRandom}; this
 * configuration publishes the production instance as a bean (tasks 5.1).
 */
@Configuration(proxyBeanMethods = false)
public class ApplicationSubmitConfiguration {

    @Bean
    ApplicationNoGenerator applicationNoGenerator() {
        return new ApplicationNoGenerator();
    }
}
