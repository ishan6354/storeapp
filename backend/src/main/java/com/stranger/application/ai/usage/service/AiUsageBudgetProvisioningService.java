package com.stranger.application.ai.usage.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.sql.Timestamp;

import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;


/**
 * Synchronizes durable PostgreSQL AI usage budgets into Redis.
 *
 * PostgreSQL owns configuration.
 * Redis owns live token balances.
 *
 * Existing Redis balances are preserved during configuration updates.
 * New buckets use two-phase initialization to prevent partially
 * provisioned budgets from accepting provider calls.
 */
@Service
public class AiUsageBudgetProvisioningService {

    private static final Logger log =
            LoggerFactory.getLogger(
                    AiUsageBudgetProvisioningService.class
            );

    private static final String KEY_PREFIX =
            "storeapp:ai-usage:v1";

    private static final long TOKEN_SCALE = 1_000_000L;

    private static final long MAX_SAFE_MICROTOKENS =
            9_007_199_254_740_991L;

    private static final long MAX_SAFE_TOKENS =
            MAX_SAFE_MICROTOKENS / TOKEN_SCALE;


    private static final String LOAD_BUDGETS_SQL = """
            SELECT
                id,
                scope_type,
                owner_id,
                provider,
                usage_family,
                capacity_tokens,
                refill_tokens_per_second,
                enabled,
                config_version,
                redis_initialized_at
            FROM ai_usage_budgets
            ORDER BY provider, usage_family, scope_type, owner_id
            """;


