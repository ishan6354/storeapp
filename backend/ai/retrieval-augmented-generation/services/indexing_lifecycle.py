import logging
import threading

from contextlib import contextmanager
from typing import Iterator
from uuid import UUID

import redis
from redis.exceptions import RedisError


logger = logging.getLogger(__name__)


class IndexingLifecycleUnavailable(RuntimeError):
    """Raised when lifecycle coordination cannot safely access Redis."""


class IndexingVersionTerminal(RuntimeError):
    """Raised when an indexing version has entered terminal cleanup."""


class IndexingAttemptStale(RuntimeError):
    """Raised when an older indexing attempt arrives after a newer one."""


class IndexingLifecycleCoordinator:
    """
    Coordinates indexing and terminal cleanup for one RAG process.

    The deployment currently uses one Uvicorn worker.

    A process-local lock serializes indexing and cleanup for each
    version. A permanent Redis tombstone prevents indexing after
    terminal cleanup, including across application restarts.

    This coordinator is not a distributed lock and must not be used
    with multiple RAG worker processes or replicas.
    """

    KEY_PREFIX = "storeapp:rag:indexing:terminal:v1"

    def __init__(
            self,
            redis_url: str | None = None,
            client: redis.Redis | None = None,
            socket_connect_timeout: float = 2.0,
            socket_timeout: float = 2.0,
    ):
        self._owns_client = client is None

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

        self._registry_guard = threading.Lock()

        # Each entry contains:
        #   lock: the per-version reentrant lock
        #   references: active and waiting callers
        self._version_locks = {}

    @staticmethod
    def _normalize_version_id(index_version_id: str | UUID) -> str:

        try:
            return str(UUID(str(index_version_id)))

        except (ValueError, TypeError, AttributeError) as exception:

            raise ValueError(
                "A valid indexing version UUID is required."
            ) from exception

    @classmethod
    def _terminal_key(cls, version_id: str) -> str:

        return f"{cls.KEY_PREFIX}:{version_id}"

    @staticmethod
    def _attempt_key(version_id: str) -> str:

        return f"storeapp:rag:indexing:attempt:v1:{version_id}"

    @contextmanager
    def _version_lock(self, version_id: str) -> Iterator[None]:
        """
        Acquire a shared process-local lock for one version.

        Reference counting prevents a lock from being removed while
        another thread is waiting to acquire it.
        """

        with self._registry_guard:

            entry = self._version_locks.get(version_id)

            if entry is None:

                entry = {
                    "lock": threading.RLock(),
                    "references": 0,
                }

                self._version_locks[version_id] = entry

            entry["references"] += 1

        entry["lock"].acquire()

        try:
            yield

        finally:

            entry["lock"].release()

            with self._registry_guard:

                entry["references"] -= 1

                if (
                    entry["references"] == 0
                    and self._version_locks.get(version_id) is entry
                ):
                    del self._version_locks[version_id]

    def _is_terminal(self, version_id: str) -> bool:
        """Read the permanent terminal marker from Redis."""

        try:

            return bool(
                self._redis.exists(
                    self._terminal_key(version_id)
                )
            )

        except RedisError as exception:

            raise IndexingLifecycleUnavailable(
                "Unable to verify the indexing version lifecycle."
            ) from exception

    def _register_attempt(
            self,
            version_id: str,
            attempt_number: int,
    ) -> None:
        """
        Persist the highest accepted attempt number.

        The process-local version lock serializes GET and SET because
        the current deployment uses one Uvicorn worker.

        Equal attempt numbers remain valid for idempotent retries.
        Lower attempt numbers are permanently rejected.
        """

        if (
                isinstance(attempt_number, bool)
                or not isinstance(attempt_number, int)
                or attempt_number < 1
        ):
            raise ValueError(
                "Attempt number must be a positive integer."
            )

        key = self._attempt_key(version_id)

        try:

            stored_value = self._redis.get(key)

            highest_attempt = (
                int(stored_value)
                if stored_value is not None
                else 0
            )

            if highest_attempt < 0:
                raise ValueError(
                    "Stored indexing attempt marker is invalid."
                )

            if attempt_number < highest_attempt:

                raise IndexingAttemptStale(
                    f"Attempt {attempt_number} is stale. "
                    f"The highest accepted attempt is {highest_attempt}."
                )

            if attempt_number > highest_attempt:

                self._redis.set(
                    key,
                    str(attempt_number),
                )

        except IndexingAttemptStale:
            raise

        except (RedisError, TypeError, ValueError) as exception:

            raise IndexingLifecycleUnavailable(
                "Unable to verify the indexing attempt."
            ) from exception

    @contextmanager
    def indexing(
            self,
            index_version_id: str | UUID,
            attempt_number: int,
    ) -> Iterator[None]:
        """
        Register an indexing attempt for its complete duration.

        The version lock remains held throughout document ingestion
        and every Qdrant upload batch.
        """

        version_id = self._normalize_version_id(
            index_version_id
        )

        with self._version_lock(version_id):

            if self._is_terminal(version_id):

                raise IndexingVersionTerminal(
                    "This indexing version is permanently terminal."
                )

            self._register_attempt(
                version_id,
                attempt_number,
            )

            yield

    @contextmanager
    def terminal_cleanup(
            self,
            index_version_id: str | UUID,
    ) -> Iterator[None]:
        """
        Permanently block future indexing before terminal cleanup.

        The marker has no expiration.

        If Qdrant deletion fails, the marker remains. A subsequent
        cleanup request can retry deletion without reopening indexing.
        """

        version_id = self._normalize_version_id(
            index_version_id
        )

        with self._version_lock(version_id):

            try:

                self._redis.set(
                    self._terminal_key(version_id),
                    "1",
                    nx=True,
                )

            except RedisError as exception:

                raise IndexingLifecycleUnavailable(
                    "Unable to establish the terminal indexing fence."
                ) from exception

            yield

    def verify_durable_configuration(self) -> None:
        """
        Require Redis settings suitable for permanent tombstones.

        Redis must use AOF, synchronous fsync, and no-eviction policy.
        The Docker deployment must also persist Redis /data.
        """

        try:

            appendonly = self._redis.config_get(
                "appendonly"
            ).get("appendonly")

            appendfsync = self._redis.config_get(
                "appendfsync"
            ).get("appendfsync")

            maxmemory_policy = self._redis.config_get(
                "maxmemory-policy"
            ).get("maxmemory-policy")

        except RedisError as exception:

            raise IndexingLifecycleUnavailable(
                "Unable to verify Redis durability configuration."
            ) from exception

        actual = {
            "appendonly": appendonly,
            "appendfsync": appendfsync,
            "maxmemory-policy": maxmemory_policy,
        }

        expected = {
            "appendonly": "yes",
            "appendfsync": "always",
            "maxmemory-policy": "noeviction",
        }

        if actual != expected:

            raise RuntimeError(
                "Redis lifecycle durability configuration is unsafe. "
                f"Expected {expected}, received {actual}."
            )

    def ping(self) -> bool:
        """Verify that the mandatory coordination Redis is available."""

        try:
            return bool(self._redis.ping())

        except RedisError as exception:

            raise IndexingLifecycleUnavailable(
                "Lifecycle coordination Redis is unavailable."
            ) from exception

    def close(self) -> None:
        """Close the Redis connection when this instance owns it."""

        if self._owns_client:
            self._redis.close()
