"""
Atomic Redis-backed AI token usage accounting.

Redis bucket hashes are provisioned from PostgreSQL budget configuration.

Expected bucket fields:
    capacity_micros
    available_micros
    refill_micros_per_second
    updated_at_ms
    enabled

One token equals 1,000,000 microtokens.

Redis server TIME is used for refill calculations so coordinators
do not depend on synchronized local clocks.

A reservation event is written before a provider call can proceed.
Terminal events are written atomically with reconciliation.
"""

import logging

from dataclasses import dataclass
from uuid import UUID, uuid4

import redis
from redis.exceptions import RedisError

from services.ai_usage_models import UsageOperationContext


logger = logging.getLogger(__name__)

USAGE_KEY_PREFIX = "storeapp:ai-usage:v1"
USAGE_STREAM_KEY = f"{USAGE_KEY_PREFIX}:events"
USAGE_EXPIRY_INDEX_KEY = f"{USAGE_KEY_PREFIX}:reservation-expiry"

TOKEN_SCALE = 1_000_000

# Lua numbers use IEEE-754 doubles. Keep microtoken arithmetic
# within the exact integer range.
MAX_SAFE_MICROTOKENS = 9_007_199_254_740_991
MAX_SAFE_TOKENS = MAX_SAFE_MICROTOKENS // TOKEN_SCALE

DEFAULT_RESERVATION_TTL_MS = 180_000


class UsageAccountingError(RuntimeError):
    """Base exception for usage-accounting failures."""


class UsageAccountingUnavailable(UsageAccountingError):
    """Raised when Redis accounting cannot safely complete."""


class UsageBudgetUnavailable(UsageAccountingError):
    """Raised when required budget configuration is missing."""


class UsageBudgetDisabled(UsageAccountingError):
    """Raised when a required token budget is disabled."""


class UsageBudgetExceeded(UsageAccountingError):
    """Raised when a required token bucket lacks sufficient tokens."""


class UsageIdempotencyConflict(UsageAccountingError):
    """Raised when an idempotency key is reused for another request."""


class UsageReservationStateError(UsageAccountingError):
    """Raised when a reservation cannot enter the requested state."""


@dataclass(frozen=True, slots=True)
class UsageReservation:
    reservation_id: str
    idempotency_key: str

    owner_id: str
    operation_id: str
    operation_type: str

    ai_job_id: str | None
    index_version_id: str | None
    job_attempt_number: int | None

    provider: str
    model: str
    usage_family: str

    provider_attempt_number: int
    reserved_tokens: int

    expires_at_ms: int

    created: bool


_REFILL_HELPER = r"""
local function redis_time_ms()
    local time = redis.call('TIME')

    return (
        tonumber(time[1]) * 1000
        + math.floor(tonumber(time[2]) / 1000)
    )
end

local function refill_bucket(key, now_ms)

    if redis.call('TYPE', key).ok ~= 'hash' then
        return nil, 'MISSING_BUCKET'
    end

    local values = redis.call(
        'HMGET',
        key,
        'capacity_micros',
        'available_micros',
        'refill_micros_per_second',
        'updated_at_ms',
        'enabled'
    )

    for index = 1, 5 do
        if not values[index] then
            return nil, 'INVALID_BUCKET'
        end
    end

    local capacity = tonumber(values[1])
    local available = tonumber(values[2])
    local refill_rate = tonumber(values[3])
    local updated_at = tonumber(values[4])
    local enabled = values[5]

    if not capacity
        or not available
        or not refill_rate
        or not updated_at then

        return nil, 'INVALID_BUCKET'
    end

    if capacity <= 0
        or capacity > 9007199254740991
        or math.floor(capacity) ~= capacity
        or refill_rate < 0
        or refill_rate > 9007199254740991
        or math.floor(refill_rate) ~= refill_rate
        or math.floor(available) ~= available
        or math.floor(updated_at) ~= updated_at then

        return nil, 'INVALID_BUCKET'
    end

    if enabled ~= '1' then
        return nil, 'DISABLED_BUCKET'
    end

    local elapsed_ms = math.max(0, now_ms - updated_at)

    local refill = math.floor(
        elapsed_ms * refill_rate / 1000
    )

    local refilled = math.min(
        capacity,
        available + refill
    )

    return {
        capacity = capacity,
        available = refilled,
        refill_rate = refill_rate
    }, nil
end

local function save_bucket(key, bucket, now_ms)

    redis.call(
        'HSET',
        key,
        'available_micros',
        tostring(bucket.available),
        'updated_at_ms',
        tostring(now_ms)
    )
end

local function append_reservation_event(
    stream_key,
    reservation_key,
    event_type,
    now_ms
)

    local values = redis.call(
        'HMGET',
        reservation_key,
        'reservation_id',
        'idempotency_key',
        'owner_id',
        'operation_id',
        'operation_type',
        'ai_job_id',
        'index_version_id',
        'job_attempt_number',
        'provider',
        'model',
        'usage_family',
        'provider_attempt_number',
        'reserved_tokens',
        'actual_input_tokens',
        'actual_output_tokens',
        'actual_total_tokens',
        'provider_request_id',
        'expires_at_ms'
    )

    redis.call(
        'XADD',
        stream_key,
        '*',
        'event_type', event_type,
        'reservation_id', values[1],
        'idempotency_key', values[2],
        'owner_id', values[3],
        'operation_id', values[4],
        'operation_type', values[5],
        'ai_job_id', values[6] or '',
        'index_version_id', values[7] or '',
        'job_attempt_number', values[8] or '',
        'provider', values[9],
        'model', values[10],
        'usage_family', values[11],
        'provider_attempt_number', values[12],
        'reserved_tokens', values[13],
        'actual_input_tokens', values[14] or '',
        'actual_output_tokens', values[15] or '',
        'actual_total_tokens', values[16] or '',
        'provider_request_id', values[17] or '',
        'expires_at_ms', values[18],
        'created_at_ms', redis.call('HGET', reservation_key, 'created_at_ms') or '',
        'occurred_at_ms', tostring(now_ms)
    )
end
"""


