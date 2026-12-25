from pathlib import Path
from typing import Iterator

import pymupdf

from parsers.base import (
    DocumentParseError,
    ExtractedSection,
    iter_string_sections,
)


class PdfDocumentParser:
    """
    Extracts text from PDF documents using PyMuPDF.

    Each PDF page is processed independently.

    Source metadata preserves the original page number so
    RAG answers can reference the correct page.
    """

    def parse(
        self,
        path: Path,
    ) -> Iterator[ExtractedSection]:

        if not path.is_file():
            raise DocumentParseError(
                "PDF document does not exist."
            )

        if path.suffix.lower() != ".pdf":
            raise DocumentParseError(
                "PdfDocumentParser requires a PDF file."
            )

        try:
            with pymupdf.open(str(path)) as document:

                if document.needs_pass:
                    raise DocumentParseError(
                        "Password-protected PDFs cannot be indexed."
                    )

                if document.page_count == 0:
                    raise DocumentParseError(
                        "PDF document contains no pages."
                    )

                # Process one page at a time.
                for page_index in range(document.page_count):

                    page = document.load_page(page_index)

                    page_text = page.get_text(
                        "text",
                        sort=True,
                    )

                    if not page_text.strip():
                        continue

                    # Divide large pages into bounded sections.
                    for section_index, text in enumerate(
                        iter_string_sections(page_text)
                    ):

                        yield ExtractedSection(
                            text=text,
                            metadata={
                                "parser": "pymupdf",
                                "page_number": page_index + 1,
                                "section_index": section_index,
                            },
                        )

                    del page_text
                    del page

        except DocumentParseError:
            raise

        except (
            pymupdf.FileDataError,
            RuntimeError,
            OSError,
            ValueError,
        ) as exception:

            raise DocumentParseError(
                "Unable to extract text from the PDF document."
            ) from exception