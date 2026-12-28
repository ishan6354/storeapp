import json
import unittest

from unittest.mock import Mock

from services.retrieval_service import RetrievalService


class RetrievalServiceTests(unittest.TestCase):

    def setUp(self):

        self.embedding_service = Mock()
        self.vector_store = Mock()
        self.response_cache = Mock()

        self.embedding_service.embed_query.return_value = [
            0.1,
            0.2,
            0.3,
        ]

        self.owner_id = "owner-1"
        self.object_id = "object-1"
        self.version_id = "version-1"

        self.results = [
            {
                "id": "point-1",
                "score": 0.95,
                "owner_id": self.owner_id,
                "object_id": self.object_id,
                "index_version_id": self.version_id,
                "attempt_number": 1,
                "source_type": "document",
                "filename": "report.pdf",
                "text": "Example retrieved document chunk.",
                "source_locations": [],
            }
        ]

        self.vector_store.search.return_value = self.results
        self.response_cache.get_with_meta.return_value = None

        self.service = RetrievalService(
            embedding_service=self.embedding_service,
            vector_store=self.vector_store,
            response_cache=self.response_cache,
        )

    def test_cache_miss_embeds_searches_and_caches_results(self):

        results, cache_hit = self.service.retrieve(
            query="What is in the report?",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(results, self.results)
        self.assertFalse(cache_hit)

        self.embedding_service.embed_query.assert_called_once()
        self.vector_store.search.assert_called_once()
        self.response_cache.set.assert_called_once()

        stored_response = self.response_cache.set.call_args.args[1]

        self.assertEqual(
            json.loads(stored_response),
            self.results,
        )

    def test_cache_hit_skips_embedding_and_qdrant(self):

        self.response_cache.get_with_meta.return_value = {
            "response": json.dumps(self.results),
        }

        results, cache_hit = self.service.retrieve(
            query="What is in the report?",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(results, self.results)
        self.assertTrue(cache_hit)

        self.embedding_service.embed_query.assert_not_called()
        self.vector_store.search.assert_not_called()
        self.response_cache.set.assert_not_called()

    def test_empty_published_versions_skip_retrieval(self):

        results, cache_hit = self.service.retrieve(
            query="Find something.",
            owner_id=self.owner_id,
            published_versions=[],
        )

        self.assertEqual(results, [])
        self.assertFalse(cache_hit)

        self.embedding_service.embed_query.assert_not_called()
        self.vector_store.search.assert_not_called()

    def test_empty_object_filter_skips_retrieval(self):

        results, cache_hit = self.service.retrieve(
            query="Find something.",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
            object_ids=[],
        )

        self.assertEqual(results, [])
        self.assertFalse(cache_hit)

        self.embedding_service.embed_query.assert_not_called()
        self.vector_store.search.assert_not_called()

    def test_cache_entry_from_another_owner_is_rejected(self):

        foreign_result = dict(self.results[0])
        foreign_result["owner_id"] = "another-owner"

        self.response_cache.get_with_meta.return_value = {
            "response": json.dumps([foreign_result]),
        }

        results, cache_hit = self.service.retrieve(
            query="What is in the report?",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(results, self.results)
        self.assertFalse(cache_hit)

        self.embedding_service.embed_query.assert_called_once()
        self.vector_store.search.assert_called_once()

    def test_cache_entry_from_another_version_is_rejected(self):

        foreign_result = dict(self.results[0])
        foreign_result["index_version_id"] = "another-version"

        self.response_cache.get_with_meta.return_value = {
            "response": json.dumps([foreign_result]),
        }

        results, cache_hit = self.service.retrieve(
            query="What is in the report?",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(results, self.results)
        self.assertFalse(cache_hit)

    def test_cache_entry_from_another_attempt_is_rejected(self):
        stale_result = dict(self.results[0])
        stale_result["attempt_number"] = 2

        self.response_cache.get_with_meta.return_value = {
            "response": json.dumps([stale_result]),
        }

        results, cache_hit = self.service.retrieve(
            query="What is in the report?",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(results, self.results)
        self.assertFalse(cache_hit)
        self.vector_store.search.assert_called_once()

    def test_rejects_conflicting_published_attempts(self):
        with self.assertRaises(ValueError):
            self.service.retrieve(
                query="Find something.",
                owner_id=self.owner_id,
                published_versions=[
                    {
                        "index_version_id": self.version_id,
                        "attempt_number": 1,
                    },
                    {
                        "index_version_id": self.version_id,
                        "attempt_number": 2,
                    },
                ],
            )

        self.embedding_service.embed_query.assert_not_called()
        self.vector_store.search.assert_not_called()

    def test_rejects_boolean_published_attempt(self):
        with self.assertRaises(ValueError):
            self.service.retrieve(
                query="Find something.",
                owner_id=self.owner_id,
                published_versions=[
                    {
                        "index_version_id": self.version_id,
                        "attempt_number": True,
                    }
                ],
            )

        self.embedding_service.embed_query.assert_not_called()
        self.vector_store.search.assert_not_called()

    def test_invalid_cached_json_falls_back_to_qdrant(self):

        self.response_cache.get_with_meta.return_value = {
            "response": "{invalid-json",
        }

        results, cache_hit = self.service.retrieve(
            query="What is in the report?",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(results, self.results)
        self.assertFalse(cache_hit)

        self.vector_store.search.assert_called_once()

    def test_cache_write_failure_does_not_change_results(self):

        self.response_cache.set.return_value = False

        results, cache_hit = self.service.retrieve(
            query="What is in the report?",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
        )

        self.assertEqual(results, self.results)
        self.assertFalse(cache_hit)

    def test_rejects_invalid_top_k(self):

        with self.assertRaises(ValueError):
            self.service.retrieve(
                query="Find something.",
                owner_id=self.owner_id,
                published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
                top_k=101,
            )
    def test_image_search_passes_threshold_to_qdrant_and_cache(self):

        service = RetrievalService(
            embedding_service=self.embedding_service,
            vector_store=self.vector_store,
            response_cache=self.response_cache,
            image_score_threshold=0.75,
        )

        image_result = dict(self.results[0])
        image_result["source_type"] = "image"
        self.vector_store.search.return_value = [image_result]

        results, cache_hit = service.retrieve(
            query="cats",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
            source_type="image",
        )

        self.assertEqual(results, [image_result])
        self.assertFalse(cache_hit)

        self.assertEqual(
            self.vector_store.search.call_args.kwargs[
                "image_score_threshold"
            ],
            0.75,
        )

        self.assertEqual(
            self.response_cache.get_with_meta.call_args.kwargs[
                "image_score_threshold"
            ],
            0.75,
        )

        self.assertEqual(
            self.response_cache.set.call_args.kwargs[
                "image_score_threshold"
            ],
            0.75,
        )


    def test_document_search_does_not_use_image_threshold(self):

        service = RetrievalService(
            embedding_service=self.embedding_service,
            vector_store=self.vector_store,
            response_cache=self.response_cache,
            image_score_threshold=0.75,
        )

        service.retrieve(
            query="document search",
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.version_id,
                    "attempt_number": 1,
                }
            ],
            source_type="document",
        )

        self.assertIsNone(
            self.vector_store.search.call_args.kwargs[
                "image_score_threshold"
            ]
        )

        self.assertIsNone(
            self.response_cache.get_with_meta.call_args.kwargs[
                "image_score_threshold"
            ]
        )

        self.assertIsNone(
            self.response_cache.set.call_args.kwargs[
                "image_score_threshold"
            ]
        )

if __name__ == "__main__":
    unittest.main()
