from dataclasses import dataclass
from typing import Any, Iterable

import tiktoken

from parsers.base import ExtractedSection


@dataclass(frozen=True)
class DocumentChunk:
    """
    Represents one searchable piece of an extracted document.

    chunk_index:
        Position of this chunk in the original document.

    text:
        Extracted text sent to the embedding model.

    token_count:
        Number of tokens in this chunk.

    source_locations:
        Original document locations represented in this chunk.

        Examples:
        - PDF page number.
        - DOCX paragraph number.
        - JSON field path.
    """

    chunk_index: int
    text: str
    token_count: int
    source_locations: list[dict[str, Any]]


class DocumentChunker:
    """
    Converts extracted document sections into overlapping token chunks.

    Processing is incremental. The entire document does not need to
    be loaded into memory before chunking begins.

    Metadata from the original sections is preserved so that
    retrieved passages can reference their original locations.
    """

    def __init__(
            self,
            chunk_size_tokens: int = 800,
            overlap_tokens: int = 120,
            encoding_name: str = "cl100k_base",
    ):

        if chunk_size_tokens <= 0:
            raise ValueError(
                "Chunk size must be positive."
            )

        if overlap_tokens < 0:
            raise ValueError(
                "Chunk overlap cannot be negative."
            )

        if overlap_tokens >= chunk_size_tokens:
            raise ValueError(
                "Chunk overlap must be smaller than chunk size."
            )

        self.chunk_size_tokens = chunk_size_tokens
        self.overlap_tokens = overlap_tokens

        # Reuse the tokenizer instead of loading it for every section.
        self.encoding = tiktoken.get_encoding(
            encoding_name
        )

        self.separator_tokens = self.encoding.encode("\n")

    def chunk_sections(
            self,
            sections: Iterable[ExtractedSection],
    ):
        """
        Incrementally convert extracted sections into document chunks.

        Sections from neighboring paragraphs or pages can share
        a chunk, preserving more context for retrieval.
        """

        buffer_tokens: list[int] = []

        # Each entry contains:
        # (start_token, end_token, original_source_metadata)
        source_spans: list[
            tuple[int, int, dict[str, Any]]
        ] = []

        chunk_index = 0
        emitted_any_chunk = False

        for section in sections:

            text = section.text.strip()

            if not text:
                continue

            section_tokens = self.encoding.encode(text)

            if not section_tokens:
                continue

            # Add a newline between extracted sections.
            if buffer_tokens:
                buffer_tokens.extend(
                    self.separator_tokens
                )

            section_start = len(buffer_tokens)

            buffer_tokens.extend(section_tokens)

            section_end = len(buffer_tokens)

            source_spans.append(
                (
                    section_start,
                    section_end,
                    dict(section.metadata),
                )
            )

            # Emit complete chunks as soon as enough tokens exist.
            while len(buffer_tokens) >= self.chunk_size_tokens:

                chunk_tokens = buffer_tokens[
                    :self.chunk_size_tokens
                ]

                yield self._create_chunk(
                    tokens=chunk_tokens,
                    source_spans=source_spans,
                    chunk_start=0,
                    chunk_end=self.chunk_size_tokens,
                    chunk_index=chunk_index,
                )

                chunk_index += 1
                emitted_any_chunk = True

                # Retain overlapping tokens for the next chunk.
                tokens_to_remove = (
                        self.chunk_size_tokens
                        - self.overlap_tokens
                )

                del buffer_tokens[:tokens_to_remove]

                # Update source positions after removing old tokens.
                updated_spans = []

                for start, end, metadata in source_spans:

                    new_start = start - tokens_to_remove
                    new_end = end - tokens_to_remove

                    if new_end > 0:

                        updated_spans.append(
                            (
                                max(new_start, 0),
                                new_end,
                                metadata,
                            )
                        )

                source_spans = updated_spans

        # Emit remaining content.
        #
        # If a complete chunk was already emitted, the remaining
        # overlap alone does not need to become another chunk.
        if buffer_tokens and (
                not emitted_any_chunk
                or len(buffer_tokens) > self.overlap_tokens
        ):

            yield self._create_chunk(
                tokens=buffer_tokens,
                source_spans=source_spans,
                chunk_start=0,
                chunk_end=len(buffer_tokens),
                chunk_index=chunk_index,
            )

    def _create_chunk(
            self,
            tokens: list[int],
            source_spans: list[
                tuple[int, int, dict[str, Any]]
            ],
            chunk_start: int,
            chunk_end: int,
            chunk_index: int,
    ) -> DocumentChunk:
        """
        Convert a token window into a DocumentChunk.

        Only source locations overlapping this chunk are included.
        Duplicate source metadata is removed.
        """

        source_locations = []
        seen_locations = set()

        for start, end, metadata in source_spans:

            # Ignore source sections outside this chunk.
            if start >= chunk_end or end <= chunk_start:
                continue

            # Use sorted key-value pairs to identify duplicate metadata.
            metadata_key = tuple(
                sorted(
                    (key, repr(value))
                    for key, value in metadata.items()
                )
            )

            if metadata_key in seen_locations:
                continue

            seen_locations.add(metadata_key)

            source_locations.append(metadata.copy())

        return DocumentChunk(
            chunk_index=chunk_index,
            text=self.encoding.decode(tokens),
            token_count=len(tokens),
            source_locations=source_locations,
        )