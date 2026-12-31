import logging
import os
import secrets
import time

from contextlib import asynccontextmanager
from io import BytesIO
from pathlib import Path

import torch

from fastapi import FastAPI, HTTPException
from fastapi.responses import Response

from PIL import Image

from stable_diffusion_generator import GenerationBusyError, StableDiffusionGenerator

from schemas import (
    HealthResponse,
    ImageGenerationRequest,
)


# ============================================================
# LOGGING
# ============================================================

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)

logger = logging.getLogger(__name__)


# ============================================================
# MODEL CONFIGURATION
# ============================================================

SOURCE_DIRECTORY = Path(__file__).resolve().parent

DEFAULT_MODEL_DIRECTORY = SOURCE_DIRECTORY / "data"

CHECKPOINT_FILENAME = "v1-5-pruned-emaonly.safetensors"
VOCAB_FILENAME = "vocab.json"
MERGES_FILENAME = "merges.txt"


def resolve_model_directory() -> Path:
    """
    Resolve model assets for local and Docker execution.

    Local:
        E:/storeapp/ai/stable-diffusion/data

    Docker:
        /models/stable-diffusion
    """

    model_directory = Path(
        os.getenv(
            "SD_MODEL_DIR",
            str(DEFAULT_MODEL_DIRECTORY),
        )
    ).expanduser()

    return model_directory.resolve()


# ============================================================
# MODEL LIFECYCLE
# ============================================================

@asynccontextmanager
async def lifespan(app: FastAPI):
    """
    Load Stable Diffusion once when the API starts.

    The persistent generator is reused across requests.
    """

    model_directory = resolve_model_directory()

    checkpoint_path = model_directory / CHECKPOINT_FILENAME
    vocab_path = model_directory / VOCAB_FILENAME
    merges_path = model_directory / MERGES_FILENAME

    device = os.getenv("SD_DEVICE", "auto")

    logger.info("Initializing Stable Diffusion service.")
    logger.info("Model directory: %s", model_directory)
    logger.info("Requested device: %s", device)

    for description, path in (
        ("Model checkpoint", checkpoint_path),
        ("Tokenizer vocabulary", vocab_path),
        ("Tokenizer merges", merges_path),
    ):

        if not path.is_file():
            raise RuntimeError(
                f"{description} not found: {path}"
            )

    generator = None

    try:

        generator = StableDiffusionGenerator(
            checkpoint_path=checkpoint_path,
            vocab_path=vocab_path,
            merges_path=merges_path,
            device=device,
        )

        app.state.generator = generator

        logger.info(
            "Stable Diffusion initialized successfully. Device: %s",
            generator.device,
        )

        yield

    except Exception:
        logger.exception(
            "Stable Diffusion service initialization or execution failed."
        )
        raise

    finally:

        app.state.generator = None

        if generator is not None:

            try:
                generator.close()

            except Exception:
                logger.exception(
                    "Failed to close Stable Diffusion generator cleanly."
                )

        logger.info("Stable Diffusion service shut down.")


# ============================================================
# FASTAPI APPLICATION
# ============================================================

app = FastAPI(
    title="StoreApp Stable Diffusion",
    description=(
        "Text-to-image generation using Stable Diffusion 1.5. "
        "Generated images are returned as temporary PNG previews."
    ),
    version="1.0.0",
    lifespan=lifespan,
)


# ============================================================
# HEALTH CHECK
# ============================================================

@app.get(
    "/health",
    response_model=HealthResponse,
    tags=["Health"],
)
def health_check():

    generator = getattr(
        app.state,
        "generator",
        None,
    )

    return HealthResponse(
        status="alive",
        model_loaded=generator is not None,
        device=(
            str(generator.device)
            if generator is not None
            else "not-loaded"
        ),
    )


# ============================================================
# READINESS CHECK
# ============================================================

