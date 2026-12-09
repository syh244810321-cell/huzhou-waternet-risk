"""
跨语言消息体数据模型（dataclass）。

字段命名采用 snake_case（Python 惯例），JSON 序列化时映射为 camelCase，
与 Java DTO 的 JSON 字段完全一致。
"""

from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime
from typing import Any


@dataclass(slots=True)
class FlowAggMessage:
    """聚合窗口消息体（由 PostgreSQL 设备遥测聚合而成）。"""

    version: str
    msg_id: str
    source: str
    device_id: str
    zone_id: int
    device_type: int
    agg_window_sec: int
    avg_flow: float
    max_flow: float
    avg_press: float
    min_press: float
    max_press: float
    signal_type: str
    abnormal_type: str
    is_abnormal: bool
    collect_time: datetime
    data_source: int

    @classmethod
    def from_json_dict(cls, data: dict[str, Any]) -> FlowAggMessage:
        """从 JSON 字典解析（camelCase 键名）。"""
        collect_raw = data.get("collectTime") or data.get("collect_time")
        if isinstance(collect_raw, str):
            from waternet_ai.protocol import DATETIME_PATTERN

            collect_time = datetime.strptime(collect_raw, DATETIME_PATTERN)
        elif isinstance(collect_raw, datetime):
            collect_time = collect_raw
        else:
            raise ValueError(f"collectTime 格式非法: {collect_raw!r}")

        return cls(
            version=str(data["version"]),
            msg_id=str(data["msgId"]),
            source=str(data["source"]),
            device_id=str(data["deviceId"]),
            zone_id=int(data["zoneId"]),
            device_type=int(data["deviceType"]),
            agg_window_sec=int(data["aggWindowSec"]),
            avg_flow=float(data["avgFlow"]),
            max_flow=float(data["maxFlow"]),
            avg_press=float(data["avgPress"]),
            min_press=float(data["minPress"]),
            max_press=float(data["maxPress"]),
            signal_type=str(data["signalType"]),
            abnormal_type=str(data.get("abnormalType", "NONE")),
            is_abnormal=bool(data.get("isAbnormal", False)),
            collect_time=collect_time,
            data_source=int(data.get("dataSource", 3)),
        )


@dataclass(slots=True)
class LeakJudgment:
    """漏损研判中间结果（规则引擎 / Deepseek 共用）。"""

    device_id: str
    zone_id: int
    leak_level: int
    leak_location: str
    alarm_desc: str
    confidence: float
    evidence_type: str
    suggest_action: str
    triggered_by: str = "RULE"  # RULE | DEEPSEEK | COMBINED
    event_type: str = "UNKNOWN"  # GRADUAL | BURST | UNKNOWN
    candidate_pipes: list[dict[str, Any]] = field(default_factory=list)
    model_version: str = "hybrid-v1"


@dataclass(slots=True)
class AiAlarmPayload:
    """Python AI_ALARM 主题推送载荷。"""

    zone_id: int
    device_id: str
    leak_level: int
    leak_location: str
    alarm_time: datetime
    alarm_desc: str
    confidence: float
    evidence_type: str
    suggest_action: str
    msg_id: str = field(default="")
    event_type: str = "UNKNOWN"
    candidate_pipes: list[dict[str, Any]] = field(default_factory=list)
    model_version: str = "hybrid-v1"

    def to_json_dict(self) -> dict[str, Any]:
        """序列化为 Java AiAlarmMessage 兼容的 camelCase JSON 字典。"""
        from waternet_ai.protocol import DATETIME_PATTERN, SOURCE_PYTHON, VERSION

        return {
            "version": VERSION,
            "msgId": self.msg_id,
            "source": SOURCE_PYTHON,
            "zoneId": self.zone_id,
            "deviceId": self.device_id,
            "leakLevel": self.leak_level,
            "leakLocation": self.leak_location,
            "alarmTime": self.alarm_time.strftime(DATETIME_PATTERN),
            "alarmDesc": self.alarm_desc,
            "confidence": round(self.confidence, 2),
            "evidenceType": self.evidence_type,
            "suggestAction": self.suggest_action,
            "eventType": self.event_type,
            "candidatePipes": self.candidate_pipes,
            "modelVersion": self.model_version,
        }
