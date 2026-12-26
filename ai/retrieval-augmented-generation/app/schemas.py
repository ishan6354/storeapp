from typing import Any, Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict, Field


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


class RetrievalRequest(BaseModel):
    """Authenticated internal retrieval request."""

    model_config = ConfigDict(extra="forbid")

    query: str = Field(min_length=1, max_length=8000)

    owner_id: UUID

    # These IDs must come from the coordinator's published
    # PostgreSQL indexing manifests.
    index_version_ids: list[UUID] = Field(
        default_factory=list,
        max_length=500,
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