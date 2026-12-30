import hashlib
import tempfile
import unittest

from pathlib import Path
from uuid import uuid4

from parsers.base import ExtractedSection

from services.ingestion_service import (
    IngestionService,
    DocumentChecksumMismatchError,
    IngestionServiceError,
)

from utils.chunking import DocumentChunk


# ================================================================
# FAKE PARSER
# ================================================================

class FakeParser:
    """
    Returns a small document section for testing.

    This replaces the actual PDF, DOCX, TXT or JSON parser.
    """

    def __init__(self):
        self.parse_calls = 0

    def parse(self, path):

        self.parse_calls += 1

        yield ExtractedSection(
            text="This is a test document.",
            metadata={
                "page": 1,
            },
        )


class FakeParserRegistry:
    """
    Provides the fake parser.

    The real registry selects a parser based on the file extension.
    """

    def __init__(self, parser):
        self.parser = parser

    def get_parser(self, filename):
        return self.parser


# ================================================================
# FAKE CHUNKER
# ================================================================

class FakeChunker:
    """
    Produces predefined chunks and records supplied sections.
    """

    def __init__(self, chunks):
        self.chunks = chunks
        self.received_sections = []

    def chunk_sections(self, sections):

        self.received_sections = list(sections)

        yield from self.chunks

# ================================================================
# FAKE EMBEDDING SERVICE
# ================================================================

class FakeEmbeddingService:
    """
    Generates predictable vectors without contacting OpenAI.
    """

    def __init__(self, batch_size=2):

        self.batch_size = batch_size

        self.batch_sizes = []

    def iter_embeddings(self, texts):

        batch = list(texts)

        self.batch_sizes.append(len(batch))

        for index, text in enumerate(batch):

            yield index, [
                0.1,
                0.2,
                0.3,
            ]


class FakeFailingEmbeddingService(FakeEmbeddingService):
    """
    Simulates an embedding-provider failure.
    """

    def iter_embeddings(self, texts):

        raise RuntimeError(
            "Simulated embedding failure."
        )

        yield


# ================================================================
# FAKE VECTOR STORE
# ================================================================

class FakeVectorStore:
    """
    Simulates Qdrant storage and records indexing arguments.
    """

    def __init__(self, fail_upsert=False):

        self.upsert_batch_size = 2
        self.fail_upsert = fail_upsert

        self.received_chunks = []
        self.received_index_version_id = None
        self.received_attempt_number = None
        self.received_source_type = None
        self.received_filename = None
        self.received_document_checksum = None

    def upsert_chunks(
            self,
            owner_id,
            object_id,
            index_version_id,
            document_checksum,
            filename,
            chunks_with_embeddings,
            source_type="document",
            attempt_number=1,
    ):

        if self.fail_upsert:
            raise RuntimeError(
                "Simulated Qdrant failure."
            )

        self.received_index_version_id = index_version_id
        self.received_attempt_number = attempt_number
        self.received_source_type = source_type
        self.received_filename = filename
        self.received_document_checksum = document_checksum

        self.received_chunks = list(
            chunks_with_embeddings
        )

        return len(self.received_chunks)

# ================================================================
# INGESTION SERVICE TESTS
# ================================================================

