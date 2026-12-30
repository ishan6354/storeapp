package com.stranger.application.ai.usage.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.data.jpa.test.autoconfigure.DataJpaTest;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.data.redis.connection.RedisStandaloneConfiguration;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

@DataJpaTest
@AutoConfigureTestDatabase(
        replace = AutoConfigureTestDatabase.Replace.NONE
)
@Testcontainers
class AiUsageBudgetProvisioningServiceIntegrationTest {

    @Container
    static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(
                    DockerImageName.parse("postgres:16-alpine")
            )
                    .withDatabaseName("storeapp_budget_provision_test")
                    .withUsername("test")
                    .withPassword("test");

    @Container
    static final GenericContainer<?> REDIS =
            new GenericContainer<>(
                    DockerImageName.parse("redis:7-alpine")
            )
                    .withExposedPorts(6379);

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

    private LettuceConnectionFactory connectionFactory;

    private StringRedisTemplate redisTemplate;

    private AiUsageBudgetProvisioningService provisioningService;

    private String provider;

    private String redisKey;


    @BeforeEach
    void setUp() {

        RedisStandaloneConfiguration redisConfiguration =
                new RedisStandaloneConfiguration(
                        REDIS.getHost(),
                        REDIS.getFirstMappedPort()
                );

        connectionFactory =
                new LettuceConnectionFactory(redisConfiguration);

        connectionFactory.afterPropertiesSet();
        connectionFactory.start();

        redisTemplate = new StringRedisTemplate(connectionFactory);
        redisTemplate.afterPropertiesSet();

        provisioningService = new AiUsageBudgetProvisioningService(
                jdbcTemplate,
                redisTemplate
        );

        provider = "TEST_" +
                UUID.randomUUID().toString().replace("-", "")
                        .toUpperCase();

        redisKey = "storeapp:ai-usage:v1:bucket:"
                + provider
                + ":EMBEDDING:GLOBAL";
    }


    @AfterEach
    void tearDown() {

        if (redisTemplate != null) {
            redisTemplate.delete(redisKey);
        }

        if (connectionFactory != null) {
            connectionFactory.destroy();
        }
    }


    private void insertBudget(
            long capacity,
            BigDecimal refillRate,
            boolean enabled
    ) {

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
                VALUES (
                    ?, 'GLOBAL', NULL, ?, 'EMBEDDING', ?, ?, ?
                )
                """,
                UUID.randomUUID(),
                provider,
                capacity,
                refillRate,
                enabled
        );
    }


    private String field(String name) {

        Object value = redisTemplate.opsForHash()
                .get(redisKey, name);

        return value == null ? null : value.toString();
    }


    private long availableTokens() {

        return Long.parseLong(field("available_micros"))
                / 1_000_000L;
    }


    private void setAvailableTokens(long tokens) {

        redisTemplate.opsForHash().put(
                redisKey,
                "available_micros",
                Long.toString(tokens * 1_000_000L)
        );
    }


    private long configVersion() {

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


    private Timestamp redisInitializedAt() {

        return jdbcTemplate.queryForObject(
                """
                SELECT redis_initialized_at
                FROM ai_usage_budgets
                WHERE provider = ?
                """,
                Timestamp.class,
                provider
        );
    }


    @Test
    void shouldCreateAndActivateNewBudgetBucket() {

        insertBudget(
                10000,
                new BigDecimal("2.500000"),
                true
        );

        int synchronizedCount =
                provisioningService.synchronizeNow();

        assertEquals(1, synchronizedCount);

        assertTrue(Boolean.TRUE.equals(redisTemplate.hasKey(redisKey)));

        assertEquals("10000000000", field("capacity_micros"));
        assertEquals("10000000000", field("available_micros"));
        assertEquals("2500000", field("refill_micros_per_second"));

        assertEquals("1", field("enabled"));
        assertEquals("1", field("config_version"));
        assertEquals("0", field("provisioning_pending"));

        assertNotNull(redisInitializedAt());
    }


    @Test
    void shouldPreserveBalanceOnRepeatedSynchronization() {

        insertBudget(
                10000,
                BigDecimal.ZERO,
                true
        );

        provisioningService.synchronizeNow();

        setAvailableTokens(4000);

        assertEquals(
                1,
                provisioningService.synchronizeNow()
        );

        assertEquals(4000, availableTokens());
    }


    @Test
    void shouldPreserveBalanceWhenCapacityIncreases() {

        insertBudget(
                10000,
                BigDecimal.ZERO,
                true
        );

        provisioningService.synchronizeNow();

        setAvailableTokens(4000);

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET capacity_tokens = ?
                WHERE provider = ?
                """,
                20000,
                provider
        );

        assertEquals(2, configVersion());

        assertEquals(
                1,
                provisioningService.synchronizeNow()
        );

        assertEquals("20000000000", field("capacity_micros"));
        assertEquals(4000, availableTokens());
        assertEquals("2", field("config_version"));
    }


    @Test
    void shouldCapBalanceWhenCapacityDecreases() {

        insertBudget(
                10000,
                BigDecimal.ZERO,
                true
        );

        provisioningService.synchronizeNow();

        setAvailableTokens(9000);

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET capacity_tokens = ?
                WHERE provider = ?
                """,
                6000,
                provider
        );

        provisioningService.synchronizeNow();

        assertEquals("6000000000", field("capacity_micros"));
        assertEquals(6000, availableTokens());
    }


    @Test
    void shouldPreserveTokenDebtWhenCapacityChanges() {

        insertBudget(
                10000,
                BigDecimal.ZERO,
                true
        );

        provisioningService.synchronizeNow();

        setAvailableTokens(-2000);

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET capacity_tokens = ?
                WHERE provider = ?
                """,
                20000,
                provider
        );

        provisioningService.synchronizeNow();

        assertEquals(
                "-2000000000",
                field("available_micros")
        );

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET capacity_tokens = ?
                WHERE provider = ?
                """,
                5000,
                provider
        );

        provisioningService.synchronizeNow();

        assertEquals(
                "-2000000000",
                field("available_micros")
        );
    }


    @Test
    void shouldDisableAnExistingBudgetInRedis() {

        insertBudget(
                10000,
                BigDecimal.ZERO,
                true
        );

        provisioningService.synchronizeNow();

        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET enabled = FALSE
                WHERE provider = ?
                """,
                provider
        );

        provisioningService.synchronizeNow();

        assertEquals("0", field("enabled"));
        assertEquals("0", field("configured_enabled"));
    }


    @Test
    void shouldFailClosedWhenInitializedRedisBucketDisappears() {

        insertBudget(
                10000,
                BigDecimal.ZERO,
                true
        );

        assertEquals(
                1,
                provisioningService.synchronizeNow()
        );

        assertNotNull(redisInitializedAt());

        redisTemplate.delete(redisKey);

        assertEquals(
                0,
                provisioningService.synchronizeNow()
        );

        assertFalse(
                Boolean.TRUE.equals(redisTemplate.hasKey(redisKey))
        );

        assertNotNull(redisInitializedAt());
    }


    @Test
    void shouldNotOverwriteNewerRedisConfiguration() {

        insertBudget(
                10000,
                BigDecimal.ZERO,
                true
        );

        provisioningService.synchronizeNow();

        redisTemplate.opsForHash().put(
                redisKey,
                "config_version",
                "2"
        );

        redisTemplate.opsForHash().put(
                redisKey,
                "capacity_micros",
                "20000000000"
        );

        assertEquals(
                0,
                provisioningService.synchronizeNow()
        );

        assertEquals("2", field("config_version"));
        assertEquals("20000000000", field("capacity_micros"));
    }
}