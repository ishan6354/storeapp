package com.stranger.application.ai.usage.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.util.Objects;
import java.util.UUID;

/**
 * Creates the PostgreSQL budgets required by AI usage accounting.
 *
 * The service:
 *
 * 1. Creates the two global OpenAI budgets.
 * 2. Creates embedding and LLM budgets for existing users.
 * 3. Creates budgets for newly registered users.
 *
 * PostgreSQL uniqueness constraints make initialization safe when
 * both coordinators execute this service concurrently.
 *
 * Existing rows are never overwritten. This preserves balances,
 * enabled state, configuration versions and Redis initialization state.
 *
 * Budget creation remains disabled unless explicitly enabled through
 * STOREAPP_AI_USAGE_BUDGET_ENABLED.
 */
@Service
public class AiUsageBudgetBootstrapService implements ApplicationRunner {

    private static final Logger LOGGER =
            LoggerFactory.getLogger(AiUsageBudgetBootstrapService.class);

    private static final String PROVIDER = "OPENAI";

    private static final String ENABLED_PROPERTY =
            "storeapp.ai.usage-budget.enabled";

    private static final String INSERT_GLOBAL_BUDGETS = """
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
            VALUES
                (?, 'GLOBAL', NULL, 'OPENAI', 'EMBEDDING', ?, ?, TRUE),
                (?, 'GLOBAL', NULL, 'OPENAI', 'LLM', ?, ?, TRUE)
            ON CONFLICT DO NOTHING
            """;

    private static final String INSERT_USER_BUDGETS = """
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
            VALUES
                (?, 'USER', ?, 'OPENAI', 'EMBEDDING', ?, ?, TRUE),
                (?, 'USER', ?, 'OPENAI', 'LLM', ?, ?, TRUE)
            ON CONFLICT DO NOTHING
            """;

    private static final String BACKFILL_USER_BUDGETS = """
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
            SELECT
                gen_random_uuid(),
                'USER',
                app_user.id,
                'OPENAI',
                budget.usage_family,
                budget.capacity_tokens,
                budget.refill_tokens_per_second,
                TRUE
            FROM users app_user
            CROSS JOIN (
                VALUES
                    (
                        'EMBEDDING',
                        CAST(? AS BIGINT),
                        CAST(? AS NUMERIC)
                    ),
                    (
                        'LLM',
                        CAST(? AS BIGINT),
                        CAST(? AS NUMERIC)
                    )
            ) AS budget (
                usage_family,
                capacity_tokens,
                refill_tokens_per_second
            )
            ON CONFLICT DO NOTHING
            """;

    private final JdbcTemplate jdbcTemplate;

    private final Environment environment;

    public AiUsageBudgetBootstrapService(
            JdbcTemplate jdbcTemplate,
            Environment environment
    ) {
        this.jdbcTemplate = jdbcTemplate;
        this.environment = environment;
    }

    /**
     * Runs once during application startup.
     *
     * This backfills global budgets and budgets for all existing users.
     */
    @Override
    public void run(ApplicationArguments args) {

        if (!isEnabled()) {

            LOGGER.info(
                    "AI usage budget bootstrap is disabled. "
                            + "No default budgets will be created."
            );

            return;
        }

        BudgetConfiguration configuration =
                loadConfiguration();

        int globalBudgets =
                insertGlobalBudgets(configuration);

        int userBudgets =
                insertMissingUserBudgets(configuration);

        LOGGER.info(
                "AI usage budget bootstrap completed. "
                        + "New global budgets: {}, new user budgets: {}.",
                globalBudgets,
                userBudgets
        );
    }

