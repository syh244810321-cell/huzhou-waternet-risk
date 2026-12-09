"""回答生成：本地模板组织事实，DeepSeek 仅做脱敏润色。

隐私边界：工具事实（管段编号、风险等级、流量/压力等）**不出内网**。
发给 DeepSeek 的只有「用户问题 + 已把编号和数字替换成占位符的草稿」，
润色结果回到本地后再还原占位符，并校验数字集合未变；任何异常都回退本地草稿。
"""

from __future__ import annotations

import json
import logging
import re
from dataclasses import dataclass

import httpx

from waternet_ai.agent.query import describe_range

from waternet_ai.config import AppConfig
from waternet_ai.kb.store import RetrievedChunk

logger = logging.getLogger(__name__)

_NUMBER_RE = re.compile(r"-?\d+(?:\.\d+)?")
_FENCE_RE = re.compile(r"```(?:json)?\s*(.*?)```", re.DOTALL)
# 需要脱敏的编号与数字：UUID / 管段号 / 设备号 / 拓扑演示管段 / 任意数字
_MASK_RE = re.compile(
    r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    r"|SGD\d{8}"
    r"|HZ01-[A-Za-z0-9]+"
    r"|SENSOR-\d+"
    r"|P-\d+"
    r"|-?\d+(?:\.\d+)?",
    re.IGNORECASE,
)

_POLISH_PROMPT = """你是供水管网值班问答的文字编辑。用户会给出 QUESTION 和 DRAFT。
你的任务只是润色 DRAFT 的中文表达：更顺、更像一线值班工程师，但必须遵守：
1. 不得新增任何事实、结论、建议或原因；不得删减结论与限制条件。
2. 所有形如 [[A]] 的占位符必须原样保留，不得改写、合并、拆分或删除。
3. 不得新增任何数字、编号、单位数值或百分比；不得把占位符替换成具体值。
4. 不输出 Markdown、列表符号或标题，总字数不超过 DRAFT 的 1.2 倍。
5. 只输出 JSON：{"answer": "润色后的中文"}"""


@dataclass(slots=True)
class Generation:
    answer: str
    highlights: list[str]
    extra_caveats: list[str]
    model: str
    degraded: bool


class AnswerGenerator:
    def __init__(self, config: AppConfig) -> None:
        self._config = config

    def generate(
        self,
        *,
        question: str,
        intent: str,
        facts: dict,
        citations: list[RetrievedChunk],
        caveats: list[str],
    ) -> Generation:
        # 事实只在本机参与模板组装，不进入发往云端的请求体
        draft = _draft_text(intent, facts, citations)
        if not self._config.deepseek_enabled or not self._config.deepseek_api_key:
            return Generation(
                answer=draft,
                highlights=[],
                extra_caveats=["当前为模板模式（未配置 DeepSeek API Key）：事实由本地模板组织。"],
                model="template",
                degraded=True,
            )

        polished = self._polish(question, draft, _sensitive_terms(facts))
        if polished:
            return Generation(
                answer=polished,
                highlights=[],
                extra_caveats=[],
                model=self._config.deepseek_model,
                degraded=False,
            )
        return Generation(
            answer=draft,
            highlights=[],
            extra_caveats=["当前为降级模式（润色不可用）：回答由本地模板生成。"],
            model="template",
            degraded=True,
        )

    def _polish(self, question: str, draft: str, terms: list[str]) -> str | None:
        masked_question, _ = _mask(question, terms)
        masked_draft, draft_map = _mask(draft, terms)
        payload = {
            "model": self._config.deepseek_model,
            "temperature": 0.2,
            "max_tokens": 1200,
            "response_format": {"type": "json_object"},
            "messages": [
                {"role": "system", "content": _POLISH_PROMPT},
                {
                    "role": "user",
                    "content": json.dumps(
                        {"QUESTION": masked_question, "DRAFT": masked_draft},
                        ensure_ascii=False,
                    ),
                },
            ],
        }
        try:
            response = httpx.post(
                f"{self._config.deepseek_base_url}/chat/completions",
                headers={
                    "Authorization": f"Bearer {self._config.deepseek_api_key}",
                    "Content-Type": "application/json",
                },
                json=payload,
                timeout=self._config.deepseek_timeout_sec,
            )
            response.raise_for_status()
            content = response.json()["choices"][0]["message"]["content"]
            polished = str(_parse_json(content).get("answer") or "").strip()
        except Exception as exc:  # noqa: BLE001 - 模型失败必须回退本地草稿
            logger.warning("DeepSeek 润色失败，回退本地模板: %s", exc)
            return None

        restored = _restore(polished, draft_map, draft)
        if restored is None:
            logger.warning("润色结果占位符/数字校验未通过，回退本地模板")
            return None
        return restored

    # ── 无模型时的模板回答 ─────────────────────────────────


