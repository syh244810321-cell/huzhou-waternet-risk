from io import BytesIO

from PIL import Image, ImageDraw

from waternet_ai.photo_inspector import inspect_image


def _jpeg_bytes(size: tuple[int, int] = (1280, 960)) -> bytes:
    image = Image.new("RGB", size, (120, 150, 180))
    draw = ImageDraw.Draw(image)
    for x in range(0, size[0], 48):
        draw.line((x, 0, x, size[1]), fill=(20, 80, 140), width=4)
    output = BytesIO()
    image.save(output, format="JPEG", quality=92)
    return output.getvalue()


def test_photo_inspection_returns_explainable_result() -> None:
    result = inspect_image(_jpeg_bytes())

    assert result.width == 1280
    assert result.height == 960
    assert len(result.perceptual_hash) == 64
    assert result.quality_status in {"PASS", "WARN", "REJECT"}
    assert result.reasons
