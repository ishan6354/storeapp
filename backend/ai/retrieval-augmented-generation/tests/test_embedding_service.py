import unittest

from types import SimpleNamespace
from unittest.mock import Mock

from services.embedding_service import (
    EmbeddingInputError,
    EmbeddingService,
)


def create_fake_client():

    client = Mock()

    def generate_response(**kwargs):

        data = []

        for index, text in enumerate(kwargs["input"]):

            # Make each vector different so ordering can be verified.
            vector = [
                float(index),
                float(len(text)),
                1.0,
            ]

            data.append(
                SimpleNamespace(
                    index=index,
                    embedding=vector,
                )
            )

        return SimpleNamespace(data=data)

    client.embeddings.create.side_effect = generate_response

    return client


class EmbeddingServiceTests(unittest.TestCase):

    def setUp(self):

        self.client = create_fake_client()

        self.service = EmbeddingService(
            model="text-embedding-3-small",
            dimensions=3,
            batch_size=2,
            max_batch_tokens=50,
            max_input_tokens=50,
            client=self.client,
        )

    def test_generates_embeddings(self):

        result = self.service.embed_texts(
            [
                "StoreApp uses PostgreSQL.",
                "StoreApp uses Redis.",
            ]
        )

        self.assertEqual(len(result), 2)

        self.assertTrue(
            all(len(vector) == 3 for vector in result)
        )

        self.assertEqual(
            self.client.embeddings.create.call_count,
            1,
        )

    def test_splits_large_input_collection_into_batches(self):

        texts = [
            "StoreApp document one.",
            "StoreApp document two.",
            "StoreApp document three.",
            "StoreApp document four.",
            "StoreApp document five.",
        ]

        results = list(
            self.service.iter_embeddings(texts)
        )

        self.assertEqual(len(results), 5)

        self.assertEqual(
            [index for index, _ in results],
            [0, 1, 2, 3, 4],
        )

        self.assertEqual(
            self.client.embeddings.create.call_count,
            3,
        )

    def test_rejects_empty_input(self):

        with self.assertRaises(EmbeddingInputError):

            self.service.embed_texts(
                ["StoreApp", ""]
            )

        self.client.embeddings.create.assert_not_called()

    def test_rejects_input_exceeding_token_limit(self):

        long_text = " ".join(
            ["StoreApp"] * 100
        )

        with self.assertRaises(EmbeddingInputError):

            self.service.embed_texts(
                [long_text]
            )

        self.client.embeddings.create.assert_not_called()

    def test_preserves_response_order(self):

        def reversed_response(**kwargs):

            data = []

            for index, text in reversed(
                    list(enumerate(kwargs["input"]))
            ):

                data.append(
                    SimpleNamespace(
                        index=index,
                        embedding=[
                            float(index),
                            1.0,
                            2.0,
                        ],
                    )
                )

            return SimpleNamespace(data=data)

        self.client.embeddings.create.side_effect = reversed_response

        results = self.service.embed_texts(
            [
                "First document.",
                "Second document.",
            ]
        )

        self.assertEqual(results[0][0], 0.0)
        self.assertEqual(results[1][0], 1.0)

    def test_embed_query_returns_single_vector(self):

        result = self.service.embed_query(
            "Where is the PostgreSQL configuration?"
        )

        self.assertEqual(len(result), 3)


if __name__ == "__main__":
    unittest.main()