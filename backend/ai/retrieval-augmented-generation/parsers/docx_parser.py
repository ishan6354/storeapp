from pathlib import Path
from typing import Iterator
from zipfile import BadZipFile, ZipFile

from lxml import etree

from parsers.base import (
    DocumentParseError,
    ExtractedSection,
    iter_string_sections,
)


# XML namespace used by Microsoft Word documents.
WORD_NAMESPACE = (
    "http://schemas.openxmlformats.org/wordprocessingml/2006/main"
)

# The paragraph element contains the text of a Word paragraph.
PARAGRAPH_TAG = f"{{{WORD_NAMESPACE}}}p"

# Word text elements.
TEXT_TAG = f"{{{WORD_NAMESPACE}}}t"

# Word formatting elements that represent whitespace or line breaks.
TAB_TAG = f"{{{WORD_NAMESPACE}}}tab"
BREAK_TAG = f"{{{WORD_NAMESPACE}}}br"
CARRIAGE_RETURN_TAG = f"{{{WORD_NAMESPACE}}}cr"


class DocxDocumentParser:
    """
    Extracts text from DOCX documents.

    Processing behavior:

    1. Open the DOCX ZIP archive.
    2. Read word/document.xml as a stream.
    3. Extract one Word paragraph at a time.
    4. Preserve paragraph numbering.
    5. Split large paragraphs into bounded sections.

    Tables are supported because their cell contents also contain
    Word paragraph elements.

    This parser does not execute macros or external relationships.
    """

    def parse(
        self,
        path: Path,
    ) -> Iterator[ExtractedSection]:

        if not path.is_file():
            raise DocumentParseError(
                "Word document does not exist."
            )

        if path.suffix.lower() != ".docx":
            raise DocumentParseError(
                "DocxDocumentParser requires a DOCX file."
            )

        paragraph_index = 0

        try:
            with ZipFile(path, "r") as archive:

                if "word/document.xml" not in archive.namelist():
                    raise DocumentParseError(
                        "Invalid DOCX document: main document XML is missing."
                    )

                with archive.open("word/document.xml") as xml_stream:

                    parser = etree.iterparse(
                        xml_stream,
                        events=("end",),
                        tag=PARAGRAPH_TAG,
                        resolve_entities=False,
                        no_network=True,
                        load_dtd=False,
                        huge_tree=False,
                    )

                    for _, paragraph in parser:

                        parts = []

                        # Reconstruct paragraph text while preserving
                        # tabs and explicit line breaks.
                        for element in paragraph.iter():

                            if element.tag == TEXT_TAG:
                                if element.text:
                                    parts.append(element.text)

                            elif element.tag == TAB_TAG:
                                parts.append("\t")

                            elif element.tag in (
                                BREAK_TAG,
                                CARRIAGE_RETURN_TAG,
                            ):
                                parts.append("\n")

                        paragraph_text = "".join(parts).strip()

                        if paragraph_text:

                            for section_index, text in enumerate(
                                iter_string_sections(paragraph_text)
                            ):

                                yield ExtractedSection(
                                    text=text,
                                    metadata={
                                        "parser": "docx",
                                        "paragraph_number": paragraph_index + 1,
                                        "section_index": section_index,
                                    },
                                )

                        paragraph_index += 1

                        # Release processed XML elements so a large
                        # document does not accumulate the full XML tree.
                        paragraph.clear()

                        while paragraph.getprevious() is not None:
                            del paragraph.getparent()[0]

        except DocumentParseError:
            raise

        except BadZipFile as exception:
            raise DocumentParseError(
                "The DOCX file is not a valid ZIP-based Word document."
            ) from exception

        except (
            OSError,
            etree.XMLSyntaxError,
            ValueError,
            KeyError,
        ) as exception:
            raise DocumentParseError(
                "Unable to extract text from the Word document."
            ) from exception