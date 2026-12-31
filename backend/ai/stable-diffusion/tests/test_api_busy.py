import unittest

from fastapi import HTTPException

import api

from schemas import ImageGenerationRequest
from stable_diffusion_generator import GenerationBusyError


class BusyGenerator:

    def generate(self, **kwargs):
        raise GenerationBusyError(
            "Stable Diffusion is already processing another generation."
        )


class StableDiffusionApiBusyTests(unittest.TestCase):

    def test_generate_image_shouldReturnHttp503WhenGeneratorIsBusy(self):

        missing = object()

        previous_generator = getattr(
            api.app.state,
            "generator",
            missing,
        )

        api.app.state.generator = BusyGenerator()

        try:
            with self.assertRaises(HTTPException) as context:
                api.generate_image(
                    ImageGenerationRequest(
                        prompt="A mountain landscape"
                    )
                )
        finally:
            if previous_generator is missing:
                delattr(api.app.state, "generator")
            else:
                api.app.state.generator = previous_generator

        self.assertEqual(
            503,
            context.exception.status_code,
        )

        self.assertEqual(
            "Stable Diffusion is already processing another generation.",
            context.exception.detail,
        )

        self.assertEqual(
            "GENERATOR_BUSY",
            context.exception.headers["X-StoreApp-Error-Code"],
        )


if __name__ == "__main__":
    unittest.main()