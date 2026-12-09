"""维修现场照片的轻量质检算法。

该模块只负责“照片是否适合作为现场证据”的辅助判断，不自动判断维修是否成功。
当前指标：分辨率、亮度、Laplacian 方差模糊度、感知哈希。
"""

from __future__ import annotations

from dataclasses import dataclass
from io import BytesIO

import numpy as np
from PIL import Image, UnidentifiedImageError


MAX_DIMENSION = 12_000


@dataclass(frozen=True, slots=True)
class PhotoInspection:
    quality_status: str
    quality_score: float
    width: int
    height: int
    blur_score: float
    brightness_score: float
    perceptual_hash: str
    reasons: list[str]
    model_version: str = "photo-quality-v1"

    def to_dict(self) -> dict[str, object]:
        return {
            "qualityStatus": self.quality_status,
            "qualityScore": round(self.quality_score, 4),
            "width": self.width,
            "height": self.height,
            "blurScore": round(self.blur_score, 4),
            "brightnessScore": round(self.brightness_score, 4),
            "perceptualHash": self.perceptual_hash,
            "reasons": self.reasons,
            "modelVersion": self.model_version,
        }


def inspect_image(image_bytes: bytes) -> PhotoInspection:
    """分析一张图片，返回可解释的质量分和原因。"""

    try:
        with Image.open(BytesIO(image_bytes)) as image:
            width, height = image.size
            if width <= 0 or height <= 0 or width > MAX_DIMENSION or height > MAX_DIMENSION:
                raise ValueError("图片尺寸不合法")
            rgb = image.convert("RGB")
    except (UnidentifiedImageError, OSError, ValueError) as exc:
        raise ValueError(f"无法解码图片: {exc}") from exc

    # 质检只在缩略图上计算，避免手机原图占用过多内存；尺寸和哈希仍使用原始比例。
    sample = rgb.copy()
    sample.thumbnail((1024, 1024), Image.Resampling.BILINEAR)
    gray = np.asarray(sample.convert("L"), dtype=np.float32)

    blur_score = _laplacian_variance(gray)
    mean_brightness = float(gray.mean())
    dark_ratio = float((gray < 25).mean())
    bright_ratio = float((gray > 245).mean())
    brightness_score = _brightness_score(mean_brightness, dark_ratio, bright_ratio)
    phash = _phash(rgb)

    min_dimension = min(width, height)
    resolution_score = min(1.0, min_dimension / 720.0)
    blur_quality = min(1.0, blur_score / 300.0)
    quality_score = max(
        0.0,
        min(1.0, 0.45 * blur_quality + 0.30 * brightness_score + 0.25 * resolution_score),
    )

    reasons: list[str] = []
    if min_dimension < 320:
        reasons.append("分辨率过低，建议重新拍摄")
    elif min_dimension < 720:
        reasons.append("分辨率偏低，建议使用原图上传")
    if blur_score < 20:
        reasons.append("画面明显模糊，请重新对焦拍摄")
    elif blur_score < 80:
        reasons.append("画面清晰度偏低，建议重新拍摄")
    if mean_brightness < 28 or dark_ratio > 0.55:
        reasons.append("画面偏暗，请补充照明后拍摄")
    elif mean_brightness > 232 or bright_ratio > 0.55:
        reasons.append("画面过曝，请调整角度后拍摄")

    if min_dimension < 320 or blur_score < 20 or brightness_score < 0.25:
        status = "REJECT"
    elif reasons:
        status = "WARN"
    else:
        status = "PASS"

    return PhotoInspection(
        quality_status=status,
        quality_score=quality_score,
        width=width,
        height=height,
        blur_score=blur_score,
        brightness_score=brightness_score,
        perceptual_hash=phash,
        reasons=reasons or ["分辨率、清晰度和亮度通过基础检查"],
    )


def _brightness_score(mean: float, dark_ratio: float, bright_ratio: float) -> float:
    distance = abs(mean - 128.0) / 128.0
    clipping_penalty = min(1.0, dark_ratio * 1.4 + bright_ratio * 1.4)
    return max(0.0, min(1.0, 1.0 - 0.65 * distance - 0.35 * clipping_penalty))


def _laplacian_variance(gray: np.ndarray) -> float:
    if gray.shape[0] < 3 or gray.shape[1] < 3:
        return 0.0
    center = gray[1:-1, 1:-1]
    laplacian = (
        4.0 * center
        - gray[:-2, 1:-1]
        - gray[2:, 1:-1]
        - gray[1:-1, :-2]
        - gray[1:-1, 2:]
    )
    return float(np.var(laplacian))


def _phash(image: Image.Image) -> str:
    """用 32x32 DCT 的低频 8x8 系数生成 64 位感知哈希。"""
    pixels = np.asarray(image.convert("L").resize((32, 32), Image.Resampling.BILINEAR), dtype=np.float32)
    n = 32
    coordinates = np.arange(n, dtype=np.float32) + 0.5
    frequencies = np.arange(n, dtype=np.float32)[:, None]
    cosine = np.cos((np.pi / n) * frequencies * coordinates)
    coefficients = cosine @ pixels @ cosine.T
    low_frequency = coefficients[:8, :8].flatten()
    median = float(np.median(low_frequency[1:]))
    return "".join("1" if value > median else "0" for value in low_frequency)
