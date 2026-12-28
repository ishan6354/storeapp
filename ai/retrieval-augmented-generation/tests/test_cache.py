
import json
import unittest

from unittest.mock import Mock

from redis.exceptions import RedisError

from app.cache import ResponseCache


class ResponseCacheTests(unittest.TestCase):

    def setUp(self):
        self.redis = Mock()

        self.cache = ResponseCache(
            redis_url="redis://localhost:6379/0",
            ttl_seconds=60,
            client=self.redis,
        )

        self.owner_id = "owner-1"
        self.published_versions = [
            {"index_version_id": "version-1", "attempt_number": 1}
        ]

    def test_cache_keys_are_scoped_by_owner(self):

        first_key = self.cache._make_key(
            "hello world",
            owner_id="owner-1",
            published_versions=self.published_versions,
        )

        second_key = self.cache._make_key(
            "hello world",
            owner_id="owner-2",
            published_versions=self.published_versions,
        )

        self.assertNotEqual(first_key, second_key)

    def test_cache_keys_are_scoped_by_index_version(self):

        first_key = self.cache._make_key(
            "hello world",
            owner_id=self.owner_id,
            published_versions=[
                {"index_version_id": "version-1", "attempt_number": 1}
            ],
        )

        second_key = self.cache._make_key(
            "hello world",
            owner_id=self.owner_id,
            published_versions=[
                {"index_version_id": "version-2", "attempt_number": 1}
            ],
        )

        self.assertNotEqual(first_key, second_key)

    def test_cache_keys_are_scoped_by_published_attempt(self):
        first_key = self.cache._make_key(
            "hello world",
            owner_id=self.owner_id,
            published_versions=[
                {"index_version_id": "version-1", "attempt_number": 1}
            ],
        )

        second_key = self.cache._make_key(
            "hello world",
            owner_id=self.owner_id,
            published_versions=[
                {"index_version_id": "version-1", "attempt_number": 2}
            ],
        )

        self.assertNotEqual(first_key, second_key)


    def test_cache_keys_are_scoped_by_image_score_threshold(self):

        first_key = self.cache._make_key(
            "cats",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
            source_type="image",
            image_score_threshold=0.45,
        )

        second_key = self.cache._make_key(
            "cats",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
            source_type="image",
            image_score_threshold=0.75,
        )

        self.assertNotEqual(first_key, second_key)
    def test_published_version_order_does_not_change_key(self):
        first_key = self.cache._make_key(
            "hello world",
            owner_id=self.owner_id,
            published_versions=[
                {"index_version_id": "version-1", "attempt_number": 1},
                {"index_version_id": "version-2", "attempt_number": 3},
            ],
        )

        second_key = self.cache._make_key(
            "hello world",
            owner_id=self.owner_id,
            published_versions=[
                {"index_version_id": "version-2", "attempt_number": 3},
                {"index_version_id": "version-1", "attempt_number": 1},
            ],
        )

        self.assertEqual(first_key, second_key)

    def test_conflicting_attempts_are_rejected(self):
        with self.assertRaises(ValueError):
            self.cache._make_key(
                "hello world",
                owner_id=self.owner_id,
                published_versions=[
                    {"index_version_id": "version-1", "attempt_number": 1},
                    {"index_version_id": "version-1", "attempt_number": 2},
                ],
            )

    def test_normalized_queries_produce_same_key(self):

        first_key = self.cache._make_key(
            " HELLO    WORLD ",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
        )

        second_key = self.cache._make_key(
            "hello world",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
        )

        self.assertEqual(first_key, second_key)

    def test_cache_keys_support_10000_published_versions(self):

        versions = [
            {
                "index_version_id": f"version-{index:05d}",
                "attempt_number": 1,
            }
            for index in range(10000)
        ]

        first_key = self.cache._make_key(
            "large collection query",
            owner_id=self.owner_id,
            published_versions=versions,
        )

        self.assertTrue(
            first_key.startswith(self.cache.KEY_PREFIX + ":")
        )

        # SHA-256 keeps the Redis key a fixed size.
        self.assertEqual(
            len(first_key.rsplit(":", 1)[1]),
            64,
        )

        changed_versions = [
            dict(version) for version in versions
        ]

        changed_versions[-1]["attempt_number"] = 2

        second_key = self.cache._make_key(
            "large collection query",
            owner_id=self.owner_id,
            published_versions=changed_versions,
        )

        self.assertNotEqual(first_key, second_key)
    def test_set_stores_json_with_ttl(self):

        result = self.cache.set(
            "hello world",
            "Cached response.",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
            sources=[{"object_id": "object-1"}],
        )

        self.assertTrue(result)

        self.redis.set.assert_called_once()

        args, kwargs = self.redis.set.call_args

        self.assertEqual(kwargs["ex"], 60)

        entry = json.loads(args[1])

        self.assertEqual(
            entry["response"],
            "Cached response.",
        )

        self.assertEqual(
            entry,
            {
                "response": "Cached response.",
            },
        )

    def test_get_returns_cached_metadata(self):

        self.redis.get.return_value = json.dumps({
            "response": "Cached response.",
            "sources": [{"object_id": "object-1"}],
            "query": "hello world",
            "owner_id": self.owner_id,
        })

        result = self.cache.get_with_meta(
            "hello world",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
        )

        self.assertIsNotNone(result)

        self.assertEqual(
            result["response"],
            "Cached response.",
        )

        self.assertEqual(
            result["sources"][0]["object_id"],
            "object-1",
        )

        self.assertEqual(
            self.cache.get_stats()["hits"],
            1,
        )

    def test_redis_read_failure_becomes_cache_miss(self):

        self.redis.get.side_effect = RedisError("Redis unavailable")

        result = self.cache.get_with_meta(
            "hello world",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
        )

        self.assertIsNone(result)

        self.assertEqual(
            self.cache.get_stats()["misses"],
            1,
        )

    def test_redis_write_failure_does_not_break_request(self):

        self.redis.set.side_effect = RedisError("Redis unavailable")

        result = self.cache.set(
            "hello world",
            "Cached response.",
            owner_id=self.owner_id,
            published_versions=self.published_versions,
        )

        self.assertFalse(result)

    def test_invalid_ttl_is_rejected(self):

        with self.assertRaises(ValueError):
            ResponseCache(
                redis_url="redis://localhost:6379/0",
                ttl_seconds=0,
                client=self.redis,
            )


if __name__ == "__main__":
    unittest.main()