_RESERVE_SCRIPT = _REFILL_HELPER + r"""

if redis.call('TYPE', KEYS[5]).ok ~= 'none'
    and redis.call('TYPE', KEYS[5]).ok ~= 'zset' then

    return {'INVALID_EXPIRY_INDEX_TYPE'}
end

local existing_status = redis.call(
    'HGET',
    KEYS[3],
    'status'
)

if existing_status then

    local values = redis.call(
        'HMGET',
        KEYS[3],
        'reservation_id',
        'idempotency_key',
        'owner_id',
        'operation_id',
        'operation_type',
        'ai_job_id',
        'index_version_id',
        'job_attempt_number',
        'provider',
        'model',
        'usage_family',
        'provider_attempt_number',
        'reserved_tokens'
    )

    if values[2] ~= ARGV[2]
        or values[3] ~= ARGV[3]
        or values[4] ~= ARGV[4]
        or values[5] ~= ARGV[5]
        or values[6] ~= ARGV[6]
        or values[7] ~= ARGV[7]
        or values[8] ~= ARGV[8]
        or values[9] ~= ARGV[9]
        or values[10] ~= ARGV[10]
        or values[11] ~= ARGV[11]
        or values[12] ~= ARGV[12]
        or values[13] ~= ARGV[13] then

        return {'IDEMPOTENCY_CONFLICT'}
    end

    local existing_expires = redis.call(
        'HGET',
        KEYS[3],
        'expires_at_ms'
    )

    if existing_status == 'RESERVED' then

        if not existing_expires then
            return {'INVALID_RESERVATION'}
        end

        redis.call(
            'ZADD',
            KEYS[5],
            existing_expires,
            ARGV[2]
        )
    end

    return {
        'EXISTING',
        existing_status,
        values[1],
        existing_expires
    }
end

if redis.call('TYPE', KEYS[4]).ok ~= 'none'
    and redis.call('TYPE', KEYS[4]).ok ~= 'stream' then

    return {'INVALID_STREAM_TYPE'}
end

local now_ms = redis_time_ms()

local global_bucket, global_error = refill_bucket(
    KEYS[1],
    now_ms
)

if not global_bucket then
    return {'GLOBAL_' .. global_error}
end

local user_bucket, user_error = refill_bucket(
    KEYS[2],
    now_ms
)

if not user_bucket then
    return {'USER_' .. user_error}
end

local reserved_tokens = tonumber(ARGV[13])
local requested_micros = reserved_tokens * 1000000

if not requested_micros
    or reserved_tokens <= 0
    or requested_micros > 9007199254740991 then

    return {'INVALID_RESERVATION'}
end

-- Persist the latest refill calculation even when the
-- reservation is denied.
save_bucket(KEYS[1], global_bucket, now_ms)
save_bucket(KEYS[2], user_bucket, now_ms)

if global_bucket.available < requested_micros
    or user_bucket.available < requested_micros then

    return {
        'BUDGET_EXCEEDED',
        tostring(math.floor(global_bucket.available / 1000000)),
        tostring(math.floor(user_bucket.available / 1000000))
    }
end

global_bucket.available =
    global_bucket.available - requested_micros

user_bucket.available =
    user_bucket.available - requested_micros

save_bucket(KEYS[1], global_bucket, now_ms)
save_bucket(KEYS[2], user_bucket, now_ms)

local expires_at_ms = now_ms + tonumber(ARGV[14])

redis.call(
    'HSET',
    KEYS[3],
    'reservation_id', ARGV[1],
    'idempotency_key', ARGV[2],
    'owner_id', ARGV[3],
    'operation_id', ARGV[4],
    'operation_type', ARGV[5],
    'ai_job_id', ARGV[6],
    'index_version_id', ARGV[7],
    'job_attempt_number', ARGV[8],
    'provider', ARGV[9],
    'model', ARGV[10],
    'usage_family', ARGV[11],
    'provider_attempt_number', ARGV[12],
    'reserved_tokens', ARGV[13],
    'status', 'RESERVED',
    'expires_at_ms', tostring(expires_at_ms),
    'created_at_ms', tostring(now_ms),
    'updated_at_ms', tostring(now_ms)
)

redis.call(
    'ZADD',
    KEYS[5],
    expires_at_ms,
    ARGV[2]
)

append_reservation_event(
    KEYS[4],
    KEYS[3],
    'RESERVED',
    now_ms
)

return {
    'CREATED',
    ARGV[1],
    tostring(expires_at_ms)
}
"""


