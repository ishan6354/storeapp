import unittest

from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)

from services.embedding_service import (
    EmbeddingService,
    EmbeddingServiceError,
)


class EmbeddingAccountingTests(unittest.TestCase):

    def setUp(self):

        self.context = UsageOperationContext(
            owner_id=str(uuid4()),
            operation_id=str(uuid4()),
            operation_type="DOCUMENT_INDEXING",
            ai_job_id=str(uuid4()),
            index_version_id=str(uuid4()),
            job_attempt_number=1,
        )

        self.sequence = UsageCallSequence()

    def create_client(self):

        client = Mock()
        call_number = 0

        def generate_response(**kwargs):

            nonlocal call_number
            call_number += 1

            data = [
                SimpleNamespace(
                    index=index,
                    embedding=[1.0, 2.0, 3.0],
                )
                for index, _ in enumerate(kwargs["input"])
            ]

            return SimpleNamespace(
                id=f"embedding-response-{call_number}",
                data=data,
                usage=SimpleNamespace(
                    prompt_tokens=5,
                    total_tokens=5,
                ),
            )

        client.embeddings.create.side_effect = generate_response

        return client

    def create_service(self, client, accounting):

        return EmbeddingService(
            model="text-embedding-3-small",
            dimensions=3,
            batch_size=2,
            max_batch_tokens=50,
            max_input_tokens=50,
            client=client,
            usage_accounting=accounting,
        )

    def test_reserves_and_settles_every_physical_batch(self):

        client = self.create_client()

        accounting = Mock()
        accounting.reserve.return_value = SimpleNamespace(
            created=True,
            reservation_id=str(uuid4()),
        )

        service = self.create_service(client, accounting)

        texts = [
            "First StoreApp document.",
            "Second StoreApp document.",
            "Third StoreApp document.",
            "Fourth StoreApp document.",
            "Fifth StoreApp document.",
        ]

        results = list(
            service.iter_embeddings(
                texts,
                usage_context=self.context,
                usage_sequence=self.sequence,
            )
        )

        self.assertEqual(len(results), 5)
        self.assertEqual(client.embeddings.create.call_count, 3)
        self.assertEqual(accounting.reserve.call_count, 3)
        self.assertEqual(accounting.settle.call_count, 3)
        accounting.mark_uncertain.assert_not_called()

        keys = [
            call.kwargs["idempotency_key"]
            for call in accounting.reserve.call_args_list
        ]

        self.assertEqual(len(keys), 3)
        self.assertEqual(len(set(keys)), 3)

        for call in accounting.settle.call_args_list:
            self.assertEqual(
                call.kwargs["actual_input_tokens"],
                5,
            )
            self.assertEqual(
                call.kwargs["actual_output_tokens"],
                0,
            )

    def test_requires_operation_context_when_accounting_is_enabled(self):

        client = self.create_client()
        accounting = Mock()

        service = self.create_service(client, accounting)

        with self.assertRaises(EmbeddingServiceError):
            service.embed_query("StoreApp usage accounting")

        client.embeddings.create.assert_not_called()
        accounting.reserve.assert_not_called()

    def test_duplicate_reservation_does_not_call_openai(self):

        client = self.create_client()

        accounting = Mock()
        accounting.reserve.return_value = SimpleNamespace(
            created=False,
            reservation_id=str(uuid4()),
        )

        service = self.create_service(client, accounting)

        with self.assertRaises(EmbeddingServiceError):
            service.embed_query(
                "StoreApp usage accounting",
                usage_context=self.context,
                usage_sequence=self.sequence,
            )

        client.embeddings.create.assert_not_called()
        accounting.settle.assert_not_called()

    def test_ambiguous_provider_failure_marks_reservation_uncertain(self):

        client = Mock()
        provider_exception = TimeoutError(
            "Provider response timed out."
        )
        provider_exception.request_id = "req_embedding_timeout_123"
        client.embeddings.create.side_effect = provider_exception

        reservation = SimpleNamespace(
            created=True,
            reservation_id=str(uuid4()),
        )

        accounting = Mock()
        accounting.reserve.return_value = reservation

        service = self.create_service(client, accounting)

        with self.assertRaises(EmbeddingServiceError):
            service.embed_query(
                "StoreApp usage accounting",
                usage_context=self.context,
                usage_sequence=self.sequence,
            )

        accounting.mark_uncertain.assert_called_once_with(
            reservation,
            provider_request_id="req_embedding_timeout_123",
        )
        accounting.settle.assert_not_called()

    def test_settlement_failure_marks_reservation_uncertain(self):

        client = self.create_client()

        reservation = SimpleNamespace(
            created=True,
            reservation_id=str(uuid4()),
        )

        accounting = Mock()
        accounting.reserve.return_value = reservation
        accounting.settle.side_effect = RuntimeError(
            "Redis reconciliation failed."
        )

        service = self.create_service(client, accounting)

        with self.assertRaises(EmbeddingServiceError):
            service.embed_query(
                "StoreApp usage accounting",
                usage_context=self.context,
                usage_sequence=self.sequence,
            )

        accounting.mark_uncertain.assert_called_once_with(
            reservation,
            provider_request_id="embedding-response-1",
        )

    def test_call_sequence_generates_distinct_keys(self):

        first = self.sequence.next_idempotency_key(
            self.context,
            provider="OPENAI",
            model="text-embedding-3-small",
            usage_family="EMBEDDING",
        )

        second = self.sequence.next_idempotency_key(
            self.context,
            provider="OPENAI",
            model="text-embedding-3-small",
            usage_family="EMBEDDING",
        )

        self.assertNotEqual(first, second)

        # A new sequence reproduces the first physical call's key.
        repeated_sequence = UsageCallSequence()

        repeated = repeated_sequence.next_idempotency_key(
            self.context,
            provider="OPENAI",
            model="text-embedding-3-small",
            usage_family="EMBEDDING",
        )

        self.assertEqual(first, repeated)


if __name__ == "__main__":
    unittest.main()