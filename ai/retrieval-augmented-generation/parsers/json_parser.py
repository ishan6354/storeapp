from collections import defaultdict
from pathlib import Path
from typing import Iterator

import ijson

from ijson.common import JSONError

from parsers.base import (
    DocumentParseError,
    ExtractedSection,
    iter_string_sections,
)


class JsonDocumentParser:
    """
    Extracts structured content from JSON documents.

    Features:

    - Incremental JSON parsing using ijson.
    - Preserves JSON field paths.
    - Supports nested objects and arrays.
    - Handles strings, numbers, booleans and null values.
    - Splits large extracted values into bounded sections.

    Example:

        {
            "database": {
                "name": "PostgreSQL"
            }
        }

    Produces:

        database.name: PostgreSQL
    """

    def parse(
        self,
        path: Path,
    ) -> Iterator[ExtractedSection]:

        if not path.is_file():
            raise DocumentParseError(
                "JSON document does not exist."
            )

        if path.suffix.lower() != ".json":
            raise DocumentParseError(
                "JsonDocumentParser requires a JSON file."
            )

        # Multiple array elements can have the same ijson prefix.
        # Track their occurrence number to retain useful identification.
        path_occurrences = defaultdict(int)

        try:
            # Binary mode is required by ijson.
            with path.open("rb") as document:

                for prefix, event, value in ijson.parse(document):

                    # Only extract actual JSON values.
                    # Container-start and container-end events are
                    # represented through the paths of their child values.
                    if event not in (
                        "string",
                        "number",
                        "boolean",
                        "null",
                    ):
                        continue

                    json_path = prefix or "$"

                    occurrence = path_occurrences[json_path]
                    path_occurrences[json_path] += 1

                    # Convert JSON values into readable text.
                    if event == "null":
                        value_text = "null"

                    elif event == "boolean":
                        value_text = (
                            "true" if value else "false"
                        )

                    else:
                        value_text = str(value)

                    # Keep the field name alongside its value.
                    formatted_text = (
                        f"{json_path}: {value_text}"
                    )

                    for section_index, text in enumerate(
                        iter_string_sections(formatted_text)
                    ):

                        yield ExtractedSection(
                            text=text,
                            metadata={
                                "parser": "json",
                                "json_path": json_path,
                                "value_occurrence": occurrence,
                                "section_index": section_index,
                                "value_type": event,
                            },
                        )

        except (
            OSError,
            UnicodeError,
            ValueError,
            JSONError,
        ) as exception:

            raise DocumentParseError(
                "Unable to extract content from the JSON document."
            ) from exception