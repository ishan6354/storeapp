from typing import Literal
from uuid import UUID

from pydantic import BaseModel, ConfigDict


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