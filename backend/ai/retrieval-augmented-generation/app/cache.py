import hashlib
import json
import logging

from collections.abc import Sequence
from typing import Any

import redis
from redis.exceptions import RedisError


logger = logging.getLogger(__name__)


class ResponseCache:
    """
    Redis-backed response cache for StoreApp RAG.

    Cache entries are scoped by:
        - StoreApp owner.
        - Normalized query.
        - Published indexing versions.
        - Selected document IDs.
        - Retrieval configuration.

    Redis failures do not prevent RAG operations.
    The cache is an optimization, not a source of truth.
    """

    KEY_PREFIX = "storeapp:rag:response-cache:v2"

    def __init__(
            self,
            redis_url: str,
            ttl_seconds: int = 300,
            socket_connect_timeout: float = 1.0,
            socket_timeout: float = 1.0,
            client: redis.Redis | None = None,
    ):
        if ttl_seconds <= 0:
            raise ValueError("Cache TTL must be positive.")

        self.ttl_seconds = ttl_seconds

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

        self._hits = 0
        self._misses = 0

    @staticmethod
    def _normalize(query: str) -> str:
        if not isinstance(query, str):
            raise ValueError("Query must be a string.")

        normalized = " ".join(query.casefold().strip().split())

        if not normalized:
            raise ValueError("Query cannot be empty.")

        return normalized

    @staticmethod
    def _normalize_ids(values: Sequence[str] | None) -> list[str]:
        if not values:
            return []

        return sorted({str(value) for value in values})


    @staticmethod
    def _normalize_published_versions(
        values: Sequence[dict[str, Any]],
    ) -> list[dict[str, Any]]:
        """
        Normalize exact published version/attempt pairs.

        Identical duplicates are collapsed. Conflicting attempts
        for the same version are rejected.
        """
        if not isinstance(values, Sequence) or isinstance(
            values, (str, bytes, bytearray)
        ):
            raise ValueError("Published versions must be a sequence.")

        normalized: dict[str, int] = {}

        for value in values:
            if not isinstance(value, dict):
                raise ValueError(
                    "Each published version must be a dictionary."
                )

            version_id = value.get("index_version_id")
            attempt_number = value.get("attempt_number")

            if not isinstance(version_id, str) or not version_id.strip():
                raise ValueError("Index version ID is required.")

            if (
                isinstance(attempt_number, bool)
                or not isinstance(attempt_number, int)
                or attempt_number <= 0
            ):
                raise ValueError(
                    "Published attempt number must be a positive integer."
                )

            version_id = version_id.strip()
            existing_attempt = normalized.get(version_id)

            if (
                existing_attempt is not None
                and existing_attempt != attempt_number
            ):
                raise ValueError(
                    "Conflicting attempts supplied for one index version."
                )

            normalized[version_id] = attempt_number

        return [
            {
                "index_version_id": version_id,
                "attempt_number": normalized[version_id],
            }
            for version_id in sorted(normalized)
        ]

    def _make_key(
            self,
            query: str,
            *,
            owner_id: str,
            published_versions: Sequence[dict[str, Any]],
            top_doc_ids: Sequence[str] | None = None,
            top_k: int = 5,
            source_type: str | None = None,
            image_score_threshold: float | None = None,
    ) -> str:

        if not owner_id:
            raise ValueError("Owner ID is required.")

        if top_k <= 0:
            raise ValueError("top_k must be positive.")

        identity = {
            "owner_id": str(owner_id),
            "query": self._normalize(query),
            "published_versions": self._normalize_published_versions(
                published_versions
            ),
            "top_doc_ids": self._normalize_ids(
                top_doc_ids
            ),
            "top_k": top_k,
            "source_type": source_type,
            "image_score_threshold": image_score_threshold,
        }

        serialized_identity = json.dumps(
            identity,
            sort_keys=True,
            separators=(",", ":"),
        )

        digest = hashlib.sha256(
            serialized_identity.encode("utf-8")
        ).hexdigest()

        return f"{self.KEY_PREFIX}:{digest}"

    def get_with_meta(
            self,
            query: str,
            *,
            owner_id: str,
            published_versions: Sequence[dict[str, Any]],
            top_doc_ids: Sequence[str] | None = None,
            top_k: int = 5,
            source_type: str | None = None,
            image_score_threshold: float | None = None,
    ) -> dict[str, Any] | None:

        key = self._make_key(
            query,
            owner_id=owner_id,
            published_versions=published_versions,
            top_doc_ids=top_doc_ids,
            top_k=top_k,
            source_type=source_type,
            image_score_threshold=image_score_threshold,
        )

        try:
            raw_entry = self._redis.get(key)

        except RedisError:
            self._misses += 1

            logger.warning(
                "Redis cache read failed. Treating it as a cache miss.",
                exc_info=True,
            )

            return None

        if raw_entry is None:
            self._misses += 1
            return None

        try:
            if isinstance(raw_entry, bytes):
                raw_entry = raw_entry.decode("utf-8")

            decoded = json.loads(raw_entry)

            if (
                    not isinstance(decoded, dict)
                    or not isinstance(decoded.get("response"), str)
            ):
                raise ValueError("Invalid cache entry.")

        except (ValueError, TypeError, UnicodeDecodeError):
            self._misses += 1

            logger.warning(
                "Invalid Redis cache entry. Removing it."
            )

            try:
                self._redis.delete(key)
            except RedisError:
                logger.warning(
                    "Unable to remove invalid cache entry.",
                    exc_info=True,
                )

            return None

        self._hits += 1
        return decoded

    def set(
            self,
            query: str,
            response: str,
            *,
            owner_id: str,
            published_versions: Sequence[dict[str, Any]],
            top_doc_ids: Sequence[str] | None = None,
            sources: Sequence[Any] | None = None,
            top_k: int = 5,
            source_type: str | None = None,
            image_score_threshold: float | None = None,
    ) -> bool:

        key = self._make_key(
            query,
            owner_id=owner_id,
            published_versions=published_versions,
            top_doc_ids=top_doc_ids,
            top_k=top_k,
            source_type=source_type,
            image_score_threshold=image_score_threshold,
        )

        # The Redis key already contains the complete retrieval identity.
        # Avoid duplicating large published-version lists in the value.
        entry = {
            "response": response,
        }

        try:
            serialized_entry = json.dumps(
                entry,
                ensure_ascii=False,
                separators=(",", ":"),
            )

            result = self._redis.set(
                key,
                serialized_entry,
                ex=self.ttl_seconds,
            )

            return bool(result)

        except (RedisError, TypeError, ValueError):
            logger.warning(
                "Redis cache write failed. Continuing without caching.",
                exc_info=True,
            )

            return False

    def ping(self) -> bool:
        """Check Redis connectivity without making it mandatory."""

        try:
            return bool(self._redis.ping())

        except RedisError:
            return False

    def get_stats(self) -> dict[str, int]:
        """Return cache hit and miss counts for this process."""

        return {
            "hits": self._hits,
            "misses": self._misses,
        }

    def close(self) -> None:
        """Close the Redis connection when this instance owns it."""

        if self._owns_client:
            self._redis.close()
