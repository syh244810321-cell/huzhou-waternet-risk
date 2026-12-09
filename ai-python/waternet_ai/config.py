"""
运行时配置加载。

读取顺序：
  1. config/ai.env（模块参数）
  2. apikey.env（Deepseek API Key，不入库）
  3. 环境变量覆盖（便于容器/CI 注入）
"""

from __future__ import annotations

import os
from dataclasses import dataclass
from pathlib import Path

from dotenv import load_dotenv

# 项目根目录（ai-python/）
PROJECT_ROOT = Path(__file__).resolve().parent.parent

# Deepseek 官方推荐模型（deepseek-chat 已逐步弃用，由 v4-flash 替代）
DEFAULT_DEEPSEEK_MODEL = "deepseek-v4-flash"


def _env_bool(key: str, default: bool) -> bool:
    raw = os.getenv(key)
    if raw is None:
        return default
    return raw.strip().lower() in {"1", "true", "yes", "on"}


def _env_int(key: str, default: int) -> int:
    raw = os.getenv(key)
    return int(raw) if raw is not None else default


def _env_float(key: str, default: float) -> float:
    raw = os.getenv(key)
    return float(raw) if raw is not None else default


@dataclass(frozen=True, slots=True)
class AppConfig:
    """AI 模块全部可配置项。"""

    # ── Deepseek API ────────────────────────────────────────
    deepseek_api_key: str
    deepseek_base_url: str
    deepseek_model: str
    deepseek_timeout_sec: float
    deepseek_enabled: bool

    # ── PostgreSQL（聚合数据源，与 Java/IoT 共用同一份库） ──────
    pg_host: str
    pg_port: int
    pg_db: str
    pg_user: str
    pg_password: str
    agg_window_sec: int

    # ── ZeroMQ（仅对外发布 AI_ALARM） ─────────────────────────
    zmq_pub_bind: str
    zmq_snd_hwm: int

    # ── 研判策略 ────────────────────────────────────────────
    analysis_buffer_size: int
    anomaly_contamination: float
    min_confidence_to_publish: float
    alarm_cooldown_sec: int
    rule_only_fallback: bool

    # ── 智能问答（管网哨兵） ─────────────────────────────────
    agent_enabled: bool
    agent_http_host: str
    agent_http_port: int
    agent_java_base_url: str
    agent_tool_timeout_sec: float
    agent_kb_auto_import: bool
    agent_top_k: int

    @classmethod
    def load(cls, project_root: Path | None = None) -> AppConfig:
        root = project_root or PROJECT_ROOT

        # 1. 通用参数（不含敏感信息）
        load_dotenv(root / "config" / "ai.env", override=False)
        # 2. API Key：已存在的环境变量优先，文件仅作本地兜底
        load_dotenv(root / "apikey.env", override=False)

        api_key = os.getenv("DEEPSEEK_API_KEY", "").strip()
        # 显式配置 DEEPSEEK_ENABLED 时尊重配置；否则按 Key 是否存在自动启用
        deepseek_enabled = _env_bool("DEEPSEEK_ENABLED", bool(api_key))

        return cls(
            deepseek_api_key=api_key,
            deepseek_base_url=os.getenv(
                "DEEPSEEK_BASE_URL", "https://api.deepseek.com"
            ).rstrip("/"),
            deepseek_model=os.getenv("DEEPSEEK_MODEL", DEFAULT_DEEPSEEK_MODEL),
            deepseek_timeout_sec=_env_float("DEEPSEEK_TIMEOUT_SEC", 30.0),
            deepseek_enabled=deepseek_enabled,
            pg_host=os.getenv("WATERNET_PG_HOST", "127.0.0.1"),
            pg_port=_env_int("WATERNET_PG_PORT", 5432),
            pg_db=os.getenv("WATERNET_PG_DB", "postgres"),
            pg_user=os.getenv("WATERNET_PG_USER", "postgres"),
            pg_password=os.getenv("WATERNET_PG_PASSWORD", "123456"),
            agg_window_sec=_env_int("AGG_WINDOW_SEC", 300),
            zmq_pub_bind=os.getenv("ZMQ_PUB_BIND", "tcp://127.0.0.1:5556"),
            zmq_snd_hwm=_env_int("ZMQ_SND_HWM", 1000),
            analysis_buffer_size=_env_int("ANALYSIS_BUFFER_SIZE", 20),
            anomaly_contamination=_env_float("ANOMALY_CONTAMINATION", 0.15),
            min_confidence_to_publish=_env_float("MIN_CONFIDENCE_TO_PUBLISH", 0.55),
            alarm_cooldown_sec=_env_int("ALARM_COOLDOWN_SEC", 300),
            rule_only_fallback=_env_bool("RULE_ONLY_FALLBACK", True),
            agent_enabled=_env_bool("AGENT_ENABLED", True),
            agent_http_host=os.getenv("AGENT_HTTP_HOST", "127.0.0.1"),
            agent_http_port=_env_int("AGENT_HTTP_PORT", 8090),
            agent_java_base_url=os.getenv(
                "AGENT_JAVA_BASE_URL", "http://127.0.0.1:8081"
            ).rstrip("/"),
            agent_tool_timeout_sec=_env_float("AGENT_TOOL_TIMEOUT_SEC", 5.0),
            agent_kb_auto_import=_env_bool("AGENT_KB_AUTO_IMPORT", True),
            agent_top_k=_env_int("AGENT_TOP_K", 4),
        )
