import unittest

from unittest.mock import patch

from uuid import uuid4

from qdrant_client import QdrantClient, models

from parsers.base import DocumentParseError

from services.vector_store import VectorStore, VectorStoreError

from utils.chunking import DocumentChunk


class VectorStoreTests(unittest.TestCase):

    def setUp(self):

        # Every test gets an isolated in-memory Qdrant database.
        self.client = QdrantClient(":memory:")

        self.store = VectorStore(
            collection_name="test_storeapp_knowledge",
            vector_size=3,
            upsert_batch_size=2,
            client=self.client,
        )

        self.owner_id = str(uuid4())
        self.other_owner_id = str(uuid4())

        self.object_id = str(uuid4())
        self.other_object_id = str(uuid4())

        self.index_version_id = str(uuid4())
        self.other_index_version_id = str(uuid4())

        self.other_object_index_version_id = str(uuid4())

        self.checksum = "document-checksum-v1"

    def tearDown(self):

        self.client.close()

    # ============================================================
    # TEST HELPERS
    # ============================================================

    def create_chunk(
            self,
            index,
            text,
            page_number=1,
    ):

        return DocumentChunk(
            chunk_index=index,
            text=text,
            token_count=10,
            source_locations=[
                {
                    "page_number": page_number,
                }
            ],
        )

    def index_document(
            self,
            owner_id,
            object_id,
            checksum,
            chunks,
            index_version_id=None,
            attempt_number=1,
            source_type="document",
    ):
        """
        Insert document chunks belonging to one indexing version.

        A new UUID is generated automatically when the caller
        does not explicitly supply a version ID.
        """

        if index_version_id is None:
            index_version_id = str(uuid4())

        records = [
            (
                chunk,
                embedding,
            )
            for chunk, embedding in chunks
        ]

        return self.store.upsert_chunks(
            owner_id=owner_id,
            object_id=object_id,
            index_version_id=index_version_id,
            document_checksum=checksum,
            filename="report.pdf",
            chunks_with_embeddings=records,
            source_type=source_type,
            attempt_number=attempt_number,
        )

    # ============================================================
    # COLLECTION INITIALIZATION
    # ============================================================


    def test_upsert_propagates_document_parse_error(self):

        def failing_chunks():
            raise DocumentParseError("PDF parsing failed.")
            yield

        with self.assertRaisesRegex(
            DocumentParseError,
            "PDF parsing failed",
        ):
            self.store.upsert_chunks(
                owner_id=self.owner_id,
                object_id=self.object_id,
                index_version_id=self.index_version_id,
                document_checksum="a" * 64,
                filename="report.pdf",
                chunks_with_embeddings=failing_chunks(),
            )

    def test_creates_qdrant_collection(self):

        self.assertTrue(
            self.store.health_check()
        )

        self.assertTrue(
            self.client.collection_exists(
                "test_storeapp_knowledge"
            )
        )

    # ============================================================
    # DOCUMENT INSERTION
    # ============================================================

    def test_inserts_document_chunks(self):

        chunks = [
            (
                self.create_chunk(
                    0,
                    "StoreApp uses PostgreSQL.",
                ),
                [1.0, 0.0, 0.0],
            ),
            (
                self.create_chunk(
                    1,
                    "StoreApp uses Redis.",
                    2,
                ),
                [0.0, 1.0, 0.0],
            ),
        ]

        count = self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            chunks,
            index_version_id=self.index_version_id,
        )

        self.assertEqual(count, 2)

        self.assertEqual(
            self.store.count_document_chunks(
                self.owner_id,
                self.object_id,
            ),
            2,
        )

        # Verify that Qdrant stored the manifest version ID.
        results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[{"index_version_id": self.index_version_id, "attempt_number": 1}],
            limit=10,
        )

        self.assertEqual(len(results), 2)

        for result in results:

            self.assertEqual(
                result["index_version_id"],
                self.index_version_id,
            )

    # ============================================================
    # OWNER ISOLATION
    # ============================================================

    def test_search_returns_only_owner_documents(self):

        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(
                        0,
                        "Distributed object storage.",
                    ),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=self.index_version_id,
        )

        self.index_document(
            self.other_owner_id,
            self.other_object_id,
            self.checksum,
            [
                (
                    self.create_chunk(
                        0,
                        "Private document belonging to another owner.",
                    ),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=self.other_index_version_id,
        )

        results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[{"index_version_id": self.index_version_id, "attempt_number": 1}],
            limit=10,
        )

        self.assertEqual(len(results), 1)

        self.assertEqual(
            results[0]["owner_id"],
            self.owner_id,
        )

        self.assertEqual(
            results[0]["object_id"],
            self.object_id,
        )

        self.assertEqual(
            results[0]["index_version_id"],
            self.index_version_id,
        )

    # ============================================================
    # SELECTED DOCUMENT FILTERING
    # ============================================================

    def test_search_can_restrict_selected_objects(self):

        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(0, "First document."),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=self.index_version_id,
        )

        self.index_document(
            self.owner_id,
            self.other_object_id,
            self.checksum,
            [
                (
                    self.create_chunk(0, "Second document."),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=self.other_object_index_version_id,
        )

        results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[{"index_version_id": self.other_object_index_version_id, "attempt_number": 1}],
            object_ids=[self.other_object_id],
            limit=10,
        )

        self.assertEqual(len(results), 1)

        self.assertEqual(
            results[0]["object_id"],
            self.other_object_id,
        )

    # ============================================================
    # IDEMPOTENT INDEXING
    # ============================================================

    def test_reindexing_same_version_does_not_duplicate_points(self):

        chunks = [
            (
                self.create_chunk(0, "StoreApp architecture."),
                [1.0, 0.0, 0.0],
            )
        ]

        # First indexing attempt.
        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            chunks,
            index_version_id=self.index_version_id,
        )

        # Retry using the same manifest version ID.
        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            chunks,
            index_version_id=self.index_version_id,
        )

        self.assertEqual(
            self.store.count_document_chunks(
                self.owner_id,
                self.object_id,
            ),
            1,
        )

    # ============================================================
    # VERSION ISOLATION
    # ============================================================

    def test_different_versions_do_not_overwrite_each_other(self):

        first_version_id = str(uuid4())
        second_version_id = str(uuid4())

        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(
                        0,
                        "First indexing attempt.",
                    ),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=first_version_id,
        )

        # Same owner, object, checksum and chunk index.
        # Only the indexing version ID is different.
        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(
                        0,
                        "Second indexing attempt.",
                    ),
                    [0.0, 1.0, 0.0],
                )
            ],
            index_version_id=second_version_id,
        )

        # Both indexing versions must exist independently.
        self.assertEqual(
            self.store.count_document_chunks(
                self.owner_id,
                self.object_id,
            ),
            2,
        )

        first_results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[{"index_version_id": first_version_id, "attempt_number": 1}],
        )

        second_results = self.store.search(
            query_vector=[0.0, 1.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[{"index_version_id": second_version_id, "attempt_number": 1}],
        )

        self.assertEqual(len(first_results), 1)
        self.assertEqual(len(second_results), 1)

        self.assertEqual(
            first_results[0]["text"],
            "First indexing attempt.",
        )

        self.assertEqual(
            second_results[0]["text"],
            "Second indexing attempt.",
        )

    # ============================================================


    def test_image_search_filters_low_similarity_results(self):

        cat_version_id = str(uuid4())
        dog_version_id = str(uuid4())
        document_version_id = str(uuid4())

        # Insert a strong image match.
        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(0, "Cat image description."),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=cat_version_id,
            source_type="image",
        )

        # Insert a weaker image match.
        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(0, "Dog image description."),
                    [0.6, 0.8, 0.0],
                )
            ],
            index_version_id=dog_version_id,
            source_type="image",
        )

        image_results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": cat_version_id,
                    "attempt_number": 1,
                },
                {
                    "index_version_id": dog_version_id,
                    "attempt_number": 1,
                },
            ],
            limit=10,
            source_type="image",
            image_score_threshold=0.75,
        )

        # Only the strong image match should remain.
        self.assertEqual(len(image_results), 1)
        self.assertEqual(
            image_results[0]["text"],
            "Cat image description.",
        )

        # Searching only the weaker image should return nothing.
        weak_results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": dog_version_id,
                    "attempt_number": 1,
                }
            ],
            source_type="image",
            image_score_threshold=0.75,
        )

        self.assertEqual(weak_results, [])

        # Insert a document with the same weaker vector.
        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(0, "Document retrieval test."),
                    [0.6, 0.8, 0.0],
                )
            ],
            index_version_id=document_version_id,
            source_type="document",
        )

        document_results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": document_version_id,
                    "attempt_number": 1,
                }
            ],
            source_type="document",
            image_score_threshold=0.75,
        )

        # The image threshold must not affect document retrieval.
        self.assertEqual(len(document_results), 1)
        self.assertEqual(
            document_results[0]["text"],
            "Document retrieval test.",
        )
    def test_search_matches_exact_published_version_attempt_pairs(self):

        indexed_attempts = [
            (
                self.index_version_id,
                1,
                "Version A stale attempt.",
            ),
            (
                self.index_version_id,
                2,
                "Version A published attempt.",
            ),
            (
                self.other_index_version_id,
                1,
                "Version B published attempt.",
            ),
            (
                self.other_index_version_id,
                2,
                "Version B stale attempt.",
            ),
        ]

        for version_id, attempt_number, content in indexed_attempts:

            self.index_document(
                self.owner_id,
                self.object_id,
                self.checksum,
                [
                    (
                        self.create_chunk(0, content),
                        [1.0, 0.0, 0.0],
                    )
                ],
                index_version_id=version_id,
                attempt_number=attempt_number,
            )

        results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[
                {
                    "index_version_id": self.index_version_id,
                    "attempt_number": 2,
                },
                {
                    "index_version_id": self.other_index_version_id,
                    "attempt_number": 1,
                },
            ],
            limit=10,
        )

        actual_pairs = {
            (
                result["index_version_id"],
                result["attempt_number"],
            )
            for result in results
        }

        expected_pairs = {
            (self.index_version_id, 2),
            (self.other_index_version_id, 1),
        }

        self.assertEqual(actual_pairs, expected_pairs)

        self.assertEqual(
            {result["text"] for result in results},
            {
                "Version A published attempt.",
                "Version B published attempt.",
            },
        )

    def test_search_batches_more_than_500_versions_and_globally_ranks_results(self):

        version_ids = [
            str(uuid4())
            for _ in range(501)
        ]

        documents = [
            (
                version_ids[0],
                "First batch medium match.",
                [0.8, 0.6, 0.0],
            ),
            (
                version_ids[1],
                "First batch lower match.",
                [0.6, 0.8, 0.0],
            ),
            (
                version_ids[500],
                "Second batch highest match.",
                [1.0, 0.0, 0.0],
            ),
        ]

        for version_id, content, embedding in documents:

            self.index_document(
                self.owner_id,
                self.object_id,
                self.checksum,
                [
                    (
                        self.create_chunk(0, content),
                        embedding,
                    )
                ],
                index_version_id=version_id,
            )

        published_versions = [
            {
                "index_version_id": version_id,
                "attempt_number": 1,
            }
            for version_id in version_ids
        ]

        with patch.object(
            self.client,
            "query_points",
            wraps=self.client.query_points,
        ) as query_points:

            results = self.store.search(
                query_vector=[1.0, 0.0, 0.0],
                owner_id=self.owner_id,
                published_versions=published_versions,
                limit=2,
            )

        # 501 versions must be split into two Qdrant queries.
        self.assertEqual(query_points.call_count, 2)

        # Results from separate batches must be globally ranked.
        self.assertEqual(
            [result["text"] for result in results],
            [
                "Second batch highest match.",
                "First batch medium match.",
            ],
        )

        self.assertGreaterEqual(
            results[0]["score"],
            results[1]["score"],
        )
    # DOCUMENT DELETION
    # ============================================================

    def test_deletes_only_the_requested_owner_document(self):

        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(0, "First document."),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=self.index_version_id,
        )

        self.index_document(
            self.other_owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(
                        0,
                        "Other owner's document.",
                    ),
                    [0.0, 1.0, 0.0],
                )
            ],
            index_version_id=self.other_index_version_id,
        )

        deleted = self.store.delete_document(
            self.owner_id,
            self.object_id,
        )

        self.assertEqual(deleted, 1)

        self.assertEqual(
            self.store.count_document_chunks(
                self.owner_id,
                self.object_id,
            ),
            0,
        )

        # The other owner's points must remain untouched.
        self.assertEqual(
            self.store.count_document_chunks(
                self.other_owner_id,
                self.object_id,
            ),
            1,
        )

    # ============================================================
    # SPECIFIC VERSION DELETION
    # ============================================================

    def test_deletes_only_the_requested_index_version(self):

        old_version_id = str(uuid4())
        new_version_id = str(uuid4())

        self.index_document(
            self.owner_id,
            self.object_id,
            "old-checksum",
            [
                (
                    self.create_chunk(
                        0,
                        "Old document version.",
                    ),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=old_version_id,
        )

        self.index_document(
            self.owner_id,
            self.object_id,
            "new-checksum",
            [
                (
                    self.create_chunk(
                        0,
                        "New document version.",
                    ),
                    [0.0, 1.0, 0.0],
                )
            ],
            index_version_id=new_version_id,
        )

        deleted = self.store.delete_index_version(
            owner_id=self.owner_id,
            object_id=self.object_id,
            index_version_id=old_version_id,
        )

        self.assertEqual(deleted, 1)

        # The newer version must remain stored.
        self.assertEqual(
            self.store.count_document_chunks(
                self.owner_id,
                self.object_id,
            ),
            1,
        )

        results = self.store.search(
            query_vector=[0.0, 1.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[{"index_version_id": new_version_id, "attempt_number": 1}],
            limit=10,
        )

        self.assertEqual(len(results), 1)

        self.assertEqual(
            results[0]["index_version_id"],
            new_version_id,
        )

        self.assertEqual(
            results[0]["text"],
            "New document version.",
        )

    def test_submits_delete_when_preliminary_count_is_zero(self):

        with patch.object(
            self.client,
            "delete",
            wraps=self.client.delete,
        ) as delete_mock:

            deleted = self.store.delete_index_version(
                owner_id=self.owner_id,
                object_id=self.object_id,
                index_version_id=self.index_version_id,
            )

        self.assertEqual(deleted, 0)
        delete_mock.assert_called_once()

    # ============================================================
    # VECTOR VALIDATION
    # ============================================================

    def test_rejects_incorrect_vector_dimensions(self):

        with self.assertRaises(ValueError):

            self.store.upsert_chunks(
                owner_id=self.owner_id,
                object_id=self.object_id,
                index_version_id=self.index_version_id,
                document_checksum=self.checksum,
                filename="report.pdf",
                chunks_with_embeddings=[
                    (
                        self.create_chunk(0, "Test document."),
                        [1.0, 2.0],
                    )
                ],
            )

    # ============================================================
    # EMPTY PUBLISHED VERSION LIST
    # ============================================================

    def test_empty_version_list_returns_no_results(self):

        # Even if the owner has indexed documents, an empty
        # published-version list must never cause unrestricted search.
        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(
                        0,
                        "Existing indexed document.",
                    ),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=self.index_version_id,
        )

        results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[],
            limit=10,
        )

        self.assertEqual(results, [])

    # ============================================================
    # EMPTY SELECTED OBJECT LIST
    # ============================================================

    def test_empty_selected_object_list_returns_no_results(self):

        results = self.store.search(
            query_vector=[1.0, 0.0, 0.0],
            owner_id=self.owner_id,
            published_versions=[{"index_version_id": self.index_version_id, "attempt_number": 1}],
            object_ids=[],
        )

        self.assertEqual(results, [])


    # ============================================================
    # QDRANT OPERATION COMPLETION
    # ============================================================

    def test_upsert_rejects_unconfirmed_qdrant_statuses(self):

        points = [
            models.PointStruct(
                id=str(uuid4()),
                vector=[1.0, 0.0, 0.0],
                payload={"text": "Completion status test."},
            )
        ]

        unconfirmed_statuses = [
            models.UpdateStatus.ACKNOWLEDGED,
            models.UpdateStatus.WAIT_TIMEOUT,
        ]

        for status in unconfirmed_statuses:

            with self.subTest(status=status.value):

                result = models.UpdateResult(
                    operation_id=101,
                    status=status,
                )

                with patch.object(
                    self.client,
                    "upsert",
                    return_value=result,
                ):

                    with self.assertRaisesRegex(
                        VectorStoreError,
                        status.value,
                    ):
                        self.store._upload_batch(points)

    def test_delete_rejects_unconfirmed_qdrant_statuses(self):

        self.index_document(
            self.owner_id,
            self.object_id,
            self.checksum,
            [
                (
                    self.create_chunk(
                        0,
                        "Document to delete.",
                    ),
                    [1.0, 0.0, 0.0],
                )
            ],
            index_version_id=self.index_version_id,
        )

        unconfirmed_statuses = [
            models.UpdateStatus.ACKNOWLEDGED,
            models.UpdateStatus.WAIT_TIMEOUT,
        ]

        for status in unconfirmed_statuses:

            with self.subTest(status=status.value):

                result = models.UpdateResult(
                    operation_id=202,
                    status=status,
                )

                with patch.object(
                    self.client,
                    "delete",
                    return_value=result,
                ):

                    with self.assertRaisesRegex(
                        VectorStoreError,
                        status.value,
                    ):
                        self.store.delete_index_version(
                            owner_id=self.owner_id,
                            object_id=self.object_id,
                            index_version_id=self.index_version_id,
                        )


if __name__ == "__main__":
    unittest.main()