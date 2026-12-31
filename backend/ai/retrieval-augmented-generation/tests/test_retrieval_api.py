import unittest

from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

from fastapi.testclient import TestClient

from app.auth import require_internal_service
from app.main import app
from config.config import get_settings
from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)
from services.vector_store import VectorStoreError


class RetrievalApiTests(unittest.TestCase):

    def setUp(self):

        self.owner_id = uuid4()
        self.object_id = uuid4()
        self.version_id = uuid4()

        self.retrieval_service = Mock()

        self.results = [
            {
                "id": str(uuid4()),
                "score": 0.95,
                "owner_id": str(self.owner_id),
                "object_id": str(self.object_id),
                "index_version_id": str(self.version_id),
                "attempt_number": 1,
                "document_checksum": "checksum-1",
                "source_type": "document",
                "filename": "report.pdf",
                "chunk_index": 0,
                "text": "Example retrieved document content.",
                "source_locations": [],
            }
        ]

        self.retrieval_service.retrieve.return_value = (
            self.results,
            False,
        )

        self.previous_service = getattr(
            app.state,
            "retrieval_service",
            None,
        )

        self.previous_overrides = (
            app.dependency_overrides.copy()
        )

        app.state.retrieval_service = self.retrieval_service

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

        if self.previous_service is None:
            if hasattr(app.state, "retrieval_service"):
                delattr(app.state, "retrieval_service")
        else:
            app.state.retrieval_service = self.previous_service

    def request_headers(self):

        return {
            "Authorization": "Bearer test-token",
        }

    def request_body(self):

        return {
            "query": "What is in the report?",
            "owner_id": str(self.owner_id),
            "published_versions": [
                {
                    "index_version_id": str(self.version_id),
                    "attempt_number": 1,
                }
            ],
            "object_ids": [
                str(self.object_id)
            ],
            "top_k": 5,
            "source_type": "document",
        }

    def test_retrieval_endpoint_returns_results(self):

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=self.request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 200)

        body = response.json()

        self.assertFalse(body["cache_hit"])
        self.assertEqual(len(body["results"]), 1)

        self.assertEqual(
            body["results"][0]["owner_id"],
            str(self.owner_id),
        )

        self.assertEqual(
            body["results"][0]["attempt_number"],
            1,
        )

        self.retrieval_service.retrieve.assert_called_once()

        retrieval_call = (
            self.retrieval_service.retrieve.call_args.kwargs
        )

        self.assertEqual(
            retrieval_call["query"],
            "What is in the report?",
        )

        self.assertEqual(
            retrieval_call["owner_id"],
            str(self.owner_id),
        )

        self.assertEqual(
            retrieval_call["published_versions"],
            [
                {
                    "index_version_id": str(self.version_id),
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(
            retrieval_call["object_ids"],
            [str(self.object_id)],
        )

        self.assertEqual(retrieval_call["top_k"], 5)
        self.assertEqual(retrieval_call["source_type"], "document")

        usage_context = retrieval_call["usage_context"]
        usage_sequence = retrieval_call["usage_sequence"]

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
            "DOCUMENT_RETRIEVAL",
        )

    def test_retrieval_endpoint_accepts_more_than_500_published_versions(self):

        body = self.request_body()

        body["published_versions"] = [
            {
                "index_version_id": str(uuid4()),
                "attempt_number": 1,
            }
            for _ in range(501)
        ]

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 200)

        self.assertEqual(
            len(
                self.retrieval_service.retrieve.call_args.kwargs[
                    "published_versions"
                ]
            ),
            501,
        )

    def test_retrieval_endpoint_rejects_more_than_10000_published_versions(self):

        body = self.request_body()

        body["published_versions"] = [
            {
                "index_version_id": str(uuid4()),
                "attempt_number": 1,
            }
            for _ in range(10001)
        ]

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)
        self.retrieval_service.retrieve.assert_not_called()
    def test_retrieval_endpoint_returns_cache_hit(self):

        self.retrieval_service.retrieve.return_value = (
            self.results,
            True,
        )

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=self.request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 200)
        self.assertTrue(response.json()["cache_hit"])

    def test_retrieval_endpoint_rejects_zero_attempt_number(self):

        body = self.request_body()
        body["published_versions"][0]["attempt_number"] = 0

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)
        self.retrieval_service.retrieve.assert_not_called()

    def test_retrieval_endpoint_rejects_boolean_attempt_number(self):

        body = self.request_body()
        body["published_versions"][0]["attempt_number"] = True

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)
        self.retrieval_service.retrieve.assert_not_called()

    def test_retrieval_endpoint_rejects_legacy_version_ids(self):

        body = self.request_body()
        body["index_version_ids"] = [str(self.version_id)]

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)
        self.retrieval_service.retrieve.assert_not_called()

    def test_retrieval_endpoint_requires_authentication(self):

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=self.request_body(),
        )

        self.assertEqual(response.status_code, 401)

        self.retrieval_service.retrieve.assert_not_called()

    def test_retrieval_endpoint_rejects_invalid_top_k(self):

        body = self.request_body()
        body["top_k"] = 101

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=body,
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.retrieval_service.retrieve.assert_not_called()

    def test_qdrant_failure_returns_service_unavailable(self):

        self.retrieval_service.retrieve.side_effect = (
            VectorStoreError("Qdrant unavailable")
        )

        response = self.client.post(
            "/api/v1/rag/retrieve",
            json=self.request_body(),
            headers=self.request_headers(),
        )

        self.assertEqual(response.status_code, 503)


if __name__ == "__main__":
    unittest.main()