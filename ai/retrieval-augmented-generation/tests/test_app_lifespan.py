import unittest

from types import SimpleNamespace
from unittest.mock import AsyncMock, Mock, patch

from app.main import app, lifespan


class AppLifespanTests(unittest.IsolatedAsyncioTestCase):

    async def test_recovery_worker_starts_and_stops_with_application(self):

        settings = SimpleNamespace(
            storeapp_rag_shared_token="test-token",
            redis_url="redis://localhost:6381/0",
            cache_ttl_seconds=300,
            openai_api_key="test-key",
            embedding_model="text-embedding-3-small",
            embedding_dim=1536,
            embedding_batch_size=64,
            embedding_batch_token_limit=50000,
            embedding_max_input_tokens=8192,
            embedding_timeout_seconds=30,
            embedding_max_retries=2,
            qdrant_url="http://localhost:6333",
            qdrant_collection_name="test-collection",
            qdrant_timeout_seconds=10,
            qdrant_upsert_batch_size=100,
            image_retrieval_min_score=0.5,
            model="test-model",
        )

        indexing = Mock()
        cache = Mock()
        embedding = Mock()
        vector_store = Mock()
        accounting = Mock()
        worker = Mock()

        worker.stop = AsyncMock()

        previous_state = app.state._state.copy()

        try:
            with (
                patch("app.main.get_settings", return_value=settings),
                patch(
                    "app.main.IndexingLifecycleCoordinator",
                    return_value=indexing,
                ),
                patch("app.main.ResponseCache", return_value=cache),
                patch("app.main.EmbeddingService", return_value=embedding),
                patch("app.main.VectorStore", return_value=vector_store),
                patch("app.main.RetrievalService"),
                patch("app.main.AnswerGenerationService"),
                patch("app.main.DocumentParserRegistry"),
                patch("app.main.DocumentChunker"),
                patch("app.main.IngestionService"),
                patch(
                    "app.main.AiUsageAccountingService",
                    return_value=accounting,
                ),
                patch(
                    "app.main.AiUsageRecoveryWorker",
                    return_value=worker,
                ) as worker_constructor,
            ):

                async with lifespan(app):

                    self.assertTrue(app.state.ready)

                    self.assertIs(
                        app.state.ai_usage_accounting,
                        accounting,
                    )

                    self.assertIs(
                        app.state.ai_usage_recovery_worker,
                        worker,
                    )

                    accounting.ping.assert_called_once()
                    worker_constructor.assert_called_once_with(
                        accounting_service=accounting,
                        interval_seconds=30.0,
                        batch_size=100,
                    )

                    worker.start.assert_called_once()

                self.assertFalse(app.state.ready)

                worker.stop.assert_awaited_once()
                accounting.close.assert_called_once()
                cache.close.assert_called_once()
                indexing.close.assert_called_once()
                vector_store.close.assert_called_once()
                embedding.client.close.assert_called_once()

        finally:
            app.state._state.clear()
            app.state._state.update(previous_state)


if __name__ == "__main__":
    unittest.main()