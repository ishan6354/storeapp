from pydantic import BaseModel


# ============================================================
# HEALTH RESPONSE
# ============================================================

class HealthResponse(BaseModel):
    """
    Describes the current availability of the VLM service.
    """

    status: str
    model_loaded: bool
    device: str


# ============================================================
# IMAGE ANALYSIS RESPONSE
# ============================================================

class ImageAnalysisResponse(BaseModel):
    """
    Represents the result returned by PaliGemma.
    """

    answer: str

    # Time taken by the model to generate its answer.
    generation_time_seconds: float