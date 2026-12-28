"""
Shared data models for AI provider usage accounting.

These models carry operation identity through the RAG pipeline.
They do not perform Redis operations or contact AI providers.
"""

from dataclasses import dataclass
from uuid import UUID


VALID_OPERATION_TYPES = frozenset({
    "DOCUMENT_INDEXING",
    "IMAGE_INDEXING",
    "IMAGE_SEARCH",
    "DOCUMENT_RETRIEVAL",
    "RAG_ANSWER",
})


def _normalize_uuid(value: str, field_name: str) -> str:
    """Validate and normalize a UUID string."""

    if not isinstance(value, str):
        raise ValueError(f"{field_name} must be a UUID string.")

    try:
        return str(UUID(value))

    except (ValueError, TypeError, AttributeError) as exception:
        raise ValueError(
            f"{field_name} must be a valid UUID."
        ) from exception


@dataclass(frozen=True, slots=True)
class UsageOperationContext:
    """
    Identity shared by all provider calls in one logical operation.

    A single operation can produce multiple physical provider calls.
    Each physical call receives its own reservation separately.
    """

    owner_id: str
    operation_id: str
    operation_type: str

    ai_job_id: str | None = None
    index_version_id: str | None = None
    job_attempt_number: int | None = None

    def __post_init__(self) -> None:

        object.__setattr__(
            self,
            "owner_id",
            _normalize_uuid(self.owner_id, "owner_id"),
        )

        object.__setattr__(
            self,
            "operation_id",
            _normalize_uuid(self.operation_id, "operation_id"),
        )

        if (
            not isinstance(self.operation_type, str)
            or self.operation_type not in VALID_OPERATION_TYPES
        ):
            raise ValueError("Invalid AI usage operation type.")

        if self.ai_job_id is not None:

            object.__setattr__(
                self,
                "ai_job_id",
                _normalize_uuid(self.ai_job_id, "ai_job_id"),
            )

        if self.index_version_id is not None:

            object.__setattr__(
                self,
                "index_version_id",
                _normalize_uuid(
                    self.index_version_id,
                    "index_version_id",
                ),
            )

        if self.ai_job_id is None:

            if self.job_attempt_number is not None:
                raise ValueError(
                    "Job attempt number requires an AI job ID."
                )

        else:

            if (
                isinstance(self.job_attempt_number, bool)
                or not isinstance(self.job_attempt_number, int)
                or self.job_attempt_number < 1
            ):
                raise ValueError(
                    "Job attempt number must be a positive integer."
                )