_SETTLE_SCRIPT = _REFILL_HELPER + r"""

local status = redis.call('HGET', KEYS[3], 'status')

if not status then
    return {'RESERVATION_NOT_FOUND'}
end

local actual_input = tonumber(ARGV[1])
local actual_output = tonumber(ARGV[2])

if not actual_input
    or not actual_output
    or actual_input < 0
    or actual_output < 0
    or math.floor(actual_input) ~= actual_input
    or math.floor(actual_output) ~= actual_output
    or actual_input + actual_output <= 0
    or (actual_input + actual_output) * 1000000 > 9007199254740991 then

    return {'INVALID_ACTUAL_USAGE'}
end

local actual_total = actual_input + actual_output

if status == 'SETTLED' then

    local existing_input = tonumber(
        redis.call('HGET', KEYS[3], 'actual_input_tokens')
    )

    local existing_output = tonumber(
        redis.call('HGET', KEYS[3], 'actual_output_tokens')
    )

    if existing_input == actual_input
        and existing_output == actual_output then

        local existing_request_id = redis.call(
            'HGET',
            KEYS[3],
            'provider_request_id'
        )

        if existing_request_id
            and existing_request_id ~= ''
            and ARGV[3] ~= ''
            and existing_request_id ~= ARGV[3] then

            return {'TERMINAL_CONFLICT'}
        end

        -- A later verified response may provide the request ID
        -- that was unavailable during the original settlement.
        if (not existing_request_id or existing_request_id == '')
            and ARGV[3] ~= '' then

            if redis.call('TYPE', KEYS[4]).ok ~= 'none'
                and redis.call('TYPE', KEYS[4]).ok ~= 'stream' then

                return {'INVALID_STREAM_TYPE'}
            end

            local now_ms = redis_time_ms()

            redis.call(
                'HSET',
                KEYS[3],
                'provider_request_id', ARGV[3],
                'updated_at_ms', tostring(now_ms)
            )

            append_reservation_event(
                KEYS[4],
                KEYS[3],
                'SETTLED',
                now_ms
            )
        end

        return {'ALREADY_SETTLED'}
    end

    return {'TERMINAL_CONFLICT'}
end

-- Administrative reconciliation must not initiate settlement
-- while a reservation is still RESERVED.
if ARGV[4] == '1' and status ~= 'UNCERTAIN' then
    return {'RESERVATION_NOT_UNCERTAIN'}
end

if status ~= 'RESERVED' and status ~= 'UNCERTAIN' then
    return {'TERMINAL_CONFLICT'}
end

-- Preserve an existing provider request ID and reject conflicts.
local existing_request_id = redis.call(
    'HGET',
    KEYS[3],
    'provider_request_id'
)

if existing_request_id
    and existing_request_id ~= ''
    and ARGV[3] ~= ''
    and existing_request_id ~= ARGV[3] then

    return {'TERMINAL_CONFLICT'}
end

local effective_request_id = ARGV[3]

if effective_request_id == '' then
    effective_request_id = existing_request_id or ''
end

if redis.call('TYPE', KEYS[4]).ok ~= 'none'
    and redis.call('TYPE', KEYS[4]).ok ~= 'stream' then

    return {'INVALID_STREAM_TYPE'}
end

local now_ms = redis_time_ms()

local global_bucket, global_error = refill_bucket(
    KEYS[1],
    now_ms
)

if not global_bucket then
    return {'GLOBAL_' .. global_error}
end

local user_bucket, user_error = refill_bucket(
    KEYS[2],
    now_ms
)

if not user_bucket then
    return {'USER_' .. user_error}
end

local reserved_tokens = tonumber(
    redis.call('HGET', KEYS[3], 'reserved_tokens')
)

if not reserved_tokens
    or reserved_tokens <= 0 then

    return {'INVALID_RESERVATION'}
end

local adjustment =
    (reserved_tokens - actual_total) * 1000000

-- An actual overrun creates token debt. It is deliberately
-- not discarded or capped at zero.
global_bucket.available = math.min(
    global_bucket.capacity,
    global_bucket.available + adjustment
)

user_bucket.available = math.min(
    user_bucket.capacity,
    user_bucket.available + adjustment
)

save_bucket(KEYS[1], global_bucket, now_ms)
save_bucket(KEYS[2], user_bucket, now_ms)

redis.call(
    'HSET',
    KEYS[3],
    'actual_input_tokens', tostring(actual_input),
    'actual_output_tokens', tostring(actual_output),
    'actual_total_tokens', tostring(actual_total),
    'provider_request_id', effective_request_id,
    'status', 'SETTLED',
    'settled_at_ms', tostring(now_ms),
    'updated_at_ms', tostring(now_ms)
)

append_reservation_event(
    KEYS[4],
    KEYS[3],
    'SETTLED',
    now_ms
)

return {'SETTLED'}
"""


