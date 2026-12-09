"""问答编排：路由 → 选工具 → 检索 → 生成 → 证据/引用/动作。"""

from __future__ import annotations

import logging
import re
import time

from waternet_ai.agent import skills_v1
from waternet_ai.agent.extractor import extract_pipe_query, extract_skill_hints
from waternet_ai.agent.generator import AnswerGenerator
from waternet_ai.agent.query import PipeQuery
from waternet_ai.agent.router import (
    INTENT_ALARM,
    INTENT_ALGO,
    INTENT_OPS,
    INTENT_PIPE,
    INTENT_PIPE_QUERY,
    INTENT_REFUSE,
    INTENT_RULE,
    INTENT_TREND,
    route,
)
from waternet_ai.agent.tools import AgentToolClient
from waternet_ai.config import AppConfig
from waternet_ai.kb.store import KnowledgeBase, RetrievedChunk

logger = logging.getLogger(__name__)

_EXPLAIN_RE = re.compile(
    r"怎么|如何|为什么|为何|依据|标准|区别|口径|准不准|实时|原理|阈值|模型|什么算"
)

_TELEMETRY_CAVEAT = "流量/压力为平台模拟数据（SIMULATED），不代表现场实测。"
_REDLINE_CAVEATS = {
    "precision": "当前算法只到管段级候选，不提供米级位置；现场定位需听漏或相关仪复核。",
    "accuracy": "准确率必须绑定样本量、漏损类型与检出分辨率；平台基准为仿真样本，不能直接外推到现场。",
    "two_points": "受计量误差与基线吸收影响，2 个百分点的暗漏变化难以稳定检出，系统不承诺该灵敏度。",
    "realtime": "当前遥测为模拟/准实时数据，不能表述为真实在线监测。",
    "valve": "系统不执行关阀；处置必须由值班人员按调度规程确认。",
}

_SUGGESTIONS = {
    INTENT_ALARM: ["这条告警的置信度是怎么算的？", "候选管段有几个？", "最近 24 小时流量趋势如何？"],
    INTENT_TREND: ["这属于模拟数据吗？", "漏损判据的阈值是多少？", "缺失率偏高说明什么？"],
    INTENT_PIPE: ["这个管段的风险等级怎么评的？", "管段流量是实时数据吗？", "风险等级和告警有什么区别？"],
    INTENT_PIPE_QUERY: ["求真路上有哪些管道？", "管龄超过 30 年的管道有哪些？", "P-2 和哪些管道相连？"],
    INTENT_ALGO: ["为什么不能给出米级位置？", "误报是怎么抑制的？", "证据类型有哪些？"],
    INTENT_OPS: ["智能问答服务怎么启动？", "AI 建单失败先查什么？", "演示前要检查哪些项？"],
    INTENT_RULE: ["灰口铸铁管用了 25 年该换吗？", "更换优先级怎么定？", "知识库规则口径是什么？"],
    INTENT_REFUSE: ["漏损判据的阈值是多少？", "这条告警为什么报？"],
}


