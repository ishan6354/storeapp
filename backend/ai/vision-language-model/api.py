import logging
import os
import threading

from contextlib import asynccontextmanager
from io import BytesIO
from pathlib import Path

from fastapi import (
    FastAPI,
    File,
    Form,
    HTTPException,
    UploadFile
)

from PIL import Image, UnidentifiedImageError

from inference import PaliGemmaInference

from schemas import (
    HealthResponse,
    ImageAnalysisResponse
)


# ============================================================
# CONFIGURATION
# ============================================================

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s"
)

logger = logging.getLogger(__name__)

MAX_IMAGE_SIZE_BYTES = 10 * 1024 * 1024

# ============================================================
# MODEL PATH CONFIGURATION
# ============================================================

def resolve_default_model_path() -> Path:
    """
    Resolve the model directory in both local and Docker environments.

    Local:
        E:/storeapp/models/vlm/paligemma-3b-pt-224-fp16

    Docker:
        /models/vlm/paligemma-3b-pt-224-fp16
    """

    docker_model_path = Path(
        "/models/vlm/paligemma-3b-pt-224-fp16"
    )

    # Prefer the Docker-mounted model directory when available.
    if docker_model_path.parent.is_dir():
        return docker_model_path

    # Otherwise, search upward from the source file for StoreApp.
    source_file = Path(__file__).resolve()

    for parent in source_file.parents:

        candidate = (
            parent
            / "models"
            / "vlm"
            / "paligemma-3b-pt-224-fp16"
        )

        if candidate.is_dir():
            return candidate

    return docker_model_path


DEFAULT_MODEL_PATH = resolve_default_model_path()


# ============================================================
# MODEL LIFECYCLE
# ============================================================

@asynccontextmanager
async def lifespan(app: FastAPI):
    """
    Load PaliGemma once when the API starts.

    The same model instance is reused across requests.
    """

    model_path = Path(
        os.getenv("MODEL_PATH", str(DEFAULT_MODEL_PATH))
    ).expanduser()

    logger.info("Initializing PaliGemma.")
    logger.info("Model directory: %s", model_path)

    if not model_path.is_dir():
        raise RuntimeError(
            f"Model directory does not exist: {model_path}"
        )

    if not (model_path / "config.json").is_file():
        raise RuntimeError(
            f"Model configuration not found: {model_path}"
        )

    weight_files = list(model_path.glob("*.safetensors"))

    if not weight_files:
        raise RuntimeError(
            f"No Safetensors weights found in {model_path}"
        )

    try:
        app.state.inference_service = PaliGemmaInference(
            str(model_path)
        )

        logger.info(
            "PaliGemma loaded successfully. Device: %s",
            app.state.inference_service.device
        )

    except Exception:
        logger.exception("PaliGemma initialization failed.")
        raise

    yield

    app.state.inference_service = None

    logger.info("PaliGemma service shut down.")


# ============================================================
# FASTAPI APPLICATION
# ============================================================

app = FastAPI(
    title="StoreApp Vision Language Model",
    description=(
        "Image analysis and visual question answering "
        "powered by PaliGemma."
    ),
    version="1.0.0",
    lifespan=lifespan
)

# Prevent simultaneous requests from executing model inference.
app.state.inference_lock = threading.Lock()


# ============================================================
# HEALTH CHECK
# ============================================================

@app.get(
    "/health",
    response_model=HealthResponse,
    tags=["Health"]
)
def health_check():
    """
    Liveness check.

    Returns HTTP 200 when the API process is running,
    even if model initialization has not completed.
    """

    inference_service = getattr(
        app.state,
        "inference_service",
        None
    )

    return HealthResponse(
        status="alive",
        model_loaded=inference_service is not None,
        device=(
            str(inference_service.device)
            if inference_service is not None
            else "not-loaded"
        )
    )


# ============================================================
# READINESS CHECK
# ============================================================

