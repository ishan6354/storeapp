package com.stranger.application.ai.usage.service;

import org.junit.jupiter.api.Test;

import org.springframework.boot.DefaultApplicationArguments;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.DockerImageName;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
class AiUsageBudgetBootstrapServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_budget_bootstrap_test")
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

    private MockEnvironment enabledEnvironment() {

        MockEnvironment environment = new MockEnvironment();

        environment.setProperty(
                "storeapp.ai.usage-budget.enabled",
                "true"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.global.embedding.capacity-tokens",
                "10000"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.global.embedding.refill-tokens-per-second",
                "2.5"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.global.llm.capacity-tokens",
                "30000"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.global.llm.refill-tokens-per-second",
                "3.0"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.user.embedding.capacity-tokens",
                "5000"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.user.embedding.refill-tokens-per-second",
                "1.0"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.user.llm.capacity-tokens",
                "8000"
        );

        environment.setProperty(
                "storeapp.ai.usage-budget.user.llm.refill-tokens-per-second",
                "1.5"
        );

        return environment;
    }

    private UUID insertUser(String email) {

        UUID id = UUID.randomUUID();

        jdbcTemplate.update(
                """
                INSERT INTO users (
                    id,
                    email,
                    password_hash,
                    role,
                    enabled,
                    created_at,
                    updated_at
                )
                VALUES (?, ?, ?, 'USER', TRUE, NOW(), NOW())
                """,
                id,
                email,
                "integration-test-password-hash"
        );

        return id;
    }

    private int countBudgets(
            String scopeType,
            UUID ownerId
    ) {

        if (ownerId == null && "GLOBAL".equals(scopeType)) {

            return jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM ai_usage_budgets
                    WHERE scope_type = 'GLOBAL'
                      AND owner_id IS NULL
                      AND provider = 'OPENAI'
                    """,
                    Integer.class
            );
        }

        if (ownerId == null && "USER".equals(scopeType)) {

            return jdbcTemplate.queryForObject(
                    """
                    SELECT COUNT(*)
                    FROM ai_usage_budgets
                    WHERE scope_type = 'USER'
                      AND owner_id IS NOT NULL
                      AND provider = 'OPENAI'
                    """,
                    Integer.class
            );
        }

        return jdbcTemplate.queryForObject(
                """
                SELECT COUNT(*)
                FROM ai_usage_budgets
                WHERE scope_type = ?
                  AND owner_id = ?
                  AND provider = 'OPENAI'
                """,
                Integer.class,
                scopeType,
                ownerId
        );
    }

    @Test
    void shouldCreateGlobalAndExistingUserBudgetsIdempotently() {

        insertUser("budget-bootstrap-one@example.test");
        insertUser("budget-bootstrap-two@example.test");

        AiUsageBudgetBootstrapService service =
                new AiUsageBudgetBootstrapService(
                        jdbcTemplate,
                        enabledEnvironment()
                );

        service.run(new DefaultApplicationArguments());
        service.run(new DefaultApplicationArguments());

        assertEquals(
                2,
                countBudgets("GLOBAL", null)
        );

        assertEquals(
                4,
                countBudgets("USER", null)
        );
    }

    @Test
    void shouldCreateNewUserBudgetsIdempotently() {

        UUID ownerId =
                insertUser("budget-bootstrap-new@example.test");

        AiUsageBudgetBootstrapService service =
                new AiUsageBudgetBootstrapService(
                        jdbcTemplate,
                        enabledEnvironment()
                );

        service.ensureUserBudgets(ownerId);
        service.ensureUserBudgets(ownerId);

        assertEquals(
                2,
                countBudgets("USER", ownerId)
        );
    }

    @Test
    void shouldNotCreateBudgetsWhenDisabled() {

        MockEnvironment environment = new MockEnvironment();

        environment.setProperty(
                "storeapp.ai.usage-budget.enabled",
                "false"
        );

        AiUsageBudgetBootstrapService service =
                new AiUsageBudgetBootstrapService(
                        jdbcTemplate,
                        environment
                );

        service.run(new DefaultApplicationArguments());

        assertEquals(
                0,
                countBudgets("GLOBAL", null)
        );

        assertEquals(
                0,
                countBudgets("USER", null)
        );
    }
}