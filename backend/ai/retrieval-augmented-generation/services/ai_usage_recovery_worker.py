import asyncio
import logging

from services.ai_usage_accounting import AiUsageAccountingService


logger = logging.getLogger(__name__)


class AiUsageRecoveryWorker:
    """
    Periodically recovers expired AI provider reservations.

    Redis operations run in a worker thread to avoid blocking
    FastAPI's asynchronous event loop.
    """

    def __init__(
            self,
            accounting_service: AiUsageAccountingService,
            interval_seconds: float = 30.0,
            batch_size: int = 100,
    ):

        if (
            isinstance(interval_seconds, bool)
            or not isinstance(interval_seconds, (int, float))
            or interval_seconds <= 0
        ):
            raise ValueError("Recovery interval must be positive.")

        if (
            isinstance(batch_size, bool)
            or not isinstance(batch_size, int)
            or not 1 <= batch_size <= 1000
        ):
            raise ValueError(
                "Recovery batch size must be between 1 and 1000."
            )

        self.accounting_service = accounting_service
        self.interval_seconds = float(interval_seconds)
        self.batch_size = batch_size

        self._stop_event = asyncio.Event()
        self._task: asyncio.Task | None = None

    def start(self) -> None:
        """Start the recovery loop."""

        if self._task is not None and not self._task.done():
            raise RuntimeError("Recovery worker is already running.")

        self._stop_event = asyncio.Event()

        self._task = asyncio.create_task(
            self._run(),
            name="ai-usage-reservation-recovery",
        )

        logger.info("AI usage reservation recovery worker started.")

    async def _run(self) -> None:

        while not self._stop_event.is_set():

            try:
                recovered = await asyncio.to_thread(
                    self.accounting_service.recover_expired_reservations,
                    self.batch_size,
                )

                if recovered:
                    logger.warning(
                        "Recovered %s expired AI reservations.",
                        recovered,
                    )

            except Exception:
                logger.exception(
                    "AI reservation recovery cycle failed. "
                    "The next cycle will retry."
                )

            try:
                await asyncio.wait_for(
                    self._stop_event.wait(),
                    timeout=self.interval_seconds,
                )

            except asyncio.TimeoutError:
                continue

    async def stop(self) -> None:
        """Stop the worker and wait for its current cycle."""

        if self._task is None:
            return

        self._stop_event.set()

        try:
            await self._task
        finally:
            self._task = None

        logger.info("AI usage reservation recovery worker stopped.")