def _draft_text(intent: str, facts: dict, citations: list[RetrievedChunk]) -> str:
    """本地草稿：全部事实在本机组装，不依赖云端模型。"""
    evidence_text = _top_citation_text(citations)
    if intent == "alarm_explain":
        return _alarm_template(facts)
    if intent == "telemetry_trend":
        return _trend_template(facts)
    if intent == "pipe_metric":
        return _pipe_template(facts)
    if intent == "pipe_query":
        return _pipe_query_template(facts)
    if intent == "refuse":
        return facts.get("answer") or "该问题涉及敏感信息或写操作，我不能处理。"
    if evidence_text:
        return f"{evidence_text}\n\n以上内容来自平台知识库，可点击下方引用查看原文。"
    return (
        "现有知识库没有检索到足够依据，无法给出可靠结论。"
        "请补充设备编号、告警编号或具体指标口径后再问。"
    )


def _token(index: int) -> str:
    letters = ""
    value = index
    while True:
        letters = chr(ord("A") + value % 26) + letters
        value = value // 26 - 1
        if value < 0:
            return f"[[{letters}]]"


def _mask(text: str, terms: list[str] | tuple[str, ...] = ()) -> tuple[str, dict[str, str]]:
    """把道路名等敏感词、编号与数字替换为占位符，返回脱敏文本与还原表。"""
    mapping: dict[str, str] = {}
    counter = 0

    def next_token() -> str:
        nonlocal counter
        token = _token(counter)
        counter += 1
        return token

    for term in terms:
        if term and term in text:
            token = next_token()
            mapping[token] = term
            text = text.replace(term, token)

    def replace(match: re.Match) -> str:
        token = next_token()
        mapping[token] = match.group(0)
        return token

    return _MASK_RE.sub(replace, text), mapping


def _sensitive_terms(facts: dict) -> list[str]:
    """事实里出现的道路/分区/设备名称同样不发给云端。"""
    keys = {"road", "roadName", "zoneName", "zone_name", "address", "deviceName"}
    values: list[str] = []

    def walk(node) -> None:
        if isinstance(node, dict):
            for key, value in node.items():
                if key in keys and isinstance(value, str) and value.strip():
                    values.append(value.strip())
                walk(value)
        elif isinstance(node, list):
            for item in node:
                walk(item)

    walk(facts)
    return sorted(set(values), key=len, reverse=True)


def _restore(text: str, mapping: dict[str, str], draft: str) -> str | None:
    """还原占位符并校验：占位符齐全、未新增数字、长度未异常膨胀。"""
    if not text or any(token not in text for token in mapping):
        return None
    restored = text
    for token, value in sorted(mapping.items(), key=lambda item: len(item[0]), reverse=True):
        restored = restored.replace(token, value)
    if "[[" in restored or "]]" in restored:
        return None
    if len(restored) > max(len(draft) * 2, len(draft) + 80):
        return None
    if sorted(_NUMBER_RE.findall(restored)) != sorted(_NUMBER_RE.findall(draft)):
        return None
    return restored


def _alarm_template(facts: dict) -> str:
    alarm = facts.get("alarm") or {}
    trend = facts.get("trend") or {}
    if not alarm.get("found"):
        device = alarm.get("deviceId") or "该设备"
        return f"没有查到 {device} 的告警/工单记录。可以换用设备编号或工单号再试。"
    item = (alarm.get("items") or [{}])[0]
    parts = [
        f"{item.get('deviceName') or item.get('deviceId') or '该测点'} 的告警已生成工单，"
        f"工单状态为「{item.get('orderStatusName') or '未知'}」。"
    ]
    if item.get("leakLevel") is not None:
        parts.append(f"漏损等级为 {item.get('leakLevel')}。")
    if item.get("confidence") is not None:
        parts.append(f"当日置信度为 {item.get('confidence')}。")
    if item.get("leakLocation"):
        parts.append(f"定位结论为：{item.get('leakLocation')}（管段级候选，需现场复核）。")
    if item.get("candidatePipes"):
        parts.append("候选管段与证据类型已在下方证据卡中列出。")
    summary = trend.get("summary") or {}
    if summary:
        parts.append(
            f"近 {trend.get('windowMinutes', 360)} 分钟趋势："
            f"均值 {summary.get('mean')}、斜率 {summary.get('slopePerHour')}/小时、"
            f"数据来源 {trend.get('dataSource', 'SIMULATED')}。"
        )
    parts.append("建议按工单指引现场复核；系统不自动派单，也不执行关阀。")
    return "".join(parts)


