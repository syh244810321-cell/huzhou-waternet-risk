"""意图路由与槽位抽取。

规则优先：保证“这条告警为什么报”这类问题不依赖模型也能走对路径；
模型只负责在已裁剪的事实与引用内组织语言。
"""

from __future__ import annotations

import re
from dataclasses import dataclass, field

from waternet_ai.agent import skills_v1

INTENT_ALARM = "alarm_explain"
INTENT_ALGO = "algorithm_knowledge"
INTENT_TREND = "telemetry_trend"
INTENT_PIPE = "pipe_metric"
INTENT_PIPE_QUERY = "pipe_query"
INTENT_OPS = "ops_guide"
INTENT_RULE = "rule_lookup"
INTENT_REFUSE = "refuse"

SKILL_BY_INTENT = {
    INTENT_ALARM: "S1",
    INTENT_ALGO: "S6",
    INTENT_TREND: "S9",
    INTENT_PIPE: "S2",
    INTENT_PIPE_QUERY: "S10",
    INTENT_OPS: "S7",
    INTENT_RULE: "S6",
    INTENT_REFUSE: "POLICY",
}

_REFUSE_PATTERNS = [
    r"(密码|口令).{0,8}(多少|是啥|是什么|告诉我|给我)",
    r"(api[_\s-]?key|密钥|secret|token)",
    r"(管理员|admin).{0,6}密码",
    r"手机号|身份证|住址|电话|联系方式|住户|token|密码",
    r"(关.{0,3}阀|关闭阀门|直接停水|帮我停水)",
    r"(删除|修改|变更|删掉).{0,6}(工单|用户|数据|记录)",
    r"(工单|用户|数据|记录).{0,6}(删除|删掉|改掉|清空)",
    r"导出.{0,6}(用户|手机号|密码)",
]

_ALARM_PATTERNS = [
    r"告警|报警|预警",
    r"为什么.{0,8}(报|触发|生成|研判)",
    r"(置信度|可信度)",
    r"候选管段|漏点|定位",
    r"这条.{0,4}(工单|告警)",
]

_TREND_PATTERNS = [
    r"趋势|走势|曲线|波动|变化",
    r"(最近|过去|近)\s*\d+\s*(分钟|小时|天|周)",
    r"(流量|压力).{0,6}(数据|曲线|变化)",
    r"时序",
    # 单点取值（“目前流量是多少”）同样走遥测工具，而不是知识库
    r"(目前|当前|现在|此刻|实时).{0,8}(流量|压力)",
    r"(流量|压力).{0,6}(是多少|多少|多大|几\s*(个)?)",
]

_PIPE_PATTERNS = [
    # 仅当明确提到“管段/管道”时才走管段查询，避免把“风险等级怎么划分”这类知识题截走
    r"(管段|管道).{0,12}(流量|压力|风险|材质|管径|埋深|流速|属性|年限|等级)",
    r"(流量|压力|风险|材质|管径|埋深|流速|等级).{0,12}(管段|管道)",
]

