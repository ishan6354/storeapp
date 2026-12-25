import logging
import math

from typing import Any, Iterable
from uuid import NAMESPACE_URL, uuid5

from qdrant_client import QdrantClient, models

from config.config import get_settings
from utils.chunking import DocumentChunk


logger = logging.getLogger(__name__)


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

    # ============================================================
    # DETERMINISTIC IDENTIFIERS
    # ============================================================

    @staticmethod
    def _create_point_id(
            owner_id: str,
            object_id: str,
            document_checksum: str,
            source_type: str,
            chunk_index: int,
    ) -> str:
        """
        Generate a deterministic Qdrant point UUID.

        Indexing the same document version again produces the
        same point IDs, so Qdrant updates existing points rather
        than accumulating duplicate chunks.
        """

        identity = (
            f"storeapp-rag:"
            f"{owner_id}:"
            f"{object_id}:"
            f"{document_checksum}:"
            f"{source_type}:"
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
            document_checksum: str,
            filename: str,
            chunks_with_embeddings: Iterable[
                tuple[DocumentChunk, list[float]]
            ],
            source_type: str = "document",
    ) -> int:
        """
        Store embedded chunks in Qdrant.

        Input is an iterable rather than a list so that document
        indexing can remain incremental.

        Points are uploaded in bounded batches.

        Returns the number of chunks processed.
        """

        self._validate_identity(
            owner_id,
            object_id,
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
                    document_checksum,
                    source_type,
                    chunk.chunk_index,
                )

                payload = {
                    "owner_id": owner_id,
                    "object_id": object_id,
                    "document_checksum": document_checksum,
                    "source_type": source_type,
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

                # Upload bounded batches rather than accumulating
                # the entire document's vectors in memory.
                if len(pending_points) >= self.upsert_batch_size:

                    self._upload_batch(pending_points)

                    pending_points = []

            # Upload the remaining points.
            if pending_points:
                self._upload_batch(pending_points)

            logger.info(
                "Indexed %s chunks for StoreApp object %s.",
                processed_count,
                object_id,
            )

            return processed_count

        except VectorStoreError:
            raise

        # Invalid input should remain a ValueError.
        # It is not a Qdrant infrastructure failure.
        except ValueError:
            raise

        except Exception as exception:

            raise VectorStoreError(
                f"Unable to index document {object_id}."
            ) from exception

    def _upload_batch(
            self,
            points: list[models.PointStruct],
    ) -> None:
        """Upload one bounded batch and wait for confirmation."""

        self.client.upsert(
            collection_name=self.collection_name,
            points=points,
            wait=True,
        )

    # ============================================================
    # VECTOR SEARCH
    # ============================================================

    def search(
            self,
            query_vector: list[float],
            owner_id: str,
            limit: int = 5,
            object_ids: list[str] | None = None,
            source_type: str | None = None,
    ) -> list[dict[str, Any]]:
        """
        Retrieve relevant chunks belonging to one StoreApp user.

        By default, searches both indexed documents and image
        descriptions belonging to that user.

        object_ids optionally restrict the search to selected
        StoreApp objects.
        """

        self._validate_vector(query_vector)

        if not owner_id:
            raise ValueError("Owner ID is required for retrieval.")

        if not 1 <= limit <= 100:
            raise ValueError("Search limit must be between 1 and 100.")

        if object_ids is not None and not object_ids:
            return []

        conditions = [
            models.FieldCondition(
                key="owner_id",
                match=models.MatchValue(value=owner_id),
            )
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

        query_filter = models.Filter(
            must=conditions
        )

        try:

            response = self.client.query_points(
                collection_name=self.collection_name,
                query=query_vector,
                query_filter=query_filter,
                limit=limit,
                with_payload=True,
                with_vectors=False,
            )

            results = []

            for point in response.points:

                payload = point.payload or {}

                results.append({
                    "id": str(point.id),
                    "score": float(point.score),
                    "owner_id": payload.get("owner_id"),
                    "object_id": payload.get("object_id"),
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

            return results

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

    def delete_obsolete_versions(
            self,
            owner_id: str,
            object_id: str,
            current_checksum: str,
            source_type: str = "document",
    ) -> int:
        """
        Remove older indexed versions after a new version
        has been successfully uploaded to Qdrant.

        The current document version is preserved.

        This method must be called only after all new chunks
        have been successfully uploaded.
        """

        query_filter = models.Filter(
            must=[
                models.FieldCondition(
                    key="owner_id",
                    match=models.MatchValue(value=owner_id),
                ),
                models.FieldCondition(
                    key="object_id",
                    match=models.MatchValue(value=object_id),
                ),
                models.FieldCondition(
                    key="source_type",
                    match=models.MatchValue(value=source_type),
                ),
            ],
            must_not=[
                models.FieldCondition(
                    key="document_checksum",
                    match=models.MatchValue(value=current_checksum),
                )
            ],
        )

        try:

            obsolete_count = self.client.count(
                collection_name=self.collection_name,
                count_filter=query_filter,
                exact=True,
            ).count

            if obsolete_count == 0:
                return 0

            self.client.delete(
                collection_name=self.collection_name,
                points_selector=models.FilterSelector(
                    filter=query_filter
                ),
                wait=True,
            )

            return obsolete_count

        except Exception as exception:

            raise VectorStoreError(
                "Unable to remove outdated document versions."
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
            document_checksum: str,
            source_type: str,
    ) -> None:

        if not owner_id:
            raise ValueError("Owner ID is required.")

        if not object_id:
            raise ValueError("Object ID is required.")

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