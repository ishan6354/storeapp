from typing import Any, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field


class ReconcileAiUsageReservationRequest(BaseModel):
    """Internal request to reconcile an uncertain AI usage reservation."""

    model_config = ConfigDict(extra="forbid")

    idempotency_key: UUID
    actual_input_tokens: int = Field(ge=0, strict=True)
    actual_output_tokens: int = Field(ge=0, strict=True)

    provider_request_id: str | None = Field(
        default=None,
        max_length=255,
    )


class ReconcileAiUsageReservationResponse(BaseModel):
    """Result of an internal AI usage reconciliation request."""

    reservation_id: UUID
    status: Literal["SETTLED", "ALREADY_SETTLED"]


class DeleteIndexVersionRequest(BaseModel):
    """Request to delete one specific Qdrant indexing version."""

    model_config = ConfigDict(extra="forbid")

    owner_id: UUID
    object_id: UUID
    index_version_id: UUID

    source_type: Literal["document", "image"]


class DeleteIndexVersionResponse(BaseModel):
    """Result of deleting an indexing version."""

    index_version_id: UUID
    deleted_points: int
    status: Literal["COMPLETED"]


class IndexDocumentResponse(BaseModel):
    """Result returned after successfully indexing one document."""

    owner_id: UUID
    object_id: UUID
    ai_job_id: UUID
    index_version_id: UUID
    attempt_number: int = Field(ge=1, strict=True)

    filename: str
    document_checksum: str

    chunks_indexed: int = Field(ge=1)
    bytes_indexed: int = Field(ge=1)

    source_type: Literal["document"]
    status: Literal["COMPLETED"]


class IndexImageRequest(BaseModel):
    """Internal request containing a VLM-generated image description."""

    model_config = ConfigDict(extra="forbid")

    owner_id: UUID
    object_id: UUID
    ai_job_id: UUID
    index_version_id: UUID

    attempt_number: int = Field(ge=1, strict=True)

    filename: str = Field(min_length=1, max_length=255)

    document_checksum: str = Field(
        min_length=64,
        max_length=64,
        pattern=r"^[0-9a-fA-F]{64}$",
    )

    description: str = Field(
        min_length=1,
        max_length=100_000,
    )


class IndexImageResponse(BaseModel):
    """Result returned after indexing an internal image description."""

    owner_id: UUID
    object_id: UUID
    ai_job_id: UUID
    index_version_id: UUID

    attempt_number: int = Field(ge=1, strict=True)

    filename: str
    document_checksum: str

    chunks_indexed: int = Field(ge=1)
    bytes_indexed: int = Field(ge=1)

    source_type: Literal["image"]
    status: Literal["COMPLETED"]


class PublishedIndexVersion(BaseModel):
    """One exact version/attempt pair published by StoreApp."""

    model_config = ConfigDict(extra="forbid")

    index_version_id: UUID
    attempt_number: int = Field(ge=1, strict=True)


class RetrievalRequest(BaseModel):
    """Authenticated internal retrieval request."""

    model_config = ConfigDict(extra="forbid")

    query: str = Field(min_length=1, max_length=8000)

    owner_id: UUID

    # Exact version/attempt pairs from published PostgreSQL manifests.
    # Allow larger collections while keeping requests bounded.
    published_versions: list[PublishedIndexVersion] = Field(
        default_factory=list,
        max_length=10_000,
    )

    object_ids: list[UUID] | None = Field(
        default=None,
        max_length=500,
    )

    top_k: int = Field(default=5, ge=1, le=100)

    source_type: Literal["document", "image"] | None = None


class RetrievedChunkResponse(BaseModel):
    """One retrieved Qdrant chunk."""

    id: str
    score: float

    owner_id: UUID
    object_id: UUID
    index_version_id: UUID
    attempt_number: int = Field(ge=1, strict=True)

    document_checksum: str | None = None
    source_type: Literal["document", "image"]

    filename: str | None = None
    chunk_index: int | None = None

    text: str = ""

    source_locations: list[dict[str, Any]] = Field(
        default_factory=list,
    )


class RetrievalResponse(BaseModel):
    """Retrieved chunks and cache metadata."""

    results: list[RetrievedChunkResponse]
    cache_hit: bool
class AnswerRequest(RetrievalRequest):
    """Authenticated request for document-grounded question answering."""


class AnswerSourceResponse(BaseModel):
    """Verified citation metadata from an actual retrieved chunk."""

    source_id: str
    object_id: UUID
    index_version_id: UUID
    attempt_number: int = Field(ge=1, strict=True)
    filename: str
    chunk_index: int | None = Field(default=None, ge=0, strict=True)
    excerpt: str
    source_locations: list[dict[str, Any]] = Field(default_factory=list)


class AnswerResponse(BaseModel):
    """Grounded answer and its verified document citations."""

    answer: str = Field(min_length=1)
    has_sufficient_evidence: bool
    sources: list[AnswerSourceResponse]
    retrieval_cache_hit: bool