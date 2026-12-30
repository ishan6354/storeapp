from datetime import datetime, timezone
from typing import List, Dict, Optional, Union

from pydantic import BaseModel, Field


class ChatRequest(BaseModel):
    """Request body accepted by the RAG chat endpoint."""

    message: str = Field(
        ...,
        min_length=1,
        max_length=10000,
        description="The user's question.",
    )

    thread_id: str = Field(
        default="default",
        description="Conversation thread identifier.",
    )


class ChatResponse(BaseModel):
    """Response returned after processing a RAG question."""

    response: str

    thread_id: str

    cached: bool = False

    sources: List[str] = Field(
        default_factory=list,
        description="IDs of documents used to generate the answer.",
    )

    metadata: Optional[Dict[str, Union[str, int]]] = Field(
        default=None,
        description="Optional processing metadata.",
    )

    timestamp: datetime = Field(
        default_factory=lambda: datetime.now(timezone.utc),
    )