import time
import unittest

from dataclasses import replace

from concurrent.futures import ThreadPoolExecutor
from threading import Barrier
from uuid import uuid4

import redis

from services.ai_usage_accounting import (
    AiUsageAccountingService,
    USAGE_STREAM_KEY,
    USAGE_EXPIRY_INDEX_KEY,
    TOKEN_SCALE,
    UsageBudgetExceeded,
    UsageIdempotencyConflict,
    UsageReservationStateError,
)

from services.ai_usage_models import UsageOperationContext


REDIS_URL = "redis://localhost:6381/0"


class AiUsageAccountingRedisTests(unittest.TestCase):

    @classmethod
    def setUpClass(cls):

        cls.redis = redis.Redis.from_url(
            REDIS_URL,
            decode_responses=True,
            socket_connect_timeout=2,
            socket_timeout=5,
        )

        cls.redis.ping()

    @classmethod
    def tearDownClass(cls):
        cls.redis.close()

    def setUp(self):

        self.service = AiUsageAccountingService(
            client=self.redis,
            reservation_ttl_ms=180000,
        )

        self.reservation_keys = set()

        # This is a dedicated test Redis instance.
        # Remove stale expiry-index entries from previous test runs.
        self.redis.delete(USAGE_EXPIRY_INDEX_KEY)

        self.provider = "OPENAI"
        self.usage_family = "EMBEDDING"

        self.owner_id = str(uuid4())

        self.context = UsageOperationContext(
            owner_id=self.owner_id,
            operation_id=str(uuid4()),
            operation_type="DOCUMENT_INDEXING",
            ai_job_id=str(uuid4()),
            index_version_id=str(uuid4()),
            job_attempt_number=1,
        )

        self.global_key = self.service._bucket_key(
            self.provider,
            self.usage_family,
            "GLOBAL",
        )

        self.user_key = self.service._bucket_key(
            self.provider,
            self.usage_family,
            "USER",
            self.owner_id,
        )

        self.set_bucket(self.global_key, 1000)
        self.set_bucket(self.user_key, 1000)

    def tearDown(self):
        self.redis.delete(
            self.global_key,
            self.user_key,
        )

        if self.reservation_keys:
            self.redis.zrem(
                USAGE_EXPIRY_INDEX_KEY,
                *self.reservation_keys,
            )

    def set_bucket(self, key, capacity_tokens, available_tokens=None):

        if available_tokens is None:
            available_tokens = capacity_tokens

        self.redis.delete(key)

        self.redis.hset(
            key,
            mapping={
                "capacity_micros": capacity_tokens * TOKEN_SCALE,
                "available_micros": available_tokens * TOKEN_SCALE,
                "refill_micros_per_second": 0,
                "updated_at_ms": int(time.time() * 1000),
                "enabled": "1",
            },
        )

    def available_tokens(self, key):

        value = self.redis.hget(key, "available_micros")

        return int(value) // TOKEN_SCALE

    def expire_reservation(self, reservation):

        seconds, microseconds = self.redis.time()

        expired_at_ms = (
            int(seconds) * 1000
            + int(microseconds) // 1000
            - 1
        )

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.redis.hset(
            reservation_key,
            "expires_at_ms",
            expired_at_ms,
        )

        self.redis.zadd(
            USAGE_EXPIRY_INDEX_KEY,
            {reservation.idempotency_key: expired_at_ms},
        )

    def reserve(
            self,
            tokens,
            idempotency_key=None,
            context=None,
            provider_attempt_number=1,
    ):

        key = idempotency_key or str(uuid4())

        reservation = self.service.reserve(
            context or self.context,
            provider=self.provider,
            model="text-embedding-3-small",
            usage_family=self.usage_family,
            reserved_tokens=tokens,
            idempotency_key=key,
            provider_attempt_number=provider_attempt_number,
        )

        self.reservation_keys.add(key)

        return reservation

    def test_reserves_global_and_user_tokens_atomically(self):

        reservation = self.reserve(50)

        self.assertTrue(reservation.created)

        self.assertEqual(
            self.available_tokens(self.global_key),
            950,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            950,
        )

    def test_repeated_idempotency_key_does_not_charge_twice(self):

        key = str(uuid4())

        first = self.reserve(50, idempotency_key=key)
        second = self.reserve(50, idempotency_key=key)

        self.assertTrue(first.created)
        self.assertFalse(second.created)

        self.assertEqual(
            first.reservation_id,
            second.reservation_id,
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            950,
        )

    def test_idempotency_conflict_is_rejected(self):

        key = str(uuid4())

        self.reserve(50, idempotency_key=key)

        with self.assertRaises(UsageIdempotencyConflict):
            self.reserve(60, idempotency_key=key)

        self.assertEqual(
            self.available_tokens(self.global_key),
            950,
        )

    def test_job_metadata_changes_are_rejected_for_existing_key(self):

        changed_contexts = [
            replace(self.context, ai_job_id=str(uuid4())),
            replace(self.context, index_version_id=str(uuid4())),
            replace(self.context, job_attempt_number=2),
        ]

        for changed_context in changed_contexts:

            with self.subTest(context=changed_context):
                key = str(uuid4())

                self.reserve(10, idempotency_key=key)

                with self.assertRaises(UsageIdempotencyConflict):
                    self.reserve(
                        10,
                        idempotency_key=key,
                        context=changed_context,
                    )

    def test_provider_attempt_change_is_rejected_for_existing_key(self):

        key = str(uuid4())

        self.reserve(
            10,
            idempotency_key=key,
            provider_attempt_number=1,
        )

        with self.assertRaises(UsageIdempotencyConflict):
            self.reserve(
                10,
                idempotency_key=key,
                provider_attempt_number=2,
            )
    def test_expired_reservation_becomes_uncertain_without_refund(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)

        recovered = self.service.recover_expired_reservations()

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.assertEqual(recovered, 1)

        self.assertEqual(
            self.redis.hget(reservation_key, "status"),
            "UNCERTAIN",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            960,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            960,
        )

        self.assertIsNone(
            self.redis.zscore(
                USAGE_EXPIRY_INDEX_KEY,
                reservation.idempotency_key,
            )
        )

    def test_repeated_recovery_does_not_transition_twice(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)

        first_recovery = self.service.recover_expired_reservations()
        second_recovery = self.service.recover_expired_reservations()

        self.assertEqual(first_recovery, 1)
        self.assertEqual(second_recovery, 0)

        entries = self.redis.xrange(USAGE_STREAM_KEY)

        matching_events = [
            fields["event_type"]
            for _, fields in entries
            if fields.get("reservation_id") == reservation.reservation_id
        ]

        self.assertEqual(
            matching_events,
            ["RESERVED", "UNCERTAIN"],
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            960,
        )

    def test_admin_reconciliation_reconstructs_and_settles_uncertain_reservation(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)

        self.assertEqual(
            self.service.recover_expired_reservations(),
            1,
        )

        result = self.service.reconcile_uncertain_reservation(
            reservation_id=reservation.reservation_id,
            idempotency_key=reservation.idempotency_key,
            actual_input_tokens=25,
            actual_output_tokens=0,
            provider_request_id="admin-reconciliation-request",
        )

        self.assertEqual(result, "SETTLED")

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "status"),
            "SETTLED",
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "actual_input_tokens"),
            "25",
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "actual_output_tokens"),
            "0",
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "provider_request_id"),
            "admin-reconciliation-request",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            975,
        )

    def test_admin_reconciliation_identical_retry_does_not_charge_twice(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)
        self.service.recover_expired_reservations()

        arguments = {
            "reservation_id": reservation.reservation_id,
            "idempotency_key": reservation.idempotency_key,
            "actual_input_tokens": 25,
            "actual_output_tokens": 0,
            "provider_request_id": "admin-retry-request",
        }

        first = self.service.reconcile_uncertain_reservation(**arguments)
        second = self.service.reconcile_uncertain_reservation(**arguments)

        self.assertEqual(first, "SETTLED")
        self.assertEqual(second, "ALREADY_SETTLED")

        self.assertEqual(
            self.available_tokens(self.global_key),
            975,
        )

    def test_admin_reconciliation_rejects_same_total_with_different_breakdown(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)
        self.service.recover_expired_reservations()

        self.service.reconcile_uncertain_reservation(
            reservation_id=reservation.reservation_id,
            idempotency_key=reservation.idempotency_key,
            actual_input_tokens=25,
            actual_output_tokens=0,
            provider_request_id="same-total-request",
        )

        with self.assertRaises(UsageReservationStateError):
            self.service.reconcile_uncertain_reservation(
                reservation_id=reservation.reservation_id,
                idempotency_key=reservation.idempotency_key,
                actual_input_tokens=20,
                actual_output_tokens=5,
                provider_request_id="same-total-request",
            )

        self.assertEqual(
            self.available_tokens(self.global_key),
            975,
        )

    def test_admin_reconciliation_rejects_wrong_reservation_id(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)
        self.service.recover_expired_reservations()

        with self.assertRaises(UsageIdempotencyConflict):
            self.service.reconcile_uncertain_reservation(
                reservation_id=str(uuid4()),
                idempotency_key=reservation.idempotency_key,
                actual_input_tokens=25,
                actual_output_tokens=0,
            )

    def test_admin_reconciliation_rejects_reserved_reservation(self):

        reservation = self.reserve(40)

        with self.assertRaises(UsageReservationStateError):
            self.service.reconcile_uncertain_reservation(
                reservation_id=reservation.reservation_id,
                idempotency_key=reservation.idempotency_key,
                actual_input_tokens=25,
                actual_output_tokens=0,
            )

    def test_late_settlement_reconciles_uncertain_reservation(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)

        self.assertEqual(
            self.service.recover_expired_reservations(),
            1,
        )

        self.service.settle(
            reservation,
            actual_input_tokens=25,
            actual_output_tokens=0,
            provider_request_id="late-settlement-test",
        )

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "status"),
            "SETTLED",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            975,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            975,
        )

        # A repeated settlement must not reconcile twice.
        self.service.settle(
            reservation,
            actual_input_tokens=25,
            actual_output_tokens=0,
            provider_request_id="late-settlement-test",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            975,
        )

    def test_concurrent_recovery_and_settlement_reconcile_once(self):

        reservation = self.reserve(40)
        self.expire_reservation(reservation)

        barrier = Barrier(2)

        def recover():
            barrier.wait()
            return self.service.recover_expired_reservations()

        def settle():
            barrier.wait()

            return self.service.settle(
                reservation,
                actual_input_tokens=25,
                actual_output_tokens=0,
                provider_request_id="concurrent-settlement-test",
            )

        with ThreadPoolExecutor(max_workers=2) as executor:

            recovery_future = executor.submit(recover)
            settlement_future = executor.submit(settle)

            recovered = recovery_future.result()
            settlement_future.result()

        self.assertIn(recovered, {0, 1})

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "status"),
            "SETTLED",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            975,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            975,
        )
    def test_user_budget_exhaustion_does_not_charge_global_bucket(self):

        self.set_bucket(self.user_key, 20)

        with self.assertRaises(UsageBudgetExceeded):
            self.reserve(30)

        self.assertEqual(
            self.available_tokens(self.global_key),
            1000,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            20,
        )

    def test_missing_bucket_fails_closed(self):

        self.redis.delete(self.user_key)

        from services.ai_usage_accounting import UsageBudgetUnavailable

        with self.assertRaises(UsageBudgetUnavailable):
            self.reserve(10)

        self.assertEqual(
            self.available_tokens(self.global_key),
            1000,
        )

    def test_disabled_bucket_fails_closed(self):

        self.redis.hset(self.user_key, "enabled", "0")

        from services.ai_usage_accounting import UsageBudgetDisabled

        with self.assertRaises(UsageBudgetDisabled):
            self.reserve(10)

        self.assertEqual(
            self.available_tokens(self.global_key),
            1000,
        )

    def test_settlement_refunds_unused_tokens(self):

        reservation = self.reserve(50)

        self.service.settle(
            reservation,
            actual_input_tokens=30,
            actual_output_tokens=0,
            provider_request_id="request-settlement-test",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            970,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            970,
        )

    def test_release_refunds_entire_reservation(self):

        reservation = self.reserve(40)

        self.service.release(reservation)

        self.assertEqual(
            self.available_tokens(self.global_key),
            1000,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            1000,
        )

    def test_uncertain_reservation_persists_provider_request_id(self):

        reservation = self.reserve(40)

        self.service.mark_uncertain(
            reservation,
            provider_request_id="uncertain-request-123",
        )

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "provider_request_id"),
            "uncertain-request-123",
        )

    def test_existing_uncertain_reservation_can_be_enriched_with_request_id(self):

        reservation = self.reserve(40)

        self.service.mark_uncertain(reservation)
        self.service.mark_uncertain(
            reservation,
            provider_request_id="late-request-id-123",
        )

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "provider_request_id"),
            "late-request-id-123",
        )

    def test_uncertain_reconciliation_rejects_conflicting_provider_request_id(self):

        reservation = self.reserve(40)

        self.service.mark_uncertain(
            reservation,
            provider_request_id="original-provider-request",
        )

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        with self.assertRaises(UsageReservationStateError):
            self.service.reconcile_uncertain_reservation(
                reservation_id=reservation.reservation_id,
                idempotency_key=reservation.idempotency_key,
                actual_input_tokens=25,
                actual_output_tokens=0,
                provider_request_id="different-provider-request",
            )

        self.assertEqual(
            self.redis.hget(reservation_key, "provider_request_id"),
            "original-provider-request",
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "status"),
            "UNCERTAIN",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            960,
        )

    def test_uncertain_reconciliation_preserves_existing_provider_request_id_when_omitted(self):

        reservation = self.reserve(40)

        self.service.mark_uncertain(
            reservation,
            provider_request_id="original-provider-request",
        )

        result = self.service.reconcile_uncertain_reservation(
            reservation_id=reservation.reservation_id,
            idempotency_key=reservation.idempotency_key,
            actual_input_tokens=25,
            actual_output_tokens=0,
        )

        reservation_key = self.service._reservation_key(
            reservation.idempotency_key
        )

        self.assertEqual(result, "SETTLED")

        self.assertEqual(
            self.redis.hget(reservation_key, "provider_request_id"),
            "original-provider-request",
        )

        self.assertEqual(
            self.redis.hget(reservation_key, "status"),
            "SETTLED",
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            975,
        )

    def test_uncertain_outcome_does_not_refund_tokens(self):

        reservation = self.reserve(40)

        self.service.mark_uncertain(reservation)

        self.assertEqual(
            self.available_tokens(self.global_key),
            960,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            960,
        )

    def test_settlement_overrun_creates_token_debt(self):

        # Start with exactly enough tokens for the reservation.
        self.set_bucket(self.global_key, 10)
        self.set_bucket(self.user_key, 10)

        reservation = self.reserve(10)

        self.service.settle(
            reservation,
            actual_input_tokens=100,
            actual_output_tokens=0,
        )

        self.assertEqual(
            self.available_tokens(self.global_key),
            -90,
        )

        self.assertEqual(
            self.available_tokens(self.user_key),
            -90,
        )

    def test_terminal_reservation_cannot_be_released(self):

        reservation = self.reserve(20)

        self.service.settle(
            reservation,
            actual_input_tokens=10,
            actual_output_tokens=0,
        )

        with self.assertRaises(UsageReservationStateError):
            self.service.release(reservation)

    def test_reservation_and_settlement_publish_stream_events(self):

        reservation = self.reserve(25)

        self.service.settle(
            reservation,
            actual_input_tokens=15,
            actual_output_tokens=0,
        )

        entries = self.redis.xrange(USAGE_STREAM_KEY)

        matching = [
            fields
            for _, fields in entries
            if fields.get("reservation_id") == reservation.reservation_id
        ]

        self.assertEqual(len(matching), 2)

        self.assertEqual(
            [entry["event_type"] for entry in matching],
            ["RESERVED", "SETTLED"],
        )

    def test_concurrent_reservations_never_exceed_global_balance(self):

        self.set_bucket(self.global_key, 100)

        contexts = [
            UsageOperationContext(
                owner_id=str(uuid4()),
                operation_id=str(uuid4()),
                operation_type="IMAGE_SEARCH",
            )
            for _ in range(10)
        ]

        for context in contexts:

            user_key = self.service._bucket_key(
                self.provider,
                self.usage_family,
                "USER",
                context.owner_id,
            )

            self.set_bucket(user_key, 100)

        def reserve_for_context(context):

            try:
                return self.service.reserve(
                    context,
                    provider=self.provider,
                    model="text-embedding-3-small",
                    usage_family=self.usage_family,
                    reserved_tokens=20,
                    idempotency_key=str(uuid4()),
                )

            except UsageBudgetExceeded:
                return None

        with ThreadPoolExecutor(max_workers=10) as executor:
            results = list(
                executor.map(reserve_for_context, contexts)
            )

        successful = [
            result for result in results
            if result is not None
        ]

        self.assertEqual(len(successful), 5)

        self.assertEqual(
            self.available_tokens(self.global_key),
            0,
        )


if __name__ == "__main__":
    unittest.main()