def _trend_template(facts: dict) -> str:
    trend = facts.get("trend") or {}
    summary = trend.get("summary") or {}
    metric = "压力" if trend.get("metric") == "press" else "流量"
    if not trend.get("found") or not summary:
        latest = trend.get("latestAvailable") or {}
        if latest.get("t"):
            return (
                f"{trend.get('deviceId', '该设备')} 在近 {trend.get('windowMinutes')} 分钟内没有采集数据；"
                f"最近一次{metric}为 {latest.get('v')}{trend.get('unit', '')}"
                f"（{latest.get('t')}，数据可能已过期，来源 {trend.get('dataSource', 'SIMULATED')}）。"
            )
        return f"{trend.get('deviceId', '该设备')} 在所选时间窗内没有可用数据，无法判断趋势。"
    return (
        f"{trend.get('deviceId')} 近 {trend.get('windowMinutes')} 分钟的{metric}："
        f"最新 {summary.get('lastValue')}{trend.get('unit', '')}"
        f"（截至 {summary.get('windowEnd')}），"
        f"均值 {summary.get('mean')}{trend.get('unit', '')}，"
        f"最低 {summary.get('min')}，最高 {summary.get('max')}，"
        f"斜率 {summary.get('slopePerHour')}{trend.get('unit', '')}/小时，"
        f"数据来源 {trend.get('dataSource', 'SIMULATED')}，缺失率 {summary.get('missingRate')}。"
        "若斜率持续偏离基线，建议结合告警工单复核，不要仅凭趋势下漏损结论。"
    )


def _pipe_template(facts: dict) -> str:
    """管段指标模板：只回答用户问到的属性字段；没有字段时保留完整画像兜底。"""
    block = facts.get("pipe") or {}
    pipe = block.get("pipe") or {}
    pipe_no = block.get("pipeNo") or "该管段"
    if not block.get("found"):
        return f"没有在管段台账中查到 {pipe_no}，请核对编号（格式如 SGD00013484）后再试。"

    fields = facts.get("pipeFields") or []
    if fields:
        return _pipe_field_template(block, pipe, pipe_no, fields)

    parts: list[str] = []
    level = pipe.get("riskLevel")
    score = pipe.get("ruleScore")
    if level:
        suffix = f"（规则分 {score}）" if score is not None else ""
        parts.append(f"{pipe_no} 的风险等级为「{level}」{suffix}。")

    attrs: list[str] = []
    if pipe.get("material"):
        attrs.append(str(pipe.get("material")))
    if pipe.get("diameterMm") is not None:
        attrs.append(f"DN{pipe.get('diameterMm')}")
    if pipe.get("ageYears") is not None:
        attrs.append(f"管龄 {pipe.get('ageYears')} 年")
    if pipe.get("depthM") is not None:
        attrs.append(f"埋深 {pipe.get('depthM')} m")
    if pipe.get("road"):
        attrs.append(str(pipe.get("road")))
    if attrs:
        parts.append("管段属性：" + "、".join(attrs) + "。")

    if pipe.get("flowLps") is not None or pipe.get("pressureMpa") is not None:
        parts.append(
            f"台账快照流量 {pipe.get('flowLps')} L/s、"
            f"压力 {pipe.get('pressureMpa')} MPa。"
        )

    telemetry = block.get("latestTelemetry") or {}
    if telemetry.get("collectTime"):
        parts.append(
            f"绑定测点 {telemetry.get('deviceId')} 最新遥测"
            f"（{telemetry.get('collectTime')}）："
            f"流量 {telemetry.get('flowM3h')} m³/h、"
            f"压力 {telemetry.get('pressMpa')} MPa，"
            f"数据来源 {telemetry.get('mode') or 'SIMULATED'}。"
        )
    else:
        parts.append(
            "该管段未绑定在线测点，目前没有实时流量/压力数据；"
            "上面的数值是风险评估台账快照，不是现场实测。"
        )

    trend = facts.get("trend") or {}
    summary = trend.get("summary") or {}
    if summary:
        parts.append(
            f"近 {trend.get('windowMinutes')} 分钟趋势："
            f"均值 {summary.get('mean')}、最新 {summary.get('lastValue')}、"
            f"斜率 {summary.get('slopePerHour')}/小时。"
        )

    parts.append("风险等级是年度评估结果，不等于实时漏损告警；处置前请结合现场复核。")
    return "".join(parts)