    /**
     * Creates the two budgets belonging to a newly registered user.
     *
     * UserRegistrationWriter invokes this method after saveAndFlush().
     * Both operations therefore participate in the same transaction.
     */
    public void ensureUserBudgets(UUID ownerId) {

        Objects.requireNonNull(
                ownerId,
                "AI usage budget owner ID cannot be null."
        );

        if (!isEnabled()) {
            return;
        }

        BudgetConfiguration configuration =
                loadConfiguration();

        insertGlobalBudgets(configuration);

        int inserted = jdbcTemplate.update(
                INSERT_USER_BUDGETS,
                UUID.randomUUID(),
                ownerId,
                configuration.userEmbedding.capacityTokens(),
                configuration.userEmbedding.refillTokensPerSecond(),
                UUID.randomUUID(),
                ownerId,
                configuration.userLlm.capacityTokens(),
                configuration.userLlm.refillTokensPerSecond()
        );

        LOGGER.debug(
                "Created {} AI usage budget rows for user {}.",
                inserted,
                ownerId
        );
    }

    private boolean isEnabled() {

        return environment.getProperty(
                ENABLED_PROPERTY,
                Boolean.class,
                false
        );
    }

    private int insertGlobalBudgets(
            BudgetConfiguration configuration
    ) {

        return jdbcTemplate.update(
                INSERT_GLOBAL_BUDGETS,
                UUID.randomUUID(),
                configuration.globalEmbedding.capacityTokens(),
                configuration.globalEmbedding.refillTokensPerSecond(),
                UUID.randomUUID(),
                configuration.globalLlm.capacityTokens(),
                configuration.globalLlm.refillTokensPerSecond()
        );
    }

    private int insertMissingUserBudgets(
            BudgetConfiguration configuration
    ) {

        return jdbcTemplate.update(
                BACKFILL_USER_BUDGETS,
                configuration.userEmbedding.capacityTokens(),
                configuration.userEmbedding.refillTokensPerSecond(),
                configuration.userLlm.capacityTokens(),
                configuration.userLlm.refillTokensPerSecond()
        );
    }

    private BudgetConfiguration loadConfiguration() {

        return new BudgetConfiguration(
                readBudget("global", "embedding"),
                readBudget("global", "llm"),
                readBudget("user", "embedding"),
                readBudget("user", "llm")
        );
    }

    private Budget readBudget(
            String scope,
            String family
    ) {

        String prefix =
                "storeapp.ai.usage-budget."
                        + scope
                        + "."
                        + family;

        long capacity = readRequiredLong(
                prefix + ".capacity-tokens"
        );

        BigDecimal refillRate = readRequiredDecimal(
                prefix + ".refill-tokens-per-second"
        );

        if (capacity <= 0) {

            throw new IllegalStateException(
                    "AI usage budget capacity must be positive: "
                            + prefix
            );
        }

        if (refillRate.signum() < 0) {

            throw new IllegalStateException(
                    "AI usage budget refill rate cannot be negative: "
                            + prefix
            );
        }

        if (refillRate.scale() > 6) {

            throw new IllegalStateException(
                    "AI usage budget refill rate supports at most "
                            + "six decimal places: " + prefix
            );
        }

        return new Budget(capacity, refillRate);
    }

    private long readRequiredLong(String property) {

        String value = readRequiredValue(property);

        try {

            return Long.parseLong(value);

        } catch (NumberFormatException exception) {

            throw new IllegalStateException(
                    "Invalid integer AI usage budget property: "
                            + property,
                    exception
            );
        }
    }

    private BigDecimal readRequiredDecimal(String property) {

        String value = readRequiredValue(property);

        try {

            return new BigDecimal(value);

        } catch (NumberFormatException exception) {

            throw new IllegalStateException(
                    "Invalid decimal AI usage budget property: "
                            + property,
                    exception
            );
        }
    }

    private String readRequiredValue(String property) {

        String value = environment.getProperty(property);

        if (value == null || value.isBlank()) {

            throw new IllegalStateException(
                    "Missing required AI usage budget configuration: "
                            + property
            );
        }

        return value.trim();
    }

    private record Budget(
            long capacityTokens,
            BigDecimal refillTokensPerSecond
    ) {
    }

    private record BudgetConfiguration(
            Budget globalEmbedding,
            Budget globalLlm,
            Budget userEmbedding,
            Budget userLlm
    ) {
    }
}