    /*
     * This script is the only mechanism used by Java to modify
     * AI usage bucket configuration.
     *
     * It never resets an existing available balance to capacity.
     *
     * When configuration changes, elapsed refill is first applied
     * using the OLD refill rate, then the new configuration is stored.
     */
    private static final String PROVISION_BUCKET_LUA = """

            local function redis_time_ms()
                local t = redis.call('TIME')

                return (
                    tonumber(t[1]) * 1000
                    + math.floor(tonumber(t[2]) / 1000)
                )
            end


            local function normalize_version(value)

                if not value
                    or not string.match(value, '^%d+$') then

                    return nil
                end

                value = string.gsub(value, '^0+', '')

                if value == '' then
                    return '0'
                end

                return value
            end


            -- Compare positive BIGINT versions without converting
            -- them to Lua floating-point numbers.
            local function compare_versions(a, b)

                a = normalize_version(a)
                b = normalize_version(b)

                if not a or not b then
                    return nil
                end

                if #a < #b then
                    return -1
                end

                if #a > #b then
                    return 1
                end

                if a < b then
                    return -1
                end

                if a > b then
                    return 1
                end

                return 0
            end


            local key_type = redis.call('TYPE', KEYS[1]).ok

            if key_type ~= 'none' and key_type ~= 'hash' then
                return 'INVALID_BUCKET_TYPE'
            end


            local initialized = ARGV[5]

            if initialized ~= '0' and initialized ~= '1' then
                return 'INVALID_INITIALIZATION_STATE'
            end


            local now_ms = redis_time_ms()
            local now_string = string.format('%.0f', now_ms)


            -- A missing bucket may only be created when PostgreSQL
            -- confirms that it has never been initialized.
            if key_type == 'none' then

                if initialized == '1' then
                    return 'MISSING_INITIALIZED_BUCKET'
                end

                redis.call(
                    'HSET',
                    KEYS[1],

                    'capacity_micros', ARGV[2],
                    'available_micros', ARGV[2],

                    'refill_micros_per_second', ARGV[3],
                    'updated_at_ms', now_string,

                    -- Never activate before PostgreSQL records
                    -- successful initialization.
                    'enabled', '0',

                    'config_version', ARGV[1],
                    'configured_enabled', ARGV[4],

                    'provisioning_pending', '1'
                )

                return 'CREATED_PENDING'
            end


            local values = redis.call(
                'HMGET',
                KEYS[1],

                'capacity_micros',
                'available_micros',
                'refill_micros_per_second',
                'updated_at_ms',
                'enabled',
                'config_version',
                'configured_enabled',
                'provisioning_pending'
            )


            for i = 1, 8 do

                if not values[i] then
                    return 'INVALID_BUCKET'
                end
            end


            local old_capacity = tonumber(values[1])
            local available = tonumber(values[2])
            local old_refill = tonumber(values[3])
            local updated_at = tonumber(values[4])


            if not old_capacity
                or not available
                or not old_refill
                or not updated_at then

                return 'INVALID_BUCKET'
            end


            if old_capacity <= 0
                or old_capacity > 9007199254740991
                or available > 9007199254740991
                or available < -9007199254740991
                or old_refill < 0
                or old_refill > 9007199254740991
                or math.floor(old_capacity) ~= old_capacity
                or math.floor(available) ~= available
                or math.floor(old_refill) ~= old_refill
                or math.floor(updated_at) ~= updated_at then

                return 'INVALID_BUCKET'
            end


            if (values[5] ~= '0' and values[5] ~= '1')
                or (values[7] ~= '0' and values[7] ~= '1')
                or (values[8] ~= '0' and values[8] ~= '1') then

                return 'INVALID_BUCKET'
            end


            local version_order = compare_versions(
                values[6],
                ARGV[1]
            )

            if version_order == nil then
                return 'INVALID_BUCKET_VERSION'
            end


            -- An older coordinator must never overwrite newer
            -- Redis configuration.
            if version_order > 0 then
                return 'STALE_CONFIGURATION'
            end


            local new_capacity = tonumber(ARGV[2])
            local new_refill = tonumber(ARGV[3])

            if not new_capacity
                or not new_refill
                or new_capacity <= 0
                or new_capacity > 9007199254740991
                or new_refill < 0
                or new_refill > 9007199254740991
                or math.floor(new_capacity) ~= new_capacity
                or math.floor(new_refill) ~= new_refill then

                return 'INVALID_CONFIGURATION'
            end


            if version_order == 0 then

                -- The same version must always describe the
                -- same immutable budget configuration.
                if values[1] ~= ARGV[2]
                    or values[3] ~= ARGV[3]
                    or values[7] ~= ARGV[4] then

                    return 'VERSION_CONFLICT'
                end

                if initialized == '0' then

                    -- Keep partially initialized buckets unusable.
                    if values[5] ~= '0'
                        or values[8] ~= '1' then

                        redis.call(
                            'HSET',
                            KEYS[1],
                            'enabled', '0',
                            'provisioning_pending', '1',
                            'updated_at_ms', now_string
                        )
                    end

                    return 'PENDING'
                end

                -- PostgreSQL has recorded initialization.
                -- Complete activation if an earlier process stopped.
                if values[8] == '1'
                    or values[5] ~= ARGV[4] then

                    redis.call(
                        'HSET',
                        KEYS[1],
                        'enabled', ARGV[4],
                        'provisioning_pending', '0',
                        'updated_at_ms', now_string
                    )

                    return 'ACTIVATED'
                end

                return 'CURRENT'
            end


            -- Configuration version is newer.
            --
            -- First apply any outstanding refill using the
            -- previous configuration, but only when it was enabled.
            if values[5] == '1' and old_refill > 0 then

                local elapsed_ms = math.max(
                    0,
                    now_ms - updated_at
                )

                local refill = math.floor(
                    elapsed_ms * old_refill / 1000
                )

                available = math.min(
                    old_capacity,
                    available + refill
                )
            end


            -- Reducing capacity can cap the balance.
            -- Increasing capacity never grants free tokens.
            -- Negative balances remain negative.
            available = math.min(
                available,
                new_capacity
            )


            local available_string = string.format(
                '%.0f',
                available
            )


            local new_enabled = initialized == '1'
                and ARGV[4]
                or '0'

            local pending = initialized == '1'
                and '0'
                or '1'


            redis.call(
                'HSET',
                KEYS[1],

                'capacity_micros', ARGV[2],
                'available_micros', available_string,

                'refill_micros_per_second', ARGV[3],
                'updated_at_ms', now_string,

                'enabled', new_enabled,

                'config_version', ARGV[1],
                'configured_enabled', ARGV[4],

                'provisioning_pending', pending
            )


            if initialized == '1' then
                return 'UPDATED'
            end

            return 'UPDATED_PENDING'
            """;


    private static final DefaultRedisScript<String>
            PROVISION_BUCKET_SCRIPT =
            new DefaultRedisScript<>(
                    PROVISION_BUCKET_LUA,
                    String.class
            );


    private final JdbcTemplate jdbcTemplate;

    private final StringRedisTemplate redisTemplate;


    public AiUsageBudgetProvisioningService(
            JdbcTemplate jdbcTemplate,
            StringRedisTemplate redisTemplate
    ) {

        this.jdbcTemplate = jdbcTemplate;
        this.redisTemplate = redisTemplate;
    }


