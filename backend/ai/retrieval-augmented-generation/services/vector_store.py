import logging
import math

from typing import Any, Iterable
from uuid import UUID, NAMESPACE_URL, uuid5
from uuid import UUID

from qdrant_client import QdrantClient, models

from parsers.base import DocumentParseError

from config.config import get_settings
from utils.chunking import DocumentChunk


logger = logging.getLogger(__name__)


PUBLISHED_VERSION_QUERY_BATCH_SIZE = 500


class VectorStoreError(RuntimeError):
    """Raised when an operation against Qdrant fails."""


class VectorStore:
    """
    Persistent vector storage for StoreApp's RAG system.

    Responsibilities:

    1. Create and validate the Qdrant collection.
    2. Store document and image-description embeddings.
    3. Retrieve vectors using owner-scoped filters.
    4. Restrict searches to selected StoreApp objects.
    5. Delete indexed documents.
    6. Remove outdated document versions.
    7. Provide document indexing statistics.

    Documents and image descriptions share one collection.

    Every point belongs to:
        - One StoreApp owner.
        - One StoreApp object.
        - One document version.
        - One source type.
    """

    def __init__(
            self,
            url: str | None = None,
            collection_name: str | None = None,
            vector_size: int | None = None,
            timeout: float | None = None,
            upsert_batch_size: int | None = None,
            client: QdrantClient | None = None,
    ):

        settings = get_settings()

        self.collection_name = (
                collection_name or settings.qdrant_collection_name
        )

        self.vector_size = (
                vector_size or settings.embedding_dim
        )

        self.upsert_batch_size = (
                upsert_batch_size or settings.qdrant_upsert_batch_size
        )

        if self.vector_size <= 0:
            raise ValueError("Vector dimensions must be positive.")

        if self.upsert_batch_size <= 0:
            raise ValueError("Upsert batch size must be positive.")

        # Allow tests to inject an in-memory Qdrant client.
        self._owns_client = client is None

        if client is not None:
            self.client = client

        else:
            self.client = QdrantClient(
                url=url or settings.qdrant_url,
                api_key=settings.qdrant_api_key,
                timeout=timeout or settings.qdrant_timeout_seconds,
            )

        # Ensure the collection is ready before accepting operations.
        self.ensure_collection()

    # ============================================================
    # COLLECTION INITIALIZATION
    # ============================================================

    def ensure_collection(self) -> None:
        """
        Create the collection if necessary.

        Existing collections are checked for vector compatibility.

        Payload indexes are created for fields used in retrieval
        and document-management filters.
        """

        try:

            if not self.client.collection_exists(
                    self.collection_name
            ):

                logger.info(
                    "Creating Qdrant collection: %s",
                    self.collection_name,
                )

                self.client.create_collection(
                    collection_name=self.collection_name,
                    vectors_config=models.VectorParams(
                        size=self.vector_size,
                        distance=models.Distance.COSINE,
                    ),
                )

            else:

                collection = self.client.get_collection(
                    self.collection_name
                )

                existing_vectors = (
                    collection.config.params.vectors
                )

                if not isinstance(
                        existing_vectors,
                        models.VectorParams,
                ):
                    raise VectorStoreError(
                        "The existing Qdrant collection does not "
                        "use the expected unnamed vector configuration."
                    )

                if existing_vectors.size != self.vector_size:
                    raise VectorStoreError(
                        "Existing Qdrant vector dimensions do not "
                        "match the configured embedding dimensions."
                    )

            self._ensure_payload_indexes()

            logger.info(
                "Qdrant collection ready: %s",
                self.collection_name,
            )

        except VectorStoreError:
            raise

        except Exception as exception:

            raise VectorStoreError(
                "Unable to initialize the Qdrant collection."
            ) from exception

    def _ensure_payload_indexes(self) -> None:
        """
        Create indexes for the metadata used in filters.

        Owner and object indexes are especially important because
        nearly every StoreApp retrieval operation uses them.
        """

        collection = self.client.get_collection(
            self.collection_name
        )

        existing_indexes = (
                collection.payload_schema or {}
        )

        indexed_fields = (
            "owner_id",
            "object_id",
            "index_version_id",
            "source_type",
            "document_checksum",
        )

        for field_name in indexed_fields:

            if field_name in existing_indexes:
                continue

            self.client.create_payload_index(
                collection_name=self.collection_name,
                field_name=field_name,
                field_schema=models.PayloadSchemaType.KEYWORD,
                wait=True,
            )

        if "attempt_number" not in existing_indexes:

            self.client.create_payload_index(
                collection_name=self.collection_name,
                field_name="attempt_number",
                field_schema=models.PayloadSchemaType.INTEGER,
                wait=True,
            )

    # ============================================================
    # DETERMINISTIC IDENTIFIERS
    # ============================================================

    @staticmethod
    def _create_point_id(
            owner_id: str,
            object_id: str,
            index_version_id: str,
            document_checksum: str,
            source_type: str,
            attempt_number: int,
            chunk_index: int,
    ) -> str:
        """
        Generate a deterministic Qdrant point UUID.

        Every indexing version receives independent point IDs.

        Retrying the same indexing version produces the same
        point IDs, preventing duplicate points.
        """

        identity = (
            f"storeapp-rag:"
            f"{owner_id}:"
            f"{object_id}:"
            f"{index_version_id}:"
            f"{document_checksum}:"
            f"{source_type}:"
            f"{attempt_number}:"
            f"{chunk_index}"
        )

        return str(
            uuid5(
                NAMESPACE_URL,
                identity,
            )
        )

    # ============================================================
    # INSERT OR UPDATE DOCUMENT CHUNKS
    # ============================================================

    def upsert_chunks(
            self,
            owner_id: str,
            object_id: str,
            index_version_id: str,
            document_checksum: str,
            filename: str,
            chunks_with_embeddings: Iterable[
                tuple[DocumentChunk, list[float]]
            ],
            source_type: str = "document",
            attempt_number: int = 1,
    ) -> int:
        """
        Store embedded chunks belonging to one indexing version.

        Every Qdrant point records its PostgreSQL manifest UUID.

        Input remains incremental and uploads use bounded batches.
        """

        if (
                isinstance(attempt_number, bool)
                or not isinstance(attempt_number, int)
                or attempt_number < 1
        ):
            raise ValueError(
                "Attempt number must be a positive integer."
            )

        self._validate_identity(            owner_id,
            object_id,
            index_version_id,
            document_checksum,
            source_type,
        )

        processed_count = 0
        pending_points = []

        try:

            for chunk, embedding in chunks_with_embeddings:

                self._validate_vector(embedding)

                point_id = self._create_point_id(
                    owner_id,
                    object_id,
                    index_version_id,
                    document_checksum,
                    source_type,
                    attempt_number,
                    chunk.chunk_index,
                )

                payload = {
                    "owner_id": owner_id,
                    "object_id": object_id,
                    "index_version_id": index_version_id,
                    "document_checksum": document_checksum,
                    "source_type": source_type,
                    "attempt_number": attempt_number,
                    "filename": filename,
                    "chunk_index": chunk.chunk_index,
                    "token_count": chunk.token_count,
                    "text": chunk.text,
                    "source_locations": chunk.source_locations,
                }

                pending_points.append(
                    models.PointStruct(
                        id=point_id,
                        vector=embedding,
                        payload=payload,
                    )
                )

                processed_count += 1

                if len(pending_points) >= self.upsert_batch_size:

                    self._upload_batch(pending_points)

                    pending_points = []

            if pending_points:
                self._upload_batch(pending_points)

            logger.info(
                "Indexed %s chunks for object %s, version %s.",
                processed_count,
                object_id,
                index_version_id,
            )

            return processed_count

        except VectorStoreError:
            raise

        except ValueError:
            raise

        except DocumentParseError:
            raise
        except Exception as exception:

            raise VectorStoreError(
                f"Unable to index document {object_id}."
            ) from exception
    @staticmethod
    def _require_completed_update(
            result: models.UpdateResult | None,
            operation: str,
    ) -> None:
        """
        Accept a Qdrant write only after explicit completion.

        ACKNOWLEDGED and WAIT_TIMEOUT do not prove that the
        operation has finished applying.
        """

        status = getattr(result, "status", None)

        if status != models.UpdateStatus.COMPLETED:

            status_value = getattr(status, "value", str(status))
            operation_id = getattr(result, "operation_id", None)

            raise VectorStoreError(
                f"Qdrant {operation} was not confirmed complete "
                f"(status={status_value}, operation_id={operation_id})."
            )

    def _upload_batch(
            self,
            points: list[models.PointStruct],
    ) -> None:
        """Upload one bounded batch and verify completion."""

        result = self.client.upsert(
            collection_name=self.collection_name,
            points=points,
            wait=True,
        )

        self._require_completed_update(
            result,
            "upsert",
        )

    # ============================================================
    # VECTOR SEARCH
    # ============================================================

    def search(
            self,
            query_vector: list[float],
            owner_id: str,
            published_versions: list[dict[str, Any]],
            limit: int = 5,
            object_ids: list[str] | None = None,
            source_type: str | None = None,
            image_score_threshold: float | None = None,
    ) -> list[dict[str, Any]]:
        """
        Retrieve chunks belonging to explicitly published versions.

        Owner filtering is mandatory.

        Version filtering is also mandatory. The caller must obtain
        allowed version IDs from StoreApp PostgreSQL.
        """

        self._validate_vector(query_vector)

        if not owner_id:
            raise ValueError("Owner ID is required for retrieval.")

        if not isinstance(published_versions, list):
            raise ValueError("Published versions must be a list.")

        if not 1 <= limit <= 100:
            raise ValueError("Search limit must be between 1 and 100.")

        if image_score_threshold is not None:

            if (
                    isinstance(image_score_threshold, bool)
                    or not isinstance(image_score_threshold, (int, float))
                    or not math.isfinite(image_score_threshold)
                    or not 0.0 <= image_score_threshold <= 1.0
            ):
                raise ValueError(
                    "Image score threshold must be between 0 and 1."
                )

        # Never search without explicit published version/attempt pairs.
        if not published_versions:
            return []

        normalized_versions = []
        seen_versions = {}

        for published_version in published_versions:

            if not isinstance(published_version, dict):
                raise ValueError("Each published version must be an object.")

            version_id = published_version.get("index_version_id")
            attempt_number = published_version.get("attempt_number")

            if not isinstance(version_id, str):
                raise ValueError("Every index version ID must be a string.")

            try:
                UUID(version_id)
            except ValueError as exception:
                raise ValueError(
                    "Invalid index version UUID."
                ) from exception

            if (
                isinstance(attempt_number, bool)
                or not isinstance(attempt_number, int)
                or attempt_number < 1
            ):
                raise ValueError(
                    "Published attempt number must be a positive integer."
                )

            previous_attempt = seen_versions.get(version_id)

            if previous_attempt is not None:
                if previous_attempt != attempt_number:
                    raise ValueError(
                        "A published version cannot have conflicting attempts."
                    )
                continue

            seen_versions[version_id] = attempt_number

            normalized_versions.append({
                "index_version_id": version_id,
                "attempt_number": attempt_number,
            })

        if object_ids is not None and not object_ids:
            return []

        conditions = [
            models.FieldCondition(
                key="owner_id",
                match=models.MatchValue(value=owner_id),
            ),
        ]

        if object_ids is not None:

            conditions.append(
                models.FieldCondition(
                    key="object_id",
                    match=models.MatchAny(any=object_ids),
                )
            )

        if source_type is not None:

            conditions.append(
                models.FieldCondition(
                    key="source_type",
                    match=models.MatchValue(value=source_type),
                )
            )

        # Query published versions in bounded batches.
        # This prevents excessively large Qdrant filters.

        try:

            results = []

            for batch_start in range(
                    0,
                    len(normalized_versions),
                    PUBLISHED_VERSION_QUERY_BATCH_SIZE,
            ):

                batch_end = (
                    batch_start + PUBLISHED_VERSION_QUERY_BATCH_SIZE
                )

                version_batch = normalized_versions[
                    batch_start:batch_end
                ]

                # Each nested filter represents one exact version/attempt pair.
                published_pair_filters = [
                    models.Filter(
                        must=[
                            models.FieldCondition(
                                key="index_version_id",
                                match=models.MatchValue(
                                    value=published_version["index_version_id"]
                                ),
                            ),
                            models.FieldCondition(
                                key="attempt_number",
                                match=models.MatchValue(
                                    value=published_version["attempt_number"]
                                ),
                            ),
                        ]
                    )
                    for published_version in version_batch
                ]

                query_filter = models.Filter(
                    must=conditions,
                    should=published_pair_filters,
                )

                query_arguments = {
                    "collection_name": self.collection_name,
                    "query": query_vector,
                    "query_filter": query_filter,
                    "limit": limit,
                    "with_payload": True,
                    "with_vectors": False,
                }

            # Apply the minimum similarity only to image searches.
            # Document retrieval remains unchanged.
                if (
                    source_type == "image"
                    and image_score_threshold is not None
            ):
                    query_arguments["score_threshold"] = (
                    image_score_threshold
                )

                response = self.client.query_points(
                **query_arguments
            )

                for point in response.points:

                    payload = point.payload or {}

                    results.append({
                        "id": str(point.id),
                        "score": float(point.score),
                        "owner_id": payload.get("owner_id"),
                        "object_id": payload.get("object_id"),
                        "index_version_id": payload.get("index_version_id"),
                        "attempt_number": payload.get("attempt_number"),
                        "document_checksum": payload.get(
                            "document_checksum"
                        ),
                        "source_type": payload.get("source_type"),
                        "filename": payload.get("filename"),
                        "chunk_index": payload.get("chunk_index"),
                        "text": payload.get("text", ""),
                        "source_locations": payload.get(
                            "source_locations",
                            [],
                        ),
                    })

            # Qdrant uses COSINE distance: higher scores rank first.
            # Merge all batches before applying the final top-k limit.
            results.sort(
                key=lambda result: result["score"],
                reverse=True,
            )

            return results[:limit]

        except Exception as exception:

            raise VectorStoreError(
                "Qdrant retrieval failed."
            ) from exception
    # ============================================================
    # DOCUMENT STATISTICS
    # ============================================================

    def count_document_chunks(
            self,
            owner_id: str,
            object_id: str,
            source_type: str | None = None,
    ) -> int:
        """
        Count indexed chunks for one StoreApp object.

        Both owner and object filters are mandatory.
        """

        conditions = [
            models.FieldCondition(
                key="owner_id",
                match=models.MatchValue(value=owner_id),
            ),
            models.FieldCondition(
                key="object_id",
                match=models.MatchValue(value=object_id),
            ),
        ]

        if source_type is not None:

            conditions.append(
                models.FieldCondition(
                    key="source_type",
                    match=models.MatchValue(value=source_type),
                )
            )

        try:

            result = self.client.count(
                collection_name=self.collection_name,
                count_filter=models.Filter(
                    must=conditions
                ),
                exact=True,
            )

            return result.count

        except Exception as exception:

            raise VectorStoreError(
                "Unable to count indexed document chunks."
            ) from exception

    # ============================================================
    # DELETE DOCUMENT
    # ============================================================

    def delete_document(
            self,
            owner_id: str,
            object_id: str,
            source_type: str | None = None,
    ) -> int:
        """
        Delete all indexed points belonging to one user's object.

        This does not allow one owner to delete another owner's
        indexed data.
        """

        conditions = [
            models.FieldCondition(
                key="owner_id",
                match=models.MatchValue(value=owner_id),
            ),
            models.FieldCondition(
                key="object_id",
                match=models.MatchValue(value=object_id),
            ),
        ]

        if source_type is not None:

            conditions.append(
                models.FieldCondition(
                    key="source_type",
                    match=models.MatchValue(value=source_type),
                )
            )

        query_filter = models.Filter(
            must=conditions
        )

        try:

            deleted_count = self.client.count(
                collection_name=self.collection_name,
                count_filter=query_filter,
                exact=True,
            ).count

            if deleted_count == 0:
                return 0

            self.client.delete(
                collection_name=self.collection_name,
                points_selector=models.FilterSelector(
                    filter=query_filter
                ),
                wait=True,
            )

            return deleted_count

        except Exception as exception:

            raise VectorStoreError(
                "Unable to delete indexed document."
            ) from exception

    # ============================================================
    # REMOVE OUTDATED DOCUMENT VERSIONS
    # ============================================================

    def delete_index_version(
            self,
            owner_id: str,
            object_id: str,
            index_version_id: str,
            source_type: str | None = None,
    ) -> int:
        """
        Delete one specific indexing version.

        This must only be called after StoreApp has marked the
        corresponding manifest version SUPERSEDED or FAILED.

        It never deletes other versions belonging to the object.
        """

        if not owner_id or not object_id or not index_version_id:
            raise ValueError(
                "Owner, object and index version IDs are required."
            )

        try:
            UUID(index_version_id)
        except ValueError as exception:
            raise ValueError(
                "Invalid index version UUID."
            ) from exception

        conditions = [
            models.FieldCondition(
                key="owner_id",
                match=models.MatchValue(value=owner_id),
            ),
            models.FieldCondition(
                key="object_id",
                match=models.MatchValue(value=object_id),
            ),
            models.FieldCondition(
                key="index_version_id",
                match=models.MatchValue(value=index_version_id),
            ),
        ]

        if source_type is not None:

            conditions.append(
                models.FieldCondition(
                    key="source_type",
                    match=models.MatchValue(value=source_type),
                )
            )

        query_filter = models.Filter(
            must=conditions
        )

        try:

            deleted_count = self.client.count(
                collection_name=self.collection_name,
                count_filter=query_filter,
                exact=True,
            ).count

            # Always submit deletion, including when count is zero.
            # Previously accepted writes may not yet be visible to count.
            delete_result = self.client.delete(
                collection_name=self.collection_name,
                points_selector=models.FilterSelector(
                    filter=query_filter
                ),
                wait=True,
            )

            self._require_completed_update(
                delete_result,
                "deletion",
            )

            return deleted_count

        except VectorStoreError:
            raise

        except Exception as exception:

            raise VectorStoreError(
                "Unable to delete indexed document version."
            ) from exception

    # ============================================================
    # HEALTH AND VALIDATION
    # ============================================================

    def health_check(self) -> bool:
        """Verify that the configured collection is accessible."""

        try:

            self.client.get_collection(
                self.collection_name
            )

            return True

        except Exception:
            return False

    def _validate_identity(
            self,
            owner_id: str,
            object_id: str,
            index_version_id: str,
            document_checksum: str,
            source_type: str,
    ) -> None:

        if not owner_id:
            raise ValueError("Owner ID is required.")

        if not object_id:
            raise ValueError("Object ID is required.")

        if not index_version_id:
            raise ValueError("Index version ID is required.")

        try:
            UUID(index_version_id)
        except (ValueError, TypeError, AttributeError) as exception:
            raise ValueError("Invalid index version UUID.") from exception

        if not document_checksum:
            raise ValueError("Document checksum is required.")

        if source_type not in ("document", "image"):
            raise ValueError(
                "Source type must be document or image."
            )

    def _validate_vector(
            self,
            vector: list[float],
    ) -> None:

        if not isinstance(vector, list):
            raise ValueError("Embedding must be a list.")

        if len(vector) != self.vector_size:
            raise ValueError(
                f"Expected {self.vector_size} dimensions, "
                f"received {len(vector)}."
            )

        if not all(
                isinstance(value, (int, float))
                and math.isfinite(value)
                for value in vector
        ):
            raise ValueError(
                "Embedding contains invalid numerical values."
            )

    def close(self) -> None:
        """Close the client when this class owns it."""

        if self._owns_client:
            self.client.close()