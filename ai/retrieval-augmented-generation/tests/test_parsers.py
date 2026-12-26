import json
import tempfile
import unittest

from pathlib import Path
from zipfile import ZipFile

import fitz

from parsers.base import (
    DocumentParseError,
    iter_string_sections,
)

from parsers.text_parser import TextDocumentParser
from parsers.pdf_parser import PdfDocumentParser
from parsers.docx_parser import DocxDocumentParser
from parsers.json_parser import JsonDocumentParser
from parsers.registry import DocumentParserRegistry


class DocumentParserTests(unittest.TestCase):
    """
    Tests the five supported RAG document formats.

    These tests generate their own temporary documents.
    No real user documents are needed.
    """

    def setUp(self):
        self.temp_directory = tempfile.TemporaryDirectory()

        self.test_directory = Path(
            self.temp_directory.name
        )

    def tearDown(self):
        self.temp_directory.cleanup()

    # ---------------------------------------------------------
    # TEXT AND MARKDOWN
    # ---------------------------------------------------------

    def test_txt_parser_extracts_content(self):

        path = self.test_directory / "notes.txt"

        expected_text = (
            "StoreApp uses PostgreSQL.\n"
            "StoreApp supports distributed object storage.\n"
            "RAG provides semantic document search."
        )

        path.write_text(
            expected_text,
            encoding="utf-8",
        )

        parser = TextDocumentParser()

        sections = list(parser.parse(path))

        extracted_text = "\n".join(
            section.text for section in sections
        )

        self.assertIn(
            "StoreApp uses PostgreSQL.",
            extracted_text,
        )

        self.assertIn(
            "distributed object storage",
            extracted_text,
        )

        self.assertTrue(sections)

    def test_markdown_parser_extracts_headings(self):

        path = self.test_directory / "documentation.md"

        path.write_text(
            "# StoreApp\n\n"
            "## Architecture\n\n"
            "StoreApp uses a distributed storage architecture.",
            encoding="utf-8",
        )

        parser = TextDocumentParser()

        sections = list(parser.parse(path))

        extracted_text = "\n".join(
            section.text for section in sections
        )

        self.assertIn("# StoreApp", extracted_text)
        self.assertIn("## Architecture", extracted_text)

    def test_text_parser_processes_large_content_in_sections(self):

        path = self.test_directory / "large.txt"

        expected_text = "A" * 40000

        path.write_text(
            expected_text,
            encoding="utf-8",
        )

        parser = TextDocumentParser()

        sections = list(parser.parse(path))

        self.assertGreater(len(sections), 1)

        self.assertTrue(
            all(len(section.text) <= 16384 for section in sections)
        )

    # ---------------------------------------------------------
    # PDF
    # ---------------------------------------------------------

    def test_pdf_parser_extracts_multiple_pages(self):

        path = self.test_directory / "report.pdf"

        document = fitz.open()

        first_page = document.new_page()

        first_page.insert_text(
            (72, 72),
            "StoreApp distributed storage architecture.",
        )

        second_page = document.new_page()

        second_page.insert_text(
            (72, 72),
            "StoreApp uses replicated storage nodes.",
        )

        document.save(str(path))
        document.close()

        parser = PdfDocumentParser()

        sections = list(parser.parse(path))

        self.assertEqual(len(sections), 2)

        self.assertEqual(
            sections[0].metadata["page_number"],
            1,
        )

        self.assertEqual(
            sections[1].metadata["page_number"],
            2,
        )

        self.assertIn(
            "distributed storage",
            sections[0].text,
        )

        self.assertIn(
            "replicated storage",
            sections[1].text,
        )

    def test_pdf_parser_rejects_invalid_pdf(self):

        path = self.test_directory / "invalid.pdf"

        path.write_text(
            "This is not a valid PDF.",
            encoding="utf-8",
        )

        parser = PdfDocumentParser()

        with self.assertRaises(DocumentParseError):
            list(parser.parse(path))

    # ---------------------------------------------------------
    # DOCX
    # ---------------------------------------------------------

    def test_docx_parser_extracts_paragraphs_and_tables(self):

        path = self.test_directory / "report.docx"

        document_xml = b"""<?xml version="1.0" encoding="UTF-8"?>
        <w:document
            xmlns:w="http://schemas.openxmlformats.org/wordprocessingml/2006/main">
            <w:body>

                <w:p>
                    <w:r>
                        <w:t>StoreApp architecture</w:t>
                    </w:r>
                </w:p>

                <w:tbl>
                    <w:tr>
                        <w:tc>
                            <w:p>
                                <w:r>
                                    <w:t>Database: PostgreSQL</w:t>
                                </w:r>
                            </w:p>
                        </w:tc>
                    </w:tr>
                </w:tbl>

            </w:body>
        </w:document>
        """

        # A DOCX is a ZIP archive containing Word XML.
        with ZipFile(path, "w") as archive:

            archive.writestr(
                "word/document.xml",
                document_xml,
            )

        parser = DocxDocumentParser()

        sections = list(parser.parse(path))

        extracted_text = "\n".join(
            section.text for section in sections
        )

        self.assertIn(
            "StoreApp architecture",
            extracted_text,
        )

        self.assertIn(
            "Database: PostgreSQL",
            extracted_text,
        )

    # ---------------------------------------------------------
    # JSON
    # ---------------------------------------------------------

    def test_json_parser_preserves_nested_field_names(self):

        path = self.test_directory / "config.json"

        data = {
            "application": {
                "name": "StoreApp",
                "database": "PostgreSQL",
                "features": [
                    "Object Storage",
                    "Distributed Replication",
                    "RAG",
                ],
            }
        }

        path.write_text(
            json.dumps(data),
            encoding="utf-8",
        )

        parser = JsonDocumentParser()

        sections = list(parser.parse(path))

        extracted_text = "\n".join(
            section.text for section in sections
        )

        self.assertIn(
            "application.name: StoreApp",
            extracted_text,
        )

        self.assertIn(
            "application.database: PostgreSQL",
            extracted_text,
        )

        self.assertIn(
            "application.features.item: RAG",
            extracted_text,
        )

    def test_json_parser_rejects_invalid_json(self):

        path = self.test_directory / "invalid.json"

        path.write_text(
            '{"application": ',
            encoding="utf-8",
        )

        parser = JsonDocumentParser()

        with self.assertRaises(DocumentParseError):
            list(parser.parse(path))

    # ---------------------------------------------------------
    # CHUNKING HELPER
    # ---------------------------------------------------------

    def test_string_section_helper_respects_section_size(self):

        original_text = "A" * 100

        sections = list(
            iter_string_sections(
                original_text,
                section_size=20,
            )
        )

        self.assertGreater(len(sections), 1)

        self.assertTrue(
            all(len(section) <= 20 for section in sections)
        )

        self.assertEqual(
            "".join(sections),
            original_text,
        )

    # ---------------------------------------------------------
    # PARSER REGISTRY
    # ---------------------------------------------------------

    def test_registry_supports_all_five_formats(self):

        registry = DocumentParserRegistry()

        expected_extensions = (
            ".docx",
            ".json",
            ".md",
            ".pdf",
            ".txt",
        )

        self.assertEqual(
            registry.supported_extensions(),
            expected_extensions,
        )

    def test_registry_rejects_unsupported_format(self):

        registry = DocumentParserRegistry()

        with self.assertRaises(DocumentParseError):
            registry.get_parser("image.png")


if __name__ == "__main__":
    unittest.main()