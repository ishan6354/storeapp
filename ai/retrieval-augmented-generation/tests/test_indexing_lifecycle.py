from threading import Event, Thread
import unittest

from uuid import uuid4

from redis.exceptions import RedisError

from services.indexing_lifecycle import (
    IndexingAttemptStale,
    IndexingLifecycleCoordinator,
    IndexingLifecycleUnavailable,
    IndexingVersionTerminal,
)


class FakeRedis:

    def __init__(self):

        self.values = {}
        self.set_calls = []

        self.fail_exists = False
        self.fail_set = False
        self.fail_get = False

        self.configuration = {
            "appendonly": "yes",
            "appendfsync": "always",
            "maxmemory-policy": "noeviction",
        }

    def get(self, key):

        if self.fail_get:
            raise RedisError("Redis unavailable.")

        return self.values.get(key)

    def exists(self, key):

        if self.fail_exists:
            raise RedisError("Redis unavailable.")

        return int(key in self.values)

    def set(self, key, value, nx=False, ex=None):

        if self.fail_set:
            raise RedisError("Redis unavailable.")

        self.set_calls.append({
            "key": key,
            "value": value,
            "nx": nx,
            "ex": ex,
        })

        if nx and key in self.values:
            return None

        self.values[key] = value

        return True

    def config_get(self, name):

        return {name: self.configuration[name]}

    def ping(self):
        return True

    def close(self):
        pass


class IndexingLifecycleCoordinatorTests(unittest.TestCase):

    def setUp(self):

        self.redis = FakeRedis()

        self.coordinator = IndexingLifecycleCoordinator(
            client=self.redis,
        )

        self.version_id = str(uuid4())

    def test_allows_indexing_without_terminal_marker(self):

        with self.coordinator.indexing(self.version_id, 1):
            self.assertEqual(
                self.redis.get(
                    self.coordinator._attempt_key(self.version_id)
                ),
                "1",
            )

    def test_rejects_stale_attempt_after_newer_attempt(self):

        with self.coordinator.indexing(self.version_id, 2):
            pass

        with self.assertRaises(IndexingAttemptStale):

            with self.coordinator.indexing(self.version_id, 1):
                pass

    def test_allows_repeated_same_attempt(self):

        with self.coordinator.indexing(self.version_id, 2):
            pass

        with self.coordinator.indexing(self.version_id, 2):
            pass

    def test_allows_newer_attempt(self):

        with self.coordinator.indexing(self.version_id, 1):
            pass

        with self.coordinator.indexing(self.version_id, 2):
            pass

        self.assertEqual(
            self.redis.get(
                self.coordinator._attempt_key(self.version_id)
            ),
            "2",
        )

    def test_attempt_marker_has_no_expiration(self):

        with self.coordinator.indexing(self.version_id, 3):
            pass

        key = self.coordinator._attempt_key(self.version_id)

        calls = [
            call
            for call in self.redis.set_calls
            if call["key"] == key
        ]

        self.assertEqual(len(calls), 1)
        self.assertIsNone(calls[0]["ex"])
        self.assertEqual(calls[0]["value"], "3")

    def test_rejects_invalid_attempt_numbers(self):

        for attempt in (0, -1, True):

            with self.subTest(attempt=attempt):

                with self.assertRaises(ValueError):

                    with self.coordinator.indexing(
                        self.version_id,
                        attempt,
                    ):
                        pass

    def test_redis_failure_blocks_attempt_registration(self):

        self.redis.fail_get = True

        with self.assertRaises(IndexingLifecycleUnavailable):

            with self.coordinator.indexing(self.version_id, 1):
                pass

    def test_terminal_marker_blocks_indexing(self):

        with self.coordinator.terminal_cleanup(self.version_id):
            pass

        with self.assertRaises(IndexingVersionTerminal):

            with self.coordinator.indexing(self.version_id, 1):
                pass

    def test_terminal_marker_has_no_expiration(self):

        with self.coordinator.terminal_cleanup(self.version_id):
            pass

        self.assertEqual(len(self.redis.set_calls), 1)

        call = self.redis.set_calls[0]

        self.assertTrue(call["nx"])
        self.assertIsNone(call["ex"])
        self.assertEqual(call["value"], "1")

    def test_cleanup_can_be_retried_after_terminal_marker_exists(self):

        with self.coordinator.terminal_cleanup(self.version_id):
            pass

        key = self.coordinator._terminal_key(self.version_id)

        self.assertIn(key, self.redis.values)

        with self.coordinator.terminal_cleanup(self.version_id):
            self.assertIn(key, self.redis.values)

        self.assertEqual(self.redis.values[key], "1")

    def test_redis_failure_blocks_indexing(self):

        self.redis.fail_exists = True

        with self.assertRaises(IndexingLifecycleUnavailable):

            with self.coordinator.indexing(self.version_id, 1):
                pass

    def test_redis_failure_blocks_terminal_cleanup(self):

        self.redis.fail_set = True

        with self.assertRaises(IndexingLifecycleUnavailable):

            with self.coordinator.terminal_cleanup(self.version_id):
                pass

    def test_cleanup_waits_for_active_indexing(self):

        indexing_entered = Event()
        release_indexing = Event()
        cleanup_started = Event()
        cleanup_entered = Event()

        errors = []

        def index_worker():

            try:

                with self.coordinator.indexing(self.version_id, 1):

                    indexing_entered.set()

                    release_indexing.wait(timeout=3)

            except Exception as exception:
                errors.append(exception)

        def cleanup_worker():

            try:

                cleanup_started.set()

                with self.coordinator.terminal_cleanup(self.version_id):
                    cleanup_entered.set()

            except Exception as exception:
                errors.append(exception)

        indexing_thread = Thread(target=index_worker)
        cleanup_thread = Thread(target=cleanup_worker)

        indexing_thread.start()

        self.assertTrue(indexing_entered.wait(timeout=2))

        cleanup_thread.start()

        self.assertTrue(cleanup_started.wait(timeout=2))

        # Cleanup cannot enter while indexing owns the version lock.
        self.assertFalse(cleanup_entered.wait(timeout=0.1))

        release_indexing.set()

        self.assertTrue(cleanup_entered.wait(timeout=2))

        indexing_thread.join(timeout=2)
        cleanup_thread.join(timeout=2)

        self.assertFalse(indexing_thread.is_alive())
        self.assertFalse(cleanup_thread.is_alive())
        self.assertEqual(errors, [])

    def test_unused_version_locks_are_released(self):

        with self.coordinator.indexing(self.version_id, 1):
            pass

        self.assertNotIn(
            self.version_id,
            self.coordinator._version_locks,
        )

    def test_accepts_durable_redis_configuration(self):

        self.coordinator.verify_durable_configuration()

    def test_rejects_non_durable_redis_configuration(self):

        self.redis.configuration["appendfsync"] = "everysec"

        with self.assertRaises(RuntimeError):
            self.coordinator.verify_durable_configuration()


if __name__ == "__main__":
    unittest.main()