    /**
     * Periodically synchronize PostgreSQL budget configuration.
     *
     * A fixed delay prevents overlapping executions within one
     * coordinator. Redis Lua version checks protect multiple
     * coordinators running simultaneously.
     */
    @Scheduled(
            fixedDelayString =
                    "${storeapp.ai.usage-budget.sync-interval-ms:5000}",
            initialDelayString =
                    "${storeapp.ai.usage-budget.sync-initial-delay-ms:0}",
            scheduler = "taskScheduler"
    )
    public void synchronizeScheduled() {

        try {

            int synchronizedBudgets = synchronizeNow();

            if (synchronizedBudgets > 0) {
                log.debug(
                        "Synchronized {} AI usage budgets.",
                        synchronizedBudgets
                );
            }

        } catch (RuntimeException exception) {

            // Fail closed: Python cannot reserve from missing,
            // disabled, or invalid Redis buckets.
            log.error(
                    "Unable to synchronize AI usage budgets.",
                    exception
            );
        }
    }


    /**
     * Synchronize every configured budget.
     *
     * Exposed separately so integration tests can invoke a
     * synchronization cycle deterministically.
     *
     * @return number of fully synchronized budgets
     */
    public int synchronizeNow() {

        List<BudgetConfiguration> budgets =
                jdbcTemplate.query(
                        LOAD_BUDGETS_SQL,
                        (resultSet, rowNumber) -> {

                            Timestamp initializedAt =
                                    resultSet.getTimestamp(
                                            "redis_initialized_at"
                                    );

                            return new BudgetConfiguration(
                                    resultSet.getObject(
                                            "id",
                                            UUID.class
                                    ),
                                    resultSet.getString("scope_type"),
                                    resultSet.getObject(
                                            "owner_id",
                                            UUID.class
                                    ),
                                    resultSet.getString("provider"),
                                    resultSet.getString("usage_family"),
                                    resultSet.getLong("capacity_tokens"),
                                    resultSet.getBigDecimal(
                                            "refill_tokens_per_second"
                                    ),
                                    resultSet.getBoolean("enabled"),
                                    resultSet.getLong("config_version"),
                                    initializedAt != null
                            );
                        }
                );

        int synchronizedCount = 0;

        for (BudgetConfiguration budget : budgets) {

            try {

                if (synchronizeBudget(budget)) {
                    synchronizedCount++;
                }

            } catch (RuntimeException exception) {

                log.error(
                        "Unable to synchronize AI usage budget {} "
                                + "at configuration version {}.",
                        budget.id(),
                        budget.configVersion(),
                        exception
                );
            }
        }

        return synchronizedCount;
    }


    private boolean synchronizeBudget(
            BudgetConfiguration budget
    ) {

        String redisKey = buildBucketKey(budget);

        String initialStatus = provision(
                budget,
                redisKey,
                budget.redisInitialized()
        );


        if (initialStatus.equals("STALE_CONFIGURATION")) {

            // A newer coordinator already provisioned this version.
            return false;
        }


        if (budget.redisInitialized()) {

            requireCompletedStatus(initialStatus);

            return true;
        }


        if (!Set.of(
                "CREATED_PENDING",
                "PENDING",
                "UPDATED_PENDING"
        ).contains(initialStatus)) {

            throw new IllegalStateException(
                    "Unexpected AI budget initialization status: "
                            + initialStatus
            );
        }


        /*
         * Phase one completed: Redis contains a disabled bucket.
         *
         * Mark initialization only when this exact configuration
         * version is still current in PostgreSQL.
         *
         * This prevents a stale coordinator from marking a newer
         * configuration as initialized.
         */
        jdbcTemplate.update(
                """
                UPDATE ai_usage_budgets
                SET redis_initialized_at =
                    COALESCE(redis_initialized_at, clock_timestamp())
                WHERE id = ?
                  AND config_version = ?
                  AND redis_initialized_at IS NULL
                """,
                budget.id(),
                budget.configVersion()
        );


        /*
         * Another coordinator may have completed initialization.
         * Confirm that the same version is still current.
         */
        Boolean initializedForVersion =
                jdbcTemplate.queryForObject(
                        """
                        SELECT
                            redis_initialized_at IS NOT NULL
                            AND config_version = ?
                        FROM ai_usage_budgets
                        WHERE id = ?
                        """,
                        Boolean.class,
                        budget.configVersion(),
                        budget.id()
                );


        if (!Boolean.TRUE.equals(initializedForVersion)) {
            return false;
        }


        // Phase two: activate the bucket only after PostgreSQL
        // confirms that initialization has been recorded.
        String activationStatus = provision(
                budget,
                redisKey,
                true
        );

        if (activationStatus.equals("STALE_CONFIGURATION")) {
            return false;
        }

        requireCompletedStatus(activationStatus);

        return true;
    }


