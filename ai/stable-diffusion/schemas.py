from pydantic import BaseModel, Field


class HealthResponse(BaseModel):
    status: str
    model_loaded: bool
    device: str


class ImageGenerationRequest(BaseModel):
    prompt: str = Field(
        min_length=1,
        max_length=2000,
    )

    negative_prompt: str = Field(
        default="",
        max_length=2000,
    )

    num_inference_steps: int = Field(
        default=50,
        ge=1,
        le=100,
    )

    guidance_scale: float = Field(
        default=7.5,
        ge=0,
        le=20,
    )

    seed: int | None = Field(
        default=None,
        ge=0,
        le=9223372036854775807,
    )

    classifier_free_guidance: bool = True
