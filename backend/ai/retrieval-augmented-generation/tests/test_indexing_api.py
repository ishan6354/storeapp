import tempfile
import unittest
import hashlib

import pymupdf

from contextlib import contextmanager, nullcontext

from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from uuid import uuid4

from fastapi.testclient import TestClient
from qdrant_client import QdrantClient

from app.auth import require_internal_service
from app.main import MAX_INDEXING_UPLOAD_BYTES, app
from config.config import get_settings

from parsers.base import DocumentParseError
from parsers.registry import DocumentParserRegistry

from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)

from services.ingestion_service import (
    DocumentChecksumMismatchError,
    IngestionService,
    IngestionServiceError,
)

from services.indexing_lifecycle import (
    IndexingAttemptStale,
    IndexingLifecycleUnavailable,
    IndexingVersionTerminal,
)
from services.vector_store import VectorStore, VectorStoreError
from utils.chunking import DocumentChunker


class IndexingApiTests(unittest.TestCase):

    def setUp(self):

        self.owner_id = uuid4()
        self.object_id = uuid4()
        self.ai_job_id = uuid4()
        self.version_id = uuid4()

        self.checksum = "a" * 64
        self.document_bytes = b"StoreApp indexing test document."

        self.ingestion_service = Mock()

        self.temporary_path = None

        self.ingestion_service.ingest_document.side_effect = (
            self.fake_successful_ingestion
        )

        self.previous_ingestion_service = getattr(
            app.state,
            "ingestion_service",
            None,
        )

        self.previous_indexing_lifecycle = getattr(
            app.state,
            "indexing_lifecycle",
            None,
        )

        self.previous_vector_store = getattr(
            app.state,
            "vector_store",
            None,
        )

        self.indexing_lifecycle = Mock()
        self.indexing_lifecycle.indexing.side_effect = (
            lambda version_id, attempt_number: nullcontext()
        )
        self.indexing_lifecycle.terminal_cleanup.side_effect = (
            lambda version_id: nullcontext()
        )

        self.vector_store = Mock()
        self.vector_store.delete_index_version.return_value = 0

        self.previous_overrides = (
            app.dependency_overrides.copy()
        )

        app.state.ingestion_service = self.ingestion_service
        app.state.indexing_lifecycle = self.indexing_lifecycle
        app.state.vector_store = self.vector_store

        app.dependency_overrides[get_settings] = (
            lambda: SimpleNamespace(
                storeapp_rag_shared_token="test-token"
            )
        )

        self.client = TestClient(app)

    def tearDown(self):

        self.client.close()

        app.dependency_overrides.clear()
        app.dependency_overrides.update(
            self.previous_overrides
        )

        if self.previous_ingestion_service is None:
            if hasattr(app.state, "ingestion_service"):
                delattr(app.state, "ingestion_service")
        else:
            app.state.ingestion_service = (
                self.previous_ingestion_service
            )

        if self.previous_indexing_lifecycle is None:
            if hasattr(app.state, "indexing_lifecycle"):
                delattr(app.state, "indexing_lifecycle")
        else:
            app.state.indexing_lifecycle = (
                self.previous_indexing_lifecycle
            )

        if self.previous_vector_store is None:
            if hasattr(app.state, "vector_store"):
                delattr(app.state, "vector_store")
        else:
            app.state.vector_store = self.previous_vector_store

    def request_headers(self):

        return {
            "Authorization": "Bearer test-token",
        }

    def request_data(self):

        return {
            "owner_id": str(self.owner_id),
            "object_id": str(self.object_id),
            "ai_job_id": str(self.ai_job_id),
            "index_version_id": str(self.version_id),
            "attempt_number": "2",
            "document_checksum": self.checksum,
            "source_type": "document",
        }

    def upload(self, filename="report.pdf", content=None):

        if content is None:
            content = self.document_bytes

        return {
            "document": (
                filename,
                content,
                "application/pdf",
            )
        }

    def fake_successful_ingestion(self, **kwargs):

        self.temporary_path = Path(kwargs["file_path"])

        # The temporary document must exist during ingestion.
        self.assertTrue(self.temporary_path.is_file())

        return SimpleNamespace(
            owner_id=kwargs["owner_id"],
            object_id=kwargs["object_id"],
            index_version_id=kwargs["index_version_id"],
            attempt_number=kwargs["attempt_number"],
            filename=kwargs["filename"],
            document_checksum=kwargs["expected_checksum"],
            chunks_indexed=3,
            bytes_indexed=len(self.document_bytes),
            source_type=kwargs["source_type"],
        )



    def create_real_pdf_ingestion_pipeline(self):
        """
        Construct the actual PDF ingestion pipeline.

        Only the embedding provider is replaced with deterministic
        vectors. PDF parsing, chunking, ingestion and Qdrant are real.
        """

        qdrant_client = QdrantClient(":memory:")

        vector_store = VectorStore(
            collection_name=f"test_pdf_indexing_{uuid4().hex}",
            vector_size=3,
            upsert_batch_size=2,
            client=qdrant_client,
        )

        class DeterministicEmbeddingService:

            batch_size = 2

            def iter_embeddings(
                self,
                texts,
                *,
                usage_context=None,
                usage_sequence=None,
            ):

                if not isinstance(
                    usage_context,
                    UsageOperationContext,
                ):
                    raise AssertionError(
                        "PDF ingestion did not forward its usage context."
                    )

                if not isinstance(
                    usage_sequence,
                    UsageCallSequence,
                ):
                    raise AssertionError(
                        "PDF ingestion did not forward its usage sequence."
                    )

                for index, _text in enumerate(texts):
                    yield index, [0.1, 0.2, 0.3]

        ingestion_service = IngestionService(
            parser_registry=DocumentParserRegistry(),
            chunker=DocumentChunker(
                chunk_size_tokens=128,
                overlap_tokens=16,
            ),
            embedding_service=DeterministicEmbeddingService(),
            vector_store=vector_store,
        )

        app.state.ingestion_service = ingestion_service
        app.state.vector_store = vector_store

        self.ingestion_service = ingestion_service

        return qdrant_client, vector_store

    def test_successfully_indexes_real_pdf_through_complete_pipeline(self):

        qdrant_client, vector_store = (
            self.create_real_pdf_ingestion_pipeline()
        )

        pdf_document = pymupdf.open()

        try:
            page = pdf_document.new_page()

            page.insert_text(
                (72, 72),
                "StoreApp PDF indexing integration regression content.",
            )

            pdf_bytes = pdf_document.tobytes()

        finally:
            pdf_document.close()

        checksum = hashlib.sha256(pdf_bytes).hexdigest()

        original_ingest = self.ingestion_service.ingest_document

        def capture_temporary_path(**kwargs):
            self.temporary_path = Path(kwargs["file_path"])
            return original_ingest(**kwargs)

        self.ingestion_service.ingest_document = capture_temporary_path

        data = self.request_data()
        data["document_checksum"] = checksum

        try:
            response = self.client.post(
                "/api/v1/rag/documents/index",
                data=data,
                files=self.upload(content=pdf_bytes),
                headers=self.request_headers(),
            )

            self.assertEqual(response.status_code, 200, response.text)

            body = response.json()

            self.assertEqual(body["status"], "COMPLETED")
            self.assertEqual(body["filename"], "report.pdf")
            self.assertGreater(body["chunks_indexed"], 0)
            self.assertEqual(body["document_checksum"], checksum)

            # Verify the actual temporary file extension.
            self.assertIsNotNone(self.temporary_path)
            self.assertEqual(self.temporary_path.suffix, ".pdf")

            # Verify actual Qdrant points were written.
            stored_count = qdrant_client.count(
                collection_name=vector_store.collection_name,
                exact=True,
            ).count

            self.assertEqual(
                stored_count,
                body["chunks_indexed"],
            )

            points, _ = qdrant_client.scroll(
                collection_name=vector_store.collection_name,
                limit=10,
                with_payload=True,
                with_vectors=False,
            )

            self.assertTrue(points)

            indexed_text = "\n".join(
                point.payload["text"] for point in points
            )

            self.assertIn(
                "StoreApp PDF indexing integration regression content.",
                indexed_text,
            )

            source_locations = [
                location
                for point in points
                for location in point.payload["source_locations"]
            ]

            self.assertTrue(
                any(
                    location.get("page_number") == 1
                    for location in source_locations
                )
            )

            self.assertFalse(self.temporary_path.exists())

        finally:
            qdrant_client.close()

    def test_corrupt_pdf_returns_unprocessable_entity_not_service_unavailable(self):

        qdrant_client, vector_store = (
            self.create_real_pdf_ingestion_pipeline()
        )

        corrupt_pdf = b"This is not a valid PDF document."

        checksum = hashlib.sha256(corrupt_pdf).hexdigest()

        original_ingest = self.ingestion_service.ingest_document

        def capture_temporary_path(**kwargs):
            self.temporary_path = Path(kwargs["file_path"])
            return original_ingest(**kwargs)

        self.ingestion_service.ingest_document = capture_temporary_path

        data = self.request_data()
        data["document_checksum"] = checksum

        try:
            response = self.client.post(
                "/api/v1/rag/documents/index",
                data=data,
                files=self.upload(content=corrupt_pdf),
                headers=self.request_headers(),
            )

            self.assertEqual(response.status_code, 422, response.text)

            self.assertIsNotNone(self.temporary_path)
            self.assertEqual(self.temporary_path.suffix, ".pdf")
            self.assertFalse(self.temporary_path.exists())

            stored_count = qdrant_client.count(
                collection_name=vector_store.collection_name,
                exact=True,
            ).count

            self.assertEqual(stored_count, 0)

        finally:
            qdrant_client.close()

    def test_successfully_indexes_document(self):

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 200)

        body = response.json()

        self.assertEqual(body["owner_id"], str(self.owner_id))
        self.assertEqual(body["object_id"], str(self.object_id))
        self.assertEqual(body["ai_job_id"], str(self.ai_job_id))
        self.assertEqual(body["index_version_id"], str(self.version_id))
        self.assertEqual(body["attempt_number"], 2)
        self.assertEqual(body["chunks_indexed"], 3)
        self.assertEqual(body["document_checksum"], self.checksum)
        self.assertEqual(body["status"], "COMPLETED")

        self.ingestion_service.ingest_document.assert_called_once()

        call = self.ingestion_service.ingest_document.call_args.kwargs

        self.assertEqual(call["owner_id"], str(self.owner_id))
        self.assertEqual(call["object_id"], str(self.object_id))
        self.assertEqual(call["index_version_id"], str(self.version_id))
        self.assertEqual(call["attempt_number"], 2)
        self.assertEqual(call["expected_checksum"], self.checksum)
        self.assertEqual(call["filename"], "report.pdf")

        # Temporary file must be removed after successful indexing.
        self.assertFalse(self.temporary_path.exists())

    def test_indexing_requires_authentication(self):

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
        )

        self.assertEqual(response.status_code, 401)

        self.ingestion_service.ingest_document.assert_not_called()

    def test_rejects_unsupported_document_format(self):

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(
                filename="image.png",
            ),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 415)

        self.ingestion_service.ingest_document.assert_not_called()

    def test_rejects_zero_attempt_number(self):

        data = self.request_data()
        data["attempt_number"] = "0"

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=data,
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.ingestion_service.ingest_document.assert_not_called()

    def test_rejects_invalid_owner_uuid(self):

        data = self.request_data()
        data["owner_id"] = "invalid-uuid"

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=data,
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.ingestion_service.ingest_document.assert_not_called()

    def test_rejects_empty_document(self):

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(content=b""),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.ingestion_service.ingest_document.assert_not_called()


    def test_rag_document_upload_limit_is_25_mib(self):

        self.assertEqual(
            MAX_INDEXING_UPLOAD_BYTES,
            25 * 1024 * 1024,
        )

    def test_accepts_document_exactly_at_upload_limit(self):

        content = b"12345678"
        self.document_bytes = content

        with patch(
            "app.main.MAX_INDEXING_UPLOAD_BYTES",
            len(content),
        ):

            response = self.client.post(
                "/api/v1/rag/documents/index",
                data=self.request_data(),
                files=self.upload(content=content),
                headers=self.request_headers(),
            )

        self.assertEqual(response.status_code, 200)

        self.ingestion_service.ingest_document.assert_called_once()

        # Temporary file must be removed after successful indexing.
        self.assertIsNotNone(self.temporary_path)
        self.assertFalse(self.temporary_path.exists())

    def test_rejects_one_byte_over_limit_and_cleans_temp_file(self):

        created_paths = []

        original_named_temporary_file = tempfile.NamedTemporaryFile

        def track_temporary_file(*args, **kwargs):

            temporary_file = original_named_temporary_file(
                *args,
                **kwargs,
            )

            created_paths.append(Path(temporary_file.name))

            return temporary_file

        with patch(
            "app.main.tempfile.NamedTemporaryFile",
            side_effect=track_temporary_file,
        ):

            with patch(
                "app.main.MAX_INDEXING_UPLOAD_BYTES",
                8,
            ):

                response = self.client.post(
                    "/api/v1/rag/documents/index",
                    data=self.request_data(),
                    files=self.upload(content=b"012345678"),
                    headers=self.request_headers(),
                )

        self.assertEqual(response.status_code, 413)

        self.ingestion_service.ingest_document.assert_not_called()

        # Confirm that the temporary file was created.
        self.assertEqual(len(created_paths), 1)

        # Confirm that the endpoint removed it after rejection.
        self.assertFalse(created_paths[0].exists())

    def test_checksum_mismatch_returns_unprocessable_entity(self):

        def fail_ingestion(**kwargs):
            self.temporary_path = Path(kwargs["file_path"])

            raise DocumentChecksumMismatchError(
                "Checksum mismatch."
            )

        self.ingestion_service.ingest_document.side_effect = (
            fail_ingestion
        )

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.assertIsNotNone(self.temporary_path)
        self.assertFalse(self.temporary_path.exists())

    def test_parser_failure_returns_unprocessable_entity(self):

        def fail_ingestion(**kwargs):
            self.temporary_path = Path(kwargs["file_path"])

            raise DocumentParseError(
                "Document parsing failed."
            )

        self.ingestion_service.ingest_document.side_effect = (
            fail_ingestion
        )

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.assertIsNotNone(self.temporary_path)
        self.assertFalse(self.temporary_path.exists())

    def test_empty_indexing_result_returns_unprocessable_entity(self):

        def fail_ingestion(**kwargs):
            self.temporary_path = Path(kwargs["file_path"])

            raise IngestionServiceError(
                "No searchable chunks."
            )

        self.ingestion_service.ingest_document.side_effect = (
            fail_ingestion
        )

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.assertFalse(self.temporary_path.exists())

    def test_qdrant_failure_returns_service_unavailable(self):

        def fail_ingestion(**kwargs):
            self.temporary_path = Path(kwargs["file_path"])

            raise VectorStoreError(
                "Qdrant unavailable."
            )

        self.ingestion_service.ingest_document.side_effect = (
            fail_ingestion
        )

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 503)

        self.assertFalse(self.temporary_path.exists())


    def test_terminal_version_is_rejected_before_ingestion(self):

        def reject(*args, **kwargs):
            raise IndexingVersionTerminal("Version is terminal.")

        self.indexing_lifecycle.indexing.side_effect = reject

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 409)
        self.ingestion_service.ingest_document.assert_not_called()

    def test_stale_attempt_is_rejected_before_ingestion(self):

        def reject(*args, **kwargs):
            raise IndexingAttemptStale("Attempt is stale.")

        self.indexing_lifecycle.indexing.side_effect = reject

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 409)
        self.ingestion_service.ingest_document.assert_not_called()

    def test_redis_coordination_failure_rejects_indexing(self):

        def reject(*args, **kwargs):
            raise IndexingLifecycleUnavailable("Redis unavailable.")

        self.indexing_lifecycle.indexing.side_effect = reject

        response = self.client.post(
            "/api/v1/rag/documents/index",
            data=self.request_data(),
            files=self.upload(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 503)
        self.ingestion_service.ingest_document.assert_not_called()

    def test_deletion_fences_version_before_qdrant_delete(self):

        events = []

        @contextmanager
        def terminal_context(version_id):
            events.append("fence-enter")
            yield
            events.append("fence-exit")

        def delete_version(**kwargs):
            events.append("qdrant-delete")
            return 0

        self.indexing_lifecycle.terminal_cleanup.side_effect = (
            terminal_context
        )

        self.vector_store.delete_index_version.side_effect = (
            delete_version
        )

        response = self.client.post(
            "/api/v1/rag/documents/delete",
            json={
                "owner_id": str(self.owner_id),
                "object_id": str(self.object_id),
                "index_version_id": str(self.version_id),
                "source_type": "document",
            },
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["deleted_points"], 0)

        self.assertEqual(
            events,
            ["fence-enter", "qdrant-delete", "fence-exit"],
        )

    def test_deletion_is_rejected_when_redis_is_unavailable(self):

        def reject(*args, **kwargs):
            raise IndexingLifecycleUnavailable("Redis unavailable.")

        self.indexing_lifecycle.terminal_cleanup.side_effect = reject

        response = self.client.post(
            "/api/v1/rag/documents/delete",
            json={
                "owner_id": str(self.owner_id),
                "object_id": str(self.object_id),
                "index_version_id": str(self.version_id),
                "source_type": "document",
            },
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 503)
        self.vector_store.delete_index_version.assert_not_called()


    # ============================================================
    # IMAGE DESCRIPTION INDEXING API
    # ============================================================

    def image_request_body(self):

        return {
            "owner_id": str(self.owner_id),
            "object_id": str(self.object_id),
            "ai_job_id": str(self.ai_job_id),
            "index_version_id": str(self.version_id),
            "attempt_number": 2,
            "filename": "cat.png",
            "document_checksum": self.checksum,
            "description": "A domestic cat sitting on a sofa.",
        }

    def test_successfully_indexes_image_description(self):

        self.ingestion_service.ingest_image_description.return_value = (
            SimpleNamespace(
                owner_id=str(self.owner_id),
                object_id=str(self.object_id),
                index_version_id=str(self.version_id),
                attempt_number=2,
                filename="cat.png",
                document_checksum=self.checksum,
                chunks_indexed=3,
                bytes_indexed=34,
                source_type="image",
            )
        )

        body = self.image_request_body()

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 200)

        result = response.json()

        self.assertEqual(result["owner_id"], str(self.owner_id))
        self.assertEqual(result["object_id"], str(self.object_id))
        self.assertEqual(result["ai_job_id"], str(self.ai_job_id))
        self.assertEqual(
            result["index_version_id"],
            str(self.version_id),
        )
        self.assertEqual(result["attempt_number"], 2)
        self.assertEqual(result["filename"], "cat.png")
        self.assertEqual(result["document_checksum"], self.checksum)
        self.assertEqual(result["chunks_indexed"], 3)
        self.assertEqual(result["source_type"], "image")
        self.assertEqual(result["status"], "COMPLETED")

        # Internal descriptions must never be returned to clients.
        self.assertNotIn(body["description"], response.text)
        self.assertNotIn("description", result)

        self.ingestion_service.ingest_image_description.assert_called_once()

        image_call = (
            self.ingestion_service
            .ingest_image_description.call_args.kwargs
        )

        self.assertEqual(
            image_call["owner_id"],
            str(self.owner_id),
        )

        self.assertEqual(
            image_call["object_id"],
            str(self.object_id),
        )

        self.assertEqual(
            image_call["index_version_id"],
            str(self.version_id),
        )

        self.assertEqual(image_call["filename"], "cat.png")
        self.assertEqual(
            image_call["description"],
            body["description"],
        )
        self.assertEqual(
            image_call["expected_checksum"],
            self.checksum,
        )
        self.assertEqual(image_call["attempt_number"], 2)

        usage_context = image_call["usage_context"]
        usage_sequence = image_call["usage_sequence"]

        self.assertIsInstance(
            usage_context,
            UsageOperationContext,
        )

        self.assertIsInstance(
            usage_sequence,
            UsageCallSequence,
        )

        self.assertEqual(
            usage_context.owner_id,
            str(self.owner_id),
        )

        self.assertEqual(
            usage_context.operation_type,
            "IMAGE_INDEXING",
        )

        self.assertEqual(
            usage_context.ai_job_id,
            body["ai_job_id"],
        )

        self.assertEqual(
            usage_context.operation_id,
            body["ai_job_id"],
        )

        self.assertEqual(
            usage_context.index_version_id,
            body["index_version_id"],
        )

        self.assertEqual(
            usage_context.job_attempt_number,
            body["attempt_number"],
        )

        self.indexing_lifecycle.indexing.assert_called_once_with(
            str(self.version_id),
            2,
        )

        # The image endpoint must not invoke document upload ingestion.
        self.ingestion_service.ingest_document.assert_not_called()

    def test_image_indexing_requires_authentication(self):

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=self.image_request_body(),
        )

        self.assertEqual(response.status_code, 401)

        self.ingestion_service.ingest_image_description.assert_not_called()

    def test_rejects_invalid_image_owner_uuid(self):

        body = self.image_request_body()
        body["owner_id"] = "invalid-uuid"

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.ingestion_service.ingest_image_description.assert_not_called()

    def test_rejects_invalid_image_checksum(self):

        body = self.image_request_body()
        body["document_checksum"] = "invalid"

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.ingestion_service.ingest_image_description.assert_not_called()

    def test_rejects_zero_image_attempt_number(self):

        body = self.image_request_body()
        body["attempt_number"] = 0

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.ingestion_service.ingest_image_description.assert_not_called()

    def test_image_indexing_rejects_stale_attempt(self):

        def reject(*args, **kwargs):
            raise IndexingAttemptStale("Attempt is stale.")

        self.indexing_lifecycle.indexing.side_effect = reject

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=self.image_request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 409)

        self.ingestion_service.ingest_image_description.assert_not_called()

    def test_image_indexing_rejects_terminal_version(self):

        def reject(*args, **kwargs):
            raise IndexingVersionTerminal("Version is terminal.")

        self.indexing_lifecycle.indexing.side_effect = reject

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=self.image_request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 409)

        self.ingestion_service.ingest_image_description.assert_not_called()

    def test_image_indexing_rejects_redis_coordination_failure(self):

        def reject(*args, **kwargs):
            raise IndexingLifecycleUnavailable("Redis unavailable.")

        self.indexing_lifecycle.indexing.side_effect = reject

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=self.image_request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 503)

        self.ingestion_service.ingest_image_description.assert_not_called()

    def test_image_indexing_maps_validation_failure_to_422(self):

        self.ingestion_service.ingest_image_description.side_effect = (
            ValueError("Invalid image description.")
        )

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=self.image_request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

    def test_image_indexing_maps_qdrant_failure_to_503(self):

        self.ingestion_service.ingest_image_description.side_effect = (
            VectorStoreError("Qdrant unavailable.")
        )

        response = self.client.post(
            "/api/v1/rag/images/index",
            json=self.image_request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 503)

if __name__ == "__main__":
    unittest.main()