import json
import unittest

from unittest.mock import Mock

from services.answer_generation_service import (
    AnswerGenerationError,
    AnswerGenerationService,
)


class AnswerGenerationServiceTests(unittest.TestCase):

    def setUp(self):

        self.client = Mock()

        self.service = AnswerGenerationService(
            client=self.client,
            model="gpt-6-luna",
        )

        self.chunks = [
            {
                "owner_id": "owner-1",
                "object_id": "object-1",
                "index_version_id": "version-1",
                "attempt_number": 1,
                "filename": "report.pdf",
                "chunk_index": 4,
                "text": "The project started in January 2025.",
                "source_locations": [{"page": 3}],
            }
        ]

    def mock_response(self, payload):

        self.client.responses.create.return_value.output_text = (
            json.dumps(payload)
        )

    def test_generates_answer_with_verified_source(self):

        self.mock_response({
            "answer": "The project started in January 2025. [S1]",
            "has_sufficient_evidence": True,
            "cited_source_ids": ["S1"],
        })

        result = self.service.generate(
            "When did the project start?",
            self.chunks,
        )

        self.assertTrue(result["has_sufficient_evidence"])

        self.assertEqual(
            result["answer"],
            "The project started in January 2025. [S1]",
        )

        self.assertEqual(len(result["sources"]), 1)

        source = result["sources"][0]

        self.assertEqual(source["source_id"], "S1")
        self.assertEqual(source["filename"], "report.pdf")
        self.assertEqual(source["chunk_index"], 4)
        self.assertEqual(source["object_id"], "object-1")
        self.assertEqual(source["source_locations"], [{"page": 3}])

        self.client.responses.create.assert_called_once()

        call = self.client.responses.create.call_args.kwargs

        self.assertEqual(call["model"], "gpt-6-luna")
        self.assertFalse(call["store"])

    def test_returns_insufficient_evidence_without_calling_llm(self):

        result = self.service.generate(
            "What happened?",
            [],
        )

        self.assertFalse(result["has_sufficient_evidence"])
        self.assertEqual(result["sources"], [])

        self.client.responses.create.assert_not_called()

    def test_skips_chunks_without_text(self):

        result = self.service._prepare_sources([
            {"filename": "empty.pdf", "text": ""},
            self.chunks[0],
        ])

        context_sources, metadata = result

        self.assertEqual(len(context_sources), 1)
        self.assertEqual(context_sources[0]["source_id"], "S1")
        self.assertIn("S1", metadata)

    def test_rejects_unknown_source_citation(self):

        with self.assertRaises(AnswerGenerationError):

            self.service._validate_response(
                json.dumps({
                    "answer": "Unsupported claim. [S9]",
                    "has_sufficient_evidence": True,
                    "cited_source_ids": ["S9"],
                }),
                {"S1": {"filename": "report.pdf"}},
            )

    def test_rejects_inline_citation_without_source_list(self):

        with self.assertRaises(AnswerGenerationError):

            self.service._validate_response(
                json.dumps({
                    "answer": "The answer is here. [S1]",
                    "has_sufficient_evidence": True,
                    "cited_source_ids": [],
                }),
                {"S1": {"filename": "report.pdf"}},
            )

    def test_rejects_source_list_without_inline_citation(self):

        with self.assertRaises(AnswerGenerationError):

            self.service._validate_response(
                json.dumps({
                    "answer": "The answer is here.",
                    "has_sufficient_evidence": True,
                    "cited_source_ids": ["S1"],
                }),
                {"S1": {"filename": "report.pdf"}},
            )

    def test_rejects_invalid_json(self):

        with self.assertRaises(AnswerGenerationError):

            self.service._validate_response(
                "not-json",
                {},
            )

    def test_rejects_empty_model_output(self):

        with self.assertRaises(AnswerGenerationError):

            self.service._validate_response(
                "",
                {},
            )

    def test_rejects_non_boolean_evidence_indicator(self):

        with self.assertRaises(AnswerGenerationError):

            self.service._validate_response(
                json.dumps({
                    "answer": "Not enough evidence.",
                    "has_sufficient_evidence": "false",
                    "cited_source_ids": [],
                }),
                {},
            )

    def test_rejects_empty_question(self):

        with self.assertRaises(ValueError):

            self.service.generate(
                "   ",
                self.chunks,
            )

        self.client.responses.create.assert_not_called()

    def test_rejects_question_over_maximum_length(self):

        with self.assertRaises(ValueError):

            self.service.generate(
                "a" * 8001,
                self.chunks,
            )

        self.client.responses.create.assert_not_called()

    def test_limits_context_size(self):

        service = AnswerGenerationService(
            client=self.client,
            model="gpt-6-luna",
            max_context_chars=10,
        )

        context, metadata = service._prepare_sources(
            self.chunks
        )

        self.assertEqual(len(context[0]["text"]), 10)
        self.assertEqual(len(metadata["S1"]["excerpt"]), 10)

    def test_wraps_openai_api_errors(self):

        self.client.responses.create.side_effect = RuntimeError(
            "Simulated API failure."
        )

        with self.assertRaises(AnswerGenerationError):

            self.service.generate(
                "What happened?",
                self.chunks,
            )


if __name__ == "__main__":
    unittest.main()