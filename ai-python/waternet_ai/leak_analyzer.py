"""
漏损研判引擎：设备级规则 + scikit-learn 异常检测。

研判流水线：
  1. 接收聚合窗口消息，按设备维护滑动窗口缓冲区
  2. 规则层：用压力偏低、压力波动和聚合异常标记识别单设备异常
  3. 统计层：IsolationForest 多变量辅助评分（只用历史样本）
  4. 融合层：ML 只能给规则结论有限加权，输出 LeakJudgment 供 Deepseek 参考或独立发布
"""

from __future__ import annotations

import logging
from collections import defaultdict, deque
from dataclasses import dataclass
from datetime import datetime, timedelta
from statistics import median
from typing import Deque

import numpy as np
from sklearn.ensemble import IsolationForest

from waternet_ai.config import AppConfig
from waternet_ai.models import FlowAggMessage, LeakJudgment
from waternet_ai.protocol import (
    ABNORMAL_FLOW_PRESS,
    ABNORMAL_FLOW_SPIKE,
    ABNORMAL_NONE,
    ABNORMAL_PRESS_HIGH,
    ABNORMAL_PRESS_LOW,
    EVIDENCE_COMBINED,
    EVIDENCE_NOISE,
    LEAK_LEVEL_MAX,
    LEAK_LEVEL_MIN,
    SOURCE_AGG,
)

logger = logging.getLogger(__name__)

# IsolationForest 训练只使用历史样本，当前样本只用于评分。
ML_MIN_SAMPLES = 8

# decision_function 的量纲随特征集合变化，给 MAD 尺度设下限，避免零方差列
# 把浮点抖动放大成“满额异常”。
DECISION_MIN_SCALE = 1e-3

# IsolationForest 属于辅助信号：只能给规则结论加权，不能单独把候选推过发布阈值。
ML_MAX_CONFIDENCE_BONUS = 0.15

# 可用维度少于 3 时辅助模型弃权。压力计的流量列恒为 0，只剩两个近乎共线性的
# 压力维度，此时 IsolationForest 的“离群”没有物理含义，只会输出噪声。
ML_MIN_FEATURES = 3

# DMA 分区 ID → 展示名称（与数据库 dma_zone 的湖州水务单分区对齐）
_ZONE_LABELS: dict[int, str] = {
    1: "湖州水务DMA（DMA-HZ-01）",
}


@dataclass(slots=True)
class AnalysisCandidate:
    """通过预筛选、待进入 Deepseek / 发布的候选。"""

    message: FlowAggMessage
    rule_judgment: LeakJudgment
    ml_score: float  # 0~1，越高越异常
    event_type: str = "UNKNOWN"  # GRADUAL | BURST | UNKNOWN
    reason_codes: tuple[str, ...] = ()


