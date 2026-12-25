from pathlib import Path
from typing import Iterator

from parsers.base import (
    DocumentParseError,
    ExtractedSection,
    open_text_file,
    iter_text_sections,
)


class TextDocumentParser:
    """
    Extracts plain text and Markdown documents.

    Supported extensions:
    - .txt
    - .md

    Content is processed incrementally.
    """

    def parse(
        self,
        path: Path,
    ) -> Iterator[ExtractedSection]:

        if not path.is_file():
            raise DocumentParseError(
                "Text document does not exist."
            )

        section_index = 0

        try:
            with open_text_file(path) as stream:

                for text in iter_text_sections(stream):

                    yield ExtractedSection(
                        text=text,
                        metadata={
                            "section_index": section_index,
                            "parser": "text",
                        },
                    )

                    section_index += 1

        except DocumentParseError:
            raise

        except (OSError, UnicodeError) as exception:
            raise DocumentParseError(
                "Failed to extract text document."
            ) from exception