    private String provision(
            BudgetConfiguration budget,
            String redisKey,
            boolean initialized
    ) {

        String provider = normalizeProvider(budget.provider());

        String family = normalizeUsageFamily(
                budget.usageFamily()
        );

        long capacityMicros = toMicroTokens(
                budget.capacityTokens(),
                "capacity_tokens"
        );

        long refillMicros = toRefillMicroTokens(
                budget.refillTokensPerSecond()
        );

        String result = redisTemplate.execute(
                PROVISION_BUCKET_SCRIPT,
                List.of(redisKey),

                Long.toString(budget.configVersion()),

                Long.toString(capacityMicros),

                Long.toString(refillMicros),

                budget.enabled() ? "1" : "0",

                initialized ? "1" : "0"
        );

        if (result == null) {
            throw new IllegalStateException(
                    "Redis returned no AI budget provisioning result."
            );
        }

        return result;
    }


    private void requireCompletedStatus(String status) {

        if (!Set.of(
                "CURRENT",
                "ACTIVATED",
                "UPDATED"
        ).contains(status)) {

            throw new IllegalStateException(
                    "AI budget provisioning failed: " + status
            );
        }
    }


    private String buildBucketKey(
            BudgetConfiguration budget
    ) {

        String provider = normalizeProvider(budget.provider());

        String family = normalizeUsageFamily(
                budget.usageFamily()
        );

        if ("GLOBAL".equals(budget.scopeType())) {

            if (budget.ownerId() != null) {
                throw new IllegalArgumentException(
                        "A global AI usage budget cannot have an owner."
                );
            }

            return KEY_PREFIX
                    + ":bucket:"
                    + provider
                    + ":"
                    + family
                    + ":GLOBAL";
        }


        if (!"USER".equals(budget.scopeType())
                || budget.ownerId() == null) {

            throw new IllegalArgumentException(
                    "Invalid AI usage budget scope."
            );
        }

        return KEY_PREFIX
                + ":bucket:"
                + provider
                + ":"
                + family
                + ":USER:"
                + budget.ownerId();
    }


    private String normalizeProvider(String provider) {

        if (provider == null) {
            throw new IllegalArgumentException(
                    "AI provider is required."
            );
        }

        String normalized = provider
                .trim()
                .toUpperCase(Locale.ROOT);

        if (!normalized.matches("[A-Z0-9_-]{1,40}")) {
            throw new IllegalArgumentException(
                    "Invalid AI provider name."
            );
        }

        return normalized;
    }


    private String normalizeUsageFamily(String family) {

        if (family == null) {
            throw new IllegalArgumentException(
                    "AI usage family is required."
            );
        }

        String normalized = family
                .trim()
                .toUpperCase(Locale.ROOT);

        if (!normalized.equals("EMBEDDING")
                && !normalized.equals("LLM")) {

            throw new IllegalArgumentException(
                    "Invalid AI usage family."
            );
        }

        return normalized;
    }


    private long toMicroTokens(
            long tokens,
            String field
    ) {

        if (tokens <= 0 || tokens > MAX_SAFE_TOKENS) {
            throw new IllegalArgumentException(
                    "Invalid AI token budget " + field + "."
            );
        }

        return Math.multiplyExact(tokens, TOKEN_SCALE);
    }


    private long toRefillMicroTokens(BigDecimal tokensPerSecond) {

        if (tokensPerSecond == null
                || tokensPerSecond.signum() < 0) {

            throw new IllegalArgumentException(
                    "Invalid AI budget refill rate."
            );
        }

        long refill;

        try {

            refill = tokensPerSecond
                    .movePointRight(6)
                    .longValueExact();

        } catch (ArithmeticException exception) {

            throw new IllegalArgumentException(
                    "AI budget refill rate exceeds safe Redis precision.",
                    exception
            );
        }

        if (refill < 0 || refill > MAX_SAFE_MICROTOKENS) {
            throw new IllegalArgumentException(
                    "AI budget refill rate exceeds safe Redis precision."
            );
        }

        return refill;
    }


    private record BudgetConfiguration(
            UUID id,
            String scopeType,
            UUID ownerId,
            String provider,
            String usageFamily,
            long capacityTokens,
            BigDecimal refillTokensPerSecond,
            boolean enabled,
            long configVersion,
            boolean redisInitialized
    ) {
    }
}