class LeakAnalyzer:
    """漏损研判分析器。"""

    def __init__(self, config: AppConfig) -> None:
        self._config = config
        self._buffers: dict[str, Deque[FlowAggMessage]] = defaultdict(
            lambda: deque(maxlen=config.analysis_buffer_size)
        )
        self._last_alarm: dict[str, datetime] = {}

    def ingest(self, message: FlowAggMessage) -> AnalysisCandidate | None:
        """
        摄入一条聚合窗口消息，返回待研判候选；无需研判时返回 None。

        预筛选条件（满足任一）：
          - 非 FLOW_SPIKE 的聚合异常信号
          - 设备规则得分 >= 0.5
          - IsolationForest 异常得分 >= 0.6（历史样本充足时）
        """
        if message.source != SOURCE_AGG:
            logger.debug("忽略非聚合窗口来源消息: source=%s", message.source)
            return None

        buf = self._buffers[message.device_id]
        buf.append(message)

        rule = self._rule_judge(message, list(buf))
        ml_score = self._ml_anomaly_score(buf)
        event_type = "UNKNOWN"
        reason_codes: tuple[str, ...] = ()

        # 同一处漏损会同时命中该管段的流量计与压力计，按分区冷却去重，
        # 避免给同一事件开出多张工单。
        if self._in_cooldown(message.device_id) or self._in_cooldown(
            f"zone:{message.zone_id}"
        ):
            logger.debug(
                "设备 %s / 分区 %s 处于预警冷却期，跳过发布",
                message.device_id,
                message.zone_id,
            )
            return None

        # 兼容历史聚合器的 FLOW_SPIKE：可能由不同设备类型混算导致，不能单独作为
        # 告警依据。
        cpp_signal = message.is_abnormal and message.abnormal_type != ABNORMAL_FLOW_SPIKE
        should_analyze = cpp_signal or rule.confidence >= 0.5 or ml_score >= 0.6
        if not should_analyze:
            return None

        # 样本不足时不把 ml=0 当作正常证据；只有真正出分才融合。
        # 融合是“给规则结论加分”而不是“按 ML 权重重算”，否则辅助模型的抖动
        # 会单独把候选推过发布阈值，误报无法归因。
        if ml_score > 0.0:
            rule.confidence = min(
                1.0,
                rule.confidence + ML_MAX_CONFIDENCE_BONUS * ml_score,
            )
            rule.triggered_by = "COMBINED" if ml_score >= 0.6 else "RULE"

        logger.info(
            "漏损候选 zone=%s device=%s type=%s abnormal=%s rule_conf=%.2f ml_score=%.2f",
            message.zone_id,
            message.device_id,
            event_type,
            message.abnormal_type,
            rule.confidence,
            ml_score,
        )
        return AnalysisCandidate(
            message=message,
            rule_judgment=rule,
            ml_score=ml_score,
            event_type=event_type,
            reason_codes=reason_codes,
        )

    def mark_published(self, message: FlowAggMessage) -> None:
        """记录预警发布时间，同时启动设备级与分区级冷却计时。

        分区级去重是必需的：同一处漏损会先后从该管段的流量计和压力计命中，
        只按设备去重会给同一个事件开出多张工单。
        """
        now = datetime.now()
        self._last_alarm[message.device_id] = now
        self._last_alarm[f"zone:{message.zone_id}"] = now

    def get_history(self, device_id: str) -> list[FlowAggMessage]:
        """获取设备历史缓冲区快照。"""
        return list(self._buffers.get(device_id, []))

    def finalize_judgment(
        self,
        candidate: AnalysisCandidate,
        ai_judgment: LeakJudgment | None,
    ) -> LeakJudgment | None:
        """
        决定是否发布。

        Deepseek 只补充自然语言建议，不能提升本地算法置信度、篡改位置或改变告警等级。
        这样即使API不可用、返回不稳定或网络断开，检测结果仍可复现。
        """
        rule = candidate.rule_judgment

        if ai_judgment is not None:
            merged = LeakJudgment(
                device_id=rule.device_id,
                zone_id=rule.zone_id,
                leak_level=rule.leak_level,
                leak_location=rule.leak_location,
                alarm_desc=rule.alarm_desc,
                confidence=rule.confidence,
                evidence_type=rule.evidence_type,
                suggest_action=ai_judgment.suggest_action or rule.suggest_action,
                triggered_by=rule.triggered_by,
                event_type=rule.event_type,
                candidate_pipes=rule.candidate_pipes,
                model_version=rule.model_version,
            )
        elif self._config.rule_only_fallback:
            merged = rule
        else:
            logger.info("Deepseek 不可用且未启用规则兜底，跳过发布 device=%s", rule.device_id)
            return None

        if merged.confidence < self._config.min_confidence_to_publish:
            logger.info(
                "置信度不足，跳过发布 device=%s confidence=%.2f threshold=%.2f",
                merged.device_id,
                merged.confidence,
                self._config.min_confidence_to_publish,
            )
            return None

        return merged

    def _in_cooldown(self, device_id: str) -> bool:
        last = self._last_alarm.get(device_id)
        if last is None:
            return False
        return datetime.now() - last < timedelta(seconds=self._config.alarm_cooldown_sec)

    def _rule_judge(
        self,
        msg: FlowAggMessage,
        history: list[FlowAggMessage],
    ) -> LeakJudgment:
        """基于异常类型与压力波动的设备级规则研判。"""
        score = 0.0
        leak_level = LEAK_LEVEL_MIN
        evidence = EVIDENCE_COMBINED
        desc_parts: list[str] = []

        abnormal = msg.abnormal_type or ABNORMAL_NONE

        if abnormal == ABNORMAL_PRESS_LOW:
            score += 0.35
            leak_level = max(leak_level, 2)
            evidence = EVIDENCE_COMBINED
            desc_parts.append(f"压力偏低（均值 {msg.avg_press:.3f} MPa）")
        elif abnormal == ABNORMAL_PRESS_HIGH:
            score += 0.25
            leak_level = max(leak_level, 1)
            desc_parts.append(f"压力偏高（均值 {msg.avg_press:.3f} MPa）")
        elif abnormal == ABNORMAL_FLOW_SPIKE:
            # FLOW_SPIKE 仅作为日志信息，避免继承旧版跨设备均值造成的误报。
            pass
        elif abnormal == ABNORMAL_FLOW_PRESS:
            score += 0.55
            leak_level = max(leak_level, 3)
            evidence = EVIDENCE_COMBINED
            desc_parts.append("流量与压力同时异常")

        if msg.is_abnormal and abnormal == ABNORMAL_NONE:
            score += 0.3
            desc_parts.append("聚合数据标记异常")

        # 压力骤降
        press_drop = msg.avg_press - msg.min_press
        if press_drop > 0.05:
            score += 0.15
            leak_level = max(leak_level, 2)
            desc_parts.append(f"压力波动大（落差 {press_drop:.3f} MPa）")

        score = min(1.0, score)
        if score >= 0.7:
            leak_level = max(leak_level, 3)
        elif score >= 0.45:
            leak_level = max(leak_level, 2)

        zone_label = _ZONE_LABELS.get(msg.zone_id, f"DMA分区{msg.zone_id}")
        alarm_desc = "；".join(desc_parts) if desc_parts else f"{zone_label} 流量压力模式异常"
        leak_location = f"{zone_label} 设备节点 {msg.device_id}"

        return LeakJudgment(
            device_id=msg.device_id,
            zone_id=msg.zone_id,
            leak_level=leak_level,
            leak_location=leak_location,
            alarm_desc=alarm_desc,
            confidence=score,
            evidence_type=evidence,
            suggest_action="建议核查该管段流量与压力并安排测漏",
            triggered_by="RULE",
        )

    def _ml_anomaly_score(self, buffer: Deque[FlowAggMessage]) -> float:
        """
        按设备做辅助异常评分：训练只使用当前样本之前的历史记录。

        Returns:
            0~1 异常得分；样本不足时返回 0
        """
        if len(buffer) < ML_MIN_SAMPLES:
            return 0.0

        messages = list(buffer)
        matrix = np.array(
            [
                [m.avg_flow, m.max_flow, m.avg_press, m.min_press]
                for m in messages[:-1]
            ],
            dtype=np.float64,
        )
        current = np.array(
            [
                messages[-1].avg_flow,
                messages[-1].max_flow,
                messages[-1].avg_press,
                messages[-1].min_press,
            ],
            dtype=np.float64,
        )
        return self._forest_score(matrix, current)

    def _forest_score(self, train: np.ndarray, current: np.ndarray) -> float:
        """把 IsolationForest 的 decision_function 相对化到历史分布的稳健 z 分。

        旧实现按历史的 5%~95% 分位数做线性归一：当特征集合近乎零方差（例如压力计的
        流量列恒为 0）时 span 退化为 1e-6，任何普通读数都会被打成满分，辅助模型就从
        判别器退化成误报放大器。这里同时剔除零方差列，并给尺度设下限。
        """
        if train.ndim != 2 or len(train) < ML_MIN_SAMPLES - 1:
            return 0.0
        if not np.isfinite(train).all() or not np.isfinite(current).all():
            return 0.0

        keep = [
            column
            for column in range(train.shape[1])
            if float(train[:, column].max() - train[:, column].min()) > 1e-9
        ]
        if len(keep) < ML_MIN_FEATURES:
            return 0.0
        train = train[:, keep]
        current = current[keep]

        try:
            forest = IsolationForest(
                n_estimators=200,
                contamination=self._config.anomaly_contamination,
                random_state=42,
            )
            forest.fit(train)
            current_decision = float(forest.decision_function(current.reshape(1, -1))[0])
            history_decisions = [
                float(value) for value in forest.decision_function(train)
            ]
            # decision_function 越小越异常；contamination 只整体平移该值，
            # 所以做 MAD 相对化后它不再影响得分。
            z = (
                median(history_decisions) - current_decision
            ) / max(self._robust_scale(history_decisions), DECISION_MIN_SCALE)
            return self._sigmoid((z - 2.0) / 1.0)
        except Exception as exc:
            logger.warning("IsolationForest 计算失败: %s", exc)
            return 0.0

    @staticmethod
    def _robust_scale(values: list[float]) -> float:
        """MAD稳健尺度，能降低少量尖峰对基线的影响。"""
        if not values:
            return 1.0
        center = median(values)
        mad = median([abs(v - center) for v in values])
        return max(1.4826 * mad, 1e-6)

    @classmethod
    def _robust_z(
        cls,
        value: float,
        values: list[float],
        min_scale: float = 0.001,
    ) -> float:
        if not values:
            return 0.0
        center = median(values)
        return (value - center) / max(cls._robust_scale(values), min_scale)

    @staticmethod
    def _sigmoid(value: float) -> float:
        return float(1.0 / (1.0 + np.exp(-np.clip(value, -30.0, 30.0))))