def _pipe_field_template(block: dict, pipe: dict, pipe_no: str, fields: list[str]) -> str:
    """属性问句：只复述问到的字段，未问到的属性不展开。"""
    clauses: list[str] = []
    missing: list[str] = []
    for key in fields:
        value = _pipe_field_value(pipe, key)
        if key in ("flow", "pressure"):
            continue
        if value:
            clauses.append(value)
        else:
            missing.append(_PIPE_FIELD_NAMES.get(key, key))

    parts: list[str] = []
    if clauses:
        parts.append(f"{pipe_no} 的" + "、".join(clauses) + "。")
    if missing:
        parts.append(f"{pipe_no} 的" + "、".join(missing) + "在台账中未记录。")

    if "flow" in fields or "pressure" in fields:
        flow = pipe.get("flowLps")
        press = pipe.get("pressureMpa")
        snapshot = []
        if "flow" in fields:
            snapshot.append(
                f"台账快照流量 {flow} L/s" if flow is not None else "台账未记录流量"
            )
        if "pressure" in fields:
            snapshot.append(
                f"压力 {press} MPa" if press is not None else "台账未记录压力"
            )
        snapshot_text = "、".join(snapshot) + "（年度风险评估快照，不是现场实测）。"
        if not clauses and not missing:
            snapshot_text = f"{pipe_no} 的" + snapshot_text
        parts.append(snapshot_text)
        telemetry = block.get("latestTelemetry") or {}
        if telemetry.get("collectTime"):
            parts.append(
                f"绑定测点 {telemetry.get('deviceId')} 最新遥测"
                f"（{telemetry.get('collectTime')}）："
                f"流量 {telemetry.get('flowM3h')} m³/h、"
                f"压力 {telemetry.get('pressMpa')} MPa。"
            )
        else:
            parts.append("该管段未绑定在线测点，目前没有实时流量/压力数据。")

    return "".join(parts)


_PIPE_FIELD_NAMES = {
    "material": "材质",
    "diameter": "管径",
    "age": "管龄",
    "depth": "埋深",
    "install": "安装年份",
    "road": "所在道路",
    "risk": "风险等级",
    "score": "规则分",
    "flow": "流量",
    "pressure": "压力",
    "velocity": "流速",
}


def _pipe_field_value(pipe: dict, key: str) -> str:
    if key == "material" and pipe.get("material"):
        return f"材质为 {pipe.get('material')}"
    if key == "diameter" and pipe.get("diameterMm") is not None:
        return f"管径为 DN{pipe.get('diameterMm')}"
    if key == "age" and pipe.get("ageYears") is not None:
        return f"管龄为 {pipe.get('ageYears')} 年"
    if key == "depth" and pipe.get("depthM") is not None:
        return f"埋深为 {pipe.get('depthM')} m"
    if key == "install" and pipe.get("installYear") is not None:
        return f"安装年份为 {pipe.get('installYear')} 年"
    if key == "road" and pipe.get("road"):
        return f"所在道路为 {pipe.get('road')}"
    if key == "risk" and pipe.get("riskLevel"):
        return f"风险等级为「{pipe.get('riskLevel')}」"
    if key == "score" and pipe.get("ruleScore") is not None:
        return f"规则分为 {pipe.get('ruleScore')}"
    return ""


def _pipe_query_template(facts: dict) -> str:
    """管段清单 / 相邻管段模板：只复述工具返回的台账与拓扑事实。"""
    neighbors = facts.get("pipeNeighbors") or {}
    if neighbors.get("pipeNo"):
        return _neighbor_template(neighbors)

    block = facts.get("pipeSet") or {}
    if block.get("error") or block.get("total") is None:
        desc = block.get("filterText") or _describe_filters(block.get("filters") or {})
        return f"暂时无法查询{desc}的管段清单（管段台账服务不可用），请稍后再试。"
    desc = block.get("filterText") or _describe_filters(block.get("filters") or {})
    total = block.get("total") or 0
    items = block.get("items") or []
    if total == 0:
        return f"没有在管段台账中查到{desc}的管段，请核对道路名或材质写法后再试。"

    sort = str((block.get("filters") or {}).get("sort") or "")
    if sort.startswith("age_") or sort.startswith("diameter_"):
        return _extreme_template(block, items, sort)

    samples = []
    for item in items[:5]:
        attrs = [str(item.get("pipeNo"))]
        if item.get("material"):
            attrs.append(str(item.get("material")))
        if item.get("diameterMm") is not None:
            attrs.append(f"DN{item.get('diameterMm')}")
        if item.get("ageYears") is not None:
            attrs.append(f"管龄 {item.get('ageYears')} 年")
        if item.get("riskLevel"):
            attrs.append(str(item.get("riskLevel")))
        samples.append("（" + "、".join(attrs) + "）")
    head = (
        f"管段台账中{desc}共 {total} 条，示例 {len(samples)} 条："
        if total > len(samples)
        else f"管段台账中{desc}共 {total} 条："
    )
    return (
        f"{head}{'；'.join(samples)}。"
        "清单与属性来自年度风险评估快照，不是实时运行状态。"
    )


