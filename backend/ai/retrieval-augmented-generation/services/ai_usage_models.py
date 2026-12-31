"""
Shared data models for AI provider usage accounting.

These models carry operation identity through the RAG pipeline.
They do not perform Redis operations or contact AI providers.
"""

from dataclasses import dataclass
from threading import Lock
from uuid import UUID, uuid5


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

class UsageCallSequence:
    """
    Generates deterministic idempotency keys for physical provider calls.
    """

    def __init__(self) -> None:
        self._counters: dict[tuple[str, str, str], int] = {}
        self._lock = Lock()

    def next_idempotency_key(
        self,
        context: UsageOperationContext,
        *,
        provider: str,
        usage_family: str,
        model: str,
        provider_attempt_number: int = 1,
    ) -> str:

        if not isinstance(context, UsageOperationContext):
            raise ValueError("Usage operation context is required.")

        if not isinstance(provider, str) or not provider.strip():
            raise ValueError("Provider is required.")

        if usage_family not in {"EMBEDDING", "LLM"}:
            raise ValueError("Invalid AI usage family.")

        if not isinstance(model, str) or not model.strip():
            raise ValueError("Model is required.")

        if (
            isinstance(provider_attempt_number, bool)
            or not isinstance(provider_attempt_number, int)
            or provider_attempt_number < 1
        ):
            raise ValueError("Provider attempt number must be positive.")

        normalized_provider = provider.strip().upper()
        normalized_model = model.strip()

        counter_key = (
            normalized_provider,
            usage_family,
            normalized_model,
        )

        with self._lock:
            call_number = self._counters.get(counter_key, 0)
            self._counters[counter_key] = call_number + 1

        operation_identity = (
            f"{context.ai_job_id or ''}:"
            f"{context.job_attempt_number or ''}:"
            f"{context.index_version_id or ''}:"
            f"{normalized_provider}:"
            f"{usage_family}:"
            f"{normalized_model}:"
            f"{call_number}:"
            f"{provider_attempt_number}"
        )

        return str(
            uuid5(
                UUID(context.operation_id),
                operation_identity,
            )
        )