_RELEASE_SCRIPT = _REFILL_HELPER + r"""

local status = redis.call('HGET', KEYS[3], 'status')

if not status then
    return {'RESERVATION_NOT_FOUND'}
end

if status == 'RELEASED' then
    return {'ALREADY_RELEASED'}
end

if status ~= 'RESERVED' then
    return {'TERMINAL_CONFLICT'}
end

if redis.call('TYPE', KEYS[4]).ok ~= 'none'
    and redis.call('TYPE', KEYS[4]).ok ~= 'stream' then

    return {'INVALID_STREAM_TYPE'}
end

local now_ms = redis_time_ms()

local global_bucket, global_error = refill_bucket(
    KEYS[1],
    now_ms
)

if not global_bucket then
    return {'GLOBAL_' .. global_error}
end

local user_bucket, user_error = refill_bucket(
    KEYS[2],
    now_ms
)

if not user_bucket then
    return {'USER_' .. user_error}
end

local reserved_tokens = tonumber(
    redis.call('HGET', KEYS[3], 'reserved_tokens')
)

if not reserved_tokens
    or reserved_tokens <= 0 then

    return {'INVALID_RESERVATION'}
end

local refund = reserved_tokens * 1000000

global_bucket.available = math.min(
    global_bucket.capacity,
    global_bucket.available + refund
)

user_bucket.available = math.min(
    user_bucket.capacity,
    user_bucket.available + refund
)

save_bucket(KEYS[1], global_bucket, now_ms)
save_bucket(KEYS[2], user_bucket, now_ms)

redis.call(
    'HSET',
    KEYS[3],
    'status', 'RELEASED',
    'released_at_ms', tostring(now_ms),
    'updated_at_ms', tostring(now_ms)
)

append_reservation_event(
    KEYS[4],
    KEYS[3],
    'RELEASED',
    now_ms
)

return {'RELEASED'}
"""


_UNCERTAIN_SCRIPT = _REFILL_HELPER + r"""

local status = redis.call('HGET', KEYS[1], 'status')
local requested_provider_request_id = ARGV[1]

if requested_provider_request_id == '' then
    requested_provider_request_id = nil
end

if not status then
    return {'RESERVATION_NOT_FOUND'}
end

local existing_provider_request_id = redis.call(
    'HGET',
    KEYS[1],
    'provider_request_id'
)

if requested_provider_request_id
    and existing_provider_request_id
    and existing_provider_request_id ~= ''
    and existing_provider_request_id ~= requested_provider_request_id then

    return {'PROVIDER_REQUEST_ID_CONFLICT'}
end

if status == 'UNCERTAIN' then

    -- A later provider response may supply an ID that was unavailable
    -- when the reservation was first marked uncertain.
    if requested_provider_request_id
        and (
            not existing_provider_request_id
            or existing_provider_request_id == ''
        ) then

        if redis.call('TYPE', KEYS[2]).ok ~= 'none'
            and redis.call('TYPE', KEYS[2]).ok ~= 'stream' then

            return {'INVALID_STREAM_TYPE'}
        end

        local now_ms = redis_time_ms()

        redis.call(
            'HSET',
            KEYS[1],
            'provider_request_id', requested_provider_request_id,
            'updated_at_ms', tostring(now_ms)
        )

        append_reservation_event(
            KEYS[2],
            KEYS[1],
            'UNCERTAIN',
            now_ms
        )
    end

    return {'ALREADY_UNCERTAIN'}
end

if status ~= 'RESERVED' then
    return {'TERMINAL_CONFLICT'}
end

if redis.call('TYPE', KEYS[2]).ok ~= 'none'
    and redis.call('TYPE', KEYS[2]).ok ~= 'stream' then

    return {'INVALID_STREAM_TYPE'}
end

local now_ms = redis_time_ms()

redis.call(
    'HSET',
    KEYS[1],
    'status', 'UNCERTAIN',
    'uncertain_at_ms', tostring(now_ms),
    'updated_at_ms', tostring(now_ms)
)

if requested_provider_request_id then
    redis.call(
        'HSET',
        KEYS[1],
        'provider_request_id', requested_provider_request_id
    )
end

append_reservation_event(
    KEYS[2],
    KEYS[1],
    'UNCERTAIN',
    now_ms
)

-- The reserved token allowance is intentionally retained.
return {'UNCERTAIN'}
"""