class AgentService:
    def __init__(self, config: AppConfig) -> None:
        self._config = config
        self._kb = KnowledgeBase(config)
        self._generator = AnswerGenerator(config)

    def answer(self, payload: dict) -> dict:
        started = time.time()
        question = str(payload.get("question") or "").strip()
        context = payload.get("context") or {}
        history = payload.get("history") or []
        user = payload.get("user") or {}
        roles = user.get("roleCodes") or ["NORMAL_USER"]
        authorization = str(payload.get("_authorization") or "")

        # Decisions use authoritative local facts before any optional language extraction.
        from waternet_ai.agent.product_decision import answer_if_decision
        decision = answer_if_decision(question, context, history, AgentToolClient(self._config, authorization))
        if decision is not None:
            decision['latencyMs'] = int((time.time() - started) * 1000)
            return decision

        # 问题理解优先交给模型（只发脱敏后的问题），失败时 skills_v1 内部回退规则；
        # 涉密问句不出网，直接走本地规则拒答
        sensitive = re.search(r"密码|密钥|秘钥|token|apikey|手机号|住址|身份证", question, re.I)
        hints = None if sensitive else extract_skill_hints(question, self._config)
        routed = route(question, context, history, hints)
        slots = routed.slots
        zone_id = slots.zone_id

        citations: list[RetrievedChunk] = []
        caveats: list[str] = []
        evidence: list[dict] = []
        actions: list[dict] = []
        facts: dict = {}
        tools = AgentToolClient(self._config, authorization)

        if routed.v1 is not None:
            result = skills_v1.answer(routed.v1, question, tools)
            return self._respond(
                started, routed, result.get("answer") or "",
                result.get("evidence") or [], citations,
                result.get("caveats") or [], tools.calls,
                degraded=False, model="rules-v1",
                refused=bool(result.get("refused")),
            )

        if routed.refused:
            answer_text = (
                "我不能提供密码、密钥、手机号等敏感信息，也不执行关阀、改单、删单等写操作。"
                "请使用对应业务页面，并由具备权限的账号操作。"
            )
            caveats.append("问答助手只读，不具备业务写权限。")
            return self._respond(
                started, routed, answer_text, evidence, citations, caveats,
                tools.calls, degraded=False, model="policy", refused=True,
            )

        # ── 按意图取数 ─────────────────────────────────────
        if routed.intent == INTENT_ALARM:
            alarm = tools.alarm(
                alarm_id=slots.alarm_id,
                order_id=slots.order_id,
                device_id=slots.device_id,
            )
            facts["alarm"] = alarm.fact()
            first = (alarm.data.get("items") or [{}])[0] if alarm.ok else {}
            device_id = slots.device_id or first.get("deviceId")
            if device_id:
                trend = tools.trend(device_id, slots.metric, slots.minutes)
                facts["trend"] = _compact_trend(trend.fact())
            citations = self._retrieve(
                f"{question} 告警 判据 置信度 证据", roles, zone_id,
                ["DOMAIN-ALGO", "DOMAIN-EVIDENCE"],
            )
            answer_text = None

        elif routed.intent == INTENT_TREND:
            if not slots.device_id:
                answer_text = "请先告诉我要查看的设备编号（例如 HZ01-IN 或 SENSOR-001），我再查趋势。"
                caveats.append("趋势问题必须绑定具体设备，避免把不同测点的数据混在一起。")
                citations = self._retrieve("流量 压力 趋势 判据 模拟数据", roles, zone_id,
                                           ["DOMAIN-ALGO", "DOMAIN-METRIC"])
            else:
                trend = tools.trend(slots.device_id, slots.metric, slots.minutes)
                facts["trend"] = _compact_trend(trend.fact())
                citations = self._retrieve(
                    "流量 压力 趋势 判据 基线 模拟数据", roles, zone_id,
                    ["DOMAIN-ALGO", "DOMAIN-METRIC"],
                )
                answer_text = None

        elif routed.intent == INTENT_PIPE:
            if not slots.pipe_no:
                answer_text = (
                    "请提供管段编号（例如 SGD00013484），我再查它的风险等级与流量/压力。"
                )
                caveats.append("管段指标查询必须绑定具体管段编号，不能按分区泛化。")
                citations = self._retrieve("风险等级 分级标准 管段属性", roles, zone_id,
                                           ["DOMAIN-METRIC", "DOMAIN-ALGO"])
            else:
                profile = tools.pipe(slots.pipe_no)
                facts["pipe"] = profile.fact()
                # 只回答用户问到的属性字段；没识别出字段时保留完整画像兜底
                fields = list(slots.fields)
                facts["pipeFields"] = fields
                devices = (profile.data.get("devices") or []) if profile.ok else []
                device_id = devices[0].get("deviceId") if devices else None
                if device_id:
                    trend = tools.trend(str(device_id), slots.metric, min(slots.minutes, 120))
                    facts["trend"] = _compact_trend(trend.fact())
                # 纯属性问句不查知识库，避免塞无关引用；解释性问法才检索口径说明
                if _asks_explanation(question):
                    citations = self._retrieve(
                        f"{question} 风险等级 分级标准 管段 流量 压力", roles, zone_id,
                        ["DOMAIN-METRIC", "DOMAIN-ALGO"],
                    )
                answer_text = None

        elif routed.intent == INTENT_PIPE_QUERY:
            if slots.relation:
                if not slots.pipe_no:
                    answer_text = (
                        "请提供管段编号（例如 P-2 或 SGD00013484），我再查与它相连的管段。"
                    )
                    caveats.append("相邻管段必须绑定具体管段编号，不能按道路或材质泛化。")
                else:
                    neighbors = tools.pipe_neighbors(slots.pipe_no)
                    neighbors_fact = neighbors.fact()
                    neighbors_fact.setdefault("pipeNo", slots.pipe_no)
                    if isinstance(neighbors_fact.get("neighbors"), list):
                        neighbors_fact.setdefault(
                            "neighborCount", len(neighbors_fact["neighbors"])
                        )
                    facts["pipeNeighbors"] = neighbors_fact
                    caveats.append(
                        "相邻关系来自 pipe_topology 的起止节点共享，只表示拓扑连接，"
                        "不代表水力连通或可关断关系。"
                    )
                    answer_text = None
                citations = self._retrieve(
                    f"{question} 管段 拓扑 相连 相邻 关阀", roles, zone_id,
                    ["DOMAIN-METRIC", "DOMAIN-ALGO"],
                )
            else:
                # 字段由 DeepSeek 从问题中抽取（仅发送问题本身），失败时用本地规则兜底；
                # 下游统一按闭区间拼 SQL，不再为每种问法单独分支。
                query = extract_pipe_query(question, self._config) or PipeQuery.from_slots(slots)
                if query.is_empty():
                    answer_text = (
                        "请补充筛选条件：道路（如求真路）、材质（如球墨铸铁）、"
                        "管龄（如超过 30 年）或管径（如 100 到 220 毫米），我再列管段清单。"
                    )
                    caveats.append("管段清单查询至少需要一个筛选条件，避免一次返回全部台账。")
                    citations = self._retrieve("管段 台账 材质 管龄 管径", roles, zone_id,
                                               ["DOMAIN-METRIC"])
                else:
                    pipe_set = tools.search_pipes(**query.to_params(), limit=10)
                    pipe_set_fact = pipe_set.fact()
                    pipe_set_fact.setdefault("filters", query.to_params())
                    # 展示文案按原始问法（“大于 DN500”）保真，SQL 仍用闭区间
                    pipe_set_fact.setdefault("filterText", query.describe())
                    facts["pipeSet"] = pipe_set_fact
                    caveats.append(
                        "管段清单按年度风险评估台账（risk_pipe）筛选，属性为快照值，不是实时遥测。"
                    )
                    if slots.area_scope:
                        caveats.append(
                            "risk_pipe 台账没有分区/区域归属字段，无法按「该区域」过滤；"
                            "清单为全局结果，可改用道路名缩小范围。"
                        )
                    citations = self._retrieve(
                        f"{question} 管段 台账 材质 管龄 管径 风险等级", roles, zone_id,
                        ["DOMAIN-METRIC", "DOMAIN-ALGO"],
                    )
                    answer_text = None

        elif routed.intent == INTENT_RULE:
            rules = tools.kb_rules(slots.material, slots.age)
            if rules.ok:
                facts["rules"] = rules.data
            citations = self._retrieve(question, roles, zone_id, ["DOMAIN-ALGO", "DOMAIN-METRIC"])
            answer_text = None

        elif routed.intent == INTENT_OPS:
            dashboard = tools.dashboard()
            facts["dashboard"] = _compact_dashboard(dashboard.fact())
            citations = self._retrieve(question, roles, zone_id, ["DOMAIN-OPS", "DOMAIN-EVIDENCE"])
            answer_text = None

        else:  # 算法/指标知识
            citations = self._retrieve(question, roles, zone_id,
                                       ["DOMAIN-ALGO", "DOMAIN-METRIC", "DOMAIN-EVIDENCE"])
            answer_text = None

        # ── 证据与告警口径 ─────────────────────────────────
        caveats.extend(self._base_caveats(routed.redlines, facts))
        if routed.intent == INTENT_TREND:
            # 趋势题即使工具失败也必须声明数据口径，避免把模拟曲线读成现场实测
            caveats.append(_TELEMETRY_CAVEAT)
        if routed.intent == INTENT_PIPE:
            pipe_fields = facts.get("pipeFields") or []
            if pipe_fields and ("flow" in pipe_fields or "pressure" in pipe_fields):
                pass  # 模板已在答案中声明“台账快照、非实时”
            elif pipe_fields:
                caveats.append("管段属性来自年度风险评估台账快照，不等同于实时运行状态。")
            else:
                caveats.append(
                    "风险等级来自年度风险评估快照（risk_pipe），不等同于实时漏损告警；"
                    "未绑定在线测点时，管段流量/压力仅为属性快照值。"
                )
        evidence = self._build_evidence(facts, citations)
        actions = self._build_actions(routed.intent, facts)

        if answer_text is None:
            generation = self._generator.generate(
                question=question,
                intent=routed.intent,
                facts=facts,
                citations=citations,
                caveats=caveats,
            )
            answer_text = generation.answer
            caveats.extend(generation.extra_caveats)
            caveats.extend(generation.highlights[:1])
            model = generation.model
            degraded = generation.degraded
        else:
            model = "policy"
            degraded = False

        if not citations and not facts.get("pipeFields"):
            caveats.append("知识库未命中相关条目，回答仅基于工具事实。")

        return self._respond(
            started, routed, answer_text, evidence, citations, caveats,
            tools.calls, degraded=degraded, model=model, actions=actions,
        )

    # ── 组装 ───────────────────────────────────────────────
    def _retrieve(self, query: str, roles: list[str], zone_id: int | None,
                  domains: list[str]) -> list[RetrievedChunk]:
        try:
            return self._kb.retrieve(query, role_codes=roles, zone_id=zone_id, domains=domains)
        except Exception as exc:  # noqa: BLE001
            logger.warning("知识库检索失败: %s", exc)
            return []

    def _base_caveats(self, redlines: list[str], facts: dict) -> list[str]:
        caveats = [_REDLINE_CAVEATS[flag] for flag in redlines if flag in _REDLINE_CAVEATS]
        trend = facts.get("trend") or {}
        if trend.get("dataSource") == "SIMULATED" or "series" in trend:
            caveats.append(_TELEMETRY_CAVEAT)
        summary = trend.get("summary") or {}
        missing = summary.get("missingRate")
        if isinstance(missing, (int, float)) and missing > 0.2:
            caveats.append(f"该时间窗样本缺失率约 {round(missing * 100)}%，趋势结论可信度下降。")
        alarm = facts.get("alarm") or {}
        first = (alarm.get("items") or [{}])[0] if alarm.get("found") else {}
        confidence = first.get("confidence")
        if isinstance(confidence, (int, float)) and confidence < 0.6:
            caveats.append("置信度低于 0.6，仅作为排查线索，不应直接派单。")
        if not caveats:
            caveats.append("结论仅基于当前平台数据与知识库，现场处置前需人工复核。")
        return _dedupe(caveats)

    def _build_evidence(self, facts: dict, citations: list[RetrievedChunk]) -> list[dict]:
        cards: list[dict] = []
        alarm = facts.get("alarm") or {}
        if alarm.get("found"):
            item = (alarm.get("items") or [{}])[0]
            parts = []
            if item.get("deviceName") or item.get("deviceId"):
                parts.append(str(item.get("deviceName") or item.get("deviceId")))
            if item.get("leakLevel") is not None:
                parts.append(f"漏损等级 {item.get('leakLevel')}")
            if item.get("confidence") is not None:
                parts.append(f"置信度 {item.get('confidence')}")
            if item.get("evidenceType"):
                parts.append(f"证据类型 {item.get('evidenceType')}")
            cards.append({
                "label": "告警/工单事实",
                "value": "；".join(parts) or "已查到工单",
                "source": "repair_order",
                "asOf": item.get("createTime") or alarm.get("asOf"),
            })
        trend = facts.get("trend") or {}
        summary = trend.get("summary") or {}
        if summary:
            cards.append({
                "label": "趋势摘要",
                "value": (
                    f"{trend.get('metric')} 均值 {summary.get('mean')}{trend.get('unit', '')}，"
                    f"斜率 {summary.get('slopePerHour')}/h，缺失率 {summary.get('missingRate')}"
                ),
                "source": "device_flow_press",
                "asOf": summary.get("windowEnd"),
                "dataSource": trend.get("dataSource"),
            })
        pipe_fact = facts.get("pipe") or {}
        pipe = pipe_fact.get("pipe") or {}
        if pipe_fact.get("found"):
            wanted = set(facts.get("pipeFields") or [])

            def picked(*keys: str) -> bool:
                return not wanted or any(key in wanted for key in keys)

            parts = []
            if picked("risk") and pipe.get("riskLevel"):
                parts.append(f"风险等级 {pipe.get('riskLevel')}")
            if picked("risk", "score") and pipe.get("ruleScore") is not None:
                parts.append(f"规则分 {pipe.get('ruleScore')}")
            if picked("material") and pipe.get("material"):
                parts.append(str(pipe.get("material")))
            if picked("diameter") and pipe.get("diameterMm") is not None:
                parts.append(f"DN{pipe.get('diameterMm')}")
            if picked("age") and pipe.get("ageYears") is not None:
                parts.append(f"管龄 {pipe.get('ageYears')} 年")
            if picked("install") and pipe.get("installYear") is not None:
                parts.append(f"安装年份 {pipe.get('installYear')}")
            if picked("depth") and pipe.get("depthM") is not None:
                parts.append(f"埋深 {pipe.get('depthM')} m")
            if picked("road") and pipe.get("road"):
                parts.append(str(pipe.get("road")))
            if parts or not wanted:
                cards.append({
                    "label": "管段属性" if wanted else "管段台账",
                    "value": "；".join(parts) or str(pipe.get("pipeNo")),
                    "source": "risk_pipe",
                    "asOf": pipe_fact.get("asOf"),
                })
            if picked("flow", "pressure") and (
                pipe.get("flowLps") is not None or pipe.get("pressureMpa") is not None
            ):
                cards.append({
                    "label": "管段属性快照",
                    "value": (
                        f"流量 {pipe.get('flowLps')} L/s，"
                        f"压力 {pipe.get('pressureMpa')} MPa"
                    ),
                    "source": "risk_pipe.flow_lps / pressure_mpa",
                    "asOf": pipe_fact.get("asOf"),
                })
            telemetry = pipe_fact.get("latestTelemetry") or {}
            if picked("flow", "pressure") and telemetry.get("collectTime"):
                cards.append({
                    "label": "测点最新遥测",
                    "value": (
                        f"{telemetry.get('deviceId')}：流量 {telemetry.get('flowM3h')} m³/h，"
                        f"压力 {telemetry.get('pressMpa')} MPa"
                    ),
                    "source": "device_flow_press",
                    "asOf": telemetry.get("collectTime"),
                    "dataSource": telemetry.get("mode"),
                })
        pipe_set = facts.get("pipeSet") or {}
        if pipe_set.get("total") is not None:
            items = pipe_set.get("items") or []
            names = "、".join(str(item.get("pipeNo")) for item in items[:5])
            filters = _filter_text(pipe_set.get("filters") or {})
            cards.append({
                "label": "管段清单",
                "value": f"{filters}共 {pipe_set.get('total')} 条，前 {len(items)} 条：{names or '无'}",
                "source": "risk_pipe",
                "asOf": pipe_set.get("asOf"),
            })
        neighbors_fact = facts.get("pipeNeighbors") or {}
        if neighbors_fact.get("pipeNo"):
            neighbors = neighbors_fact.get("neighbors") or []
            if neighbors_fact.get("found"):
                value = "、".join(str(item.get("pipeNo")) for item in neighbors) or "没有相邻管段"
            else:
                value = (
                    f"{neighbors_fact.get('pipeNo')} 未纳入 pipe_topology"
                    f"（当前覆盖 {neighbors_fact.get('topologyPipeCount', 0)} 条管段），无法给出相邻管段"
                )
            cards.append({
                "label": "相邻管段",
                "value": value,
                "source": "pipe_topology",
                "asOf": neighbors_fact.get("asOf"),
            })
        rules = facts.get("rules") or []
        for rule in rules[:2]:
            if isinstance(rule, dict):
                cards.append({
                    "label": "修规匹配",
                    "value": str(rule.get("ruleName") or rule.get("rule_name") or rule),
                    "source": "kb_rule",
                    "asOf": None,
                })
        for index, chunk in enumerate(citations[:3]):
            cards.append({
                "label": f"知识库引用 {index + 1}",
                "value": chunk.title,
                "source": chunk.source_ref,
                "asOf": None,
            })
        return cards[:6]

    def _build_actions(self, intent: str, facts: dict) -> list[dict]:
        alarm = facts.get("alarm") or {}
        item = (alarm.get("items") or [{}])[0] if alarm.get("found") else {}
        if intent == INTENT_ALARM and item.get("orderId"):
            return [{"label": "查看工单", "route": f"/order/list?orderId={item['orderId']}"}]
        if intent == INTENT_TREND:
            device = (facts.get("trend") or {}).get("deviceId")
            route = f"/dashboard?deviceId={device}" if device else "/dashboard"
            return [{"label": "打开实时看板", "route": route}]
        if intent == INTENT_PIPE:
            return [{"label": "查看风险总览", "route": "/risk/overview"}]
        if intent == INTENT_PIPE_QUERY:
            return [{"label": "查看风险总览", "route": "/risk/overview"}]
        if intent in (INTENT_ALGO, INTENT_RULE):
            return [{"label": "查看漏损知识库", "route": "/risk/kb"}]
        if intent == INTENT_OPS:
            return [{"label": "返回系统首页", "route": "/dashboard"}]
        return []

    def _respond(self, started: float, routed, answer: str, evidence: list[dict],
                 citations: list[RetrievedChunk], caveats: list[str],
                 tool_calls: list[dict], *, degraded: bool, model: str,
                 refused: bool = False, actions: list[dict] | None = None) -> dict:
        latency = int((time.time() - started) * 1000)
        return {
            "answer": answer,
            "intent": routed.intent,
            "skill": routed.skill,
            "refused": refused,
            "degraded": degraded,
            "evidence": evidence,
            "citations": [chunk.citation() for chunk in citations[:4]],
            "caveats": _dedupe(caveats),
            "actions": actions or [],
            "suggestedQuestions": _SUGGESTIONS.get(routed.intent, [])[:3],
            "latencyMs": latency,
            "slots": _slots_payload(routed),
            "meta": {
                "intent": routed.intent,
                "skill": routed.skill,
                "model": model,
                "toolCalls": tool_calls,
                "chunkIds": [chunk.chunk_id for chunk in citations],
                "latencyMs": latency,
            },
        }


