package com.example.businessapplication;

import com.redis.testcontainers.RedisContainer;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestConstructor;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * Base class for integration tests: boots the app under the {@code test} profile
 * with MySQL and Redis from Testcontainers.
 *
 * <p><b>Container lifecycle:</b> all integration-test classes share a single Spring
 * context (same {@code @SpringBootTest} configuration and the same
 * {@code @DynamicPropertySource} suppliers from this base), so they share one cached
 * {@code ApplicationContext}. The containers are therefore managed as a <b>singleton</b>
 * started once for the whole test run (see {@link Containers}) rather than via
 * {@code @Container} fields — a per-class {@code @Container} would stop the container
 * when the first class finishes while later classes still reuse the cached context
 * bound to the now-dead JDBC URL.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
@ActiveProfiles("test")
@Testcontainers
@TestConstructor(autowireMode = TestConstructor.AutowireMode.ALL)
public abstract class IntegrationTestBase {

    @DynamicPropertySource
    static void datasourceProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", Containers.MYSQL::getJdbcUrl);
        registry.add("spring.datasource.username", Containers.MYSQL::getUsername);
        registry.add("spring.datasource.password", Containers.MYSQL::getPassword);
    }

    @DynamicPropertySource
    static void redisProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.data.redis.host", Containers.REDIS::getHost);
        registry.add("spring.data.redis.port", () -> Containers.REDIS.getMappedPort(6379));
    }

    /**
     * Singleton MySQL + Redis containers, started lazily on first access and stopped
     * on JVM shutdown. Reuse is enabled so repeated runs reattach to the same containers.
     */
    static final class Containers {

        static final MySQLContainer<?> MYSQL;
        static final RedisContainer REDIS;

        static {
            MYSQL = (MySQLContainer<?>) new MySQLContainer<>("mysql:8.4")
                    .withDatabaseName("business_application")
                    .withUsername("test")
                    .withPassword("test")
                    .withReuse(true);
            REDIS = new RedisContainer(RedisContainer.DEFAULT_IMAGE_NAME
                    .withTag(RedisContainer.DEFAULT_TAG))
                    .withReuse(true);

            MYSQL.start();
            REDIS.start();

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                REDIS.stop();
                MYSQL.stop();
            }));
        }

        private Containers() {
        }
    }
}