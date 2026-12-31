import unittest

from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

from fastapi.testclient import TestClient

from app.auth import require_internal_service
from app.main import app
from config.config import get_settings

from services.answer_generation_service import AnswerGenerationError
from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)
from services.vector_store import VectorStoreError


class AnswerApiTests(unittest.TestCase):

    def setUp(self):

        self.owner_id = uuid4()
        self.object_id = uuid4()
        self.version_id = uuid4()

        self.retrieval_service = Mock()
        self.answer_service = Mock()

        self.retrieved_chunks = [
            {
                "id": str(uuid4()),
                "owner_id": str(self.owner_id),
                "object_id": str(self.object_id),
                "index_version_id": str(self.version_id),
                "attempt_number": 1,
                "filename": "report.pdf",
                "chunk_index": 4,
                "text": "The project started in January 2025.",
                "source_locations": [{"page": 3}],
            }
        ]

        self.retrieval_service.retrieve.return_value = (
            self.retrieved_chunks,
            False,
        )

        self.answer_service.generate.return_value = {
            "answer": "The project started in January 2025. [S1]",
            "has_sufficient_evidence": True,
            "sources": [
                {
                    "source_id": "S1",
                    "object_id": str(self.object_id),
                    "index_version_id": str(self.version_id),
                    "attempt_number": 1,
                    "filename": "report.pdf",
                    "chunk_index": 4,
                    "excerpt": "The project started in January 2025.",
                    "source_locations": [{"page": 3}],
                }
            ],
        }

        self.previous_retrieval = getattr(
            app.state,
            "retrieval_service",
            None,
        )

        self.previous_answer_service = getattr(
            app.state,
            "answer_generation_service",
            None,
        )

        self.previous_overrides = (
            app.dependency_overrides.copy()
        )

        app.state.retrieval_service = self.retrieval_service
        app.state.answer_generation_service = self.answer_service

        app.dependency_overrides[get_settings] = (
            lambda: SimpleNamespace(
                storeapp_rag_shared_token="test-token"
            )
        )

        self.client = TestClient(app)

    def tearDown(self):

        self.client.close()

        app.dependency_overrides.clear()
        app.dependency_overrides.update(self.previous_overrides)

        if self.previous_retrieval is None:
            if hasattr(app.state, "retrieval_service"):
                delattr(app.state, "retrieval_service")
        else:
            app.state.retrieval_service = self.previous_retrieval

        if self.previous_answer_service is None:
            if hasattr(app.state, "answer_generation_service"):
                delattr(app.state, "answer_generation_service")
        else:
            app.state.answer_generation_service = (
                self.previous_answer_service
            )

    def headers(self):

        return {
            "Authorization": "Bearer test-token",
        }

    def request_body(self):

        return {
            "query": "When did the project start?",
            "owner_id": str(self.owner_id),
            "published_versions": [
                {
                    "index_version_id": str(self.version_id),
                    "attempt_number": 1,
                }
            ],
            "object_ids": [str(self.object_id)],
            "top_k": 5,
            "source_type": "document",
        }

    def assert_answer_generation_called(self, expected_chunks):

        self.answer_service.generate.assert_called_once()

        answer_kwargs = (
            self.answer_service.generate.call_args.kwargs
        )

        self.assertEqual(
            answer_kwargs["query"],
            "When did the project start?",
        )

        self.assertEqual(
            answer_kwargs["retrieved_chunks"],
            expected_chunks,
        )

        usage_context = answer_kwargs["usage_context"]
        usage_sequence = answer_kwargs["usage_sequence"]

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
            "RAG_ANSWER",
        )

        retrieval_kwargs = (
            self.retrieval_service.retrieve.call_args.kwargs
        )

        # Retrieval and answer generation use the same logical
        # operation context and physical-call sequence.
        self.assertIs(
            retrieval_kwargs["usage_context"],
            usage_context,
        )

        self.assertIs(
            retrieval_kwargs["usage_sequence"],
            usage_sequence,
        )
    def test_returns_grounded_answer_and_verified_sources(self):

        response = self.client.post(
            "/api/v1/rag/answer",
            json=self.request_body(),
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 200)

        body = response.json()

        self.assertEqual(
            body["answer"],
            "The project started in January 2025. [S1]",
        )

        self.assertTrue(body["has_sufficient_evidence"])
        self.assertFalse(body["retrieval_cache_hit"])

        self.assertEqual(len(body["sources"]), 1)
        self.assertEqual(body["sources"][0]["source_id"], "S1")
        self.assertEqual(body["sources"][0]["filename"], "report.pdf")

        self.assert_answer_generation_called(self.retrieved_chunks)

    def test_returns_insufficient_evidence_answer(self):

        self.retrieval_service.retrieve.return_value = ([], False)

        self.answer_service.generate.return_value = {
            "answer": "No relevant published evidence was found.",
            "has_sufficient_evidence": False,
            "sources": [],
        }

        response = self.client.post(
            "/api/v1/rag/answer",
            json=self.request_body(),
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 200)

        body = response.json()

        self.assertFalse(body["has_sufficient_evidence"])
        self.assertEqual(body["sources"], [])

        self.assert_answer_generation_called([])

    def test_requires_internal_authentication(self):

        response = self.client.post(
            "/api/v1/rag/answer",
            json=self.request_body(),
        )

        self.assertEqual(response.status_code, 401)

        self.retrieval_service.retrieve.assert_not_called()
        self.answer_service.generate.assert_not_called()

    def test_rejects_invalid_published_attempt(self):

        body = self.request_body()
        body["published_versions"][0]["attempt_number"] = 0

        response = self.client.post(
            "/api/v1/rag/answer",
            json=body,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 422)

        self.retrieval_service.retrieve.assert_not_called()
        self.answer_service.generate.assert_not_called()

    def test_qdrant_failure_returns_service_unavailable(self):

        self.retrieval_service.retrieve.side_effect = (
            VectorStoreError("Qdrant unavailable.")
        )

        response = self.client.post(
            "/api/v1/rag/answer",
            json=self.request_body(),
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 503)
        self.answer_service.generate.assert_not_called()

    def test_answer_generation_failure_returns_service_unavailable(self):

        self.answer_service.generate.side_effect = (
            AnswerGenerationError("Generation unavailable.")
        )

        response = self.client.post(
            "/api/v1/rag/answer",
            json=self.request_body(),
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 503)

    def test_answer_endpoint_accepts_more_than_500_published_versions(self):

        body = self.request_body()

        body["published_versions"] = [
            {
                "index_version_id": str(uuid4()),
                "attempt_number": 1,
            }
            for _ in range(501)
        ]

        response = self.client.post(
            "/api/v1/rag/answer",
            json=body,
            headers=self.headers(),
        )

        self.assertEqual(response.status_code, 200)

        forwarded_versions = (
            self.retrieval_service.retrieve.call_args.kwargs[
                "published_versions"
            ]
        )

        self.assertEqual(len(forwarded_versions), 501)
    def test_forwards_exact_published_versions_to_retrieval(self):

        self.client.post(
            "/api/v1/rag/answer",
            json=self.request_body(),
            headers=self.headers(),
        )

        kwargs = self.retrieval_service.retrieve.call_args.kwargs

        self.assertEqual(kwargs["owner_id"], str(self.owner_id))

        self.assertEqual(
            kwargs["published_versions"],
            [
                {
                    "index_version_id": str(self.version_id),
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(
            kwargs["object_ids"],
            [str(self.object_id)],
        )


if __name__ == "__main__":
    unittest.main()