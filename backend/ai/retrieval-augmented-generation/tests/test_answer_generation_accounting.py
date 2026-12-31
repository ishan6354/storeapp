import json
import unittest

from types import SimpleNamespace
from unittest.mock import Mock
from uuid import uuid4

from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)
from services.answer_generation_service import (
    AnswerGenerationError,
    AnswerGenerationService,
)


class AnswerGenerationAccountingTests(unittest.TestCase):

    def setUp(self):

        self.client = Mock()
        self.accounting = Mock()

        self.reservation = SimpleNamespace(
            created=True,
            reservation_id="reservation-123",
        )

        self.accounting.reserve.return_value = self.reservation

        self.context = UsageOperationContext(
            owner_id=str(uuid4()),
            operation_id=str(uuid4()),
            operation_type="RAG_ANSWER",
        )

        self.sequence = UsageCallSequence()

        self.chunks = [
            {
                "object_id": str(uuid4()),
                "index_version_id": str(uuid4()),
                "filename": "report.pdf",
                "chunk_index": 1,
                "text": "The project started in January 2025.",
                "source_locations": [],
            }
        ]

        self.response = SimpleNamespace(
            id="resp_test_123",
            output_text=json.dumps({
                "answer": "The project started in January 2025. [S1]",
                "has_sufficient_evidence": True,
                "cited_source_ids": ["S1"],
            }),
            usage=SimpleNamespace(
                input_tokens=321,
                output_tokens=42,
            ),
        )

        self.client.responses.create.return_value = self.response

        self.service = AnswerGenerationService(
            client=self.client,
            model="gpt-6-luna",
            max_output_tokens=1200,
            usage_accounting=self.accounting,
        )

    def generate(self):

        return self.service.generate(
            query="When did the project start?",
            retrieved_chunks=self.chunks,
            usage_context=self.context,
            usage_sequence=self.sequence,
        )

    def test_reserves_before_provider_call_and_settles_actual_usage(self):

        events = []

        def reserve(*args, **kwargs):
            events.append("reserve")
            return self.reservation

        def provider_call(**kwargs):
            events.append("provider")
            return self.response

        def settle(*args, **kwargs):
            events.append("settle")

        self.accounting.reserve.side_effect = reserve
        self.client.responses.create.side_effect = provider_call
        self.accounting.settle.side_effect = settle

        result = self.generate()

        self.assertTrue(result["has_sufficient_evidence"])
        self.assertEqual(
            events,
            ["reserve", "provider", "settle"],
        )

        reserve_kwargs = self.accounting.reserve.call_args.kwargs

        self.assertIs(
            self.accounting.reserve.call_args.args[0],
            self.context,
        )

        self.assertEqual(reserve_kwargs["provider"], "OPENAI")
        self.assertEqual(reserve_kwargs["model"], "gpt-6-luna")
        self.assertEqual(reserve_kwargs["usage_family"], "LLM")
        self.assertEqual(reserve_kwargs["provider_attempt_number"], 1)

        self.assertGreater(
            reserve_kwargs["reserved_tokens"],
            self.service.max_output_tokens,
        )

        self.assertTrue(reserve_kwargs["idempotency_key"])

        self.accounting.settle.assert_called_once_with(
            self.reservation,
            actual_input_tokens=321,
            actual_output_tokens=42,
            provider_request_id="resp_test_123",
        )

        self.accounting.mark_uncertain.assert_not_called()

    def test_requires_context_when_accounting_is_enabled(self):

        with self.assertRaises(AnswerGenerationError):
            self.service.generate(
                query="When did the project start?",
                retrieved_chunks=self.chunks,
            )

        self.accounting.reserve.assert_not_called()
        self.client.responses.create.assert_not_called()

    def test_prevents_duplicate_provider_call(self):

        self.accounting.reserve.return_value = SimpleNamespace(
            created=False,
        )

        with self.assertRaises(AnswerGenerationError):
            self.generate()

        self.accounting.reserve.assert_called_once()
        self.client.responses.create.assert_not_called()
        self.accounting.settle.assert_not_called()

    def test_marks_reservation_uncertain_after_provider_failure(self):

        provider_exception = TimeoutError(
            "Simulated provider timeout."
        )
        provider_exception.request_id = "req_answer_timeout_123"
        self.client.responses.create.side_effect = provider_exception

        with self.assertRaises(AnswerGenerationError):
            self.generate()

        self.accounting.mark_uncertain.assert_called_once_with(
            self.reservation,
            provider_request_id="req_answer_timeout_123",
        )

        self.accounting.settle.assert_not_called()

    def test_marks_reservation_uncertain_when_usage_is_missing(self):

        self.response.usage = None

        with self.assertRaises(AnswerGenerationError):
            self.generate()

        self.accounting.mark_uncertain.assert_called_once_with(
            self.reservation,
            provider_request_id="resp_test_123",
        )

        self.accounting.settle.assert_not_called()

    def test_marks_reservation_uncertain_when_settlement_fails(self):

        self.accounting.settle.side_effect = RuntimeError(
            "Simulated Redis settlement failure."
        )

        with self.assertRaises(AnswerGenerationError):
            self.generate()

        self.accounting.settle.assert_called_once()

        self.accounting.mark_uncertain.assert_called_once_with(
            self.reservation,
            provider_request_id="resp_test_123",
        )

    def test_does_not_reserve_without_usable_evidence(self):

        result = self.service.generate(
            query="What happened?",
            retrieved_chunks=[],
            usage_context=self.context,
            usage_sequence=self.sequence,
        )

        self.assertFalse(result["has_sufficient_evidence"])

        self.accounting.reserve.assert_not_called()
        self.client.responses.create.assert_not_called()


if __name__ == "__main__":
    unittest.main()