@app.get(
    "/ready",
    response_model=HealthResponse,
    tags=["Health"],
)
def readiness_check():

    generator = getattr(
        app.state,
        "generator",
        None,
    )

    if generator is None:
        raise HTTPException(
            status_code=503,
            detail="Stable Diffusion model is not ready.",
        )

    return HealthResponse(
        status="ready",
        model_loaded=True,
        device=str(generator.device),
    )


# ============================================================
# TEXT-TO-IMAGE GENERATION
# ============================================================

@app.post(
    "/api/v1/stable-diffusion/generate",
    tags=["Generation"],
    responses={
        200: {
            "description": "Generated PNG preview.",
            "content": {
                "image/png": {},
            },
        },
        400: {
            "description": "Invalid generation request.",
        },
        503: {
            "description": "Model unavailable or GPU memory exhausted.",
        },
    },
)
def generate_image(request: ImageGenerationRequest):

    generator = getattr(
        app.state,
        "generator",
        None,
    )

    if generator is None:
        raise HTTPException(
            status_code=503,
            detail="Stable Diffusion model is not ready.",
        )

    # --------------------------------------------------------
    # VALIDATE PROMPT
    # --------------------------------------------------------

    prompt = request.prompt.strip()
    negative_prompt = request.negative_prompt.strip()

    if not prompt:
        raise HTTPException(
            status_code=400,
            detail="Prompt cannot be empty.",
        )

    # Generate a reproducible seed when one is not supplied.
    seed = (
        request.seed
        if request.seed is not None
        else secrets.randbits(63)
    )

    # --------------------------------------------------------
    # RUN GENERATION
    # --------------------------------------------------------

    try:

        logger.info(
            "Starting image generation. Steps: %s, Seed: %s",
            request.num_inference_steps,
            seed,
        )

        start_time = time.perf_counter()

        # StableDiffusionGenerator internally serializes
        # requests using its own thread lock.
        generated_image = generator.generate(
            prompt=prompt,
            uncond_prompt=negative_prompt,
            do_cfg=request.classifier_free_guidance,
            cfg_scale=request.guidance_scale,
            steps=request.num_inference_steps,
            seed=seed,
            show_progress=False,
        )

        generation_time = time.perf_counter() - start_time

        # Validate the generator output.
        if generated_image.shape != (512, 512, 3):
            raise RuntimeError(
                f"Unexpected generated image shape: "
                f"{generated_image.shape}"
            )

        # ----------------------------------------------------
        # ENCODE IMAGE INTO PNG BYTES
        # ----------------------------------------------------

        with BytesIO() as buffer:

            with Image.fromarray(generated_image) as image:
                image.save(
                    buffer,
                    format="PNG",
                )

            png_bytes = buffer.getvalue()

        logger.info(
            "Image generation completed in %.3f seconds.",
            generation_time,
        )

        # Return bytes to the caller.
        # No permanent file or StoreApp object is created here.
        return Response(
            content=png_bytes,
            media_type="image/png",
            headers={
                "Content-Disposition": 'inline; filename="preview.png"',
                "Cache-Control": "no-store",
                "X-Content-Type-Options": "nosniff",
                "X-Generation-Time-Seconds": f"{generation_time:.3f}",
                "X-Generation-Seed": str(seed),
                "X-Image-Width": "512",
                "X-Image-Height": "512",
            },
        )

    except GenerationBusyError as exception:

        logger.info(
            "Rejecting generation request because the generator is busy."
        )

        raise HTTPException(
            status_code=503,
            detail=str(exception),
            headers={
                "X-StoreApp-Error-Code": "GENERATOR_BUSY",
            },
        )

    except ValueError as exception:

        raise HTTPException(
            status_code=400,
            detail=str(exception),
        )

    except torch.cuda.OutOfMemoryError:

        logger.exception(
            "CUDA ran out of memory during image generation."
        )

        if torch.cuda.is_available():
            torch.cuda.empty_cache()

        raise HTTPException(
            status_code=503,
            detail="Insufficient GPU memory for image generation.",
        )

    except Exception:

        logger.exception(
            "Stable Diffusion image generation failed."
        )

        raise HTTPException(
            status_code=500,
            detail="Image generation failed.",
        )