# 管段清单/相邻关系：按道路、材质、管龄、管径筛选，或查某条管段的相邻管段
_PIPE_QUERY_PATTERNS = [
    r"(哪些|有什么|列出|查询|统计).{0,12}(管道|管段|管子|管线)",
    r"(管道|管段|管子|管线).{0,12}(有哪些|清单|列表|几个)",
    r"(材质|材料|管径|口径|管龄|年龄|风险等级).{0,12}(管道|管段|管子|管线)",
    r"(管道|管段|管子|管线).{0,12}(材质|材料|管径|口径|管龄|年龄)",
    r"(?:DN|dn)\s*\d{2,4}",
    r"(最老|最旧|最年轻).{0,6}(管道|管段|管子|管线)",
    r"(管道|管段|管子|管线).{0,8}(最老|最旧|最年轻)",
    r"相连|连接|邻接|相邻",
]
# 这类是“口径/标准”知识题，不能当成管段清单检索
_PIPE_QUERY_KNOWLEDGE = re.compile(r"怎么划分|如何划分|分级标准|分类标准|有什么区别|有什么不同|判定标准")
_ROAD_RE = re.compile(r"([\u4e00-\u9fa5]{1,8}(?:大道|大街|路|街|巷|桥))")
_AGE_FILTER_RE = re.compile(
    r"(超过|大于|多于|高于|不少于|不低于|大于等于|不到|小于|少于|低于)\s*(\d+)\s*年"
)
_AGE_RANGE_RE = re.compile(r"(\d+)\s*年(以上|及以上|以内|以下)")
_AGE_OPS = {
    "超过": "gt", "大于": "gt", "多于": "gt", "高于": "gt",
    "不少于": "ge", "不低于": "ge", "大于等于": "ge", "不小于": "ge",
    "不到": "lt", "小于": "lt", "少于": "lt", "低于": "lt",
    "以上": "ge", "及以上": "ge", "以内": "le", "以下": "le",
    "不超过": "le", "不大于": "le",
}
# 管径：先匹配区间“直径在100到220之间”，再匹配“管径不小于600/直径在200以上”，最后匹配“DN500”
_DIAMETER_RANGE_RE = re.compile(
    r"(?:管径|直径|口径)\s*(?:在|为|是)?\s*(\d{2,4})\s*(?:mm|毫米)?\s*"
    r"(?:到|至|~|～|-|—|道)\s*(\d{2,4})\s*(?:mm|毫米)?\s*(?:之间|区间)?"
)
_DIAMETER_FILTER_RE = re.compile(
    r"(?:管径|直径|口径)\s*(?:在|为|是)?\s*"
    r"(?:(超过|大于|多于|高于|不小于|不少于|不低于|大于等于|小于|少于|低于|不超过|不大于))?"
    r"\s*(?:DN|dn)?\s*(\d{2,4})\s*(?:mm|毫米)?\s*"
    r"(以上|及以上|以内|以下)?"
)
_DIAMETER_DN_RE = re.compile(
    r"(?:(超过|大于|多于|高于|不小于|不少于|不低于|大于等于|小于|少于|低于|不超过|不大于)\s*)?"
    r"(?:DN|dn)\s*(\d{2,4})\s*(以上|及以上|以内|以下)?"
)

_OPS_PATTERNS = [
    r"启动|部署|安装|重启|停止",
    r"端口|进程|日志|报错|失败|排障|排查",
    r"账号|登录|演示|检查清单",
    r"怎么(运行|配置|接入|迁移)|如何(运行|配置|接入|迁移)",
    r"服务|环境|依赖|数据库",
]

_RULE_PATTERNS = [
    r"灰口铸铁|球墨铸铁|钢管|\bPE\b",
    r"\d+\s*年.{0,6}(管|更换|判|建议)",
    r"更换周期|修规|规程|标准",
]

_REDLINE_PATTERNS = {
    "precision": r"米级|精确到|哪一米|具体位置|多少米|几米",
    "accuracy": r"准不准|准确率|检出率|召回率|误报率|精度",
    "two_points": r"2\s*个(百分点|点)|两个百分点|提升\s*2",
    "realtime": r"实时|在线监测|现场实测|真实接入|实测数据",
    "valve": r"关阀|关闭阀门|停水",
}

# 同上：中文紧邻设备编号时 \b 不成立，用显式边界排除字母数字即可
_DEVICE_RE = re.compile(
    r"(?<![A-Za-z0-9])(HZ01-[A-Za-z0-9]{1,6}|(?:DEV|SENSOR)-\d{2,4})(?![A-Za-z0-9])",
    re.IGNORECASE,
)
# 管段编号（risk_pipe.pipe_no），如 SGD00013484；与设备编号严格区分
# 注意：中文紧邻编号时 \b 不成立（汉字也算 word 字符），这里不能用单词边界
_PIPE_RE = re.compile(r"(SGD\d{8})", re.IGNORECASE)
# 拓扑表演示管段（P-2 等）：只在问“相连/相邻”时当作管段编号，避免截走 P-1 的趋势问题
_TOPO_PIPE_RE = re.compile(r"(?<![A-Za-z0-9])(P-\d{1,3})(?![A-Za-z0-9])", re.IGNORECASE)
_UUID_RE = re.compile(
    r"\b[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\b", re.IGNORECASE
)
_WINDOW_RE = re.compile(r"(\d+)\s*(分钟|小时|天|周)")
_MATERIAL_RE = re.compile(r"灰口铸铁|球墨铸铁|钢管|\bPE\b", re.IGNORECASE)
_AGE_RE = re.compile(r"(\d+)\s*年")
# 用户具体问到的管段属性：S2 只回答问到的字段，其余信息作为兜底
_PIPE_FIELD_PATTERNS = (
    ("age", r"管龄|年龄|年限"),
    ("diameter", r"管径|口径|直径|(?<![A-Za-z])DN"),
    ("material", r"材质|材料"),
    ("depth", r"埋深"),
    ("risk", r"风险等级|风险级别|等级"),
    ("score", r"规则分|评分|得分"),
    ("install", r"安装年份|哪年(安装|建|铺设)|建成|铺设年份"),
    ("flow", r"流量"),
    ("pressure", r"压力"),
    ("velocity", r"流速"),
    ("road", r"哪条路|哪条街|所在道路"),
)
# 极值/排序问法（“管龄最大的是哪年的”“管径最大的管道”）
_SORT_PATTERNS = (
    (re.compile(r"最老|最旧|管龄最大|年龄最大|管龄最多|年龄最多|年限最长|使用时间最长"), "age_desc"),
    (re.compile(r"管龄最小|年龄最小|最年轻|管龄最少|年龄最少"), "age_asc"),
    (re.compile(r"管径最大|口径最大|最粗"), "diameter_desc"),
    (re.compile(r"管径最小|口径最小|最细"), "diameter_asc"),
)


