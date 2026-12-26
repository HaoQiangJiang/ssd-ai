package com.example.businessapplication;

import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

class ContextLoadsTest extends IntegrationTestBase {

    private final ApplicationContext context;

    ContextLoadsTest(ApplicationContext context) {
        this.context = context;
    }

    @Test
    void contextLoads() {
        assertThat(context).isNotNull();
    }
}