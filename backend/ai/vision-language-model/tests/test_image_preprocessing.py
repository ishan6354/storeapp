from io import BytesIO

import pytest
from PIL import Image

from image_preprocessing import prepare_image


PIXELS = [
    (255, 0, 0),      # Red
    (0, 255, 0),      # Green
    (0, 0, 255),      # Blue
    (255, 255, 0),    # Yellow
    (255, 0, 255),    # Magenta
    (0, 255, 255),    # Cyan
]


def create_png(orientation=None):
    """Create a small lossless PNG, optionally containing EXIF orientation."""
    source = Image.new("RGB", (3, 2))
    source.putdata(PIXELS)

    buffer = BytesIO()
    save_options = {}

    if orientation is not None:
        exif = Image.Exif()
        exif[274] = orientation
        save_options["exif"] = exif

    source.save(buffer, format="PNG", **save_options)
    source.close()

    return buffer.getvalue()


@pytest.mark.parametrize(
    ("orientation", "expected_size", "expected_pixels"),
    [
        (
            3,
            (3, 2),
            [
                (0, 255, 255),
                (255, 0, 255),
                (255, 255, 0),
                (0, 0, 255),
                (0, 255, 0),
                (255, 0, 0),
            ],
        ),
        (
            6,
            (2, 3),
            [
                (255, 255, 0),
                (255, 0, 0),
                (255, 0, 255),
                (0, 255, 0),
                (0, 255, 255),
                (0, 0, 255),
            ],
        ),
        (
            8,
            (2, 3),
            [
                (0, 0, 255),
                (0, 255, 255),
                (0, 255, 0),
                (255, 0, 255),
                (255, 0, 0),
                (255, 255, 0),
            ],
        ),
    ],
)
def test_prepare_image_applies_exif_orientation(
    orientation,
    expected_size,
    expected_pixels,
):
    image_bytes = create_png(orientation)

    # Confirm that the test image really contains the requested EXIF tag.
    with Image.open(BytesIO(image_bytes)) as source:
        assert source.getexif().get(274) == orientation

    prepared = prepare_image(image_bytes)

    try:
        assert prepared.mode == "RGB"
        assert prepared.size == expected_size
        assert list(prepared.get_flattened_data()) == expected_pixels
    finally:
        prepared.close()


def test_prepare_image_preserves_pixels_without_exif_orientation():
    prepared = prepare_image(create_png())

    try:
        assert prepared.mode == "RGB"
        assert prepared.size == (3, 2)
        assert list(prepared.get_flattened_data()) == PIXELS
    finally:
        prepared.close()


def test_prepare_image_converts_rgba_to_rgb():
    source = Image.new("RGBA", (1, 1), (10, 20, 30, 40))
    buffer = BytesIO()
    source.save(buffer, format="PNG")
    source.close()

    prepared = prepare_image(buffer.getvalue())

    try:
        assert prepared.mode == "RGB"
        assert prepared.getpixel((0, 0)) == (10, 20, 30)
    finally:
        prepared.close()