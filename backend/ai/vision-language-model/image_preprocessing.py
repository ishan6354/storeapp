from io import BytesIO

from PIL import Image, ImageOps


def prepare_image(image_bytes: bytes) -> Image.Image:
    """Decode an uploaded image, apply EXIF orientation, and return RGB data."""
    with Image.open(BytesIO(image_bytes)) as uploaded_image:
        uploaded_image.load()

        oriented_image = ImageOps.exif_transpose(uploaded_image)

        try:
            return oriented_image.convert("RGB")
        finally:
            # The context manager owns the original uploaded image.
            if oriented_image is not uploaded_image:
                oriented_image.close()