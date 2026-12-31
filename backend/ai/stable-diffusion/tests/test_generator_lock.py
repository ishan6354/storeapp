import threading
import unittest
from unittest.mock import patch

from stable_diffusion_generator import (
    GenerationBusyError,
    StableDiffusionGenerator,
)


class StableDiffusionGeneratorLockTests(unittest.TestCase):

    def setUp(self):
        # Avoid loading model weights. These tests exercise only lock behavior.
        self.generator = StableDiffusionGenerator.__new__(
            StableDiffusionGenerator
        )

        self.generator._lock = threading.Lock()
        self.generator._models = object()
        self.generator._tokenizer = object()
        self.generator._closed = False
        self.generator.device = "cpu"

    def assert_lock_released(self):
        acquired = self.generator._lock.acquire(blocking=False)

        self.assertTrue(
            acquired,
            "The generator lock should have been released."
        )

        if acquired:
            self.generator._lock.release()

    @patch("stable_diffusion_generator.pipeline.generate")
    def test_generate_releases_lock_after_success(self, mock_generate):
        expected_result = object()
        mock_generate.return_value = expected_result

        result = self.generator.generate(
            prompt="A mountain landscape"
        )

        self.assertIs(expected_result, result)
        mock_generate.assert_called_once()
        self.assert_lock_released()

    @patch("stable_diffusion_generator.pipeline.generate")
    def test_generate_releases_lock_after_inference_failure(
        self,
        mock_generate,
    ):
        mock_generate.side_effect = RuntimeError(
            "Simulated inference failure."
        )

        with self.assertRaisesRegex(
            RuntimeError,
            "Simulated inference failure",
        ):
            self.generator.generate(
                prompt="A mountain landscape"
            )

        mock_generate.assert_called_once()
        self.assert_lock_released()

    @patch("stable_diffusion_generator.pipeline.generate")
    def test_concurrent_generation_is_rejected_immediately(
        self,
        mock_generate,
    ):
        inference_started = threading.Event()
        allow_inference_to_finish = threading.Event()

        expected_result = object()
        worker_results = []
        worker_errors = []

        def simulated_inference(**kwargs):
            inference_started.set()

            if not allow_inference_to_finish.wait(timeout=5):
                raise TimeoutError(
                    "Test did not release the simulated inference."
                )

            return expected_result

        mock_generate.side_effect = simulated_inference

        def run_first_generation():
            try:
                result = self.generator.generate(
                    prompt="First generation"
                )
                worker_results.append(result)
            except Exception as exception:
                worker_errors.append(exception)

        worker = threading.Thread(
            target=run_first_generation,
            name="stable-diffusion-test-worker",
        )

        worker.start()

        try:
            self.assertTrue(
                inference_started.wait(timeout=3),
                "The first inference did not start."
            )

            # The first request owns the lock.
            # A second request must be rejected without waiting.
            with self.assertRaises(GenerationBusyError):
                self.generator.generate(
                    prompt="Second generation"
                )

        finally:
            allow_inference_to_finish.set()
            worker.join(timeout=6)

        self.assertFalse(
            worker.is_alive(),
            "The first inference thread did not finish."
        )

        self.assertEqual([], worker_errors)
        self.assertEqual([expected_result], worker_results)

        # The second request must never reach pipeline.generate().
        mock_generate.assert_called_once()

        self.assert_lock_released()


if __name__ == "__main__":
    unittest.main()