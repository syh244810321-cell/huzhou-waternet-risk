"""
PostgreSQL 聚合数据源（从设备遥测按窗口聚合）。

Java IoT 采集层把每条遥测写入 ``device_flow_press``；本模块按固定窗口
（默认 300 秒）读取该表，按设备聚合平均/最大流量与平均/最小/最大压力，
组装成 ``FlowAggMessage`` 交给研判器。AI 与 Java 共用同一份数据库。
"""

from __future__ import annotations

import logging
import threading
import time
from datetime import datetime, timedelta
from typing import Callable

from waternet_ai.config import AppConfig
from waternet_ai.models import FlowAggMessage
from waternet_ai.protocol import (
    ABNORMAL_NONE,
    SIGNAL_FLOW_PRESS_AGG,
    SOURCE_AGG,
    VERSION,
)

logger = logging.getLogger(__name__)

# 聚合窗口 SQL：device_flow_press 只有原始遥测，分区与设备类型来自 pipe_device。
_WINDOW_SQL = """
SELECT f.device_id,
       COALESCE(d.zone_id, 1) AS zone_id,
       COALESCE(d.device_type, 4) AS device_type,
       COALESCE(AVG(f.flow_value), 0) AS avg_flow,
       COALESCE(MAX(f.flow_value), 0) AS max_flow,
       COALESCE(AVG(f.press_value), 0) AS avg_press,
       COALESCE(MIN(f.press_value), 0) AS min_press,
       COALESCE(MAX(f.press_value), 0) AS max_press
FROM device_flow_press f
LEFT JOIN pipe_device d ON d.device_id = f.device_id
WHERE f.collect_time >= %s
  AND f.collect_time < %s
GROUP BY f.device_id, d.zone_id, d.device_type
ORDER BY f.device_id
"""


class DbFlowAggSource:
    """按窗口轮询 PostgreSQL 并回调逐设备的 FlowAggMessage。"""

    def __init__(self, config: AppConfig, on_message: Callable[[FlowAggMessage], None]) -> None:
        self._config = config
        self._on_message = on_message
        self._stop = threading.Event()
        self._thread: threading.Thread | None = None

    def start(self) -> None:
        if self._thread is not None:
            return
        self._thread = threading.Thread(target=self._loop, name="db-flow-agg", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._thread is not None:
            self._thread.join(timeout=3.0)
            self._thread = None

    def _loop(self) -> None:
        window = max(60, int(self._config.agg_window_sec))
        boundary = (int(time.time()) // window + 1) * window
        logger.info(
            "聚合数据源已启动: PostgreSQL %s:%d/%s, 窗口=%ds",
            self._config.pg_host,
            self._config.pg_port,
            self._config.pg_db,
            window,
        )
        while not self._stop.is_set():
            delay = max(0.0, boundary - time.time())
            if delay > 0 and self._stop.wait(delay):
                break
            window_end = datetime.fromtimestamp(boundary)
            window_start = window_end - timedelta(seconds=window)
            try:
                self._emit_window(window_start, window_end, window)
            except Exception as exc:  # 数据库抖动不应终止采集线程
                logger.warning("聚合窗口读取失败（下个窗口重试）: %s", exc)
            boundary += window
        logger.info("聚合数据源已停止")

    def _emit_window(self, window_start: datetime, window_end: datetime, window: int) -> None:
        import psycopg2

        conn = psycopg2.connect(
            host=self._config.pg_host,
            port=self._config.pg_port,
            dbname=self._config.pg_db,
            user=self._config.pg_user,
            password=self._config.pg_password,
            connect_timeout=3,
        )
        try:
            with conn.cursor() as cur:
                cur.execute(_WINDOW_SQL, (window_start, window_end))
                rows = cur.fetchall()
        finally:
            conn.close()

        if not rows:
            logger.info("聚合窗口 %s 无遥测数据", window_end.strftime("%H:%M:%S"))
            return

        stamp = window_end.strftime("%Y%m%d%H%M%S")
        for row in rows:
            device_id = str(row[0])
            message = FlowAggMessage(
                version=VERSION,
                msg_id=f"DB-{stamp}-{device_id}",
                source=SOURCE_AGG,
                device_id=device_id,
                zone_id=int(row[1]),
                device_type=int(row[2]),
                agg_window_sec=window,
                avg_flow=round(float(row[3]), 3),
                max_flow=round(float(row[4]), 3),
                avg_press=round(float(row[5]), 4),
                min_press=round(float(row[6]), 4),
                max_press=round(float(row[7]), 4),
                signal_type=SIGNAL_FLOW_PRESS_AGG,
                abnormal_type=ABNORMAL_NONE,
                is_abnormal=False,
                collect_time=window_end,
                data_source=3,
            )
            self._on_message(message)

        logger.info(
            "聚合窗口 %s 已产出: %d 台设备",
            window_end.strftime("%H:%M:%S"),
            len(rows),
        )