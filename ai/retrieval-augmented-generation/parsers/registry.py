from pathlib import Path

from parsers.base import (
    DocumentParseError,
    DocumentParser,
)

from parsers.text_parser import TextDocumentParser
from parsers.pdf_parser import PdfDocumentParser
from parsers.docx_parser import DocxDocumentParser
from parsers.json_parser import JsonDocumentParser


class DocumentParserRegistry:
    """
    Selects the appropriate parser based on the document extension.

    Each parser implements the same DocumentParser interface.
    The ingestion service does not need to know how individual
    file formats are extracted.
    """

    def __init__(self):

        # TXT and Markdown share the same text extraction logic.
        text_parser = TextDocumentParser()

        self._parsers: dict[str, DocumentParser] = {
            ".txt": text_parser,
            ".md": text_parser,
            ".pdf": PdfDocumentParser(),
            ".docx": DocxDocumentParser(),
            ".json": JsonDocumentParser(),
        }

    def get_parser(self, filename: str) -> DocumentParser:

        extension = Path(filename).suffix.lower()

        parser = self._parsers.get(extension)

        if parser is None:
            raise DocumentParseError(
                f"Unsupported document format: {extension or 'no extension'}."
            )

        return parser

    def supported_extensions(self) -> tuple[str, ...]:

        return tuple(sorted(self._parsers.keys()))