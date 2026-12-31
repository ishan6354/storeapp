import codecs
from dataclasses import dataclass, field
from pathlib import Path
from typing import Iterator, Protocol, TextIO

from charset_normalizer import from_path


# Read files incrementally instead of loading their entire contents.
READ_BUFFER_SIZE = 64 * 1024

# Keep individual extracted sections reasonably small.
DEFAULT_SECTION_SIZE = 16 * 1024


class DocumentParseError(Exception):
    """Raised when a document cannot be extracted safely."""


@dataclass(frozen=True)
class ExtractedSection:
    """
    Represents one extracted section of a document.

    Examples:
    - A PDF page.
    - A PowerPoint slide.
    - An Excel worksheet section.
    - A group of paragraphs from a text document.

    Metadata preserves the original location of the content.
    """

    text: str

    metadata: dict = field(default_factory=dict)


class DocumentParser(Protocol):
    """
    Common interface implemented by every document parser.
    """

    def parse(self, path: Path) -> Iterator[ExtractedSection]:
        """
        Extract document content incrementally.

        Each yielded section should contain:
        - Extracted text.
        - Source-location metadata.
        """
        ...


def detect_text_encoding(path: Path) -> str:
    """
    Detect a text document's encoding.

    Strictly validate the complete file as UTF-8 using an
    incremental decoder before attempting charset detection.

    Incremental decoding preserves multi-byte characters split
    across read boundaries and prevents ASCII-prefix misdetection.

    charset-normalizer is used only when UTF-8 validation fails.
    """

    try:
        with path.open("rb") as file:

            # Read enough bytes to identify common Unicode BOMs.
            prefix = file.read(4)

            # UTF-8 BOM: validate the entire document using utf-8-sig.
            utf8_encoding = "utf-8"

            if prefix.startswith(b"\xef\xbb\xbf"):
                utf8_encoding = "utf-8-sig"

            # Check UTF-32 before UTF-16.
            elif prefix.startswith((
                b"\xff\xfe\x00\x00",
                b"\x00\x00\xfe\xff",
            )):
                return "utf-32"

            elif prefix.startswith((
                b"\xff\xfe",
                b"\xfe\xff",
            )):
                return "utf-16"

            decoder = codecs.getincrementaldecoder(utf8_encoding)(
                errors="strict"
            )

            try:
                # Validate the bytes already read.
                decoder.decode(prefix, final=False)

                # Validate the entire remaining document.
                while True:
                    chunk = file.read(READ_BUFFER_SIZE)

                    if not chunk:
                        break

                    decoder.decode(chunk, final=False)

                # Reject incomplete multi-byte sequences at EOF.
                decoder.decode(b"", final=True)

                return utf8_encoding

            except UnicodeDecodeError:
                # The document is not valid UTF-8.
                pass

    except OSError as exception:
        raise DocumentParseError(
            "Unable to read the input document."
        ) from exception

    # Inspect the complete file instead of a truncated sample.
    try:
        match = from_path(path).best()

    except OSError as exception:
        raise DocumentParseError(
            "Unable to detect the input document encoding."
        ) from exception

    if match is None or not match.encoding:
        return "utf-8"

    return match.encoding
def open_text_file(path: Path) -> TextIO:
    """
    Open a text document using its detected encoding.

    Invalid individual character sequences are replaced instead
    of causing the entire indexing operation to fail.
    """

    encoding = detect_text_encoding(path)

    try:
        return path.open(
            "r",
            encoding=encoding,
            errors="replace",
            newline=None,
        )

    except (OSError, LookupError) as exception:
        raise DocumentParseError(
            "Unable to open the text document."
        ) from exception


def clean_text(text: str) -> str:
    """
    Perform basic text cleanup without destroying document structure.

    We preserve line breaks because they can be useful when
    reconstructing context for RAG.
    """

    text = text.replace("\x00", "")
    text = text.replace("\r\n", "\n")
    text = text.replace("\r", "\n")

    return text.strip()


def iter_text_sections(
    stream: TextIO,
    section_size: int = DEFAULT_SECTION_SIZE,
) -> Iterator[str]:
    """
    Read a text stream incrementally and produce bounded sections.

    This prevents large TXT and Markdown documents from being
    loaded entirely into Python memory.

    Sections are split near newline boundaries where possible.
    """

    if section_size <= 0:
        raise ValueError("Section size must be positive.")

    buffer = ""

    while True:
        chunk = stream.read(READ_BUFFER_SIZE)

        if not chunk:
            break

        buffer += chunk

        while len(buffer) > section_size:

            # Prefer splitting at a newline to preserve paragraphs.
            split_position = buffer.rfind(
                "\n",
                0,
                section_size,
            )

            # Avoid producing extremely small sections.
            if split_position < section_size // 2:
                split_position = section_size

            section = clean_text(
                buffer[:split_position]
            )

            if section:
                yield section

            buffer = buffer[split_position:]

    # Emit any remaining content.
    final_section = clean_text(buffer)

    if final_section:
        yield final_section

def iter_string_sections(
    text: str,
    section_size: int = DEFAULT_SECTION_SIZE,
) -> Iterator[str]:
    """
    Split extracted document text into bounded sections.

    Prefer newline boundaries to preserve paragraph structure.
    """

    if section_size <= 0:
        raise ValueError("Section size must be positive.")

    start = 0

    while len(text) - start > section_size:

        end = start + section_size

        # Prefer splitting at a newline.
        split_position = text.rfind("\n", start, end)

        # Avoid creating excessively small sections.
        if split_position < start + section_size // 2:
            split_position = end

        section = clean_text(text[start:split_position])

        if section:
            yield section

        start = split_position

    # Return the remaining content.
    final_section = clean_text(text[start:])

    if final_section:
        yield final_section