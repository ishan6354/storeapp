import hashlib
import logging
import re

from dataclasses import dataclass
from itertools import islice
from pathlib import Path
from uuid import UUID
from typing import Iterable, Iterator

from parsers.base import ExtractedSection
from parsers.registry import DocumentParserRegistry
from services.embedding_service import EmbeddingService
from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)
from services.vector_store import VectorStore
from utils.chunking import DocumentChunk, DocumentChunker


logger = logging.getLogger(__name__)

# Read document files in bounded blocks.
CHECKSUM_BUFFER_SIZE = 64 * 1024

# Used only as a fallback when determining batch sizes.
DEFAULT_CHUNK_BATCH_SIZE = 64


class IngestionServiceError(RuntimeError):
    """Raised when a document cannot be indexed successfully."""


class DocumentChecksumMismatchError(IngestionServiceError):
    """Raised when the document differs from its expected checksum."""


@dataclass(frozen=True)
class IngestionResult:
    """Statistics returned after indexing one document version."""

    owner_id: str
    object_id: str
    index_version_id: str
    attempt_number: int
    filename: str
    document_checksum: str
    chunks_indexed: int
    bytes_indexed: int
    source_type: str


class IngestionService:
    """
    Coordinates the complete document-indexing pipeline.

    Responsibilities:

    1. Validate document identity and checksum.
    2. Select the correct document parser.
    3. Extract document sections incrementally.
    4. Convert sections into overlapping token chunks.
    5. Generate embeddings in bounded batches.
    6. Store embeddings and metadata in Qdrant.
    7. Remove obsolete versions only after successful indexing.

    The service never loads an entire document or all its embeddings
    into memory at once.
    """

    def __init__(
            self,
            parser_registry: DocumentParserRegistry,
            chunker: DocumentChunker,
            embedding_service: EmbeddingService,
            vector_store: VectorStore,
    ):

        self.parser_registry = parser_registry
        self.chunker = chunker
        self.embedding_service = embedding_service
        self.vector_store = vector_store

        # Align our intermediate batch size with both downstream
        # components. This prevents us from building unnecessarily
        # large lists of chunks and vectors.
        embedding_batch_size = getattr(
            embedding_service,
            "batch_size",
            DEFAULT_CHUNK_BATCH_SIZE,
        )

        vector_batch_size = getattr(
            vector_store,
            "upsert_batch_size",
            DEFAULT_CHUNK_BATCH_SIZE,
        )

        if (
                not isinstance(embedding_batch_size, int)
                or embedding_batch_size <= 0
        ):
            raise ValueError("Invalid embedding batch size.")

        if (
                not isinstance(vector_batch_size, int)
                or vector_batch_size <= 0
        ):
            raise ValueError("Invalid vector-storage batch size.")

        self.chunk_batch_size = min(
            embedding_batch_size,
            vector_batch_size,
        )

    def ingest_document(
            self,
            owner_id: str,
            object_id: str,
            index_version_id: str,
            filename: str,
            file_path: str | Path,
            expected_checksum: str,
            source_type: str = "document",
            attempt_number: int = 1,
            usage_context: UsageOperationContext | None = None,
            usage_sequence: UsageCallSequence | None = None,
    ) -> IngestionResult:
        """
        Index one document belonging to a StoreApp object.

        expected_checksum must come from StoreApp's object metadata.

        file_path refers to a temporary local copy of the object
        downloaded through StoreApp's ObjectService.

        Returns indexing statistics after successful completion.
        """

        # --------------------------------------------------------
        # 1. VALIDATE DOCUMENT IDENTITY
        # --------------------------------------------------------

        if not isinstance(owner_id, str) or not owner_id.strip():
            raise ValueError("Document owner ID is required.")

        if not isinstance(object_id, str) or not object_id.strip():
            raise ValueError("Document object ID is required.")
        if not isinstance(index_version_id, str):
            raise ValueError("Index version ID is required.")

        try:
            from uuid import UUID
            UUID(index_version_id)
        except (ValueError, TypeError, AttributeError) as exception:
            raise ValueError(
                "Index version ID must be a valid UUID."
            ) from exception

        if not isinstance(filename, str) or not filename.strip():
            raise ValueError("Document filename is required.")

        if (
                isinstance(attempt_number, bool)
                or not isinstance(attempt_number, int)
                or attempt_number < 1
        ):
            raise ValueError(
                "Attempt number must be a positive integer."
            )

        if not isinstance(source_type, str) or not source_type.strip():
            raise ValueError("Document source type is required.")

        if not isinstance(expected_checksum, str):
            raise ValueError("Document checksum is required.")

        expected_checksum = expected_checksum.strip().lower()

        if not re.fullmatch(r"[0-9a-f]{64}", expected_checksum):
            raise ValueError(
                "Expected document checksum must be a SHA-256 hash."
            )

        document_path = Path(file_path)

        if not document_path.is_file():
            raise FileNotFoundError(
                "The document file does not exist."
            )

        # --------------------------------------------------------
        # 2. SELECT THE CORRECT PARSER
        # --------------------------------------------------------

        # The original StoreApp filename determines the format.
        # The temporary file itself might have a generated name.
        parser = self.parser_registry.get_parser(filename)

        # --------------------------------------------------------
        # 3. VERIFY DOCUMENT CHECKSUM
        # --------------------------------------------------------

        actual_checksum, document_size = self._calculate_checksum(
            document_path
        )

        if actual_checksum != expected_checksum:

            raise DocumentChecksumMismatchError(
                "Downloaded document checksum does not match "
                "StoreApp object metadata."
            )

        logger.info(
            "Starting document indexing. Object ID: %s, "
            "Size: %s bytes, Source type: %s",
            object_id,
            document_size,
            source_type,
        )

        # --------------------------------------------------------
        # 4. EXTRACT DOCUMENT CONTENT
        # --------------------------------------------------------

        # The parser returns an iterator.
        # It does not load the complete document into memory.
        sections = parser.parse(document_path)

        # --------------------------------------------------------
        # 5. CREATE DOCUMENT CHUNKS
        # --------------------------------------------------------

        # The chunker consumes extracted sections incrementally.
        chunks = self.chunker.chunk_sections(sections)

        # --------------------------------------------------------
        # 6. GENERATE EMBEDDINGS AND STORE IN QDRANT
        # --------------------------------------------------------

        # _iter_chunks_with_embeddings() keeps intermediate memory
        # bounded while connecting chunks to their corresponding
        # embedding vectors.
        chunks_with_embeddings = self._iter_chunks_with_embeddings(
            chunks,
            usage_context=usage_context,
            usage_sequence=usage_sequence,
        )

        indexed_count = self.vector_store.upsert_chunks(
            owner_id=owner_id,
            object_id=object_id,
            index_version_id=index_version_id,
            document_checksum=expected_checksum,
            filename=filename,
            chunks_with_embeddings=chunks_with_embeddings,
            source_type=source_type,
            attempt_number=attempt_number,
        )

        # Empty documents should not replace previously indexed
        # content with an empty index.
        if indexed_count <= 0:

            raise IngestionServiceError(
                "Document extraction produced no searchable chunks."
            )

        logger.info(
            "Successfully stored %s document chunks. "
            "Object ID: %s",
            indexed_count,
            object_id,
        )

        # --------------------------------------------------------
        # 7. REMOVE OBSOLETE DOCUMENT VERSIONS
        # --------------------------------------------------------

        # This operation happens only after upsert_chunks()
        # has successfully consumed and stored every chunk.
        #
        # If parsing, embedding or Qdrant storage fails, execution
        # never reaches this point.
        logger.info(
            "Document indexing completed. Object ID: %s, "
            "Version ID: %s, Chunks: %s",
            object_id,
            index_version_id,
            indexed_count,
        )

        return IngestionResult(
            owner_id=owner_id,
            object_id=object_id,
            index_version_id=index_version_id,
            attempt_number=attempt_number,
            filename=filename,
            document_checksum=expected_checksum,
            chunks_indexed=indexed_count,
            bytes_indexed=document_size,
            source_type=source_type,
        )
    def ingest_image_description(
            self,
            owner_id: str,
            object_id: str,
            index_version_id: str,
            filename: str,
            description: str,
            expected_checksum: str,
            attempt_number: int = 1,
            usage_context: UsageOperationContext | None = None,
            usage_sequence: UsageCallSequence | None = None,
    ) -> IngestionResult:
        """
        Index an internally generated VLM image description.

        The original image is not uploaded or parsed again.
        Its StoreApp checksum remains the indexing identity.

        The description is chunked, embedded and stored in Qdrant
        using source_type="image".
        """

        # --------------------------------------------------------
        # 1. VALIDATE IMAGE IDENTITY
        # --------------------------------------------------------

        if not isinstance(owner_id, str) or not owner_id.strip():
            raise ValueError("Image owner ID is required.")

        if not isinstance(object_id, str) or not object_id.strip():
            raise ValueError("Image object ID is required.")

        if not isinstance(index_version_id, str):
            raise ValueError("Index version ID is required.")

        try:
            UUID(index_version_id)
        except (ValueError, TypeError, AttributeError) as exception:
            raise ValueError(
                "Index version ID must be a valid UUID."
            ) from exception

        if (
                isinstance(attempt_number, bool)
                or not isinstance(attempt_number, int)
                or attempt_number < 1
        ):
            raise ValueError(
                "Attempt number must be a positive integer."
            )

        # --------------------------------------------------------
        # 2. VALIDATE ORIGINAL IMAGE FILENAME
        # --------------------------------------------------------

        if (
                not isinstance(filename, str)
                or not filename.strip()
                or len(filename) > 255
                or filename in {".", ".."}
                or "/" in filename
                or "\\" in filename
                or "\x00" in filename
                or "\r" in filename
                or "\n" in filename
        ):
            raise ValueError("A valid original image filename is required.")

        # --------------------------------------------------------
        # 3. VALIDATE INTERNAL VLM DESCRIPTION
        # --------------------------------------------------------

        if not isinstance(description, str):
            raise ValueError("Image description must be text.")

        description = description.strip()

        if not description:
            raise ValueError("Image description cannot be empty.")

        if len(description) > 100_000:
            raise ValueError(
                "Image description exceeds the permitted size."
            )

        # --------------------------------------------------------
        # 4. VALIDATE ORIGINAL IMAGE CHECKSUM
        # --------------------------------------------------------

        if not isinstance(expected_checksum, str):
            raise ValueError("Image checksum is required.")

        expected_checksum = expected_checksum.strip().lower()

        if not re.fullmatch(r"[0-9a-f]{64}", expected_checksum):
            raise ValueError(
                "Expected image checksum must be a SHA-256 hash."
            )

        logger.info(
            "Starting image-description indexing. Object ID: %s, "
            "Version ID: %s, Attempt: %s",
            object_id,
            index_version_id,
            attempt_number,
        )

        # --------------------------------------------------------
        # 5. CONVERT DESCRIPTION INTO SEARCHABLE CHUNKS
        # --------------------------------------------------------

        section = ExtractedSection(
            text=description,
            metadata={
                "type": "image_description",
            },
        )

        chunks = self.chunker.chunk_sections([section])

        # --------------------------------------------------------
        # 6. GENERATE EMBEDDINGS AND STORE IN QDRANT
        # --------------------------------------------------------

        chunks_with_embeddings = self._iter_chunks_with_embeddings(
            chunks,
            usage_context=usage_context,
            usage_sequence=usage_sequence,
        )

        indexed_count = self.vector_store.upsert_chunks(
            owner_id=owner_id,
            object_id=object_id,
            index_version_id=index_version_id,
            document_checksum=expected_checksum,
            filename=filename,
            chunks_with_embeddings=chunks_with_embeddings,
            source_type="image",
            attempt_number=attempt_number,
        )

        if indexed_count <= 0:
            raise IngestionServiceError(
                "Image description produced no searchable chunks."
            )

        description_bytes = len(
            description.encode("utf-8")
        )

        logger.info(
            "Successfully indexed image description. "
            "Object ID: %s, Chunks: %s",
            object_id,
            indexed_count,
        )

        return IngestionResult(
            owner_id=owner_id,
            object_id=object_id,
            index_version_id=index_version_id,
            attempt_number=attempt_number,
            filename=filename,
            document_checksum=expected_checksum,
            chunks_indexed=indexed_count,
            bytes_indexed=description_bytes,
            source_type="image",
        )

    def _iter_chunks_with_embeddings(
            self,
            chunks: Iterable[DocumentChunk],
            usage_context: UsageOperationContext | None = None,
            usage_sequence: UsageCallSequence | None = None,
    ) -> Iterator[tuple[DocumentChunk, list[float]]]:
        """
        Pair document chunks with their corresponding embeddings.

        Only one bounded batch of chunks and vectors is retained
        at a time.

        This avoids calling embed_texts() with an entire document.
        """

        chunk_iterator = iter(chunks)

        while True:

            # Read only a bounded number of chunks.
            chunk_batch = list(
                islice(
                    chunk_iterator,
                    self.chunk_batch_size,
                )
            )

            if not chunk_batch:
                break

            # Send this bounded group to the embedding service.
            #
            # iter_embeddings() may internally divide it further
            # according to its token budget.
            embedding_inputs = (
                chunk.text
                for chunk in chunk_batch
            )

            if usage_context is None and usage_sequence is None:

                embedding_results = list(
                    self.embedding_service.iter_embeddings(
                        embedding_inputs
                    )
                )

            else:

                if not isinstance(usage_context, UsageOperationContext):
                    raise IngestionServiceError(
                        "AI usage operation context is required."
                    )

                if not isinstance(usage_sequence, UsageCallSequence):
                    raise IngestionServiceError(
                        "AI usage call sequence is required."
                    )

                embedding_results = list(
                    self.embedding_service.iter_embeddings(
                        embedding_inputs,
                        usage_context=usage_context,
                        usage_sequence=usage_sequence,
                    )
                )

            if len(embedding_results) != len(chunk_batch):

                raise IngestionServiceError(
                    "Embedding service returned an unexpected "
                    "number of vectors."
                )

            # Verify that embedding order matches chunk order.
            for expected_index, (chunk, embedding_result) in enumerate(
                    zip(chunk_batch, embedding_results)
            ):

                embedding_index, embedding_vector = embedding_result

                if embedding_index != expected_index:

                    raise IngestionServiceError(
                        "Embedding service returned vectors "
                        "in an unexpected order."
                    )

                yield chunk, embedding_vector

    @staticmethod
    def _calculate_checksum(
            file_path: Path,
    ) -> tuple[str, int]:
        """
        Calculate SHA-256 without loading the entire file.

        Reads the file in 64 KB blocks.

        Returns:
            (checksum, file_size_bytes)
        """

        digest = hashlib.sha256()
        total_bytes = 0

        try:

            with file_path.open("rb") as document_file:

                while True:

                    buffer = document_file.read(
                        CHECKSUM_BUFFER_SIZE
                    )

                    if not buffer:
                        break

                    digest.update(buffer)
                    total_bytes += len(buffer)

        except OSError as exception:

            raise IngestionServiceError(
                "Unable to calculate the document checksum."
            ) from exception

        return digest.hexdigest(), total_bytes