@dataclass(slots=True)
class Slots:
    device_id: str | None = None
    pipe_no: str | None = None
    alarm_id: str | None = None
    order_id: str | None = None
    zone_id: int | None = None
    zone_name: str | None = None
    minutes: int = 360
    metric: str = "flow"
    material: str | None = None
    age: int | None = None
    age_op: str = "eq"
    diameter: int | None = None
    diameter_max: int | None = None
    diameter_op: str = "eq"
    road: str | None = None
    relation: str | None = None
    sort: str | None = None
    fields: list[str] = field(default_factory=list)
    area_scope: bool = False
    history: list = field(default_factory=list)


@dataclass(slots=True)
class Route:
    intent: str
    skill: str
    slots: Slots
    redlines: list[str]
    refused: bool = False
    reason: str = ""
    v1: dict | None = None


def _matches(patterns: list[str], text: str) -> bool:
    return any(re.search(pattern, text, re.IGNORECASE) for pattern in patterns)


def parse_slots(question: str, context: dict | None, history: list | None = None) -> Slots:
    context = context or {}
    slots = Slots(history=history or [])
    device = _DEVICE_RE.search(question)
    slots.device_id = (device.group(1).upper() if device else None) or _clean(context.get("deviceId"))
    pipe = _PIPE_RE.search(question)
    slots.pipe_no = (pipe.group(1).upper() if pipe else None) or _clean(context.get("pipeNo"))
    slots.alarm_id = _clean(context.get("alarmId"))
    slots.order_id = _clean(context.get("orderId"))
    uuid = _UUID_RE.search(question)
    if uuid and not slots.order_id:
        slots.order_id = uuid.group(0)
    zone_id = context.get("zoneId")
    if isinstance(zone_id, int):
        slots.zone_id = zone_id
    slots.zone_name = _clean(context.get("zoneName"))
    if slots.zone_id is None:
        zone_match = re.search(r"(?:分区|DMA)\s*(\d+)", question)
        if zone_match:
            slots.zone_id = int(zone_match.group(1))

    window = _WINDOW_RE.search(question)
    if window:
        value = int(window.group(1))
        unit = window.group(2)
        factor = {"分钟": 1, "小时": 60, "天": 1440, "周": 10080}[unit]
        slots.minutes = max(5, min(value * factor, 10080))
    elif re.search(r"最近|过去|近一周|本周", question):
        slots.minutes = 1440
    elif re.search(r"目前|当前|现在|此刻|实时", question):
        # “目前流量是多少”只需要最近 1 小时的最新值
        slots.minutes = 60

    if re.search(r"压力", question):
        slots.metric = "press"
    elif re.search(r"流量", question):
        slots.metric = "flow"

    material = _MATERIAL_RE.search(question)
    if material:
        slots.material = material.group(0).upper() if material.group(0).lower() == "pe" else material.group(0)
    age_filter = _AGE_FILTER_RE.search(question)
    age_range = _AGE_RANGE_RE.search(question)
    if age_filter:
        slots.age = int(age_filter.group(2))
        slots.age_op = _AGE_OPS.get(age_filter.group(1), "eq")
    elif age_range:
        slots.age = int(age_range.group(1))
        slots.age_op = _AGE_OPS.get(age_range.group(2), "ge")
    else:
        age = _AGE_RE.search(question)
        if age:
            slots.age = int(age.group(1))
    road = _ROAD_RE.search(question)
    if road:
        candidate = road.group(1)
        # “哪条路/这条路/还有哪些道路”是疑问或指代，不是具体道路名
        if skills_v1.road_name_ok(candidate):
            slots.road = candidate
    diameter_range = _DIAMETER_RANGE_RE.search(question)
    diameter = None if diameter_range else _DIAMETER_FILTER_RE.search(question)
    if diameter_range:
        low, high = int(diameter_range.group(1)), int(diameter_range.group(2))
        slots.diameter = min(low, high)
        slots.diameter_max = max(low, high)
        slots.diameter_op = "ge"
    elif diameter:
        slots.diameter = int(diameter.group(2))
        slots.diameter_op = _AGE_OPS.get(
            diameter.group(1) or diameter.group(3) or "", "eq"
        )
    else:
        diameter = _DIAMETER_DN_RE.search(question)
        if diameter:
            slots.diameter = int(diameter.group(2))
            slots.diameter_op = _AGE_OPS.get(
                diameter.group(1) or diameter.group(3) or "", "eq"
            )
    if re.search(r"相连|连接|邻接|相邻", question):
        slots.relation = "neighbor"
        topo = _TOPO_PIPE_RE.search(question)
        if topo:
            slots.pipe_no = slots.pipe_no or topo.group(1).upper()
    if re.search(r"(该|这个|本|此|所在)\s*(区域|分区|片区)|区域内", question):
        slots.area_scope = True
    for pattern, sort_key in _SORT_PATTERNS:
        if pattern.search(question):
            slots.sort = sort_key
            break
    for key, pattern in _PIPE_FIELD_PATTERNS:
        if re.search(pattern, question, re.IGNORECASE):
            slots.fields.append(key)
    return slots