class IngestionServiceTests(unittest.TestCase):

    def setUp(self):

        # Create a temporary file for every test.
        self.temp_directory = tempfile.TemporaryDirectory()

        self.document_path = (
                Path(self.temp_directory.name) / "document.txt"
        )

        self.document_bytes = (
            b"StoreApp ingestion test document."
        )

        self.document_path.write_bytes(
            self.document_bytes
        )

        # Calculate the expected SHA-256 checksum.
        self.checksum = hashlib.sha256(
            self.document_bytes
        ).hexdigest()

        # Every test receives a unique indexing version UUID.
        self.index_version_id = str(uuid4())

        # Fake document parser.
        self.parser = FakeParser()

        self.parser_registry = FakeParserRegistry(
            self.parser
        )

        # Five predefined document chunks.
        self.chunks = [
            DocumentChunk(
                chunk_index=index,
                text=f"Test chunk {index}",
                token_count=3,
                source_locations=[
                    {
                        "page": index + 1,
                    }
                ],
            )
            for index in range(5)
        ]

        self.chunker = FakeChunker(
            self.chunks
        )

        # Embedding batch size is intentionally two.
        self.embedding_service = FakeEmbeddingService(
            batch_size=2
        )

        self.vector_store = FakeVectorStore()

        # Construct the actual ingestion service with fake dependencies.
        self.service = IngestionService(
            parser_registry=self.parser_registry,
            chunker=self.chunker,
            embedding_service=self.embedding_service,
            vector_store=self.vector_store,
        )

    def tearDown(self):

        self.temp_directory.cleanup()

    # ============================================================
    # COMMON TEST HELPER
    # ============================================================

    def _ingest(self, attempt_number=1):

        return self.service.ingest_document(
            owner_id="owner-123",
            object_id="object-456",
            index_version_id=self.index_version_id,
            filename="document.txt",
            file_path=self.document_path,
            expected_checksum=self.checksum,
            attempt_number=attempt_number,
        )

    # ============================================================
    # SUCCESSFUL DOCUMENT INDEXING
    # ============================================================

    def test_successfully_indexes_document(self):

        result = self._ingest()

        self.assertEqual(
            result.owner_id,
            "owner-123",
        )

        self.assertEqual(
            result.object_id,
            "object-456",
        )

        self.assertEqual(
            result.index_version_id,
            self.index_version_id,
        )

        self.assertEqual(
            result.filename,
            "document.txt",
        )

        self.assertEqual(
            result.document_checksum,
            self.checksum,
        )

        self.assertEqual(
            result.chunks_indexed,
            5,
        )

        self.assertEqual(
            result.bytes_indexed,
            len(self.document_bytes),
        )

        self.assertEqual(
            result.source_type,
            "document",
        )

        # All five chunks should reach the vector store.
        self.assertEqual(
            len(self.vector_store.received_chunks),
            5,
        )

        # The manifest UUID must be passed to Qdrant.
        self.assertEqual(
            self.vector_store.received_index_version_id,
            self.index_version_id,
        )

    # ============================================================
    def test_attempt_number_reaches_vector_store(self):

        result = self._ingest(attempt_number=2)

        self.assertEqual(result.attempt_number, 2)

        self.assertEqual(
            self.vector_store.received_attempt_number,
            2,
        )

    def test_invalid_attempt_number_is_rejected(self):

        with self.assertRaises(ValueError):
            self._ingest(attempt_number=0)

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    # ============================================================
    # BOUNDED EMBEDDING BATCHES
    # ============================================================

    def test_embeddings_are_generated_in_bounded_batches(self):

        self._ingest()

        # Five chunks with a batch size of two.
        #
        # Expected batches:
        # 2 + 2 + 1 = 5
        self.assertEqual(
            self.embedding_service.batch_sizes,
            [2, 2, 1],
        )

        # No embedding batch exceeds the configured limit.
        self.assertTrue(
            all(
                batch_size <= 2
                for batch_size in self.embedding_service.batch_sizes
            )
        )

    # ============================================================
    # CHECKSUM VALIDATION
    # ============================================================

    def test_checksum_mismatch_prevents_indexing(self):

        with self.assertRaises(
                DocumentChecksumMismatchError
        ):

            self.service.ingest_document(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="document.txt",
                file_path=self.document_path,
                expected_checksum="0" * 64,
            )

        # Parsing must never begin when the checksum is incorrect.
        self.assertEqual(
            self.parser.parse_calls,
            0,
        )

        # Nothing should be passed to Qdrant.
        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    # ============================================================
    # INVALID CHECKSUM
    # ============================================================

    def test_invalid_checksum_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_document(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="document.txt",
                file_path=self.document_path,
                expected_checksum="invalid",
            )

        self.assertEqual(
            self.parser.parse_calls,
            0,
        )

    # ============================================================
    # EMPTY DOCUMENT
    # ============================================================

    def test_empty_document_is_not_reported_as_successful(self):

        self.service.chunker = FakeChunker([])

        with self.assertRaises(
                IngestionServiceError
        ):

            self._ingest()

        # The document produces no searchable chunks.
        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    # ============================================================
    # EMBEDDING FAILURE
    # ============================================================

    def test_embedding_failure_propagates(self):

        self.service.embedding_service = (
            FakeFailingEmbeddingService(
                batch_size=2
            )
        )

        with self.assertRaises(RuntimeError):

            self._ingest()

        # Qdrant did not receive successfully generated chunks.
        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    # ============================================================
    # QDRANT FAILURE
    # ============================================================

    def test_qdrant_failure_propagates(self):

        self.vector_store.fail_upsert = True

        with self.assertRaises(RuntimeError):

            self._ingest()

        # TGet-ChildItem -LiteralPath E:\storeapp\ai -Directory |
        #     Select-Object Name, FullNamehe simulated Qdrant failure prevents successful indexing.
        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )



    # ============================================================
    # IMAGE DESCRIPTION INDEXING
    # ============================================================

    def test_successfully_indexes_image_description(self):

        description = (
            "A domestic cat sitting comfortably on a sofa."
        )

        result = self.service.ingest_image_description(
            owner_id="owner-123",
            object_id="object-456",
            index_version_id=self.index_version_id,
            filename="cat.png",
            description=description,
            expected_checksum=self.checksum,
            attempt_number=2,
        )

        self.assertEqual(result.owner_id, "owner-123")
        self.assertEqual(result.object_id, "object-456")
        self.assertEqual(
            result.index_version_id,
            self.index_version_id,
        )
        self.assertEqual(result.filename, "cat.png")
        self.assertEqual(
            result.document_checksum,
            self.checksum,
        )
        self.assertEqual(result.attempt_number, 2)
        self.assertEqual(result.chunks_indexed, 5)
        self.assertEqual(
            result.bytes_indexed,
            len(description.encode("utf-8")),
        )
        self.assertEqual(result.source_type, "image")

        # The description must be passed to the chunker.
        self.assertEqual(
            len(self.chunker.received_sections),
            1,
        )
        self.assertEqual(
            self.chunker.received_sections[0].text,
            description,
        )

        # Qdrant must receive an image indexing identity.
        self.assertEqual(
            self.vector_store.received_source_type,
            "image",
        )
        self.assertEqual(
            self.vector_store.received_filename,
            "cat.png",
        )
        self.assertEqual(
            self.vector_store.received_document_checksum,
            self.checksum,
        )
        self.assertEqual(
            self.vector_store.received_attempt_number,
            2,
        )

        self.assertEqual(
            len(self.vector_store.received_chunks),
            5,
        )

    def test_empty_image_description_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="   ",
                expected_checksum=self.checksum,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_invalid_image_checksum_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum="invalid",
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_invalid_image_attempt_number_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
                attempt_number=0,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_invalid_image_filename_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="../cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_image_description_embedding_failure_propagates(self):

        self.service.embedding_service = (
            FakeFailingEmbeddingService(
                batch_size=2
            )
        )

        with self.assertRaises(RuntimeError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_image_description_qdrant_failure_propagates(self):

        self.vector_store.fail_upsert = True

        with self.assertRaises(RuntimeError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
            )


    # ============================================================
    # IMAGE DESCRIPTION INDEXING
    # ============================================================

    def test_successfully_indexes_image_description(self):

        description = (
            "A domestic cat sitting comfortably on a sofa."
        )

        result = self.service.ingest_image_description(
            owner_id="owner-123",
            object_id="object-456",
            index_version_id=self.index_version_id,
            filename="cat.png",
            description=description,
            expected_checksum=self.checksum,
            attempt_number=2,
        )

        self.assertEqual(result.owner_id, "owner-123")
        self.assertEqual(result.object_id, "object-456")
        self.assertEqual(
            result.index_version_id,
            self.index_version_id,
        )
        self.assertEqual(result.filename, "cat.png")
        self.assertEqual(
            result.document_checksum,
            self.checksum,
        )
        self.assertEqual(result.attempt_number, 2)
        self.assertEqual(result.chunks_indexed, 5)
        self.assertEqual(
            result.bytes_indexed,
            len(description.encode("utf-8")),
        )
        self.assertEqual(result.source_type, "image")

        # The description must be passed to the chunker.
        self.assertEqual(
            len(self.chunker.received_sections),
            1,
        )
        self.assertEqual(
            self.chunker.received_sections[0].text,
            description,
        )

        # Qdrant must receive an image indexing identity.
        self.assertEqual(
            self.vector_store.received_source_type,
            "image",
        )
        self.assertEqual(
            self.vector_store.received_filename,
            "cat.png",
        )
        self.assertEqual(
            self.vector_store.received_document_checksum,
            self.checksum,
        )
        self.assertEqual(
            self.vector_store.received_attempt_number,
            2,
        )

        self.assertEqual(
            len(self.vector_store.received_chunks),
            5,
        )

    def test_empty_image_description_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="   ",
                expected_checksum=self.checksum,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_invalid_image_checksum_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum="invalid",
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_invalid_image_attempt_number_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
                attempt_number=0,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_invalid_image_filename_is_rejected(self):

        with self.assertRaises(ValueError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="../cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_image_description_embedding_failure_propagates(self):

        self.service.embedding_service = (
            FakeFailingEmbeddingService(
                batch_size=2
            )
        )

        with self.assertRaises(RuntimeError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
            )

        self.assertEqual(
            self.vector_store.received_chunks,
            [],
        )

    def test_image_description_qdrant_failure_propagates(self):

        self.vector_store.fail_upsert = True

        with self.assertRaises(RuntimeError):

            self.service.ingest_image_description(
                owner_id="owner-123",
                object_id="object-456",
                index_version_id=self.index_version_id,
                filename="cat.png",
                description="A cat sitting on a sofa.",
                expected_checksum=self.checksum,
            )

if __name__ == "__main__":
    unittest.main()