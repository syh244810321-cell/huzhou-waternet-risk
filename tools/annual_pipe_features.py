"""Leakage-safe static features from the supplied pipe geometry and attributes.

Only SHP coordinates and DBF pipe IDs are read. DBF accident, burst and risk
fields are intentionally never exposed to the model.
"""
from __future__ import annotations

import math
import struct
import zipfile
from collections import defaultdict
from pathlib import Path

import numpy as np
import pandas as pd

ROOT = Path(__file__).resolve().parents[1]
DEFAULT_SHAPE = ROOT / "local-runtime" / "source-data" / "管网管道shapefile.zip"


def _dbf_ids(blob: bytes) -> list[str]:
    count = struct.unpack_from("<I", blob, 4)[0]
    header_size = struct.unpack_from("<H", blob, 8)[0]
    record_size = struct.unpack_from("<H", blob, 10)[0]
    offset = 1
    id_column = None
    for pos in range(32, header_size - 1, 32):
        if blob[pos] == 13:
            break
        name = blob[pos:pos + 11].split(b"\0", 1)[0].decode("ascii")
        width = blob[pos + 16]
        if name == "ID":
            id_column = offset, width
        offset += width
    if id_column is None:
        raise ValueError("Geometry DBF lacks ID")
    start, width = id_column
    ids = []
    for row in range(count):
        base = header_size + row * record_size
        if blob[base] == 42:
            raise ValueError("Deleted DBF pipe record is unsupported")
        ids.append(blob[base + start:base + start + width].strip().decode("ascii"))
    if len(set(ids)) != len(ids):
        raise ValueError("Geometry DBF pipe IDs are not unique")
    return ids


def _lines(blob: bytes) -> list[list[tuple[float, float]]]:
    if struct.unpack_from(">i", blob, 0)[0] != 9994:
        raise ValueError("Invalid SHP magic")
    position = 100
    result = []
    while position < len(blob):
        _, words = struct.unpack_from(">ii", blob, position)
        position += 8
        record = memoryview(blob)[position:position + words * 2]
        position += words * 2
        shape_type = struct.unpack_from("<i", record, 0)[0]
        if shape_type not in (3, 13, 23):
            raise ValueError(f"Expected polyline SHP, got {shape_type}")
        part_count, point_count = struct.unpack_from("<ii", record, 36)
        if part_count != 1 or point_count < 2:
            raise ValueError("Each pipe must have one line with at least two vertices")
        points = [struct.unpack_from("<dd", record, 44 + 4 * part_count + i * 16)
                  for i in range(point_count)]
        result.append(points)
    return result


def geometry_features(frame: pd.DataFrame, shape_path: Path = DEFAULT_SHAPE) -> pd.DataFrame:
    """Return one row per input ID, using no event or outcome fields."""
    with zipfile.ZipFile(shape_path) as source:
        def member(suffix: str) -> bytes:
            names = [name for name in source.namelist() if name.lower().endswith("demopipes." + suffix)]
            if len(names) != 1:
                raise ValueError(f"Expected exactly one DemoPipes.{suffix} in {shape_path}")
            return source.read(names[0])

        projection = member("prj").decode("utf-8", errors="replace")
        if "Local_Assumed" not in projection or 'UNIT["Meter"' not in projection:
            raise ValueError("Pipe geometry units/projection differ from audited source")
        ids = _dbf_ids(member("dbf"))
        lines = _lines(member("shp"))
    if len(ids) != len(lines):
        raise ValueError("SHP and DBF rows disagree")
    frame_ids = frame["ID"].astype(str).tolist()
    if set(frame_ids) != set(ids):
        raise ValueError("Geometry IDs and pipe attribute IDs differ; provide matching-year geometry")

    lengths = {}
    endpoints = {}
    incident: dict[tuple[float, float], set[str]] = defaultdict(set)
    for pipe_id, points in zip(ids, lines):
        length = sum(math.dist(left, right) for left, right in zip(points, points[1:]))
        if not np.isfinite(length) or length <= 0:
            raise ValueError(f"Invalid geometry length for pipe {pipe_id}")
        lengths[pipe_id] = length
        # Only actual line endpoints create connections. Crossing interiors do not.
        start = tuple(round(value, 2) for value in points[0])
        finish = tuple(round(value, 2) for value in points[-1])
        endpoints[pipe_id] = start, finish
        incident[start].add(pipe_id)
        incident[finish].add(pipe_id)

    indexed = frame.set_index("ID")
    age = pd.to_numeric(indexed["PIPEAGE"], errors="coerce")
    diameter = pd.to_numeric(indexed["GJ"], errors="coerce")
    material = indexed["CZ"].astype(str)
    depth_start = pd.to_numeric(indexed["QDMS"], errors="coerce")
    depth_finish = pd.to_numeric(indexed["ZDMS"], errors="coerce")
    rows = []
    for pipe_id in frame_ids:
        start, finish = endpoints[pipe_id]
        neighbors = (incident[start] | incident[finish]) - {pipe_id}
        neighbor_ids = sorted(neighbors)
        neighbor_age = age.reindex(neighbor_ids)
        neighbor_diameter = diameter.reindex(neighbor_ids)
        rows.append({
            "ID": pipe_id,
            "PIPELEN": lengths[pipe_id],
            "LOG_PIPELEN": math.log1p(lengths[pipe_id]),
            "END_DEG_MIN": min(len(incident[start]), len(incident[finish])),
            "END_DEG_MAX": max(len(incident[start]), len(incident[finish])),
            "NEIGHBOR_COUNT": len(neighbors),
            "IS_DEAD_END": int(len(incident[start]) == 1 or len(incident[finish]) == 1),
            "NEIGHBOR_AGE_MEAN": float(neighbor_age.mean()) if len(neighbor_ids) else np.nan,
            "NEIGHBOR_DIAMETER_MEAN": float(neighbor_diameter.mean()) if len(neighbor_ids) else np.nan,
            "NEIGHBOR_MATERIAL_CHANGE": (
                float(np.mean(material.reindex(neighbor_ids).to_numpy() != material.loc[pipe_id]))
                if len(neighbor_ids) else np.nan),
            "END_DEPTH_DIFF": abs(depth_start.loc[pipe_id] - depth_finish.loc[pipe_id]),
        })
    return pd.DataFrame(rows)