_RECOVER_EXPIRED_SCRIPT = _REFILL_HELPER + r"""

local index_type = redis.call('TYPE', KEYS[3]).ok

if index_type ~= 'none' and index_type ~= 'zset' then
    return {'INVALID_EXPIRY_INDEX_TYPE'}
end

local status = redis.call(
    'HGET',
    KEYS[1],
    'status'
)

-- Remove stale index entries whose reservation no longer exists.
if not status then
    redis.call('ZREM', KEYS[3], ARGV[1])
    return {'CLEANED'}
end

-- SETTLED, RELEASED and already-UNCERTAIN reservations
-- must not be transitioned again.
if status ~= 'RESERVED' then
    redis.call('ZREM', KEYS[3], ARGV[1])
    return {'CLEANED'}
end

local expires_at_ms = tonumber(
    redis.call('HGET', KEYS[1], 'expires_at_ms')
)

if not expires_at_ms
    or expires_at_ms <= 0
    or math.floor(expires_at_ms) ~= expires_at_ms then

    return {'INVALID_EXPIRY'}
end

local now_ms = redis_time_ms()

-- Recheck expiry using Redis server time. The Python-side
-- sorted-set lookup is only a candidate selection step.
if expires_at_ms > now_ms then

    redis.call(
        'ZADD',
        KEYS[3],
        expires_at_ms,
        ARGV[1]
    )

    return {'NOT_EXPIRED'}
end

if redis.call('TYPE', KEYS[2]).ok ~= 'none'
    and redis.call('TYPE', KEYS[2]).ok ~= 'stream' then

    return {'INVALID_STREAM_TYPE'}
end

redis.call(
    'HSET',
    KEYS[1],
    'status', 'UNCERTAIN',
    'uncertain_at_ms', tostring(now_ms),
    'updated_at_ms', tostring(now_ms)
)

redis.call('ZREM', KEYS[3], ARGV[1])

append_reservation_event(
    KEYS[2],
    KEYS[1],
    'UNCERTAIN',
    now_ms
)

-- Never refund an expired, unresolved provider call.
return {'UNCERTAIN'}
"""


