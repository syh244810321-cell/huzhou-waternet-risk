"""
AI 研判流水线：串联 PostgreSQL 聚合 → 漏损分析 → Deepseek → ZMQ 发布。

线程模型：
  - 主线程：信号处理与优雅退出
  - 聚合线程：按窗口读取 device_flow_press，回调 _on_flow_agg（同步处理，避免竞态）
"""

from __future__ import annotations

import logging
import threading
from datetime import datetime

from waternet_ai.config import AppConfig
from waternet_ai.db_flow_source import DbFlowAggSource
from waternet_ai.deepseek_client import DeepseekClient
from waternet_ai.leak_analyzer import LeakAnalyzer
from waternet_ai.models import FlowAggMessage
from waternet_ai.zmq_publisher import AiAlarmPublisher

logger = logging.getLogger(__name__)


class AiPipeline:
    """漏损 AI 研判主管道。"""

    def __init__(self, config: AppConfig) -> None:
        self._config = config
        self._analyzer = LeakAnalyzer(config)
        self._deepseek = DeepseekClient(config)
        self._publisher = AiAlarmPublisher(config)
        self._source = DbFlowAggSource(config, self._on_flow_agg)
        self._lock = threading.Lock()
        self._stats = {"received": 0, "candidates": 0, "published": 0}

    @property
    def stats(self) -> dict[str, int]:
        return dict(self._stats)

    def start(self) -> None:
        """启动聚合数据源并开始接收窗口数据。"""
        mode = "Deepseek+规则" if self._deepseek.available else "仅规则兜底"
        logger.info("AI 研判管道启动 mode=%s", mode)
        self._source.start()

    def stop(self) -> None:
        """释放全部资源。"""
        self._source.stop()
        self._publisher.close()
        self._deepseek.close()
        logger.info(
            "AI 研判管道已停止 stats received=%d candidates=%d published=%d",
            self._stats["received"],
            self._stats["candidates"],
            self._stats["published"],
        )

    def _on_flow_agg(self, message: FlowAggMessage) -> None:
        """聚合窗口消息回调（在聚合线程中执行）。"""
        with self._lock:
            self._stats["received"] += 1
            candidate = self._analyzer.ingest(message)
            if candidate is None:
                return
            self._stats["candidates"] += 1

            history = self._analyzer.get_history(message.device_id)
            ai_result = self._deepseek.analyze_leak(
                message,
                history,
                rule_hint=candidate.rule_judgment,
            )
            final = self._analyzer.finalize_judgment(candidate, ai_result)
            if final is None:
                return

            ok = self._publisher.publish(final, alarm_time=datetime.now())
            if ok:
                self._stats["published"] += 1
                self._analyzer.mark_published(message)
