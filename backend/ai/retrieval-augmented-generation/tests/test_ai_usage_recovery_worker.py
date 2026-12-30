import asyncio
import unittest

from threading import Event, Lock

from services.ai_usage_recovery_worker import AiUsageRecoveryWorker


class FakeAccountingService:

    def __init__(self, fail_first=False):

        self.calls = []
        self.lock = Lock()

        self.first_call = Event()
        self.second_call = Event()

        self.fail_first = fail_first

    def recover_expired_reservations(self, batch_size):

        with self.lock:
            self.calls.append(batch_size)
            call_number = len(self.calls)

        self.first_call.set()

        if call_number >= 2:
            self.second_call.set()

        if self.fail_first and call_number == 1:
            raise RuntimeError("Simulated Redis failure.")

        return 1


class AiUsageRecoveryWorkerTests(unittest.IsolatedAsyncioTestCase):

    async def wait_for_thread_event(self, event, timeout=2):

        return await asyncio.to_thread(event.wait, timeout)

    async def test_worker_runs_recovery_immediately(self):

        service = FakeAccountingService()

        worker = AiUsageRecoveryWorker(
            accounting_service=service,
            interval_seconds=60,
            batch_size=17,
        )

        worker.start()

        self.assertTrue(
            await self.wait_for_thread_event(service.first_call)
        )

        await worker.stop()

        self.assertEqual(service.calls, [17])

    async def test_worker_retries_after_recovery_failure(self):

        service = FakeAccountingService(fail_first=True)

        worker = AiUsageRecoveryWorker(
            accounting_service=service,
            interval_seconds=0.01,
            batch_size=25,
        )

        worker.start()

        try:
            self.assertTrue(
                await self.wait_for_thread_event(
                    service.second_call
                )
            )

        finally:
            await worker.stop()

        self.assertGreaterEqual(len(service.calls), 2)
        self.assertEqual(service.calls[0], 25)
        self.assertEqual(service.calls[1], 25)

    async def test_worker_stops_without_waiting_for_interval(self):

        service = FakeAccountingService()

        worker = AiUsageRecoveryWorker(
            accounting_service=service,
            interval_seconds=60,
        )

        worker.start()

        self.assertTrue(
            await self.wait_for_thread_event(service.first_call)
        )

        await asyncio.wait_for(
            worker.stop(),
            timeout=1,
        )

        self.assertEqual(len(service.calls), 1)

    async def test_worker_rejects_duplicate_start(self):

        service = FakeAccountingService()

        worker = AiUsageRecoveryWorker(
            accounting_service=service,
            interval_seconds=60,
        )

        worker.start()

        try:
            with self.assertRaises(RuntimeError):
                worker.start()

        finally:
            await worker.stop()

    async def test_worker_can_restart_after_stopping(self):

        service = FakeAccountingService()

        worker = AiUsageRecoveryWorker(
            accounting_service=service,
            interval_seconds=60,
        )

        worker.start()

        self.assertTrue(
            await self.wait_for_thread_event(service.first_call)
        )

        await worker.stop()

        previous_calls = len(service.calls)

        service.first_call.clear()

        worker.start()

        try:
            self.assertTrue(
                await self.wait_for_thread_event(service.first_call)
            )

        finally:
            await worker.stop()

        self.assertEqual(len(service.calls), previous_calls + 1)

    def test_rejects_invalid_interval(self):

        service = FakeAccountingService()

        with self.assertRaises(ValueError):
            AiUsageRecoveryWorker(
                accounting_service=service,
                interval_seconds=0,
            )

    def test_rejects_invalid_batch_size(self):

        service = FakeAccountingService()

        for batch_size in (0, -1, 1001, True):

            with self.subTest(batch_size=batch_size):

                with self.assertRaises(ValueError):
                    AiUsageRecoveryWorker(
                        accounting_service=service,
                        batch_size=batch_size,
                    )


if __name__ == "__main__":
    unittest.main()