import json
import logging

from collections.abc import Sequence
from typing import Any

from app.cache import ResponseCache
from services.embedding_service import EmbeddingService
from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)
from services.vector_store import VectorStore


logger = logging.getLogger(__name__)


class RetrievalService:
    """
    Coordinates query embedding, Qdrant retrieval and Redis caching.

    Cache entries are scoped by:
        - Owner ID.
        - Query.
        - Published index versions.
        - Selected objects.
        - Retrieval limit.
        - Source type.

    Redis is optional. A cache failure must never prevent retrieval.
    """

    def __init__(
            self,
            embedding_service: EmbeddingService,
            vector_store: VectorStore,
            response_cache: ResponseCache,
            image_score_threshold: float | None = None,
    ):
        self.embedding_service = embedding_service
        self.vector_store = vector_store
        self.response_cache = response_cache
        self.image_score_threshold = image_score_threshold

    @staticmethod
    def _normalize_ids(values: Sequence[str]) -> list[str]:
        return list(dict.fromkeys(str(value) for value in values))

    @staticmethod
    def _normalize_published_versions(
        values: Sequence[dict[str, Any]],
    ) -> list[dict[str, Any]]:
        """
        Normalize exact published version/attempt pairs.

        A single version cannot be published for two different attempts.
        Identical duplicate pairs are safely collapsed.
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

    @staticmethod
    def _is_valid_cached_results(
        results: Any,
        owner_id: str,
        published_versions: list[dict[str, Any]],
        object_ids: list[str] | None,
        source_type: str | None,
        top_k: int,
    ) -> bool:

        if not isinstance(results, list) or len(results) > top_k:
            return False

        allowed_pairs = {
            (
                version["index_version_id"],
                version["attempt_number"],
            )
            for version in published_versions
        }
        allowed_objects = (
            set(object_ids) if object_ids is not None else None
        )

        for result in results:

            if not isinstance(result, dict):
                return False

            if result.get("owner_id") != owner_id:
                return False

            attempt_number = result.get("attempt_number")

            if (
                isinstance(attempt_number, bool)
                or not isinstance(attempt_number, int)
                or (
                    result.get("index_version_id"),
                    attempt_number,
                ) not in allowed_pairs
            ):
                return False

            if (
                allowed_objects is not None
                and result.get("object_id") not in allowed_objects
            ):
                return False

            if (
                source_type is not None
                and result.get("source_type") != source_type
            ):
                return False

        return True

    def retrieve(
        self,
        query: str,
        owner_id: str,
        published_versions: Sequence[dict[str, Any]],
        object_ids: Sequence[str] | None = None,
        top_k: int = 5,
        source_type: str | None = None,
        usage_context: UsageOperationContext | None = None,
        usage_sequence: UsageCallSequence | None = None,
    ) -> tuple[list[dict[str, Any]], bool]:
        """
        Retrieve relevant chunks.

        Returns:
            (results, cache_hit)

        Published version IDs must come from StoreApp PostgreSQL.
        This service never decides which versions are published.
        """

        if not isinstance(query, str) or not query.strip():
            raise ValueError("A non-empty query is required.")

        if not isinstance(owner_id, str) or not owner_id.strip():
            raise ValueError("Owner ID is required.")

        if not 1 <= top_k <= 100:
            raise ValueError("top_k must be between 1 and 100.")

        if source_type not in (None, "document", "image"):
            raise ValueError("Invalid source type.")

        versions = self._normalize_published_versions(
            published_versions
        )

        objects = (
            self._normalize_ids(object_ids)
            if object_ids is not None
            else None
        )

        # Never perform unrestricted retrieval.
        if not versions:
            return [], False

        # An explicitly empty object filter must return no results.
        if objects is not None and not objects:
            return [], False

        normalized_query = query.strip()

        # Apply minimum similarity only to image searches.
        # Document and mixed-source searches remain unaffected.
        image_score_threshold = (
            self.image_score_threshold
            if source_type == "image"
            else None
        )

        # --------------------------------------------------------
        # 1. CHECK REDIS CACHE
        # --------------------------------------------------------

        cached_entry = self.response_cache.get_with_meta(
            normalized_query,
            owner_id=owner_id,
            published_versions=versions,
            top_doc_ids=objects,
            top_k=top_k,
            source_type=source_type,
            image_score_threshold=image_score_threshold,
        )

        if cached_entry is not None:

            try:
                cached_results = json.loads(
                    cached_entry["response"]
                )

                if self._is_valid_cached_results(
                    cached_results,
                    owner_id,
                    versions,
                    objects,
                    source_type,
                    top_k,
                ):
                    logger.debug("RAG retrieval cache hit.")

                    return cached_results, True

            except (KeyError, TypeError, ValueError):
                logger.warning(
                    "Invalid cached retrieval result. "
                    "Performing a fresh retrieval."
                )

        # --------------------------------------------------------
        # 2. GENERATE QUERY EMBEDDING
        # --------------------------------------------------------

        if usage_context is None and usage_sequence is None:

            query_vector = self.embedding_service.embed_query(
                normalized_query
            )

        else:

            if not isinstance(usage_context, UsageOperationContext):
                raise ValueError(
                    "AI usage operation context is required."
                )

            if not isinstance(usage_sequence, UsageCallSequence):
                raise ValueError(
                    "AI usage call sequence is required."
                )

            query_vector = self.embedding_service.embed_query(
                normalized_query,
                usage_context=usage_context,
                usage_sequence=usage_sequence,
            )

        # --------------------------------------------------------
        # 3. SEARCH QDRANT
        # --------------------------------------------------------

        results = self.vector_store.search(
            query_vector=query_vector,
            owner_id=owner_id,
            published_versions=versions,
            limit=top_k,
            object_ids=objects,
            source_type=source_type,
            image_score_threshold=image_score_threshold,
        )

        # --------------------------------------------------------
        # 4. CACHE THE RETRIEVAL RESULT
        # --------------------------------------------------------

        try:
            serialized_results = json.dumps(
                results,
                ensure_ascii=False,
                separators=(",", ":"),
                allow_nan=False,
            )

            self.response_cache.set(
                normalized_query,
                serialized_results,
                owner_id=owner_id,
                published_versions=versions,
                top_doc_ids=objects,
                top_k=top_k,
                source_type=source_type,
                image_score_threshold=image_score_threshold,
            )

        except (TypeError, ValueError):
            logger.warning(
                "Unable to serialize retrieval results for caching."
            )

        return results, False
