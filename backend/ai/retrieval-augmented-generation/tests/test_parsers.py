import json
import tempfile
from unittest.mock import Mock, patch
import unittest

from pathlib import Path
from zipfile import ZipFile

import fitz

from parsers.base import (
    READ_BUFFER_SIZE,
    DocumentParseError,
    detect_text_encoding,
    iter_string_sections,
    open_text_file,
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


    def test_txt_parser_preserves_utf8_after_ascii_prefix(self):

        path = self.test_directory / "unicode-after-ascii.txt"

        unicode_suffix = (
            "crème brûlée — “quoted text” — "
            "東京 — Ελληνικά — हिन्दी"
        )

        expected_text = (
            "A" * (READ_BUFFER_SIZE + 32)
            + "\n"
            + unicode_suffix
        )

        path.write_bytes(expected_text.encode("utf-8"))

        parser = TextDocumentParser()

        # Valid UTF-8 should never invoke charset-normalizer.
        with patch("parsers.base.from_path") as normalizer:

            sections = list(parser.parse(path))

            normalizer.assert_not_called()

        extracted_text = "\n".join(
            section.text for section in sections
        )

        self.assertIn(unicode_suffix, extracted_text)
        self.assertNotIn("\ufffd", extracted_text)

    def test_utf8_character_crossing_read_boundary_is_decoded_correctly(self):

        path = self.test_directory / "boundary.txt"

        # The first four bytes are read for BOM detection.
        # The following 64 KB read ends halfway through "é".
        expected_text = (
            "A" * (READ_BUFFER_SIZE + 3)
            + "é — 東京"
        )

        path.write_bytes(expected_text.encode("utf-8"))

        self.assertEqual(
            detect_text_encoding(path),
            "utf-8",
        )

        with open_text_file(path) as stream:
            extracted_text = stream.read()

        self.assertEqual(extracted_text, expected_text)

    def test_utf8_and_utf16_bom_detection_is_preserved(self):

        utf8_path = self.test_directory / "bom-utf8.txt"
        utf16_path = self.test_directory / "bom-utf16.txt"

        utf8_text = "café — 東京"
        utf16_text = "crème brûlée — हिन्दी"

        utf8_path.write_bytes(
            b"\xef\xbb\xbf" + utf8_text.encode("utf-8")
        )

        utf16_path.write_bytes(
            utf16_text.encode("utf-16")
        )

        self.assertEqual(
            detect_text_encoding(utf8_path),
            "utf-8-sig",
        )

        self.assertEqual(
            detect_text_encoding(utf16_path),
            "utf-16",
        )

        with open_text_file(utf8_path) as stream:
            self.assertEqual(stream.read(), utf8_text)

        with open_text_file(utf16_path) as stream:
            self.assertEqual(stream.read(), utf16_text)

    def test_invalid_utf8_uses_charset_normalizer_fallback(self):

        path = self.test_directory / "legacy-encoding.txt"

        path.write_bytes(b"caf\xe9")

        fallback_match = Mock()
        fallback_match.encoding = "cp1252"

        with patch("parsers.base.from_path") as normalizer:

            normalizer.return_value.best.return_value = fallback_match

            self.assertEqual(
                detect_text_encoding(path),
                "cp1252",
            )

            normalizer.assert_called_once_with(path)

            with open_text_file(path) as stream:
                self.assertEqual(stream.read(), "café")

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


    def test_invalid_pdf_releases_file_handle_for_immediate_cleanup(self):

        path = self.test_directory / "invalid-cleanup.pdf"

        path.write_bytes(
            b"This is not a valid PDF document."
        )

        parser = PdfDocumentParser()

        with self.assertRaises(DocumentParseError):
            list(parser.parse(path))

        # No garbage collection or delay should be necessary.
        path.unlink()

        self.assertFalse(path.exists())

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