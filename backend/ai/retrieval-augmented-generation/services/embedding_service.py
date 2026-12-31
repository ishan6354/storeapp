import logging
import math

from typing import Iterable, Iterator

import tiktoken

from openai import OpenAI

from services.ai_usage_accounting import AiUsageAccountingService
from services.ai_usage_models import (
    UsageCallSequence,
    UsageOperationContext,
)


logger = logging.getLogger(__name__)


# OpenAI embedding API limits.
MAX_API_INPUT_TOKENS = 8192
MAX_API_BATCH_INPUTS = 2048
MAX_API_BATCH_TOKENS = 300000


class EmbeddingServiceError(RuntimeError):
    """
    Raised when the embedding provider fails or returns
    an invalid embedding response.
    """


class EmbeddingInputError(ValueError):
    """
    Raised when text cannot be accepted by the embedding service.
    """


class EmbeddingService:
    """
    Generates text embeddings using OpenAI.

    Important design decisions:

    1. Uses text-embedding-3-small by default.
    2. Produces 1536-dimensional vectors.
    3. Sends texts in bounded batches.
    4. Never requires the complete document to be held in memory.
    5. Preserves the original input order.
    6. Validates returned vector dimensions and values.
    7. Uses OpenAI SDK retries for transient API failures.

    The iter_embeddings() method is intended for document indexing.
    It yields each embedding as soon as its batch has completed.
    """

    DEFAULT_MODEL = "text-embedding-3-small"
    DEFAULT_DIMENSIONS = 1536

    DEFAULT_BATCH_SIZE = 64
    DEFAULT_BATCH_TOKEN_LIMIT = 50000

    DEFAULT_TIMEOUT_SECONDS = 60
    DEFAULT_MAX_RETRIES = 2

    def __init__(
            self,
            api_key: str | None = None,
            model: str = DEFAULT_MODEL,
            dimensions: int = DEFAULT_DIMENSIONS,
            batch_size: int = DEFAULT_BATCH_SIZE,
            max_batch_tokens: int = DEFAULT_BATCH_TOKEN_LIMIT,
            max_input_tokens: int = MAX_API_INPUT_TOKENS,
            timeout_seconds: float = DEFAULT_TIMEOUT_SECONDS,
            max_retries: int = DEFAULT_MAX_RETRIES,
            client: OpenAI | None = None,
            usage_accounting: AiUsageAccountingService | None = None,
    ):

        if not model:
            raise ValueError("Embedding model is required.")

        if dimensions <= 0:
            raise ValueError("Embedding dimensions must be positive.")

        if not 1 <= batch_size <= MAX_API_BATCH_INPUTS:
            raise ValueError("Invalid embedding batch size.")

        if not 1 <= max_input_tokens <= MAX_API_INPUT_TOKENS:
            raise ValueError("Invalid maximum input token count.")

        if not 1 <= max_batch_tokens <= MAX_API_BATCH_TOKENS:
            raise ValueError("Invalid maximum batch token count.")

        if timeout_seconds <= 0:
            raise ValueError("Embedding timeout must be positive.")

        if max_retries < 0:
            raise ValueError("Maximum retries cannot be negative.")

        if max_batch_tokens < max_input_tokens:
            raise ValueError(
                "Batch token limit must be at least the input token limit."
            )

        self.model = model
        self.dimensions = dimensions
        self.batch_size = batch_size
        self.max_batch_tokens = max_batch_tokens
        self.max_input_tokens = max_input_tokens
        self.usage_accounting = usage_accounting

        # OpenAI's embedding models use the cl100k_base tokenizer.
        self.tokenizer = tiktoken.get_encoding("cl100k_base")

        # Allow dependency injection for unit tests.
        if client is not None:
            self.client = client

        else:
            if not api_key:
                raise ValueError(
                    "OPENAI_API_KEY must be configured."
                )

            self.client = OpenAI(
                api_key=api_key,
                timeout=timeout_seconds,
                # SDK retries would bypass per-request accounting.
                max_retries=(
                    0 if usage_accounting is not None else max_retries
                ),
            )

        logger.info(
            "Embedding service initialized. Model: %s, dimensions: %s",
            self.model,
            self.dimensions,
        )

    def count_tokens(self, text: str) -> int:
        """
        Counts tokens before sending text to the API.

        Special-token-looking strings in uploaded documents are treated
        as ordinary document content rather than tokenizer instructions.
        """

        return len(
            self.tokenizer.encode(
                text,
                disallowed_special=(),
            )
        )

    def iter_embeddings(
            self,
            texts: Iterable[str],
            usage_context: UsageOperationContext | None = None,
            usage_sequence: UsageCallSequence | None = None,
    ) -> Iterator[tuple[int, list[float]]]:
        """
        Generate embeddings incrementally.

        Input:
            An iterable of document chunks.

        Output:
            (original_input_index, embedding_vector)

        Only one API batch is kept in memory at a time.

        This is important when indexing large StoreApp objects.
        """

        if self.usage_accounting is not None:

            if not isinstance(usage_context, UsageOperationContext):
                raise EmbeddingServiceError(
                    "An AI usage operation context is required."
                )

            if not isinstance(usage_sequence, UsageCallSequence):
                raise EmbeddingServiceError(
                    "An AI usage call sequence is required."
                )

        batch: list[tuple[int, str, int]] = []

        batch_token_count = 0
        global_index = 0

        for text in texts:

            # Reject invalid input before sending API requests.
            if not isinstance(text, str):
                raise EmbeddingInputError(
                    "Every embedding input must be a string."
                )

            if not text.strip():
                raise EmbeddingInputError(
                    "Empty text cannot be embedded."
                )

            token_count = self.count_tokens(text)

            if token_count == 0:
                raise EmbeddingInputError(
                    "Text contains no embedding tokens."
                )

            if token_count > self.max_input_tokens:
                raise EmbeddingInputError(
                    f"Input contains {token_count} tokens; "
                    f"the configured maximum is {self.max_input_tokens}."
                )

            if token_count > self.max_batch_tokens:
                raise EmbeddingInputError(
                    "A single input exceeds the embedding batch token limit."
                )

            # Check whether adding this item would exceed either
            # the configured number of inputs or the token budget.
            batch_is_full = (
                    len(batch) >= self.batch_size
                    or batch_token_count + token_count > self.max_batch_tokens
            )

            if batch and batch_is_full:

                # Finish the existing batch before adding another input.
                yield from self._embed_batch(
                    batch,
                    usage_context,
                    usage_sequence,
                )

                batch = []
                batch_token_count = 0

            batch.append(
                (
                    global_index,
                    text,
                    token_count,
                )
            )

            batch_token_count += token_count
            global_index += 1

        # Send the remaining inputs.
        if batch:
            yield from self._embed_batch(
                batch,
                usage_context,
                usage_sequence,
            )

    def _reserve_usage(
            self,
            batch: list[tuple[int, str, int]],
            usage_context: UsageOperationContext | None,
            usage_sequence: UsageCallSequence | None,
    ):
        """Reserve tokens before one physical embedding request."""

        if self.usage_accounting is None:
            return None

        if usage_context is None or usage_sequence is None:
            raise EmbeddingServiceError(
                "AI usage accounting context is missing."
            )

        reserved_tokens = sum(item[2] for item in batch)

        idempotency_key = usage_sequence.next_idempotency_key(
            usage_context,
            provider="OPENAI",
            model=self.model,
            usage_family="EMBEDDING",
            provider_attempt_number=1,
        )

        try:
            reservation = self.usage_accounting.reserve(
                usage_context,
                provider="OPENAI",
                model=self.model,
                usage_family="EMBEDDING",
                reserved_tokens=reserved_tokens,
                idempotency_key=idempotency_key,
                provider_attempt_number=1,
            )

        except Exception as exception:
            raise EmbeddingServiceError(
                "Unable to reserve tokens for the embedding request."
            ) from exception

        if not reservation.created:
            raise EmbeddingServiceError(
                "This embedding provider-call attempt was already reserved. "
                "A duplicate provider request was prevented."
            )

        return reservation

    def _mark_usage_uncertain(
            self,
            reservation,
            provider_request_id=None,
    ) -> None:
        """Retain reserved tokens when provider usage is uncertain."""

        if reservation is None or self.usage_accounting is None:
            return

        try:
            if provider_request_id is None:
                self.usage_accounting.mark_uncertain(reservation)
            else:
                self.usage_accounting.mark_uncertain(
                    reservation,
                    provider_request_id=provider_request_id,
                )

        except Exception:
            logger.exception(
                "Unable to mark embedding reservation uncertain. "
                "Reservation ID: %s",
                getattr(reservation, "reservation_id", "unknown"),
            )

    def _settle_usage(self, reservation, response) -> None:
        """Settle the reservation using provider-reported usage."""

        if reservation is None or self.usage_accounting is None:
            return

        provider_request_id = getattr(response, "id", None)

        if (
            not isinstance(provider_request_id, str)
            or not provider_request_id.strip()
            or len(provider_request_id) > 255
        ):
            provider_request_id = None

        try:
            usage = getattr(response, "usage", None)

            actual_input_tokens = getattr(
                usage,
                "prompt_tokens",
                None,
            )

            if actual_input_tokens is None:
                actual_input_tokens = getattr(
                    usage,
                    "input_tokens",
                    None,
                )

            actual_total_tokens = getattr(
                usage,
                "total_tokens",
                None,
            )

            if (
                isinstance(actual_input_tokens, bool)
                or not isinstance(actual_input_tokens, int)
                or actual_input_tokens < 0
            ):
                raise ValueError(
                    "OpenAI returned invalid embedding input usage."
                )

            if (
                isinstance(actual_total_tokens, bool)
                or not isinstance(actual_total_tokens, int)
                or actual_total_tokens < 1
            ):
                raise ValueError(
                    "OpenAI returned invalid embedding total usage."
                )

            actual_output_tokens = (
                actual_total_tokens - actual_input_tokens
            )

            if actual_output_tokens < 0:
                raise ValueError(
                    "OpenAI embedding usage totals are inconsistent."
                )

            self.usage_accounting.settle(
                reservation,
                actual_input_tokens=actual_input_tokens,
                actual_output_tokens=actual_output_tokens,
                provider_request_id=provider_request_id,
            )

        except Exception as exception:
            self._mark_usage_uncertain(
                reservation,
                provider_request_id,
            )

            raise EmbeddingServiceError(
                "Unable to reconcile actual embedding provider usage."
            ) from exception
    def _embed_batch(
            self,
            batch: list[tuple[int, str, int]],
            usage_context: UsageOperationContext | None = None,
            usage_sequence: UsageCallSequence | None = None,
    ) -> Iterator[tuple[int, list[float]]]:
        """
        Submit one bounded batch to OpenAI.

        The API response includes an index for every embedding.
        We use that index to preserve the original document order.
        """

        texts = [
            item[1]
            for item in batch
        ]

        reservation = self._reserve_usage(
            batch,
            usage_context,
            usage_sequence,
        )

        try:

            response = self.client.embeddings.create(
                model=self.model,
                input=texts,
                dimensions=self.dimensions,
                encoding_format="float",
            )

        except Exception as exception:

            # A timeout does not prove that OpenAI never received the request.
            provider_request_id = getattr(
                exception,
                "request_id",
                None,
            )

            if (
                not isinstance(provider_request_id, str)
                or not provider_request_id.strip()
                or len(provider_request_id) > 255
            ):
                provider_request_id = None

            self._mark_usage_uncertain(
                reservation,
                provider_request_id,
            )

            logger.error(
                "OpenAI embedding request failed. Error type: %s",
                type(exception).__name__,
            )

            raise EmbeddingServiceError(
                "The embedding provider request failed."
            ) from exception

        # Reconcile actual provider usage before validating vectors.
        self._settle_usage(reservation, response)

        if response is None or response.data is None:

            raise EmbeddingServiceError(
                "Embedding provider returned an empty response."
            )

        if len(response.data) != len(batch):

            raise EmbeddingServiceError(
                "Embedding provider returned an unexpected number of vectors."
            )

        # Store returned vectors by their batch-local index.
        vectors_by_index: dict[int, list[float]] = {}

        for item in response.data:

            response_index = item.index

            if not isinstance(response_index, int):
                raise EmbeddingServiceError(
                    "Embedding response contains an invalid index."
                )

            if not 0 <= response_index < len(batch):
                raise EmbeddingServiceError(
                    "Embedding response index is outside the requested batch."
                )

            if response_index in vectors_by_index:
                raise EmbeddingServiceError(
                    "Embedding response contains a duplicate index."
                )

            vector = [
                float(value)
                for value in item.embedding
            ]

            # Every vector must have the configured dimension.
            if len(vector) != self.dimensions:
                raise EmbeddingServiceError(
                    "Embedding vector has an unexpected dimension."
                )

            # Reject invalid floating-point values.
            if not all(math.isfinite(value) for value in vector):
                raise EmbeddingServiceError(
                    "Embedding vector contains an invalid numerical value."
                )

            vectors_by_index[response_index] = vector

        if len(vectors_by_index) != len(batch):
            raise EmbeddingServiceError(
                "Embedding response is missing one or more vectors."
            )

        logger.debug(
            "Generated %s embeddings using %s.",
            len(batch),
            self.model,
        )

        # Yield in original request order, not response order.
        for batch_index, original_index_and_text in enumerate(batch):

            original_index = original_index_and_text[0]

            yield (
                original_index,
                vectors_by_index[batch_index],
            )

    def embed_query(
            self,
            text: str,
            usage_context: UsageOperationContext | None = None,
            usage_sequence: UsageCallSequence | None = None,
    ) -> list[float]:
        """
        Generate the vector for one user question.

        Document chunks and questions must use the same embedding
        model and dimensions.
        """

        results = list(
            self.iter_embeddings(
                [text],
                usage_context=usage_context,
                usage_sequence=usage_sequence,
            )
        )

        if len(results) != 1:
            raise EmbeddingServiceError(
                "Unable to generate the question embedding."
            )

        return results[0][1]

    def embed_texts(
            self,
            texts: Iterable[str],
            usage_context: UsageOperationContext | None = None,
            usage_sequence: UsageCallSequence | None = None,
    ) -> list[list[float]]:
        """
        Convenience method for relatively small collections of text.

        Do not use this method for an entire large document during
        indexing. Use iter_embeddings() instead.
        """

        return [
            vector
            for _, vector in self.iter_embeddings(
                texts,
                usage_context=usage_context,
                usage_sequence=usage_sequence,
            )
        ]