from pydantic import BaseModel, Field
from datetime import datetime, timezone
from typing import List, Dict, Optional,Union

class ChatRequest(BaseModel):
    message: str = Field(
        ...,
        min_length=1,
        max_length=10000,
        description="The user's message to the agent"
    )
    thread_id: str = Field(
        default="default",
        description="Conversation thread ID"
    )

class ChatResponse(BaseModel):
    response: str
    thread_id: str
    cached: bool = False
    sources: List[str] = Field(default_factory=list, description="IDs of documents used to generate the response")
    security_notes: List[str] = Field(default_factory=list, description="Any security/PII notes or warnings produced during processing")
    metadata: Optional[Dict[str, Union[str, int]]] = Field(default=None, description="Optional metadata")
    timestamp: datetime = Field(default_factory=lambda: datetime.now(timezone.utc))