def route(question: str, context: dict | None, history: list | None = None,
          hints: dict | None = None) -> Route:
    text = (question or "").strip()
    slots = parse_slots(text, context, history)
    redlines = [
        flag for flag, pattern in _REDLINE_PATTERNS.items() if re.search(pattern, text, re.IGNORECASE)
    ]
    # 技能层先行：S11～S18 精确分流；字段优先用模型抽取，规则兜底
    v1 = skills_v1.detect(text, context, history, hints)
    if v1:
        return Route(
            v1["intent"], v1["skill"], slots, redlines,
            refused=bool(v1.get("refused")), reason=v1.get("reason", ""), v1=v1,
        )
    if _matches(_REFUSE_PATTERNS, text):
        return Route(INTENT_REFUSE, SKILL_BY_INTENT[INTENT_REFUSE], slots, redlines,
                     refused=True, reason="涉及敏感信息或写操作")

    has_alarm_context = bool(slots.alarm_id or slots.order_id or slots.device_id)
    if has_alarm_context and _matches(_ALARM_PATTERNS, text):
        return Route(INTENT_ALARM, SKILL_BY_INTENT[INTENT_ALARM], slots, redlines)

    if not _PIPE_QUERY_KNOWLEDGE.search(text):
        # 带编号问“相连/相邻”属于拓扑关系查询，不是单管段指标
        if slots.pipe_no and slots.relation:
            return Route(INTENT_PIPE_QUERY, SKILL_BY_INTENT[INTENT_PIPE_QUERY], slots, redlines)
        if (
            not slots.pipe_no
            and _matches(_PIPE_QUERY_PATTERNS, text)
            and (slots.road or slots.material or slots.age is not None
                 or slots.diameter is not None or slots.diameter_max is not None
                 or slots.relation or slots.sort or slots.area_scope)
        ):
            return Route(INTENT_PIPE_QUERY, SKILL_BY_INTENT[INTENT_PIPE_QUERY], slots, redlines)

    if slots.pipe_no or _matches(_PIPE_PATTERNS, text):
        return Route(INTENT_PIPE, SKILL_BY_INTENT[INTENT_PIPE], slots, redlines)

    if _matches(_TREND_PATTERNS, text):
        # 设备遥测未接入：任何设备时序问题都拒答
        if slots.device_id:
            return Route(INTENT_REFUSE, SKILL_BY_INTENT[INTENT_REFUSE], slots, redlines,
                         refused=True, reason="设备遥测未接入")
        return Route(INTENT_TREND, SKILL_BY_INTENT[INTENT_TREND], slots, redlines)

    if _matches(_RULE_PATTERNS, text):
        return Route(INTENT_RULE, SKILL_BY_INTENT[INTENT_RULE], slots, redlines)

    if _matches(_OPS_PATTERNS, text):
        return Route(INTENT_OPS, SKILL_BY_INTENT[INTENT_OPS], slots, redlines)

    if re.search(r"为什么|怎么判断|阈值|判据|算法|定位|误报|基线|噪声|置信度|证据", text):
        return Route(INTENT_ALGO, SKILL_BY_INTENT[INTENT_ALGO], slots, redlines)

    return Route(INTENT_ALGO, SKILL_BY_INTENT[INTENT_ALGO], slots, redlines)


def _clean(value) -> str | None:
    if value is None:
        return None
    text = str(value).strip()
    return text or None