@app.get(
    "/ready",
    response_model=HealthResponse,
    tags=["Health"]
)
def readiness_check():
    """
    Readiness check.

    Returns HTTP 200 only when PaliGemma is loaded.
    """

    inference_service = getattr(
        app.state,
        "inference_service",
        None
    )

    if inference_service is None:
        raise HTTPException(
            status_code=503,
            detail="PaliGemma model is not ready."
        )

    return HealthResponse(
        status="ready",
        model_loaded=True,
        device=str(inference_service.device)
    )


# ============================================================
# IMAGE ANALYSIS
# ============================================================

@app.post(
    "/api/v1/vlm/generate",
    response_model=ImageAnalysisResponse,
    tags=["Inference"]
)
@app.post(
    "/analyze",
    response_model=ImageAnalysisResponse,
    include_in_schema=False
)
def analyze_image(
    image: UploadFile = File(...),

    prompt: str = Form(
        ...,
        min_length=1,
        max_length=2000
    ),

    max_tokens_to_generate: int = Form(
        default=100,
        ge=1,
        le=256
    ),

    temperature: float = Form(
        default=0.8,
        gt=0,
        le=2
    ),

    top_p: float = Form(
        default=0.9,
        gt=0,
        le=1
    ),

    do_sample: bool = Form(default=False)
):
    """
    Accept an image and prompt.

    Run inference using the already-loaded PaliGemma model.

    Return the generated answer and generation duration.
    """

    inference_service = getattr(
        app.state,
        "inference_service",
        None
    )

    if inference_service is None:
        raise HTTPException(
            status_code=503,
            detail="PaliGemma model is not ready."
        )

    # --------------------------------------------------------
    # VALIDATE PROMPT
    # --------------------------------------------------------

    prompt = prompt.strip()

    if not prompt:
        raise HTTPException(
            status_code=400,
            detail="Prompt cannot be empty."
        )

    # --------------------------------------------------------
    # READ IMAGE
    # --------------------------------------------------------

    try:
        image_bytes = image.file.read(
            MAX_IMAGE_SIZE_BYTES + 1
        )

    except OSError:
        raise HTTPException(
            status_code=400,
            detail="Unable to read uploaded image."
        )

    if not image_bytes:
        raise HTTPException(
            status_code=400,
            detail="Uploaded image is empty."
        )

    if len(image_bytes) > MAX_IMAGE_SIZE_BYTES:
        raise HTTPException(
            status_code=413,
            detail="Image exceeds the 10 MB upload limit."
        )

    # --------------------------------------------------------
    # DECODE IMAGE
    # --------------------------------------------------------

    try:
        with Image.open(BytesIO(image_bytes)) as uploaded_image:

            uploaded_image.load()

            prepared_image = uploaded_image.convert("RGB")

    except (
        UnidentifiedImageError,
        OSError,
        Image.DecompressionBombError
    ):
        raise HTTPException(
            status_code=400,
            detail="Uploaded file is not a valid supported image."
        )

    # --------------------------------------------------------
    # RUN INFERENCE
    # --------------------------------------------------------

    try:
        logger.info("Starting image analysis.")

        # Only one request can use the model at a time.
        with app.state.inference_lock:

            result = inference_service.analyze_image(
                image=prepared_image,
                prompt=prompt,
                max_tokens_to_generate=max_tokens_to_generate,
                temperature=temperature,
                top_p=top_p,
                do_sample=do_sample
            )

        logger.info(
            "Image analysis completed in %.3f seconds.",
            result["generation_time_seconds"]
        )

        return ImageAnalysisResponse(
            answer=result["answer"],
            generation_time_seconds=result[
                "generation_time_seconds"
            ]
        )

    except ValueError as exception:
        raise HTTPException(
            status_code=400,
            detail=str(exception)
        )

    except Exception:
        logger.exception("PaliGemma inference failed.")

        raise HTTPException(
            status_code=500,
            detail="Image analysis failed."
        )

    finally:
        prepared_image.close()