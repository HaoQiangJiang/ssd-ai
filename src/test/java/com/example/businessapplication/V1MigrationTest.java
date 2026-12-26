package com.example.businessapplication;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Verifies the V1 migration applied by the application's own Flyway configuration
 * (test profile + Testcontainers MySQL) and that both unique indexes exist.
 */
class V1MigrationTest extends IntegrationTestBase {

    private final JdbcTemplate jdbc;

    V1MigrationTest(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Test
    void v1MigrationIsApplied() {
        assertThat(jdbc.queryForList(
                "SELECT version, description, success FROM flyway_schema_history ORDER BY installed_rank"))
                .singleElement()
                .satisfies(row -> {
                    assertThat(row.get("version")).isEqualTo("1");
                    assertThat(row.get("description")).isEqualTo("create business application");
                    // MySQL 8.4 reports flyway_schema_history.success as BOOLEAN
                    assertThat(row.get("success")).isEqualTo(Boolean.TRUE);
                });
    }

    @Test
    void bothUniqueIndexesExist() {
        assertThat(jdbc.queryForList(
                "SELECT DISTINCT index_name FROM information_schema.statistics"
                        + " WHERE table_schema = DATABASE() AND table_name = 'business_application'"
                        + " AND non_unique = 0 ORDER BY index_name"))
                .extracting(row -> row.get("index_name"))
                .containsExactly("PRIMARY", "uk_application_no", "uk_user_idem");
    }
}