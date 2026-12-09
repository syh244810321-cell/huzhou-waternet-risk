"""用 DeepSeek 把问题翻译成管段查询字段（工具参数填充）。

边界：这里只发送「用户问题本身」（编号先做脱敏），不发送任何台账事实；
DeepSeek 只负责把自然语言换算成 `PipeQuery` 的字段，不回答事实。
未配置 Key、调用失败或结果不合法时返回 None，由调用方回退本地规则。
"""

from __future__ import annotations

import json
import logging
import re

import httpx

from waternet_ai.agent.query import PipeQuery, range_from_op
from waternet_ai.config import AppConfig

logger = logging.getLogger(__name__)

_PROMPT = """你是管网台账查询的参数抽取器，只把问题翻译成查询字段，不回答问题，不补充任何事实。
字段（全部可选，缺失就不要出现）：
- road：道路名，只能取用户原话里的道路名
- material：管材，只能取 灰口铸铁 / 球墨铸铁 / 钢管 / PE
- age：管龄条件（年，整数），取值见下
- diameter：管径条件（毫米，整数），取值见下
age / diameter 的取值二选一：
- 单边或精确值：{"op": "gt|ge|lt|le|eq", "value": 整数}
  gt = 大于 / 超过；ge = 不小于 / 至少 / 及以上；lt = 小于 / 不到；
  le = 不大于 / 不超过 / 以下 / 以内；eq = 精确值（如 DN500）
- 区间：{"min": 整数, "max": 整数}，用于「A 到 B 之间」
- sort：极值/排序，只能取 age_desc / age_asc / diameter_desc / diameter_asc
  最老 / 管龄最大 / 年龄最多 → age_desc；管龄最小 / 最年轻 → age_asc；
  管径最大 → diameter_desc；管径最小 → diameter_asc
- 与管段筛选无关或没有任何条件 → filters 为空对象
只输出 JSON，例如：{"filters": {"road": "求真路", "diameter": {"min": 100, "max": 220}}}
"""

_ID_PATTERNS = (
    (re.compile(r"SGD\d{8}", re.IGNORECASE), "管段编号"),
    (re.compile(r"HZ01-[A-Za-z0-9]+", re.IGNORECASE), "设备编号"),
    (re.compile(r"(?:DEV|SENSOR)-\d+", re.IGNORECASE), "设备编号"),
    (
        re.compile(
            r"\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b",
            re.IGNORECASE,
        ),
        "单号",
    ),
    (re.compile(r"(?<![A-Za-z0-9])P-\d{1,3}(?![A-Za-z0-9])", re.IGNORECASE), "管段编号"),
)


def extract_pipe_query(question: str, config: AppConfig) -> PipeQuery | None:
    text = (question or "").strip()
    if not text or not config.deepseek_enabled or not config.deepseek_api_key:
        return None

    payload = {
        "model": config.deepseek_model,
        "temperature": 0,
        "max_tokens": 200,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": _PROMPT},
            {"role": "user", "content": _mask_ids(text)},
        ],
    }
    try:
        response = httpx.post(
            f"{config.deepseek_base_url}/chat/completions",
            headers={
                "Authorization": f"Bearer {config.deepseek_api_key}",
                "Content-Type": "application/json",
            },
            json=payload,
            timeout=min(config.deepseek_timeout_sec, 10),
        )
        response.raise_for_status()
        content = response.json()["choices"][0]["message"]["content"]
        filters = json.loads(content).get("filters") or {}
    except Exception as exc:  # noqa: BLE001 - 抽取失败必须回退本地规则
        logger.warning("DeepSeek 查询字段抽取失败，回退本地规则: %s", exc)
        return None

    if not isinstance(filters, dict):
        return None
    age_min, age_max, age_op, age_value = _condition(filters, "age")
    diameter_min, diameter_max, diameter_op, diameter_value = _condition(filters, "diameter")
    query = PipeQuery(
        road=_text(filters.get("road")),
        material=_text(filters.get("material")),
        age_min=age_min,
        age_max=age_max,
        diameter_min=diameter_min,
        diameter_max=diameter_max,
        age_op=age_op,
        age_value=age_value,
        diameter_op=diameter_op,
        diameter_value=diameter_value,
        sort=_text(filters.get("sort")),
    ).normalized()
    return None if query.is_empty() else query


def _condition(filters: dict, name: str) -> tuple[int | None, int | None, str | None, int | None]:
    """解析一组条件：优先 {op, value} / {min, max}，兼容旧的扁平 min/max 键。"""
    node = filters.get(name)
    if isinstance(node, dict):
        low = _int(node.get("min"))
        high = _int(node.get("max"))
        value = _int(node.get("value"))
        op = (_text(node.get("op")) or "").lower() or None
    else:
        low = _int(filters.get(f"{name}_min"))
        high = _int(filters.get(f"{name}_max"))
        value, op = None, None
    if low is None and high is None and value is not None:
        low, high = range_from_op(value, op)
    return low, high, op, value


def _mask_ids(text: str) -> str:
    """编号类字段先脱敏，避免把管段/设备标识发给云端。"""
    for pattern, label in _ID_PATTERNS:
        text = pattern.sub(label, text)
    return text


def _text(value) -> str | None:
    if value is None:
        return None
    result = str(value).strip()
    return result or None