def _extreme_template(block: dict, items: list[dict], sort: str) -> str:
    """极值问法（管龄/管径最大或最小）：只报排序后的第一条与同值条数。"""
    top = items[0]
    desc = sort.endswith("_desc")
    if sort.startswith("age"):
        label = "管龄最大" if desc else "管龄最小"
        key = "ageYears"
        value = f"管龄 {top.get('ageYears')} 年"
        if top.get("installYear") is not None:
            value += f"、安装年份 {top.get('installYear')}"
    else:
        label = "管径最大" if desc else "管径最小"
        key = "diameterMm"
        value = f"管径 DN{top.get('diameterMm')}"
    for field in ("material", "road", "riskLevel"):
        if top.get(field):
            value += f"、{top.get(field)}"
    text = f"管段台账中{label}的是 {top.get('pipeNo')}（{value}）"
    ties = [item for item in items if item.get(key) == top.get(key)]
    if len(ties) > 1:
        if len(items) >= 10 and len(ties) == len(items):
            text += f"；同值的还有 {len(ties) - 1} 条（此处只列前 {len(items)} 条）"
        else:
            rest = "、".join(str(item.get("pipeNo")) for item in ties[1:6])
            text += f"；同值的还有 {len(ties) - 1} 条：{rest}"
    return text + "。清单与属性来自年度风险评估快照，不是实时运行状态。"


def _neighbor_template(block: dict) -> str:
    pipe_no = block.get("pipeNo") or "该管段"
    count = block.get("topologyPipeCount", 0)
    if not block.get("found"):
        if block.get("error"):
            return f"暂时无法查询 {pipe_no} 的相邻管段（管道拓扑服务不可用），请稍后再试。"
        extra = "存在于风险台账，但" if block.get("inRiskLedger") else ""
        return (
            f"{pipe_no} {extra}未纳入管道拓扑表"
            f"（当前 pipe_topology 只覆盖 {count} 条管段），无法给出与它相连的管段；"
            "不能凭台账属性猜测连接关系。"
        )
    root = block.get("pipe") or {}
    nodes = f"起止节点 {root.get('nodeStart')} → {root.get('nodeEnd')}"
    neighbors = block.get("neighbors") or []
    if not neighbors:
        return f"{pipe_no}（{nodes}）在拓扑表中没有其他相邻管段。"
    names = "、".join(str(item.get("pipeNo")) for item in neighbors)
    return (
        f"与 {pipe_no}（{nodes}）相连的管段有 {len(neighbors)} 条：{names}。"
        "相邻只表示共享起止节点，不代表水力连通或可关断关系。"
    )


def _describe_filters(filters: dict) -> str:
    parts: list[str] = []
    if filters.get("road"):
        parts.append(f"{filters['road']}上")
    if filters.get("material"):
        parts.append(f"材质为{filters['material']}")
    age = describe_range(
        "管龄",
        filters.get("ageMin", filters.get("age_min")),
        filters.get("ageMax", filters.get("age_max")),
        "年",
    )
    if age:
        parts.append(age)
    diameter = describe_range(
        "管径",
        filters.get("diameterMin", filters.get("diameter_min")),
        filters.get("diameterMax", filters.get("diameter_max")),
        "",
        "DN",
    )
    if diameter:
        parts.append(diameter)
    return "、".join(parts) or "符合条件"


def _top_citation_text(citations: list[RetrievedChunk], limit: int = 260) -> str:
    if not citations:
        return ""
    chunk = citations[0]
    body = re.sub(r"^【[^】]+】\s*", "", chunk.content).strip()
    body = re.sub(r"\s+", " ", body)
    if len(body) > limit:
        body = body[:limit].rstrip() + "…"
    return body


def _parse_json(content: str) -> dict:
    text = content.strip()
    fenced = _FENCE_RE.search(text)
    if fenced:
        text = fenced.group(1).strip()
    start = text.find("{")
    end = text.rfind("}")
    if start >= 0 and end > start:
        text = text[start : end + 1]
    return json.loads(text)