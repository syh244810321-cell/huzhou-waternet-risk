"""
ZeroMQ PUB 客户端：推送 AI_ALARM 预警至 Java 后端。

绑定独立端口（默认 tcp://127.0.0.1:5556），供 Java 后端订阅 AI_ALARM。
Java 后端通过第二路 SUB 连接此端口，仅订阅 AI_ALARM 主题。
"""

from __future__ import annotations

import json
import logging
import os
import time
import uuid
from datetime import datetime
from pathlib import Path

import zmq

from waternet_ai.config import PROJECT_ROOT, AppConfig
from waternet_ai.models import AiAlarmPayload, LeakJudgment
from waternet_ai.protocol import TOPIC_AI_ALARM

logger = logging.getLogger(__name__)

# 每条已发布预警落一份 JSONL，供离线回测与人工复盘使用。
# repair_order 只保留了 level/location，置信度、证据类型和候选管段在入库时被丢弃，
# 没有这份留痕就无法计算误报率与 Top-k 定位命中率。
ALARM_SINK_PATH = Path(
    os.getenv("WATERNET_ALARM_SINK")
    or PROJECT_ROOT.parent / "local-runtime" / "ai-alarms.jsonl"
)

# 与 IOT-Simulate 共用同一个演示轮次标识，回测才能把"哪批告警对哪批注入"分开。
# 依次尝试：演示脚本下发的环境变量 → 模拟器写下的共享文件 → 退化为时间+进程号。
# 第三种情况只出现在 AI 先于模拟器启动时，此时回测会因两边对不上而打印警告。
def _resolve_run_id() -> str:
    from_env = os.getenv("WATERNET_DEMO_RUN_ID")
    if from_env:
        return from_env.strip()
    marker = ALARM_SINK_PATH.parent / ".current-run-id"
    try:
        if marker.exists():
            value = marker.read_text(encoding="utf-8").strip()
            if value:
                return value
    except OSError as exc:
        logger.warning("读取轮次标识失败: %s", exc)
    return f"{time.strftime('%Y%m%d-%H%M%S')}-{os.getpid()}"


RUN_ID = _resolve_run_id()


class AiAlarmPublisher:
    """AI_ALARM 主题发布器。"""

    def __init__(self, config: AppConfig) -> None:
        self._config = config
        self._context = zmq.Context()
        self._socket = self._context.socket(zmq.PUB)
        self._socket.setsockopt(zmq.SNDHWM, config.zmq_snd_hwm)
        self._socket.setsockopt(zmq.LINGER, 0)
        self._socket.setsockopt(zmq.SNDTIMEO, 500)
        self._socket.bind(config.zmq_pub_bind)
        logger.info("ZMQ PUB 已绑定: %s topic=%s", config.zmq_pub_bind, TOPIC_AI_ALARM)

    def close(self) -> None:
        self._socket.close()
        self._context.term()
        logger.info("ZMQ PUB 已关闭")

    def publish(self, judgment: LeakJudgment, alarm_time: datetime | None = None) -> bool:
        """
        将研判结果封装为 AI_ALARM 消息并推送。

        Args:
            judgment: 最终漏损研判结果
            alarm_time: 预警时刻，默认当前时间

        Returns:
            发送成功返回 True
        """
        payload = AiAlarmPayload(
            msg_id=str(uuid.uuid4()),
            zone_id=judgment.zone_id,
            device_id=judgment.device_id,
            leak_level=judgment.leak_level,
            leak_location=judgment.leak_location,
            alarm_time=alarm_time or datetime.now(),
            alarm_desc=judgment.alarm_desc,
            confidence=judgment.confidence,
            evidence_type=judgment.evidence_type,
            suggest_action=judgment.suggest_action,
            event_type=judgment.event_type,
            candidate_pipes=judgment.candidate_pipes,
            model_version=judgment.model_version,
        )

        data = payload.to_json_dict()
        body = json.dumps(data, ensure_ascii=False)
        try:
            self._socket.send_string(TOPIC_AI_ALARM, flags=zmq.SNDMORE)
            self._socket.send_string(body)
            # runId 只写进本地留痕，不上 ZeroMQ 线：Java 的 AiAlarmMessage 没有这个字段。
            self._record_alarm({**data, "runId": RUN_ID})
            logger.info(
                "推送 AI_ALARM device=%s level=%d confidence=%.2f evidence=%s triggered_by=%s",
                judgment.device_id,
                judgment.leak_level,
                judgment.confidence,
                judgment.evidence_type,
                judgment.triggered_by,
            )
            return True
        except zmq.Again:
            logger.warning("AI_ALARM 发送超时 device=%s", judgment.device_id)
        except zmq.ZMQError as exc:
            logger.error("AI_ALARM 发送失败 device=%s err=%s", judgment.device_id, exc)
        return False

    @staticmethod
    def _record_alarm(record: dict) -> None:
        """留痕只影响回测，写盘失败不能阻断预警推送。"""
        try:
            ALARM_SINK_PATH.parent.mkdir(parents=True, exist_ok=True)
            with ALARM_SINK_PATH.open("a", encoding="utf-8") as sink:
                sink.write(json.dumps(record, ensure_ascii=False) + "\n")
        except OSError as exc:
            logger.warning("AI_ALARM 留痕写入失败: %s", exc)
