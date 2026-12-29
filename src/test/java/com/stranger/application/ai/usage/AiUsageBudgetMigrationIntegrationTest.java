package com.stranger.application.ai.usage;

import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
class AiUsageBudgetMigrationIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_budget_test")
                    .withUsername("test")
                    .withPassword("test");

    @DynamicPropertySource
    static void configureDatabase(
            DynamicPropertyRegistry registry
    ) {

        registry.add(
                "spring.datasource.url",
                POSTGRES::getJdbcUrl
        );

        registry.add(
                "spring.datasource.username",
                POSTGRES::getUsername
        );

        registry.add(
                "spring.datasource.password",
                POSTGRES::getPassword
        );

        registry.add(
                "spring.datasource.driver-class-name",
                POSTGRES::getDriverClassName
        );

        registry.add(
                "spring.liquibase.enabled",
                () -> true
        );

        registry.add(
                "spring.liquibase.change-log",
                () -> "classpath:/db/changelog/db.changelog-master.yaml"
        );
    }

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private String insertGlobalBudget() {

        String provider =
                "TEST_" + UUID.randomUUID().toString().replace("-", "");

        jdbcTemplate.update(
                """
                INSERT INTO ai_usage_budgets (
                    id,
                    scope_type,
                    owner_id,
                    provider,
                    usage_family,
                    capacity_tokens,
                    refill_tokens_per_second,
                    enabled
                )
                VALUES (?, 'GLOBAL', NULL, ?, 'EMBEDDING', ?, ?, TRUE)
                """,
                UUID.randomUUID(),
                provider,
                10000L,
                new BigDecimal("2.500000")
        );

        return provider;
    }

    private long getVersion(String provider) {

        return jdbcTemplate.queryForObject(
                """
                SELECT config_version
                FROM ai_usage_budgets
                WHERE provider = ?
                """,
                Long.class,
                provider
        );
    }

    private Timestamp getUpdatedAt(String provider) {

        return jdbcTemplate.queryForObject(
                """
                SELECT updated_at
                FROM ai_usage_budgets
                WHERE provider = ?
                """,
                Timestamp.class,
                provider
        );
    }

    @Test
    void shouldLeaveRedisInitializationTimestampUnsetForNewBudget() {

        String provider = insertGlobalBudget();

        Timestamp initializedAt = jdbcTemplate.queryForObject(
                """
                SELECT redis_initialized_at
                FROM ai_usage_budgets
                WHERE provider = ?
                """,
                Timestamp.class,
                provider
        );

        assertNull(initializedAt);
    }
    @Test
    void shouldInitializeConfigurationVersionToOne() {

        String provider = insertGlobalBudget();

        assertEquals(1L, getVersion(provider));
    }

    @Test
    void shouldIncrementVersionWhenBudgetConfigurationChanges() {

        String provider = insertGlobalBudget();

        Timestamp previousUpdatedAt = getUpdatedAt(provider);

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET capacity_tokens = ?
                WHERE provider = ?
                """,
                20000L,
                provider
        );

        assertEquals(2L, getVersion(provider));

        assertTrue(
                getUpdatedAt(provider).after(previousUpdatedAt),
                "Configuration update timestamp must advance."
        );
    }

    @Test
    void shouldNotIncrementVersionForNoOpUpdate() {

        String provider = insertGlobalBudget();

        Timestamp previousUpdatedAt = getUpdatedAt(provider);

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET capacity_tokens = capacity_tokens
                WHERE provider = ?
                """,
                provider
        );

        assertEquals(1L, getVersion(provider));

        assertEquals(
                previousUpdatedAt,
                getUpdatedAt(provider)
        );
    }

    @Test
    void shouldIgnoreCallerSuppliedConfigurationVersion() {

        String provider = insertGlobalBudget();

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET capacity_tokens = ?,
                    config_version = ?
                WHERE provider = ?
                """,
                20000L,
                999L,
                provider
        );

        assertEquals(2L, getVersion(provider));
    }

    @Test
    void shouldPreventPhysicalBudgetDeletion() {

        String provider = insertGlobalBudget();

        assertThrows(
                DataAccessException.class,
                () -> jdbcTemplate.update(
                        """
                        DELETE FROM ai_usage_budgets
                        WHERE provider = ?
                        """,
                        provider
                )
        );
    }

    @Test
    void shouldAllowDisablingBudgetWithoutDeletingIt() {

        String provider = insertGlobalBudget();

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET enabled = FALSE
                WHERE provider = ?
                """,
                provider
        );

        Boolean enabled = jdbcTemplate.queryForObject(
                """
                SELECT enabled
                FROM ai_usage_budgets
                WHERE provider = ?
                """,
                Boolean.class,
                provider
        );

        assertFalse(enabled);
        assertEquals(2L, getVersion(provider));
    }
}