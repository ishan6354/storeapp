import unittest

from parsers.base import ExtractedSection
from utils.chunking import DocumentChunker


class DocumentChunkerTests(unittest.TestCase):

    def test_small_document_produces_one_chunk(self):

        chunker = DocumentChunker(
            chunk_size_tokens=100,
            overlap_tokens=10,
        )

        sections = [
            ExtractedSection(
                text="StoreApp uses PostgreSQL.",
                metadata={"page_number": 1},
            )
        ]

        chunks = list(
            chunker.chunk_sections(sections)
        )

        self.assertEqual(len(chunks), 1)

        self.assertEqual(chunks[0].chunk_index, 0)

        self.assertIn(
            "PostgreSQL",
            chunks[0].text,
        )

    def test_large_document_produces_multiple_chunks(self):

        chunker = DocumentChunker(
            chunk_size_tokens=40,
            overlap_tokens=8,
        )

        sections = [
            ExtractedSection(
                text=" ".join(
                    f"StoreApp document token{i}."
                    for i in range(300)
                ),
                metadata={"page_number": 1},
            )
        ]

        chunks = list(
            chunker.chunk_sections(sections)
        )

        self.assertGreater(len(chunks), 1)

        self.assertTrue(
            all(
                chunk.token_count <= 40
                for chunk in chunks
            )
        )

    def test_chunk_metadata_preserves_source_locations(self):

        chunker = DocumentChunker(
            chunk_size_tokens=100,
            overlap_tokens=10,
        )

        sections = [
            ExtractedSection(
                text="StoreApp uses PostgreSQL.",
                metadata={"page_number": 1},
            ),
            ExtractedSection(
                text="StoreApp uses Redis.",
                metadata={"page_number": 2},
            ),
        ]

        chunks = list(
            chunker.chunk_sections(sections)
        )

        self.assertEqual(len(chunks), 1)

        locations = chunks[0].source_locations

        self.assertEqual(len(locations), 2)

        self.assertEqual(
            locations[0]["page_number"],
            1,
        )

        self.assertEqual(
            locations[1]["page_number"],
            2,
        )

    def test_empty_sections_produce_no_chunks(self):

        chunker = DocumentChunker()

        chunks = list(
            chunker.chunk_sections(
                [
                    ExtractedSection("", {}),
                    ExtractedSection("   ", {}),
                ]
            )
        )

        self.assertEqual(chunks, [])

    def test_invalid_overlap_is_rejected(self):

        with self.assertRaises(ValueError):

            DocumentChunker(
                chunk_size_tokens=100,
                overlap_tokens=100,
            )


if __name__ == "__main__":
    unittest.main()