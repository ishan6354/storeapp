import json
import logging

from collections.abc import Sequence
from typing import Any

from app.cache import ResponseCache
from services.embedding_service import EmbeddingService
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
    ):
        self.embedding_service = embedding_service
        self.vector_store = vector_store
        self.response_cache = response_cache

    @staticmethod
    def _normalize_ids(values: Sequence[str]) -> list[str]:
        return list(dict.fromkeys(str(value) for value in values))

    @staticmethod
    def _is_valid_cached_results(
        results: Any,
        owner_id: str,
        index_version_ids: list[str],
        object_ids: list[str] | None,
        source_type: str | None,
        top_k: int,
    ) -> bool:

        if not isinstance(results, list) or len(results) > top_k:
            return False

        allowed_versions = set(index_version_ids)
        allowed_objects = (
            set(object_ids) if object_ids is not None else None
        )

        for result in results:

            if not isinstance(result, dict):
                return False

            if result.get("owner_id") != owner_id:
                return False

            if result.get("index_version_id") not in allowed_versions:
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
        index_version_ids: Sequence[str],
        object_ids: Sequence[str] | None = None,
        top_k: int = 5,
        source_type: str | None = None,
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

        versions = self._normalize_ids(index_version_ids)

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

        # --------------------------------------------------------
        # 1. CHECK REDIS CACHE
        # --------------------------------------------------------

        cached_entry = self.response_cache.get_with_meta(
            normalized_query,
            owner_id=owner_id,
            index_version_ids=versions,
            top_doc_ids=objects,
            top_k=top_k,
            source_type=source_type,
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

        query_vector = self.embedding_service.embed_query(
            normalized_query
        )

        # --------------------------------------------------------
        # 3. SEARCH QDRANT
        # --------------------------------------------------------

        results = self.vector_store.search(
            query_vector=query_vector,
            owner_id=owner_id,
            index_version_ids=versions,
            limit=top_k,
            object_ids=objects,
            source_type=source_type,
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
                index_version_ids=versions,
                top_doc_ids=objects,
                top_k=top_k,
                source_type=source_type,
            )

        except (TypeError, ValueError):
            logger.warning(
                "Unable to serialize retrieval results for caching."
            )

        return results, False