def _slots_payload(routed) -> dict:
    """输出可回传下一轮的槽位（多轮继承用），只保留非空值。"""
    slots = routed.slots
    payload = {
        "pipeNo": slots.pipe_no,
        "road": slots.road,
        "deviceId": slots.device_id,
        "material": slots.material,
    }
    params = (getattr(routed, "v1", None) or {}).get("params") or {}
    if params.get("risk_levels"):
        payload["riskLevels"] = list(params["risk_levels"])
    return {key: value for key, value in payload.items() if value}


def _compact_trend(fact: dict) -> dict:
    if not isinstance(fact, dict):
        return {}
    allowed = {
        "tool", "metric", "unit", "deviceId", "device", "windowMinutes",
        "sampleCount", "found", "dataSource", "rawDataSources", "asOf", "summary",
        "latestAvailable",
    }
    return {key: value for key, value in fact.items() if key in allowed}


def _compact_dashboard(fact: dict) -> dict:
    if not isinstance(fact, dict):
        return {}
    data = fact.get("data") or {}
    if not isinstance(data, dict):
        return {"asOf": fact.get("asOf")}
    # 仅保留页面顶部的统计与最近告警，避免把整张快照塞给模型
    keys = ["zoneCount", "deviceCount", "onlineCount", "activeAlarmCount",
            "todayOrderCount", "averagePressure", "averageFlow"]
    compact = {key: data.get(key) for key in keys if key in data}
    alarms = data.get("recentAlarms")
    if isinstance(alarms, list):
        compact["recentAlarms"] = alarms[:3]
    compact["asOf"] = fact.get("asOf")
    return compact


def _asks_explanation(question: str) -> bool:
    """解释性问法才需要知识库口径；纯属性问句只答字段。"""
    return bool(_EXPLAIN_RE.search(question or ""))


def _filter_text(filters: dict) -> str:
    """把管段检索条件转成人话前缀，例如「道路「求真路」：」。"""
    parts: list[str] = []
    if filters.get("road"):
        parts.append(f"道路「{filters['road']}」")
    if filters.get("material"):
        parts.append(f"材质「{filters['material']}」")
    age = filters.get("age")
    if age is not None:
        prefix = {"gt": "超过", "ge": "不少于", "lt": "不到", "le": "不超过"}.get(
            str(filters.get("ageOp")), ""
        )
        parts.append(f"管龄{prefix + ' ' if prefix else ' '}{age} 年")
    return "、".join(parts) + "：" if parts else ""


def _dedupe(items: list[str]) -> list[str]:
    seen: set[str] = set()
    result: list[str] = []
    for item in items:
        text = str(item).strip()
        if text and text not in seen:
            seen.add(text)
            result.append(text)
    return result