class AiUsageAccountingService:
    """
    Redis-backed token bucket and provider usage reservation manager.

    PostgreSQL budget configuration must be provisioned into Redis
    before this service accepts provider calls.

    The service fails closed when Redis or budget configuration
    is unavailable.
    """

    def __init__(
            self,
            redis_url: str | None = None,
            client: redis.Redis | None = None,
            reservation_ttl_ms: int = DEFAULT_RESERVATION_TTL_MS,
            socket_connect_timeout: float = 2.0,
            socket_timeout: float = 5.0,
    ):

        if reservation_ttl_ms <= 0:
            raise ValueError("Reservation TTL must be positive.")

        self._owns_client = client is None
        self.reservation_ttl_ms = reservation_ttl_ms

        if client is not None:
            self._redis = client

        else:
            if not redis_url:
                raise ValueError("Redis URL is required.")

            self._redis = redis.Redis.from_url(
                redis_url,
                decode_responses=True,
                socket_connect_timeout=socket_connect_timeout,
                socket_timeout=socket_timeout,
                health_check_interval=30,
            )

        self._reserve_script = self._redis.register_script(
            _RESERVE_SCRIPT
        )

        self._settle_script = self._redis.register_script(
            _SETTLE_SCRIPT
        )

        self._release_script = self._redis.register_script(
            _RELEASE_SCRIPT
        )

        self._uncertain_script = self._redis.register_script(
            _UNCERTAIN_SCRIPT
        )

        self._recover_expired_script = self._redis.register_script(
            _RECOVER_EXPIRED_SCRIPT
        )

    @staticmethod
    def _normalize_provider(value: str) -> str:

        if not isinstance(value, str):
            raise ValueError("Provider is required.")

        normalized = value.strip().upper()

        if (
            not normalized
            or len(normalized) > 40
            or not normalized.replace("_", "").replace("-", "").isalnum()
        ):
            raise ValueError("Invalid provider name.")

        return normalized

    @staticmethod
    def _normalize_model(value: str) -> str:

        if not isinstance(value, str):
            raise ValueError("Model is required.")

        normalized = value.strip()

        if not normalized or len(normalized) > 100:
            raise ValueError("Invalid model name.")

        return normalized

    @staticmethod
    def _validate_positive_integer(value: int, field: str) -> int:

        if (
            isinstance(value, bool)
            or not isinstance(value, int)
            or value <= 0
            or value > MAX_SAFE_TOKENS
        ):
            raise ValueError(
                f"{field} must be a positive safe integer."
            )

        return value

    @staticmethod
    def _bucket_key(
            provider: str,
            usage_family: str,
            scope: str,
            owner_id: str | None = None,
    ) -> str:

        if scope == "GLOBAL":
            return (
                f"{USAGE_KEY_PREFIX}:bucket:"
                f"{provider}:{usage_family}:GLOBAL"
            )

        if scope == "USER" and owner_id:
            return (
                f"{USAGE_KEY_PREFIX}:bucket:"
                f"{provider}:{usage_family}:USER:{owner_id}"
            )

        raise ValueError("Invalid token bucket scope.")

    @staticmethod
    def _reservation_key(idempotency_key: str) -> str:
        return (
            f"{USAGE_KEY_PREFIX}:reservation:"
            f"{idempotency_key}"
        )

    @staticmethod
    def _check_uuid(value: str, field: str) -> str:

        try:
            return str(UUID(value))

        except (ValueError, TypeError, AttributeError) as exception:
            raise ValueError(
                f"{field} must be a valid UUID."
            ) from exception

    def ping(self) -> bool:

        try:
            return bool(self._redis.ping())

        except RedisError as exception:
            raise UsageAccountingUnavailable(
                "AI usage accounting Redis is unavailable."
            ) from exception

    def reserve(
            self,
            context: UsageOperationContext,
            *,
            provider: str,
            model: str,
            usage_family: str,
            reserved_tokens: int,
            idempotency_key: str,
            provider_attempt_number: int = 1,
    ) -> UsageReservation:
        """
        Reserve tokens from both global and user buckets atomically.

        The caller must execute the provider call only when
        the returned reservation has created=True.

        Re-delivery of an existing idempotency key never authorizes
        another physical provider call.
        """

        if not isinstance(context, UsageOperationContext):
            raise ValueError("Usage operation context is required.")

        provider = self._normalize_provider(provider)
        model = self._normalize_model(model)

        if usage_family not in {"EMBEDDING", "LLM"}:
            raise ValueError("Invalid AI usage family.")

        reserved_tokens = self._validate_positive_integer(
            reserved_tokens,
            "Reserved token count",
        )

        if (
            isinstance(provider_attempt_number, bool)
            or not isinstance(provider_attempt_number, int)
            or provider_attempt_number < 1
        ):
            raise ValueError(
                "Provider attempt number must be positive."
            )

        idempotency_key = self._check_uuid(
            idempotency_key,
            "Idempotency key",
        )

        reservation_id = str(uuid4())

        global_key = self._bucket_key(
            provider,
            usage_family,
            "GLOBAL",
        )

        user_key = self._bucket_key(
            provider,
            usage_family,
            "USER",
            context.owner_id,
        )

        reservation_key = self._reservation_key(
            idempotency_key
        )

        args = [
            reservation_id,
            idempotency_key,
            context.owner_id,
            context.operation_id,
            context.operation_type,
            context.ai_job_id or "",
            context.index_version_id or "",
            str(context.job_attempt_number or ""),
            provider,
            model,
            usage_family,
            str(provider_attempt_number),
            str(reserved_tokens),
            str(self.reservation_ttl_ms),
        ]

        try:
            result = self._reserve_script(
                keys=[
                    global_key,
                    user_key,
                    reservation_key,
                    USAGE_STREAM_KEY,
                    USAGE_EXPIRY_INDEX_KEY,
                ],
                args=args,
            )

        except RedisError as exception:
            raise UsageAccountingUnavailable(
                "Unable to reserve AI provider tokens."
            ) from exception

        status = result[0]

        if status == "BUDGET_EXCEEDED":
            raise UsageBudgetExceeded(
                "The configured AI token budget has insufficient capacity."
            )

        if status in {
            "GLOBAL_MISSING_BUCKET",
            "USER_MISSING_BUCKET",
            "GLOBAL_INVALID_BUCKET",
            "USER_INVALID_BUCKET",
        }:
            raise UsageBudgetUnavailable(
                "Required AI token budget configuration is unavailable."
            )

        if status in {"GLOBAL_DISABLED_BUCKET", "USER_DISABLED_BUCKET"}:
            raise UsageBudgetDisabled(
                "The required AI token budget is disabled."
            )

        if status == "IDEMPOTENCY_CONFLICT":
            raise UsageIdempotencyConflict(
                "An idempotency key was reused for another provider request."
            )

        if status != "CREATED" and status != "EXISTING":
            raise UsageAccountingUnavailable(
                f"Redis rejected the token reservation: {status}."
            )

        created = status == "CREATED"

        if created:

            returned_reservation_id = result[1]
            expires_at_ms = int(result[2])

        else:

            returned_status = result[1]

            if returned_status != "RESERVED":
                raise UsageReservationStateError(
                    "The provider-call reservation already has a terminal state."
                )

            returned_reservation_id = result[2]
            expires_at_ms = int(result[3])

        return UsageReservation(
            reservation_id=returned_reservation_id,
            idempotency_key=idempotency_key,
            owner_id=context.owner_id,
            operation_id=context.operation_id,
            operation_type=context.operation_type,
            ai_job_id=context.ai_job_id,
            index_version_id=context.index_version_id,
            job_attempt_number=context.job_attempt_number,
            provider=provider,
            model=model,
            usage_family=usage_family,
            provider_attempt_number=provider_attempt_number,
            reserved_tokens=reserved_tokens,
            expires_at_ms=expires_at_ms,
            created=created,
        )

    def reconcile_uncertain_reservation(
            self,
            *,
            reservation_id: str,
            idempotency_key: str,
            actual_input_tokens: int,
            actual_output_tokens: int,
            provider_request_id: str | None = None,
    ) -> str:
        """
        Reconstruct and settle one uncertain reservation.

        Redis remains the authority for reservation state and
        performs the balance adjustment atomically.

        An identical retry is safe after a successful settlement.
        Different token counts or provider request IDs are rejected.
        """

        reservation_id = self._check_uuid(
            reservation_id,
            "Reservation ID",
        )

        idempotency_key = self._check_uuid(
            idempotency_key,
            "Idempotency key",
        )

        reservation_key = self._reservation_key(idempotency_key)

        try:
            metadata = self._redis.hgetall(reservation_key)

        except RedisError as exception:
            raise UsageAccountingUnavailable(
                "Unable to read the AI usage reservation."
            ) from exception

        if not metadata:
            raise UsageReservationStateError(
                "AI usage reservation was not found."
            )

        if (
            metadata.get("reservation_id") != reservation_id
            or metadata.get("idempotency_key") != idempotency_key
        ):
            raise UsageIdempotencyConflict(
                "Reservation identity does not match the supplied identifiers."
            )

        status = metadata.get("status")

        # SETTLED is allowed here only to support an identical retry
        # after Redis committed but the caller did not receive the response.
        if status not in {"UNCERTAIN", "SETTLED"}:
            raise UsageReservationStateError(
                "Only uncertain reservations can be administratively reconciled."
            )

        required_fields = (
            "owner_id",
            "operation_id",
            "operation_type",
            "provider",
            "model",
            "usage_family",
            "provider_attempt_number",
            "reserved_tokens",
            "expires_at_ms",
        )

        if any(not metadata.get(field) for field in required_fields):
            raise UsageReservationStateError(
                "Stored reservation metadata is incomplete."
            )

        try:
            owner_id = self._check_uuid(
                metadata["owner_id"],
                "Stored owner ID",
            )

            operation_id = self._check_uuid(
                metadata["operation_id"],
                "Stored operation ID",
            )

            ai_job_id = (
                self._check_uuid(metadata["ai_job_id"], "Stored AI job ID")
                if metadata.get("ai_job_id")
                else None
            )

            index_version_id = (
                self._check_uuid(
                    metadata["index_version_id"],
                    "Stored index version ID",
                )
                if metadata.get("index_version_id")
                else None
            )

            job_attempt_number = (
                int(metadata["job_attempt_number"])
                if metadata.get("job_attempt_number")
                else None
            )

            reservation = UsageReservation(
                reservation_id=reservation_id,
                idempotency_key=idempotency_key,
                owner_id=owner_id,
                operation_id=operation_id,
                operation_type=metadata["operation_type"],
                ai_job_id=ai_job_id,
                index_version_id=index_version_id,
                job_attempt_number=job_attempt_number,
                provider=metadata["provider"],
                model=metadata["model"],
                usage_family=metadata["usage_family"],
                provider_attempt_number=int(
                    metadata["provider_attempt_number"]
                ),
                reserved_tokens=int(metadata["reserved_tokens"]),
                expires_at_ms=int(metadata["expires_at_ms"]),
                created=False,
            )

        except (ValueError, TypeError, KeyError) as exception:
            raise UsageReservationStateError(
                "Stored reservation metadata is invalid."
            ) from exception

        return self.settle(
            reservation,
            actual_input_tokens=actual_input_tokens,
            actual_output_tokens=actual_output_tokens,
            provider_request_id=provider_request_id,
            _require_uncertain=True,
        )

    def settle(
            self,
            reservation: UsageReservation,
            *,
            actual_input_tokens: int,
            actual_output_tokens: int,
            provider_request_id: str | None = None,
            _require_uncertain: bool = False,
    ) -> str:
        """
        Reconcile the reservation with actual provider usage.

        An overrun creates token debt in both buckets.
        An underrun refunds the unused reserved allowance.
        """

        if not isinstance(reservation, UsageReservation):
            raise ValueError("Usage reservation is required.")

        self._validate_positive_integer(
            actual_input_tokens + actual_output_tokens,
            "Actual total tokens",
        )

        if (
            isinstance(actual_input_tokens, bool)
            or not isinstance(actual_input_tokens, int)
            or actual_input_tokens < 0
        ):
            raise ValueError("Invalid actual input token count.")

        if (
            isinstance(actual_output_tokens, bool)
            or not isinstance(actual_output_tokens, int)
            or actual_output_tokens < 0
        ):
            raise ValueError("Invalid actual output token count.")

        if provider_request_id is None:
            provider_request_id = ""

        if (
            not isinstance(provider_request_id, str)
            or len(provider_request_id) > 255
        ):
            raise ValueError("Invalid provider request identifier.")

        result = self._execute_lifecycle_script(
            self._settle_script,
            reservation,
            [
                str(actual_input_tokens),
                str(actual_output_tokens),
                provider_request_id,
                "1" if _require_uncertain else "0",
            ],
        )

        if result not in {"SETTLED", "ALREADY_SETTLED"}:
            raise UsageReservationStateError(
                f"Unable to settle provider usage: {result}."
            )

        return result

    def release(
            self,
            reservation: UsageReservation,
    ) -> None:
        """
        Release a reservation only if the provider call definitely
        never started.
        """

        result = self._execute_lifecycle_script(
            self._release_script,
            reservation,
            [],
        )

        if result not in {"RELEASED", "ALREADY_RELEASED"}:
            raise UsageReservationStateError(
                f"Unable to release provider reservation: {result}."
            )

    def recover_expired_reservations(
            self,
            batch_size: int = 100,
    ) -> int:
        """
        Transition expired RESERVED reservations to UNCERTAIN.

        Returns the number of reservations newly transitioned.

        A late provider response can still settle an UNCERTAIN
        reservation. No token balance is refunded during recovery.
        """

        if (
            isinstance(batch_size, bool)
            or not isinstance(batch_size, int)
            or batch_size < 1
            or batch_size > 1000
        ):
            raise ValueError(
                "Recovery batch size must be between 1 and 1000."
            )

        try:
            index_type = self._redis.type(
                USAGE_EXPIRY_INDEX_KEY
            )

            if index_type == "none":
                return 0

            if index_type != "zset":
                raise UsageAccountingUnavailable(
                    "AI reservation expiry index has an invalid Redis type."
                )

            # Use Redis server time, not the coordinator's clock.
            seconds, microseconds = self._redis.time()

            now_ms = (
                int(seconds) * 1000
                + int(microseconds) // 1000
            )

            candidates = self._redis.zrangebyscore(
                USAGE_EXPIRY_INDEX_KEY,
                min="-inf",
                max=now_ms,
                start=0,
                num=batch_size,
            )

        except RedisError as exception:
            raise UsageAccountingUnavailable(
                "Unable to inspect expired AI reservations."
            ) from exception

        recovered = 0

        for idempotency_key in candidates:

            try:
                idempotency_key = self._check_uuid(
                    idempotency_key,
                    "Reservation idempotency key",
                )

                reservation_key = self._reservation_key(
                    idempotency_key
                )

                result = self._recover_expired_script(
                    keys=[
                        reservation_key,
                        USAGE_STREAM_KEY,
                        USAGE_EXPIRY_INDEX_KEY,
                    ],
                    args=[idempotency_key],
                )

            except RedisError as exception:
                raise UsageAccountingUnavailable(
                    "Unable to recover an expired AI reservation."
                ) from exception

            except ValueError as exception:
                raise UsageAccountingUnavailable(
                    "The AI reservation expiry index contains an invalid entry."
                ) from exception

            status = result[0]

            if status == "UNCERTAIN":
                recovered += 1

            elif status in {"CLEANED", "NOT_EXPIRED"}:
                continue

            else:
                raise UsageAccountingUnavailable(
                    f"AI reservation recovery failed: {status}."
                )

        return recovered

    def mark_uncertain(
            self,
            reservation: UsageReservation,
            provider_request_id: str | None = None,
    ) -> None:
        """
        Mark an outcome uncertain without refunding reserved tokens.

        Use this when a provider request may have been accepted
        but its actual usage cannot be confirmed.
        """

        if not isinstance(reservation, UsageReservation):
            raise ValueError("Usage reservation is required.")

        if provider_request_id is not None and (
            not isinstance(provider_request_id, str)
            or not provider_request_id.strip()
            or len(provider_request_id) > 255
        ):
            raise ValueError("Provider request ID is invalid.")

        reservation_key = self._reservation_key(
            reservation.idempotency_key
        )

        try:
            result = self._uncertain_script(
                keys=[
                    reservation_key,
                    USAGE_STREAM_KEY,
                ],
                args=[provider_request_id or ""],
            )

        except RedisError as exception:
            raise UsageAccountingUnavailable(
                "Unable to mark AI provider usage uncertain."
            ) from exception

        if result[0] not in {"UNCERTAIN", "ALREADY_UNCERTAIN"}:
            raise UsageReservationStateError(
                f"Unable to mark reservation uncertain: {result[0]}."
            )

    def _execute_lifecycle_script(
            self,
            script,
            reservation: UsageReservation,
            args: list[str],
    ) -> str:

        if not isinstance(reservation, UsageReservation):
            raise ValueError("Usage reservation is required.")

        global_key = self._bucket_key(
            reservation.provider,
            reservation.usage_family,
            "GLOBAL",
        )

        user_key = self._bucket_key(
            reservation.provider,
            reservation.usage_family,
            "USER",
            reservation.owner_id,
        )

        reservation_key = self._reservation_key(
            reservation.idempotency_key
        )

        try:
            result = script(
                keys=[
                    global_key,
                    user_key,
                    reservation_key,
                    USAGE_STREAM_KEY,
                ],
                args=args,
            )

        except RedisError as exception:
            raise UsageAccountingUnavailable(
                "Unable to reconcile AI provider usage."
            ) from exception

        return result[0]

    def close(self) -> None:
        """Close the Redis connection when this service owns it."""

        if self._owns_client:
            self._redis.close()