def _int(value) -> int | None:
    if value is None or isinstance(value, bool):
        return None
    try:
        return int(float(str(value).strip()))
    except (TypeError, ValueError):
        return None


_SKILL_PROMPT = """你是供水管网问答的语义抽取器，只把用户问题翻译成结构化字段，不回答事实，不编造台账数据。
输出 JSON：
{
  "task": "single|list|aggregate|topology|knowledge|ops|refuse|unknown",
  "road": 道路名或 null,
  "material": 管材或 null,
  "age": {"op": "gt|ge|lt|le|eq", "value": 整数} 或 {"min": 整数, "max": 整数} 或 null,
  "diameter": 同上,
  "risk_levels": ["低","中","较高","高"] 或 [],
  "sort": "age_desc|age_asc|diameter_desc|diameter_asc" 或 null,
  "metrics": ["age","diameter","material","depth","install","flow","pressure","velocity","road","risk"],
  "topic": 字符串或 null
}
判定规则：
- task=single：问某一根具体管段（给了编号，或用「这个/这条/该/它」指代上一轮管段）的属性；
- task=list：要一组管段，例如「有哪些管道」「某条路的管道」「管龄超过 40 的管道」；
- task=aggregate：数量、占比、分布、按道路排行；task=topology：相连/相邻/连通分量；
- task=knowledge：口径、算法、阈值、字段边界等知识；task=ops：部署与运维；task=refuse：写操作或敏感信息。
- 忽略错别字和口语（如「管年龄」「管经」「多粗」「最老」），按语义映射到 age / diameter。
- age 单位为年：gt=超过/大于，ge=不小于/至少/及以上，lt=不到/小于，le=不超过/以下/以内，eq=精确值。
- risk_levels 只填用户限定的等级；「中以上」→["中","较高","高"]；未限定填 []。
- 没有的字段填 null 或 []。只输出 JSON。"""

_SKILL_TASKS = {"single", "list", "aggregate", "topology", "knowledge", "ops", "refuse", "unknown"}
_RISK_ALIAS = {"低": "低风险", "中": "中风险", "中风险": "中风险", "较高": "较高风险",
               "较高风险": "较高风险", "高": "高风险", "高风险": "高风险"}
_SORTS = {"age_desc", "age_asc", "diameter_desc", "diameter_asc"}
_METRICS = {"age", "diameter", "material", "depth", "install", "flow", "pressure",
            "velocity", "road", "risk"}


def extract_skill_hints(question: str, config: AppConfig) -> dict | None:
    """让模型决定问题语义与筛选字段；失败时返回 None，由本地规则兜底。

    只发送脱敏后的问题本身，不发送任何台账事实。
    """
    text = (question or "").strip()
    if not text or not config.deepseek_enabled or not config.deepseek_api_key:
        return None
    payload = {
        "model": config.deepseek_model,
        "temperature": 0,
        "max_tokens": 300,
        "response_format": {"type": "json_object"},
        "messages": [
            {"role": "system", "content": _SKILL_PROMPT},
            {"role": "user", "content": _mask_ids(text)},
        ],
    }
    try:
        response = httpx.post(
            f"{config.deepseek_base_url}/chat/completions",
            headers={
                "Authorization": f"Bearer {config.deepseek_api_key}",
                "Content-Type": "application/json",
            },
            json=payload,
            timeout=min(config.deepseek_timeout_sec, 10),
        )
        response.raise_for_status()
        content = response.json()["choices"][0]["message"]["content"]
        data = json.loads(content)
    except Exception as exc:  # noqa: BLE001 - 抽取失败必须回退本地规则
        logger.warning("DeepSeek 语义抽取失败，回退本地规则: %s", exc)
        return None
    return _normalize_hints(data) if isinstance(data, dict) else None


def _normalize_hints(data: dict) -> dict:
    """校验模型输出，过滤掉不合法的字段，避免脏值进入查询。"""
    task = (_text(data.get("task")) or "").lower()
    risk_levels = []
    for item in data.get("risk_levels") or []:
        level = _RISK_ALIAS.get(str(item).strip())
        if level and level not in risk_levels:
            risk_levels.append(level)
    metrics = [m for m in (data.get("metrics") or []) if m in _METRICS]
    sort = _text(data.get("sort"))
    return {
        "task": task if task in _SKILL_TASKS else None,
        "road": _text(data.get("road")),
        "material": _text(data.get("material")),
        "age": _range_hint(data.get("age")),
        "diameter": _range_hint(data.get("diameter")),
        "risk_levels": risk_levels,
        "sort": sort if sort in _SORTS else None,
        "metrics": metrics,
        "topic": _text(data.get("topic")),
    }


def _range_hint(node) -> dict | None:
    if not isinstance(node, dict):
        return None
    low, high = _int(node.get("min")), _int(node.get("max"))
    value, op = _int(node.get("value")), (_text(node.get("op")) or "").lower()
    if low is None and high is None and value is not None:
        if op == "gt":
            low, high = value + 1, None
        elif op == "ge":
            low, high = value, None
        elif op == "lt":
            low, high = None, max(value - 1, 0)
        elif op == "le":
            low, high = None, value
        elif op == "eq":
            low, high = value, value
    if low is None and high is None:
        return None
    return {"min": low, "max": high, "op": op or None, "value": value}