"""压力模型法定位：比较单管爆裂假设，输出有依据的候选管段。

## 原理

漏损会改变管段流量 → 改变水头损失 → 在各压力监测点产生压力降。
每条管段对每个监测点的影响是**可计算的**（离线用 `demo_model` 的
「分区基线 + 沿程固定偏移 − 泄漏线性压降」模型算好，不做水力计算），
组成灵敏度矩阵 `S`（监测点 × 管段，单位 MPa/(m³/h)）后，对每条管段
单独拟合非负漏量并比较残差：

    q_j = max(0, S_j·Δp / ‖S_j‖²)
    e_j = ‖S_j·q_j − Δp‖₂

`Δp` 是各监测点相对自身基线的压力降，按 `e_j` 从小到大排序。
该方法假定**一次只爆一条管段**；并发漏损不能这样确定。

由于 6 条演示管段只有 5 个监测点，联合反解欠定。单管假设
在这份模拟拓扑上的配对基准中略优于原 NNLS；仍需现场模型与标定数据。

## 与旧实现的关系

旧实现是一张**硬编码的影响权重矩阵**（5 条演示管段 × PA/PB 两个传感器），
而模拟器当时给同分区所有压力计发**同一个压力值**，导致：

- 所有传感器读数完全同步 → 灵敏度矩阵秩恒为 1
- 加权和恒等于常数比 → 排序结果只由先验权重决定，与实测残差无关

实测 22 条历史告警的候选集**永远是同 3 条管段**，只有顺序在换。

现在模拟器按"分区基线 + 沿程固定偏移 − 泄漏线性压降"生成各节点压力（不做水力计算）。
同模型配对基准中 5 个压力测点的管段级命中约 96%，但这个数只反映算法与生成模型的
一致性，不含真实管网误差，详见
`scripts/ml/benchmark_pressure_localization.py`。低信噪比或测点不足时不输出候选。

## 能力边界

这是**粗定位**：输出"漏在哪条管段"（管长 120~216 m），不输出管段内的里程。
只有三条演示分区、每区六条管段的标定矩阵；不能直接定位 7288 条
属性表管段。真实管网需另建水力模型、压力计与管段映射并取得现场真值。
"""

from __future__ import annotations

import json
import logging
from dataclasses import dataclass
from pathlib import Path

import numpy as np

logger = logging.getLogger(__name__)

# 灵敏度矩阵文件（由 scripts/export_sensitivity.py 生成）
MODEL_PATH = Path(__file__).resolve().parent.parent / "config" / "pipe_sensitivity.json"

# 压力残差小于该值（MPa）时视为没有有效证据，不给出候选
MIN_RESIDUAL_MPA = 0.014  # 演示噪声 σ≈0.007 MPa 的两倍
# 反解出的漏量低于该值（m³/h）视为该管段无关
MIN_LEAK_Q_M3H = 3.0


@dataclass(frozen=True, slots=True)
class PipeCandidate:
    pipe_id: str
    from_node: str
    to_node: str
    score: float
    evidence: str

    def to_dict(self) -> dict[str, object]:
        return {
            "pipeId": self.pipe_id,
            "fromNode": self.from_node,
            "toNode": self.to_node,
            "score": round(self.score, 3),
            "evidence": self.evidence,
        }


@dataclass(frozen=True, slots=True)
class _ZoneModel:
    monitors: tuple[str, ...]              # 压力传感器后缀，如 ("PA","PB","PC","PD","PE")
    pipes: tuple[dict, ...]                # 每条管段的 pipeNo / fromNode / toNode / lengthM
    matrix: np.ndarray                     # (监测点, 管段)，MPa/(m³/h)


_models: dict[int, "_ZoneModel | None"] = {}


def load_model(zone_id: int) -> "_ZoneModel | None":
    """加载（并缓存）该分区的灵敏度模型。文件缺失时返回 None 并告警一次。"""
    if zone_id in _models:
        return _models[zone_id]

    model: "_ZoneModel | None" = None
    try:
        document = json.loads(MODEL_PATH.read_text(encoding="utf-8"))
        zone = document["zones"].get(str(zone_id))
        if zone is not None:
            model = _ZoneModel(
                monitors=tuple(zone["monitors"]),
                pipes=tuple(zone["pipes"]),
                matrix=np.asarray(zone["matrix"], dtype=np.float64),
            )
    except (OSError, KeyError, ValueError, TypeError) as exc:
        logger.warning(
            "压力灵敏度模型不可用（%s）：%s。请运行 python scripts/export_sensitivity.py "
            "重新导出；本次将不给出管段候选。",
            MODEL_PATH, exc,
        )

    _models[zone_id] = model
    return model


def rank_pipes(
    zone_id: int,
    pressure_residuals: dict[str, float],
    top_k: int = 3,
) -> list[PipeCandidate]:
    """按压力残差反解候选管段。

    Args:
        zone_id: DMA 分区号。
        pressure_residuals: 各压力传感器的压力降（MPa，正值表示下降），
            键为传感器后缀（`PA`/`PB`/`PC`/`PD`/`PE`）。
        top_k: 返回前几条候选。

    Returns:
        候选管段列表（按可能性降序）。证据不足或模型缺失时返回空列表 ——
        **宁可不给候选，也不要给一个没依据的排序**（旧实现的教训）。
    """
    model = load_model(zone_id)
    if model is None:
        return []

    observed = [(index, float(pressure_residuals[name]))
                for index, name in enumerate(model.monitors)
                if name in pressure_residuals and np.isfinite(pressure_residuals[name])]
    # Missing pressure gauges are not zero-pressure-drop measurements.
    if len(observed) < 3:
        return []
    rows = [index for index, _ in observed]
    residual = np.array([max(0.0, value) for _, value in observed], dtype=np.float64)
    if float(residual.max()) < MIN_RESIDUAL_MPA:
        return []
    matrix = model.matrix[rows, :]
    if matrix.shape[1] != len(model.pipes) or not np.isfinite(matrix).all():
        logger.warning("压力模型矩阵损坏 zone=%s", zone_id)
        return []
    denominator = np.sum(matrix * matrix, axis=0)
    q_hat = np.maximum(0.0, matrix.T @ residual / np.maximum(denominator, 1e-15))
    misfit = np.linalg.norm(residual[:, None] - matrix * q_hat[None, :], axis=0)
    order = np.argsort(misfit, kind="stable")
    selected = [int(index) for index in order if q_hat[index] >= MIN_LEAK_Q_M3H][:max(1, top_k)]
    if not selected:
        return []
    noise_scale = max(0.007 * np.sqrt(len(observed)), 1e-6)
    return [
        PipeCandidate(
            pipe_id=str(model.pipes[index]["pipeNo"]),
            from_node=str(model.pipes[index]["fromNode"]),
            to_node=str(model.pipes[index]["toNode"]),
            score=float(np.exp(-(misfit[index] - misfit[selected[0]]) / noise_scale)),
            evidence=(
                f"{len(observed)} 个压力测点的单管假设拟合，估计漏量 {q_hat[index]:.1f} m³/h"
                f"（拟合残差 {misfit[index] * 1000:.1f} kPa；分数只用于排序）"
            ),
        )
        for index in selected
    ]


def rank_demo_pipes(
    zone_id: int,
    pressure_residuals: dict[str, float],
    top_k: int = 3,
) -> list[PipeCandidate]:
    """兼容旧调用名。当前使用单管假设拟合，调用方无需改动。"""
    return rank_pipes(zone_id, pressure_residuals, top_k=top_k)
