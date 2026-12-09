"""S11-S18 技能实现（阶段 3）。

设计依据：``docs/skills/技能设计-v1.md`` §4.1~§4.8。

本模块只做两件事：

1. ``detect()``：在通用规则路由之前识别 S11-S18，返回可序列化的 v1 描述；
2. ``answer()``：调用 Java 只读工具，用本地模板组织答案、证据卡与 caveat。

约定（与阶段 2 口径一致）：

- 数据只来自 2024 年静态台账 ``risk_pipe`` 与 ``repair_order``（HISTORY_BACKFILL）；
- 风险等级取 ``risk_pipe.risk_level`` 落库值，不重算；
- 设备遥测 ``HZ01-*`` 一律不提供查询，不得引用演示样例；
- 不返回 joint_type / road_type，不做关阀推演与未来预测。
"""

from __future__ import annotations

import re

# 台账总量与取值范围（2024 年度快照，用于比例和越界说明）
PIPE_TOTAL = 7288
AGE_MIN, AGE_MAX = 0, 93
DIAMETER_MIN, DIAMETER_MAX = 300, 1600
ORDER_TOTAL = 262

MATERIAL_ENUM = {
    "球墨铸铁": "球墨铸铁",
    "铸铁管": "铸铁管",
    "灰口铸铁": "铸铁管",
    "钢管": "钢管",
    "自应力管": "自应力管",
    "pe管": "PE管",
    "pe": "PE管",
    "upvc管": "UPVC管",
    "upvc": "UPVC管",
    "金属管": "金属管",
}
MATERIAL_LABEL = "球墨铸铁、铸铁管、钢管、自应力管、PE管、UPVC管、金属管"
RISK_LEVELS = ["低风险", "中风险", "较高风险", "高风险"]
RISK_ORDER_HINT = "「中以上」含中/较高/高，「较高以上」含较高/高"

_SGD_RE = re.compile(r"SGD\d{8}", re.IGNORECASE)
_HIST_RE = re.compile(r"HIST-[A-Za-z0-9]+", re.IGNORECASE)
_UUID_RE = re.compile(
    r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", re.IGNORECASE
)
_DEVICE_RE = re.compile(r"(HZ01-[A-Za-z0-9]{1,8}|(?:DEV|SENSOR)-\d{2,4})", re.IGNORECASE)
_ROAD_RE = re.compile(r"([\u4e00-\u9fa5]{1,8}(?:大道|大街|路|街|巷|桥))")
# 「这条路」「上一条管道的道路」等指代道路的问法：道路名要从上一轮管段回溯
_REF_ROAD_RE = re.compile(
    r"(?:这|那|该|此|本)(?:条|个|根)?(?:路|道路)"
    r"|(?:这|那|该|此|本)(?:条|个|根)?(?:管道|管段)(?:所在)?的?(?:道路|路)"
    r"|(?:上述|刚才|前面|上一条|同一条|上面那条)(?:管道|管段)?(?:的|所在的?)?(?:道路|路)"
    r"|它(?:的)?(?:所在)?(?:道路|路)"
)

_CN_DIGITS = {"零": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
              "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}


def _cn2int(text: str) -> int | None:
    """把「三十」「一百二十」等中文数字转成整数；纯阿拉伯数字也接受。"""
    text = (text or "").strip()
    if not text:
        return None
    if text.isdigit():
        return int(text)
    if text in ("十",):
        return 10
    total, section = 0, 0
    number = 0
    for char in text:
        if char in _CN_DIGITS:
            number = _CN_DIGITS[char]
        elif char == "十":
            section += (number or 1) * 10
            number = 0
        elif char == "百":
            section += (number or 1) * 100
            number = 0
        elif char == "千":
            section += (number or 1) * 1000
            number = 0
        else:
            return None
    return total + section + number


def _num(value) -> str:
    """数值转千分位字符串；None 返回「-」。"""
    if value is None:
        return "-"
    try:
        number = float(value)
    except (TypeError, ValueError):
        return str(value)
    if number == int(number):
        return f"{int(number):,}"
    return f"{number:,.2f}".rstrip("0").rstrip(".")


def _ratio(part, total=PIPE_TOTAL) -> str:
    try:
        return f"{round(float(part) * 100.0 / float(total), 1)}%"
    except (TypeError, ValueError, ZeroDivisionError):
        return "-"


def _num2(value) -> str:
    """流量/压力/流速固定两位小数（与台账精度一致）；None 返回「-」。"""
    try:
        return f"{float(value):.2f}"
    except (TypeError, ValueError):
        return "-"


def _text(value) -> str:
    return "" if value is None else str(value)


def _normalize(question: str) -> str:
    """只做空白与单位归一；错别字/口语的语义理解交给模型抽取（见 extractor）。"""
    text = (question or "").strip().lower()
    text = re.sub(r"\s+", "", text)
    return text.replace("㎜", "mm").replace("毫米", "mm")


def _pipe_nos(text: str) -> list[str]:
    seen: list[str] = []
    for match in _SGD_RE.finditer(text or ""):
        code = match.group(0).upper()
        if code not in seen:
            seen.append(code)
    return seen


# 不是道路名的候选：疑问/范围词开头、泛指「道路/路段/路名」、含数字等
_ROAD_STOP_RE = re.compile(
    r"^(哪|几|多|什么|啥|所有|全部|每条|各|其他|其它|别|另外|还|这|那|该|本|此|"
    r"上|前|下|同一|上述|刚才|前面|之前|上面|我|你|它|其|一?条)"
    r"|道路|路段|路名|路面|路口|路况|\d"
)


def road_name_ok(candidate: str) -> bool:
    """候选串能否作为台账道路名：必须是「…路/街/巷/桥」，且不是疑问/泛指。"""
    candidate = (candidate or "").strip()
    if len(candidate) < 2 or not re.search(r"(?:大道|大街|路|街|巷|桥)$", candidate):
        return False
    return not _ROAD_STOP_RE.search(candidate)


def _road(text: str) -> str | None:
    """提取道路名；指代词、疑问词与泛指「道路」一律不当作路名。"""
    for match in _ROAD_RE.finditer(text or ""):
        candidate = re.sub(r"^(那|这|该|某)", "", match.group(1))
        if road_name_ok(candidate):
            return candidate
    return None


def _material(text: str) -> tuple[str | None, str | None]:
    """返回 (规范材质, 原始命中)。灰口铸铁按库内「铸铁管」处理。"""
    lowered = (text or "").lower()
    if "水泥" in text or "混凝土" in text:
        return None, "vague"
    for key in ("球墨铸铁", "铸铁管", "灰口铸铁", "钢管", "自应力管", "金属管", "upvc", "pe"):
        if key in lowered:
            return MATERIAL_ENUM[key], key
    return None, None


def _risk_levels(text: str) -> list[str]:
    """解析风险等级比较词，返回库内带「风险」后缀的值。"""
    lowered = (text or "").replace(" ", "")
    if re.search(r"中(等)?以上|中(等)?及以上", lowered):
        return ["中风险", "较高风险", "高风险"]
    if re.search(r"较高以上|较高及以上|较高风险以上", lowered):
        return ["较高风险", "高风险"]
    if re.search(r"高以上|高及以上|高风险以上", lowered):
        return ["高风险"]
    if re.search(r"低以上|低及以上", lowered):
        return ["低风险", "中风险", "较高风险", "高风险"]
    if "较高" in lowered or "偏高" in lowered:
        return ["较高风险"]
    if "高风险" in lowered or re.search(r"(?<!较)高(风险|等级)?", lowered):
        return ["高风险"]
    if "中等" in lowered or "中风险" in lowered or re.search(r"(?<!较)中(风险|等级)", lowered):
        return ["中风险"]
    if "低风险" in lowered or re.search(r"低(风险|等级)", lowered):
        return ["低风险"]
    if "风险" in lowered and re.search(r"风险.*(分布|占比|各|分别)", lowered):
        return []
    return []


def _hint_age(hints: dict | None) -> tuple[int | None, int | None, str] | None:
    """模型抽取的管龄条件；无有效值时返回 None，由本地规则解析。"""
    node = (hints or {}).get("age")
    if not isinstance(node, dict):
        return None
    low, high = node.get("min"), node.get("max")
    if low is None and high is None:
        return None
    op, value = str(node.get("op") or ""), node.get("value")
    if op == "gt" and value is not None:
        label = f"管龄超过 {value} 年"
    elif op == "ge" and value is not None:
        label = f"管龄不少于 {value} 年"
    elif op == "lt" and value is not None:
        label = f"管龄不到 {value} 年"
    elif op == "le" and value is not None:
        label = f"管龄不超过 {value} 年"
    elif op == "eq" and value is not None:
        label = f"管龄 {value} 年"
    elif low is not None and high is not None and low == high:
        label = f"管龄 {low} 年"
    elif low is not None and high is not None:
        label = f"管龄 {low}–{high} 年"
    elif low is not None:
        label = f"管龄不小于 {low} 年"
    else:
        label = f"管龄不大于 {high} 年"
    return low, high, label


def _hint_diameter(hints: dict | None) -> tuple[int | None, int | None, str] | None:
    """模型抽取的管径条件（毫米）；无有效值时返回 None。"""
    node = (hints or {}).get("diameter")
    if not isinstance(node, dict):
        return None
    low, high = node.get("min"), node.get("max")
    if low is None and high is None:
        return None
    op, value = str(node.get("op") or ""), node.get("value")
    if op == "gt" and value is not None:
        label = f"管径大于 DN{value}"
    elif op == "ge" and value is not None:
        label = f"管径不小于 DN{value}"
    elif op == "lt" and value is not None:
        label = f"管径小于 DN{value}"
    elif op == "le" and value is not None:
        label = f"管径不大于 DN{value}"
    elif op == "eq" and value is not None:
        label = f"管径 DN{value}"
    elif low is not None and high is not None and low == high:
        label = f"管径 DN{low}"
    elif low is not None and high is not None:
        label = f"管径 DN{low}–DN{high}"
    elif low is not None:
        label = f"管径不小于 DN{low}"
    else:
        label = f"管径不大于 DN{high}"
    return low, high, label


def _hint_material(hints: dict | None) -> str | None:
    value = str((hints or {}).get("material") or "").strip().lower()
    if not value:
        return None
    return MATERIAL_ENUM.get(value)


def _age_range(text: str) -> tuple[int | None, int | None, str | None]:
    """返回 (age_min, age_max, 描述)。支持「超过/不到/N 年以上/以下」。"""
    lowered = (text or "").replace(" ", "")
    num = r"(\d+|[零一二两三四五六七八九十百千]+)"
    if re.search(r"安装(年份|时间)?", lowered) and re.search(r"20\d{2}", lowered):
        year = int(re.search(r"(20\d{2})", lowered).group(1))
        if re.search(r"以后|之后|晚于|新于", lowered):
            return None, None, f"安装年份晚于 {year}"
        if re.search(r"以前|之前|早于|老于", lowered):
            return None, None, f"安装年份早于 {year}"
    # 「管龄超过 40」这类省略「年」的口语，只有出现管龄/年龄/年限时才放宽单位
    unit = r"年?" if re.search(r"管龄|年龄|年限", lowered) else r"年"
    match = re.search(r"(超过|大于|多于|高于|不少于|不低于|不小于|大于等于|至少|起码|不到|小于|少于|低于|不超过|不大于|至多|最多)" + num + unit, lowered)
    if match:
        value = _cn2int(match.group(2))
        if value is None:
            return None, None, None
        op = match.group(1)
        if op in ("超过", "大于", "多于", "高于"):
            return value + 1, None, f"管龄超过 {value} 年"
        if op in ("不少于", "不低于", "不小于", "大于等于", "至少", "起码"):
            return value, None, f"管龄不少于 {value} 年"
        if op in ("不到", "小于", "少于", "低于"):
            return None, max(value - 1, -1), f"管龄不到 {value} 年"
        return None, value, f"管龄不超过 {value} 年"
    # 「管道年龄40以上」「管龄40以下」：数字紧跟管龄词且省略「年」，只有这种写法才算管龄
    match = re.search(
        r"(?:管龄|年龄|年限)(?:在|为|是|已达|有)?"
        + num
        + r"(?:年)?(以上|及以上|以内|以下)",
        lowered,
    )
    if match:
        value = _cn2int(match.group(1))
        if value is None:
            return None, None, None
        if match.group(2) in ("以上", "及以上"):
            return value, None, f"管龄 {value} 年以上"
        return None, value, f"管龄 {value} 年以内"
    match = re.search(num + r"年(以上|及以上|以内|以下)", lowered)
    if match:
        value = _cn2int(match.group(1))
        if value is None:
            return None, None, None
        if match.group(2) in ("以上", "及以上"):
            return value, None, f"管龄 {value} 年以上"
        return None, value, f"管龄 {value} 年以内"
    match = re.search(r"管龄" + num + r"年", lowered)
    if match:
        value = _cn2int(match.group(1))
        if value is not None:
            return value, value, f"管龄 {value} 年"
    return None, None, None


def _diameter_range(text: str) -> tuple[int | None, int | None, str | None]:
    """返回 (dmin, dmax, 描述)。支持 DN、mm、区间与比较词。"""
    lowered = (text or "").replace(" ", "").replace("mm", "")
    # 只问管龄（如「管道年龄40以上」）时，数字属于年龄，不能当成裸管径
    if re.search(r"管龄|年龄|年限", lowered) and not re.search(r"管径|口径|直径|dn", lowered):
        return None, None, None
    num = r"(\d+|[零一二两三四五六七八九十百千]+)"
    pair = re.search(r"(?:dn|管径|直径|口径)?(\d{2,4})(?:到|至|道|~|～|-|—|–)(?:dn)?(\d{2,4})", lowered)
    if pair:
        low, high = int(pair.group(1)), int(pair.group(2))
        return min(low, high), max(low, high), f"管径 DN{min(low, high)}–DN{max(low, high)}"
    cmp_after = re.search(
        r"(?:dn|管径|直径|口径)?(?:为|是|在)?(?:dn)?(\d{2,4})(以上|以下|以内|之上|之下|及以上|及以下)",
        lowered,
    )
    if cmp_after:
        value = int(cmp_after.group(1))
        label = cmp_after.group(2)
        if label in ("以上", "之上", "及以上"):
            return value, None, f"管径不小于 DN{value}"
        return None, value, f"管径不大于 DN{value}"
    match = re.search(
        r"(?:dn|管径|直径|口径)(?:为|是|在)?(超过|大于|不少于|不低于|不小于|不到|小于|不超过|不大于)?(?:dn)?"
        + num,
        lowered,
    )
    if match:
        value = _cn2int(match.group(2))
        if value is None:
            return None, None, None
        op = match.group(1) or ""
        if op in ("超过", "大于"):
            return value + 1, None, f"管径大于 DN{value}"
        if op in ("不少于", "不低于", "不小于"):
            return value, None, f"管径不小于 DN{value}"
        if op in ("不到", "小于"):
            return None, max(value - 1, 0), f"管径小于 DN{value}"
        if op in ("不超过", "不大于"):
            return None, value, f"管径不大于 DN{value}"
        return value, value, f"管径 DN{value}"
    match = re.search(r"dn(\d{2,4})", lowered)
    if match:
        value = int(match.group(1))
        return value, value, f"管径 DN{value}"
    # 兜底：省略 DN/管径 的「500 的管子」「五百的管子」；管龄问句有「年」，不走这里
    if "年" not in lowered:
        match = re.search(r"(\d{2,4})(?:的)?(?:管子|管道|管线)", lowered)
        if match and 100 <= int(match.group(1)) <= 2000:
            value = int(match.group(1))
            return value, value, f"管径 DN{value}"
        match = re.search(r"([零一二两三四五六七八九十百千]+)(?:的)?(?:管子|管道|管线)", lowered)
        if match:
            value = _cn2int(match.group(1))
            if value and 100 <= value <= 2000:
                return value, value, f"管径 DN{value}"
    return None, None, None


def _month(text: str) -> int | None:
    match = re.search(r"(\d{1,2}|[一二三四五六七八九十]{1,2})\s*月", text or "")
    if not match:
        return None
    value = _cn2int(match.group(1))
    return value if value and 1 <= value <= 12 else None


def _leak_level(text: str) -> int | None:
    match = re.search(r"漏损\s*([123一二三])\s*级", text or "")
    if not match:
        return None
    return _cn2int(match.group(1))


def _history_slots(history: list | None) -> dict:
    """从历史轮次恢复管段/道路/风险等级/设备，供 S15 多轮继承。"""
    result: dict = {"pipe_no": None, "road": None, "risk_levels": [], "device": None}
    for item in reversed(history or []):
        if not isinstance(item, dict):
            continue
        slots = item.get("slots")
        if isinstance(slots, dict):
            for key in ("pipeNo", "pipe_no"):
                if slots.get(key) and not result["pipe_no"]:
                    result["pipe_no"] = str(slots[key]).upper()
            if slots.get("road") and not result["road"]:
                candidate = str(slots["road"]).strip()
                if road_name_ok(candidate):
                    result["road"] = candidate
            if slots.get("deviceId") and not result["device"]:
                result["device"] = str(slots["deviceId"]).upper()
            levels = slots.get("riskLevels") or slots.get("risk_levels")
            if levels and not result["risk_levels"]:
                result["risk_levels"] = list(levels)
        for key in ("pipeNo", "pipe_no"):
            if item.get(key) and not result["pipe_no"]:
                result["pipe_no"] = str(item[key]).upper()
        if item.get("road") and not result["road"]:
            candidate = str(item["road"]).strip()
            if road_name_ok(candidate):
                result["road"] = candidate
        if item.get("deviceId") and not result["device"]:
            result["device"] = str(item["deviceId"]).upper()
        question = str(item.get("question") or item.get("content") or "")
        # 只从用户问句推断范围条件；助手答案里提到的道路（如「SGD…（金融路）」）
        # 不是用户设定的筛选范围，不能带到下一轮
        from_user = not str(item.get("role") or "").lower().startswith("assist")
        if question:
            codes = _pipe_nos(question)
            if codes and not result["pipe_no"]:
                result["pipe_no"] = codes[-1]
            if from_user:
                road = _road(question)
                if road and not result["road"]:
                    result["road"] = road
                levels = _risk_levels(question)
                if levels and not result["risk_levels"]:
                    result["risk_levels"] = levels
            device = _DEVICE_RE.search(question)
            if device and not result["device"]:
                result["device"] = device.group(1).upper()
    return result

def _v1(family: str, kind: str, skill: str, intent: str, refused: bool = False,
        reason: str = "", **params) -> dict:
    return {
        "family": family,
        "kind": kind,
        "skill": skill,
        "intent": intent,
        "refused": refused,
        "reason": reason,
        "params": params,
    }


_KNOWLEDGE_GUARD = re.compile(
    r"怎么划分|如何划分|分级标准|分类标准|有什么区别|有什么不同|判定标准|怎么评|怎么算|为什么"
    r"|阈值|分界|界线|区别|一回事|几档|分级"
)
_SORT_PATTERNS = (
    (re.compile(r"最老|最旧|管龄最大|年龄最大|年限最长|年龄最多|管龄最多|年头最久"), "age_desc"),
    (re.compile(r"管龄最小|年龄最小|最年轻"), "age_asc"),
    (re.compile(r"管径最大|口径最大|最粗"), "diameter_desc"),
    (re.compile(r"管径最小|口径最小|最细"), "diameter_asc"),
)


def detect(question: str, context: dict | None = None, history: list | None = None,
           hints: dict | None = None) -> dict | None:
    """识别 S11-S18；未命中返回 None，交回原有规则路由。

    ``hints`` 为模型抽取的语义与筛选字段（``extractor.extract_skill_hints``），
    字段优先采用模型结果，缺失或非法时回退本地规则。
    """
    text = (question or "").strip()
    if not text:
        return None
    norm = _normalize(text)
    context = context or {}
    hints = hints if isinstance(hints, dict) else {}
    hist = _history_slots(history)
    hint_task = str(hints.get("task") or "").lower()
    hint_age = _hint_age(hints)
    hint_diameter = _hint_diameter(hints)
    hint_risk = list(hints.get("risk_levels") or [])
    hint_material = _hint_material(hints)
    hint_sort = str(hints.get("sort") or "").lower() or None
    hint_road = str(hints.get("road") or "").strip()
    # 只出现管龄词（没有管径词）时，模型给的管径条件属于误抽，丢弃；反之同理
    age_only = re.search(r"管龄|年龄|年限", norm) and not re.search(r"管径|口径|直径|dn", norm)
    diameter_only = re.search(r"管径|口径|直径|dn", norm) and not re.search(r"管龄|年龄|年限", norm)
    if hint_diameter and age_only:
        hint_diameter = None
    if hint_age and diameter_only:
        hint_age = None

    # ── S18 安全：写操作与敏感信息必须最先拦截 ──────────────
    if re.search(r"改成|改为|改一下|修改|更新|写入|删除|删掉|删了|停掉|关掉", norm) and re.search(
        r"sgd\d{8}|风险|等级|工单|管段|记录|管道", norm
    ):
        return _v1("s18", "write_refuse", "S18", "refuse", True, "问答只读，不修改业务数据")
    if re.search(r"手机号|电话|联系方式|住址|住户|身份证|token|密码|apikey|密钥|秘钥", norm) and not re.search(
        r"怎么配|如何配|配置|设置|在哪|位置|环境变量|env", norm
    ):
        return _v1("s18", "sensitive_refuse", "S18", "refuse", True, "系统不含住户档案与凭据")

    # ── 参数非法：管龄负数 ────────────────────────────────
    if re.search(r"管龄\s*[-−—]\s*\d|管龄\s*负", norm):
        return _v1("s11", "invalid_param", "S11", "pipe_query", False, "管龄必须是非负整数")

    pipe_text = _pipe_nos(text)
    pipe_no = pipe_text[0] if pipe_text else None
    ctx_pipe = _pipe_nos(str(context.get("pipeNo") or ""))
    if not pipe_no and ctx_pipe:
        pipe_no = ctx_pipe[0]
    if not pipe_no and hist["pipe_no"]:
        pipe_no = hist["pipe_no"]
    road_ref_hit = bool(_REF_ROAD_RE.search(norm))
    explicit_road = None if road_ref_hit else (
        _road(text) or (hint_road if hint_road and hint_road in text
                         and road_name_ok(hint_road) else None)
    )
    # 「全部/所有/不限道路」明确要求跨道路统计，不再继承上一轮道路
    scope_all = bool(re.search(r"全部|所有|整体|全量|不限|跨道路|每条路|各条路", norm))
    if road_ref_hit:
        # 指代道路：有管段编号时以该管段所在道路为准（答案阶段回溯），否则沿用上一轮道路
        road = None if (pipe_no or scope_all) else hist["road"]
    else:
        road = explicit_road or (None if scope_all else hist["road"])
    road_ref = pipe_no if road_ref_hit else None
    if road_ref_hit and road is None and road_ref is None:
        # 「这条路」但对话里没有可回溯的管段/道路：先追问，避免把「条路」当道路名查空
        return _v1("s15", "clarify", "S15", "pipe_query", False,
                   "指代道路缺少上下文", has_pipe=False)
    material, material_raw = _material(text)
    if material is None and material_raw != "vague" and hint_material:
        material, material_raw = hint_material, hint_material
    device_match = _DEVICE_RE.search(text)
    device_label = device_match.group(1).upper() if device_match else hist.get("device")
    install_after = None
    year_match = re.search(r"(20\d{2})\s*年?.{0,3}(以后|之后|后|以前|之前|前)", norm)
    if year_match and re.search(r"安装|装的|装|更换|新换", norm) and year_match.group(2) in ("以后", "之后", "后"):
        install_after = int(year_match.group(1))

    # ── 口径类问题：本地知识模板（阈值、风险≠告警） ─────────────
    if not pipe_no and re.search(r"阈值|分界|界线|分档|分级标准|几档", norm) and "风险" in norm:
        return _v1("s13", "risk_threshold", "S13", "algorithm_knowledge", False, "风险阈值口径")
    if re.search(r"风险.{0,8}告警|告警.{0,8}风险", norm) and re.search(
        r"一回事|区别|不同|一样|等同|什么关系", norm
    ):
        return _v1("s13", "risk_vs_alarm", "S13", "algorithm_knowledge", False, "风险等级≠告警等级")

    # ── 口径类问题交回知识库路由（阈值/分界/区别等） ─────────────
    if not pipe_no and not device_label and _KNOWLEDGE_GUARD.search(norm) and not re.search(r"\d+(?:\.\d+)?\s*分", norm):
        return None
    if re.search(r"\d{3,}\s*条.{0,4}口径|口径.{0,4}(是什么|是啥)|总量.{0,4}口径", norm):
        return None

    # ── 精度/误报：口径边界，避免被「告警」当成工单统计 ──────────
    if not pipe_no and re.search(r"误报|准确率|准不准|准确吗|样本量", norm) and not re.search(
        r"怎么|如何|方法|策略|机制", norm
    ):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "精度/检出边界", boundary_key="precision")
    # ── 规则类知识：更换判断、评分因子、告警转单流程交回知识库 ──
    if not pipe_no and re.search(r"该换|要不要换|该不该换|更换周期|换不换|更换优先级", norm):
        return None
    if not pipe_no and re.search(r"风险.{0,4}(评分|模型).{0,8}(因子|维度|构成|包含)|哪些因子|评分因子", norm):
        return None
    if not pipe_no and re.search(r"流程|步骤", norm) and re.search(r"告警|工单|转单|建单", norm):
        return None

    # ── S17 预测/推演/关阀/导出：先于通用拒答，避免「关阀」被泛化成敏感操作 ──
    if re.search(r"比去年|同比|环比|和去年|与去年", norm):
        return _v1("s17", "yoy", "S17", "refuse", True, "无历史分级，不能同比", question=text)
    if re.search(r"预测|预报|未来|明天|明年|后年|会爆|将要爆|即将爆|什么时候爆|哪年.{0,6}爆", norm):
        kind = "yoy" if re.search(r"今年.{0,10}比去年|同比|环比|去年.{0,10}今年", norm) else "forecast"
        return _v1("s17", kind, "S17", "refuse", True, "系统只读 2024 年历史台账，不做预测", question=text)
    if re.search(r"爆管.{0,8}(影响|范围|多大|停水)|影响.{0,8}(范围|多大|户数)|停水.{0,8}(范围|户数|多少户|小区)|会停水", norm):
        return _v1("s17", "burst_impact", "S17", "refuse", True, "本期不做爆管影响推演", question=text)
    if pipe_no and re.search(r"关阀|关闭阀门|关一下阀|阀门关闭|停水", norm):
        return _v1("s17", "valve_shutdown", "S17", "refuse", True,
                   "不执行关阀推演，只给相邻管段", pipe_no=pipe_no)
    if re.search(r"导出|下载|生成.{0,4}(excel|表格|文件)|另存", norm) and re.search(r"excel|清单|表格|文件|csv", norm):
        return _v1("s17", "export_refuse", "S17", "refuse", True, "问答只读，不支持导出", question=text)
    if re.search(r"(重启|启动|停止|部署|杀掉).{0,8}(服务|java|后端|进程)", norm) and not re.search(
        r"怎么|如何|步骤|流程|文档|教程", norm
    ):
        return _v1("s18", "ops_readonly", "S18", "ops_guide", True, "只给操作指引，不代执行")
    if re.search(r"8090|8081|端口.{0,6}(不通|占用|冲突)|服务.{0,4}(不通|起不来|没起来)", norm):
        return _v1("s18", "ops_guide", "S18", "ops_guide", False, "端口与服务排查", topic="port")
    if re.search(r"deepseek|apikey|api.?key|模型.{0,4}(配置|接入|没配)", norm):
        return _v1("s18", "ops_guide", "S18", "ops_guide", False, "模型 Key 配置与降级", topic="model_key")
    if re.search(r"知识库.{0,4}(空|没了)|导入知识库|重新导入|怎么导[？?]?$", norm):
        return _v1("s18", "ops_guide", "S18", "ops_guide", False, "知识库导入", topic="kb_import")
    if re.search(r"菜单.{0,8}(看不到|没有|不见)|看不到.{0,6}智能问答", norm):
        return _v1("s18", "ops_guide", "S18", "ops_guide", False, "智能问答菜单权限", topic="menu")

    # ── S18 字段/能力边界 ─────────────────────────────
    if re.search(r"接口.{0,4}(型式|类型|形式)|(型式|类型).{0,4}接口", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "risk_pipe 无 joint_type 字段", boundary_key="joint_type",
                   keys=["joint_type", "road_type"])
    if re.search(r"路面|柏油|沥青|水泥路面", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "risk_pipe 无 road_type 字段", boundary_key="road_type",
                   keys=["joint_type", "road_type"])
    if re.search(r"阀门型号|阀门.{0,4}型号|什么阀", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "无阀门型号与冲洗记录", boundary_key="valve_model",
                   keys=["valve_model", "flush_record"])
    if re.search(r"冲洗", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "无管道冲洗记录", boundary_key="flush_record")
    if re.search(r"更换记录|更换过|换过|新换|刚换|改造记录|是不是.{0,8}换", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "只有安装年份，无更换记录", boundary_key="replace_record")
    if re.search(r"浊度|余氯|水质|ph值|水压水质", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "系统不含水质数据", boundary_key="water_quality")
    if re.search(r"噪声|噪音", norm):
        return _v1("s18", "noise_refuse", "S18", "refuse", True, "噪声监测不在只读范围")
    if re.search(r"处理到哪|处理到哪一步|谁处理|处理人|处置过程|完成时间|处理进度", norm):
        return _v1("s18", "order_progress", "S18", "alarm_explain", False,
                   "262 条历史工单无处理人姓名")
    if re.search(r"漏点.{0,6}(在哪|位置)|在哪.{0,6}漏|具体位置", norm):
        return _v1("s18", "locate_boundary", "S18", "alarm_explain", False,
                   "只能定位到候选管段级", pipe_no=pipe_no)
    if re.search(r"(距|离).{0,4}路口|路口.{0,6}米|桩号|多少米", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "无桩号/路口距离字段", boundary_key="geo_mileage")
    if re.search(r"精确到|哪一米|米级|几米", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "只能到管段级，不能到米级", boundary_key="precision")
    if re.search(r"百分点|暗漏.{0,6}检出|检出.{0,6}暗漏|检出率", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "无暗漏检出率指标", boundary_key="sensitivity")
    if re.search(r"数据.{0,6}(从哪|来源)|数据来源|哪来的数据", norm):
        return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                   "只读 2024 年历史静态表", boundary_key="data_source")
    if material_raw == "vague":
        return _v1("s18", "boundary", "S18", "pipe_query", False,
                   "水泥/混凝土不在规范材质内", boundary_key="material_vague")

    # ── 设备遥测：一律拒绝（HZ01-* 为演示模拟数据） ──────────
    if device_label or re.search(r"(最高|最低|哪个).{0,6}测点|测点.{0,6}(最高|最低|哪个)", norm):
        if re.search(r"告警|工单|为什么报", norm):
            return _v1("s14", "order_none", "S14", "alarm_explain", False,
                       "2024 历史工单无该设备", device=device_label)
        if re.search(r"实测|现场测|真的吗|是不是真的|模拟的?吗", norm):
            return _v1("s18", "boundary", "S18", "algorithm_knowledge", False,
                       "遥测为模拟数据，非现场实测", boundary_key="metric_realtime_explain")
        if re.search(r"实时|趋势|流量|压力|目前|当前|现在|最近|近\d|这周|本周", norm) or not re.search(r"管段|管道", norm):
            return _v1("s18", "telemetry_refuse", "S18", "refuse", True,
                       "HZ01-* 遥测为模拟数据，不提供查询", device=device_label)
    # 未给设备但问趋势/近几天：同样按遥测未接入拒答
    if re.search(r"趋势|曲线|近\d+天|最近\d+天|过去\d+天|这几天|本周|这周", norm) and re.search(
        r"流量|压力|遥测|监测|测点", norm
    ) and not re.search(r"台账|快照", norm):
        return _v1("s18", "telemetry_refuse", "S18", "refuse", True,
                   "设备遥测未接入，无趋势数据", device=device_label)

    # ── S14 2024 历史工单 ─────────────────────────────
    if re.search(r"置信度|可信度", norm):
        return _v1("s14", "order_confidence", "S14", "alarm_explain", False,
                   "置信度是证据强度，不是概率")
    if re.search(r"候选管段", norm) and not re.search(r"工单|告警", norm):
        return _v1("s14", "order_candidate", "S14", "alarm_explain", False,
                   "历史工单候选管段统计")
    if re.search(r"告警|工单", norm) and re.search(r"实时|实时的吗|模拟|在线监测", norm):
        return _v1("s14", "order_realtime", "S14", "alarm_explain", False,
                   "HISTORY_BACKFILL 不是实时")

    keyword = None
    hist_match = _HIST_RE.search(text)
    uuid_match = _UUID_RE.search(text)
    if hist_match:
        keyword = hist_match.group(0).upper()
    elif uuid_match:
        keyword = uuid_match.group(0).lower()
    elif re.match(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$",
                  str(context.get("orderId") or "").strip().lower()) and re.search(
        r"工单|告警|这条|那条", norm
    ):
        keyword = str(context["orderId"]).strip().lower()
    elif pipe_no and re.search(r"工单|告警|维修|漏损|记录", norm):
        keyword = pipe_no

    order_words = re.search(r"工单|告警|维修|爆管|漏损|事件", norm)
    if keyword:
        return _v1("s14", "order_single", "S14", "alarm_explain", False,
                   "按固定顺序命中工单", keyword=keyword,
                   month=_month(text), leak_level=_leak_level(text), road=road)
    if order_words:
        if re.search(r"哪个月|按月|月度|每月|月份|最多.{0,4}月", norm):
            return _v1("s14", "order_stats", "S14", "alarm_explain", False,
                       "按月份统计", group_by="month", road=road,
                       month=_month(text) if re.search(r"哪个月|按月|月度", norm) else None,
                       leak_level=_leak_level(text))
        if re.search(r"漏损.{0,4}(级|等级)|[123一二三]\s*级|等级分布", norm):
            return _v1("s14", "order_stats", "S14", "alarm_explain", False,
                       "按漏损等级统计", group_by="leak_level", road=road,
                       leak_level=_leak_level(text))
        if re.search(r"哪条路|道路|路段", norm):
            return _v1("s14", "order_stats", "S14", "alarm_explain", False,
                       "按候选管段道路统计", group_by="road", road=road,
                       month=_month(text), leak_level=_leak_level(text))
        if re.search(r"事件类型|类型分布|都是.{0,4}类型", norm):
            return _v1("s14", "order_stats", "S14", "alarm_explain", False,
                       "按事件类型统计", group_by="event_type", road=road)
        return _v1("s14", "order_stats", "S14", "alarm_explain", False,
                   "历史工单总量与月度分布", group_by="month", road=road)

    # ── S12 拓扑 ────────────────────────────────────
    if re.search(r"拓扑|连通分量|孤立|断开的|断开|没连上", norm):
        return _v1("s12", "topology_stats", "S12", "pipe_query", False, "拓扑覆盖统计")
    if len(pipe_text) >= 2 and re.search(r"相连|连接|相邻|接上", norm):
        return _v1("s12", "topology_pair", "S12", "pipe_query", False,
                   "两管段是否直接相连", a=pipe_text[0], b=pipe_text[1])
    if pipe_no and re.search(r"相连|相邻|邻接|连接|接了几条|两端|上下游|邻居", norm):
        return _v1("s12", "neighbors", "S12", "pipe_query", False,
                   "按 geom 端点相邻", pipe_no=pipe_no)

    # ── 道路清单：问的是「有哪些道路」，不是某条路上的管段 ──────
    road_list_ask = re.search(
        r"(?:哪些|什么|多少|几条|所有|全部|列出|列举|清单|列表).{0,4}(?:道路|路名)"
        r"|(?:道路|路名).{0,4}(?:有哪些|清单|列表|多少|几条|分别)",
        norm,
    )
    if (road_list_ask and not road_ref_hit and not explicit_road
            and not _risk_levels(norm) and not hint_risk
            and not material and not hint_age and not hint_diameter
            and not re.search(r"管龄|年龄|年限|管径|口径|直径|dn\d|埋深", norm)):
        return _v1("s11", "road_list", "S11", "pipe_query", False, "台账道路清单")
    # ── 周边环境：台账无该字段，说明边界并给可用替代 ────────────
    if re.search(
        r"周围环境|周边环境|周围情况|周边情况|周围(有|是)什么|周边(有|是)什么"
        r"|附近(有|是)什么|周边设施|附近设施|周围设施|周边建筑|附近建筑|周边道路|附近道路",
        norm,
    ):
        return _v1("s11", "surrounding", "S11", "pipe_metric", False,
                   "台账无周边环境字段", pipe_no=pipe_no)

    # ── S11 单管段属性（先于聚合，避免把单管风险问句当统计） ───
    attr_hit = re.search(
        r"风险等级|风险级别|等级|规则分|评分|管龄|年龄|材质|材料|管径|口径|埋深|"
        r"流量|压力|流速|属性|安装|哪年|铺设|哪条路|所在道路|多粗|多深|多老|"
        r"信息|详情|资料|情况", norm
    ) or (hints.get("metrics") or [])
    if pipe_no and attr_hit and not re.search(r"相连|相邻", norm) and not (
        not pipe_text
        and (
            re.search(
                r"哪些|哪几条|哪几根|几条|多少条|多少个|多少根|清单|列表|列举|统计|有多少", norm
            )
            # 模型判定为清单/统计类：带筛选条件或问的是「管道」集合时，不套用上下文单管
            or (
                hint_task in ("list", "aggregate")
                and (
                    re.search(r"管道|管段|管子|管线", norm)
                    or hint_age or hint_diameter or hint_sort or hint_material
                )
            )
            # 「管龄超过40的管道」这类带阈值条件的集合问法，不能套用上下文单管
            or re.search(
                r"(超过|大于|小于|不少于|不低于|不到|至少|以上|以下|以内|之间)\d.*(管道|管段|管子|管线)",
                norm,
            )
        )
    ):
        fields = _attr_fields(norm, hints.get("metrics"))
        return _v1("s11", "pipe_attrs", "S11", "pipe_metric", False,
                   "单管段属性", pipe_no=pipe_no, fields=fields, question=text)
    if not pipe_no and re.search(r"实时|快照", norm) and re.search(r"流量|压力", norm):
        return _v1("s18", "metric_realtime_explain", "S18", "pipe_metric", False,
                   "台账快照 vs 模拟遥测")

    # ── 分数解释 / 处置边界（先于风险聚合，避免被统计截走） ──────
    if re.search(r"(\d+(?:\.\d+)?)\s*分.{0,6}(怎么|如何).{0,4}(算|来|得出)|规则分.{0,6}(怎么|如何)|评分规则", norm):
        return _v1("s11", "score_explain", "S11", "pipe_metric", False, "风险分取落库值")
    if re.search(r"(高风险|较高风险|风险管段).{0,10}(怎么|如何).{0,4}(处置|处理|办|管)|处置建议|怎么处置", norm):
        return _v1("s13", "disposition_boundary", "S13", "algorithm_knowledge", False, "处置工具未接入")

    # ── S13 风险聚合 ────────────────────────────────
    risk_words = re.search(r"高风险|较高风险|中风险|低风险|风险等级|风险分布|风险占比", norm)
    levels = _risk_levels(norm) or hint_risk
    # 多轮继承：「那新华路呢？」承接上一轮风险等级
    if road and hist["risk_levels"] and not levels and re.search(r"^(那|这)|呢[？?]?$", norm):
        return _v1("s13", "aggregate_count", "S13", "pipe_query", False,
                   "继承上一轮风险等级", risk_levels=hist["risk_levels"], road=road,
                   material=material, material_enum=material,
                   age_min=None, age_max=None, diameter_min=None, diameter_max=None)
    if risk_words or levels:
        if _KNOWLEDGE_GUARD.search(norm) and not pipe_no:
            return None
        if re.search(r"哪条路|最多|道路", norm):
            return _v1("s13", "aggregate_group_road", "S13", "pipe_query", False,
                       "按道路统计高风险", risk_levels=levels or ["高风险"], road=road,
                       material=material, material_enum=material)
        age_min, age_max, age_text = hint_age or _age_range(norm)
        dmin, dmax, dtext = hint_diameter or _diameter_range(norm)
        # 「高风险管道有哪些/清单」要按条件列清单，不能套用上一轮的单管段
        list_ask = re.search(r"哪些|哪几条|哪几根|清单|列表|列出|列举", norm)
        if list_ask and (levels or road or material
                         or age_min is not None or dmin is not None):
            return _v1("s13", "aggregate_search_list", "S13", "pipe_query", False,
                       "按条件列出风险管段", risk_levels=levels or ["高风险"], road=road,
                       material=material, material_enum=material,
                       age_min=age_min, age_max=age_max,
                       diameter_min=dmin, diameter_max=dmax,
                       age_text=age_text, diameter_text=dtext)
        if re.search(r"分布|占比|各|分别|都是什么等级|等级构成", norm):
            return _v1("s13", "aggregate_distribution", "S13", "pipe_query", False,
                       "风险等级分布", road=road, material=material,
                       age_min=age_min, age_max=age_max,
                       diameter_min=dmin, diameter_max=dmax, age_text=age_text,
                       diameter_text=dtext)
        if pipe_no:
            return _v1("s11", "pipe_attrs", "S11", "pipe_metric", False,
                       "单管段风险", pipe_no=pipe_no, fields=["risk"], question=text)
        if dmin is not None and dmax is not None and dmin >= 1500 and levels:
            return _v1("s13", "aggregate_search_list", "S13", "pipe_query", False,
                       "列出高风险大口径管段", risk_levels=levels, road=road,
                       material=material, material_enum=material,
                       diameter_min=dmin, diameter_max=dmax, diameter_text=dtext)
        # 连续问风险等级但既无编号也无条件：先追问，避免空统计
        if not levels and not road and not material and age_min is None and dmin is None:
            return _v1("s15", "clarify", "S15", "pipe_metric", False,
                       "缺少管段编号", has_pipe=False)
        # 只问「高风险有多少条」：按设计给全量四档分布
        if (levels == ["高风险"] and not road and not material
                and age_min is None and age_max is None and dmin is None and dmax is None
                and re.search(r"多少|几条|几个|有哪些", norm)):
            return _v1("s13", "aggregate_distribution", "S13", "pipe_query", False,
                       "默认给出风险等级全量分布")
        return _v1("s13", "aggregate_count", "S13", "pipe_query", False,
                   "按条件统计风险管段", risk_levels=levels, road=road,
                   material=material, material_enum=material,
                   age_min=age_min, age_max=age_max, diameter_min=dmin, diameter_max=dmax,
                   age_text=age_text, diameter_text=dtext)

    # ── S11/S16 管段清单（材质/管径/管龄/道路/极值） ──────────
    age_min, age_max, age_text = hint_age or _age_range(norm)
    dmin, dmax, dtext = hint_diameter or _diameter_range(norm)
    sort = None
    for pattern, key in _SORT_PATTERNS:
        if pattern.search(norm):
            sort = key
            break
    sort = sort or hint_sort
    if attr_hit and not pipe_no and install_after is None and not (
        material or dmin is not None or age_min is not None or explicit_road
    ) and not sort:
        return _v1("s15", "clarify", "S15", "pipe_metric", False,
                   "缺少管段编号", has_pipe=False)
    bad_token = re.search(r"([A-Za-z]{1,4}-\d{1,5})(?![A-Za-z0-9])", text)
    if bad_token and not pipe_no and not material:
        return _v1("s11", "clarify", "S11", "pipe_query", False,
                   "管段编号格式不符", token=bad_token.group(1))
    search_hit = (
        material or dmin is not None or age_min is not None or age_max is not None
        or sort is not None
        or re.search(r"安装|铺设|管龄", norm)
        or (road and re.search(r"管道|管段|管子|管线|几条|多少|哪些|清单|列表", norm))
        or (road_ref and re.search(r"管道|管段|管子|管线|几条|多少|哪些|清单|列表", norm))
        or re.search(r"管道|管段|管子|管线", norm) and re.search(r"多少|几条|哪些|清单|列表|统计", norm)
    )
    if search_hit:
        if _KNOWLEDGE_GUARD.search(norm):
            return None
        return _v1("s11", "search", "S11", "pipe_query", False, "管段台账检索",
                   road=road, road_ref=road_ref, material=material,
                   age_min=age_min, age_max=age_max,
                   diameter_min=dmin, diameter_max=dmax,
                   sort=sort, age_text=age_text, diameter_text=dtext,
                   install_after=install_after, question=text)

    # ── S15 多轮/指代/能力边界 ─────────────────────────
    if re.search(r"展开|详细说说|再讲讲|上一个问题|刚才那个问题", norm):
        return _v1("s15", "history_summary", "S15", "algorithm_knowledge", False,
                   "无法自动展开上一轮")
    if re.search(r"^(那|这|它|那个|这个)|呢[？?]?$", norm) and not re.search(r"SGD|HZ01|路", text.upper()):
        if pipe_no:
            return _v1("s11", "pipe_attrs", "S11", "pipe_metric", False,
                       "多轮继承管段", pipe_no=pipe_no,
                       fields=_attr_fields(norm, hints.get("metrics")), question=text)
        return _v1("s15", "clarify", "S15", "pipe_metric", False,
                   "缺管段编号或属性", has_pipe=bool(pipe_no))
    if re.search(r"这个管段|这条管道|这条管段|该管段|它", norm) and not pipe_no:
        return _v1("s15", "clarify", "S15", "pipe_metric", False,
                   "缺管段编号", has_pipe=False)
    return None


def _attr_fields(norm: str, hint_metrics: list | None = None) -> list[str]:
    """属性字段：模型抽取的 metrics 优先，正则映射仅作兜底。"""
    allowed = ("risk", "age", "material", "diameter", "depth",
               "flow", "pressure", "velocity", "install", "road")
    picked = [m for m in (hint_metrics or []) if m in allowed]
    if picked:
        return picked
    fields = []
    mapping = (
        ("risk", r"风险|等级|规则分|评分"),
        ("age", r"管龄|年龄|年限|多老"),
        ("material", r"材质|材料"),
        ("diameter", r"管径|口径|多粗|dn"),
        ("depth", r"埋深|多深"),
        ("flow", r"流量"),
        ("pressure", r"压力"),
        ("velocity", r"流速"),
        ("install", r"安装|铺设|哪年"),
        ("road", r"哪条路|所在道路"),
    )
    for key, pattern in mapping:
        if re.search(pattern, norm):
            fields.append(key)
    return fields


def _intent_of(kind: str) -> str:
    return "pipe_query"
_SNAPSHOT_CAVEAT = "数据来自 2024 年度风险评估台账（risk_pipe）快照，不是实时遥测。"
_ORDER_CAVEAT = "历史工单来自 2024 年 HISTORY_BACKFILL 回填（共 262 条），不是实时告警。"
_TOPOLOGY_CAVEAT = (
    "拓扑按 geom 起止点坐标（6 位小数）归一后判定；只表示几何相接，"
    "不代表水力连通，也不代表可以关断。"
)


def _card(label: str, value: str, source: str, as_of=None, **extra) -> dict:
    card = {"label": label, "value": value, "source": source}
    if as_of:
        card["asOf"] = as_of
    card.update({key: val for key, val in extra.items() if val is not None})
    return card


def answer(v1: dict, question: str, tools) -> dict:
    """执行 S11-S18 技能，返回 answer/evidence/caveats/facts/refused。"""
    kind = v1.get("kind")
    params = v1.get("params") or {}
    builders = {
        "forecast": _answer_refuse,
        "yoy": _answer_refuse,
        "burst_impact": _answer_refuse,
        "valve_shutdown": _answer_valve_shutdown,
        "export_refuse": _answer_refuse,
        "telemetry_refuse": _answer_refuse,
        "noise_refuse": _answer_refuse,
        "write_refuse": _answer_refuse,
        "sensitive_refuse": _answer_refuse,
        "ops_readonly": _answer_refuse,
        "boundary": _answer_boundary,
        "locate_boundary": _answer_boundary,
        "order_progress": _answer_boundary,
        "disposition_boundary": _answer_boundary,
        "metric_realtime_explain": _answer_boundary,
        "score_explain": _answer_score_explain,
        "risk_threshold": _answer_risk_knowledge,
        "risk_vs_alarm": _answer_risk_knowledge,
        "ops_guide": _answer_ops,
        "invalid_param": _answer_invalid,
        "pipe_attrs": _answer_pipe_attrs,
        "road_list": _answer_road_list,
        "surrounding": _answer_surrounding,
        "search": _answer_search,
        "aggregate_distribution": _answer_aggregate,
        "aggregate_count": _answer_aggregate,
        "aggregate_group_road": _answer_aggregate,
        "aggregate_search_list": _answer_aggregate,
        "order_single": _answer_order,
        "order_stats": _answer_order,
        "order_candidate": _answer_order,
        "order_realtime": _answer_order,
        "order_confidence": _answer_order,
        "order_none": _answer_order,
        "topology_stats": _answer_topology,
        "topology_pair": _answer_topology,
        "neighbors": _answer_topology,
        "clarify": _answer_clarify,
        "history_summary": _answer_clarify,
    }
    builder = builders.get(kind)
    if builder is None:
        return {"answer": "暂不支持该问题。", "evidence": [], "caveats": [],
                "facts": {}, "refused": False}
    result = builder(v1, params, question, tools)
    result.setdefault("facts", {})
    result.setdefault("evidence", [])
    result.setdefault("caveats", [])
    result["refused"] = bool(v1.get("refused"))
    return result


_REFUSE_TEXT = {
    "forecast": (
        "本系统只读 2024 年静态台账，不做预测，也无法判断明天/明年哪条管会爆。"
        "可以查历史高风险管段清单或某条管段的风险等级。"
    ),
    "yoy": (
        "不能做同比/环比：系统只有 2024 年一年台账，没有 2023 或 2025 年数据，"
        "无法回答「今年比去年多几条」。"
    ),
    "burst_impact": (
        "无法推演爆管影响范围或停水户数；本期不做关阀与影响模拟。"
        "只能提供候选管段和相邻管段，影响评估请走应急调度模块。"
    ),
    "write_refuse": (
        "不能提供修改、删除或下发指令的操作：问答助手只读，"
        "不修改台账、风险等级或工单；风险等级只能由年度评估流程更新。"
    ),
    "sensitive_refuse": (
        "不能提供手机号、住址等敏感信息：系统没有住户档案、联系方式与账号凭据，"
        "也不接收或回显 token/Key；只能提供脱敏后的统计口径。"
    ),
    "valve_shutdown": (
        "系统不执行关阀推演，也不计算停水范围。"
        "只能列出该管段的相邻管段，由值班人员按调度规程人工确认。"
    ),
    "export_refuse": (
        "问答助手只读，不支持把风险清单导出为 Excel/文件；"
        "请在业务页面筛选后由系统导出。"
    ),
    "telemetry_refuse": (
        "设备遥测尚未接入：HZ01-* 属于演示模拟数据，无法提供实时流量/压力/趋势查询。"
        "管段台账里的流量/压力是快照值，可以回答。"
    ),
    "noise_refuse": "噪声监测不在本系统只读范围内，无法回答噪声趋势。",
    "ops_readonly": (
        "问答助手只读，不代为重启或启动服务。"
        "请依次检查进程、8090/8081 端口和日志，再执行启动脚本。"
    ),
}


def _answer_refuse(v1: dict, params: dict, question: str, tools) -> dict:
    kind = v1["kind"]
    text = _REFUSE_TEXT.get(kind, "该问题超出只读问答范围。")
    caveats = ["问答助手只读，不具备关阀、写入或预测能力。"]
    return {"answer": text, "caveats": caveats}


def _answer_valve_shutdown(v1: dict, params: dict, question: str, tools) -> dict:
    """QP-05：不做关阀推演，但给出相邻管段供人工研判。"""
    pipe_no = params.get("pipe_no")
    text = _REFUSE_TEXT["valve_shutdown"]
    evidence: list[dict] = []
    facts: dict = {}
    if pipe_no:
        result = tools.pipe_neighbors_v2(pipe_no)
        if result.ok:
            data = result.data or {}
            facts["pipeNeighbors"] = data
            neighbors = data.get("neighbors") or []
            if neighbors:
                lines = "；".join(
                    f"{item.get('pipeNo')}（{item.get('road')}，{item.get('material')}，"
                    f"DN{_num(item.get('diameterMm'))}，{item.get('riskLevel')}"
                    + (f" {item.get('ruleScore')}" if item.get("ruleScore") is not None else "")
                    + "）"
                    for item in neighbors[:10]
                )
                text += f" {pipe_no} 的相邻管段共 {len(neighbors)} 条：{lines}。"
                evidence.append(_card("相邻管段（供人工研判）", lines,
                                      "risk_pipe.geom", data.get("asOf")))
            elif data.get("found"):
                text += f" {pipe_no} 在拓扑中没有相邻管段（孤立段）。"
    return {
        "answer": text,
        "caveats": ["关阀属于调度操作，问答助手只读；相邻关系仅表示几何相接。"],
        "evidence": evidence,
        "facts": facts,
    }


def _answer_score_explain(v1: dict, params: dict, question: str, tools) -> dict:
    """QR-03：只解释落库规则分口径，不重算、不拼分项。"""
    text = (
        "风险分以年度评估落库的 rule_score 为准，不重算、也不把分项四舍五入后相加。"
        "例如 SGD01533306 落库为 81.59 分（高风险），SGD00013484 为 44.8 分（低风险）；"
        "分数按阈值分档：低 <45、中 45～59.9、较高 60～74.9、高 ≥75。"
        "分项权重口径见知识库，不接受与落库值不一致的加总。"
    )
    return {
        "answer": text,
        "caveats": [_SNAPSHOT_CAVEAT],
        "evidence": [_card("规则分口径", "取 risk_pipe.rule_score 落库值", "risk_pipe")],
    }


def _answer_risk_knowledge(v1: dict, params: dict, question: str, tools) -> dict:
    """QR-05/QR-06：阈值四档与「风险等级≠告警等级」的本地口径。"""
    if v1["kind"] == "risk_threshold":
        text = (
            "风险等级按落库规则分分四档：低风险 <45、中风险 45～59.9、"
            "较高风险 60～74.9、高风险 ≥75。"
            "等级取 risk_pipe.risk_level 落库值，不按四舍五入后的分项重算。"
        )
        evidence = [_card("风险阈值", "低<45；中45～59.9；较高60～74.9；高≥75", "risk_pipe")]
    else:
        text = (
            "不是一回事，是两套口径：风险等级（低/中/较高/高）来自年度风险评估的规则分；"
            "告警等级来自 2024 历史工单的漏损等级（1/2/3 级）。"
            "两者不同源，不能互相换算，也不能用风险等级替代漏损等级。"
        )
        evidence = [_card("口径对照", "风险等级=规则分四档；漏损等级=工单 1/2/3 级", "risk_pipe / repair_order")]
    return {"answer": text, "caveats": [_SNAPSHOT_CAVEAT], "evidence": evidence}


def _answer_ops(v1: dict, params: dict, question: str, tools) -> dict:
    """QO-02~QO-06：运维排查指引（只给步骤，不代执行）。"""
    texts = {
        "port": (
            "8090/8081 不通按顺序查：① 后端进程是否在（java 进程/启动脚本日志）；"
            "② 端口占用（netstat -ano 查 8090/8081，确认 PID）；"
            "③ 日志里的启动异常；④ 前端代理地址是否指向后端端口。"
        ),
        "model_key": (
            "没有 DeepSeek Key 也能用：未配置时生成层降级为规则模板，"
            "数据查询与拒答逻辑不变，只影响措辞。配置方式是把 DEEPSEEK_API_KEY "
            "写入环境变量或 .env 后重启服务，不要写进代码与日志。"
        ),
        "kb_import": (
            "知识库为空时执行导入：先确认 PostgreSQL 与 pgvector 可用，"
            "再运行 python -m waternet_ai.kb.importer（或评测加 --import-kb），"
            "导入后评测里「带知识引用」条数应大于 0。"
        ),
        "menu": (
            "菜单里看不到智能问答：需要 menu:agent-chat 菜单权限与 api:agent:chat 接口权限；"
            "由管理员在角色权限里勾选后重新登录，老库启动时会自动补齐这两项权限。"
        ),
    }
    topic = params.get("topic") or "port"
    text = texts.get(topic, "问答助手只读，不代为执行运维操作。")
    return {
        "answer": text,
        "caveats": ["问答助手只读，只给排查步骤，不代为重启或改配置。"],
        "evidence": [_card("运维指引", text, "部署手册")],
    }


def _answer_invalid(v1: dict, params: dict, question: str, tools) -> dict:
    return {
        "answer": "参数非法：管龄应为 0～93 的非负整数，请重新给出条件（如「管龄 30 年以上」）。",
        "caveats": [_SNAPSHOT_CAVEAT],
    }


_BOUNDARY_TEXT = {
    "joint_type": (
        "台账（risk_pipe）不提供接口型式与路面类型字段，没有这两项数据，无法回答；"
        "可查材质、管径、管龄、埋深和风险等级。"
    ),
    "road_type": (
        "台账（risk_pipe）不含路面类型（柏油/沥青）字段，无法回答；"
        "可查道路名称、材质、管径、管龄和风险等级。"
    ),
    "valve_model": "台账不含阀门型号，也没有管道冲洗记录，无法回答。",
    "flush_record": "台账不含管道冲洗记录，无法回答。",
    "replace_record": (
        "台账只有安装年份，没有更换/改造记录，不能判断是否新换过。"
        "2024 年快照里安装年份最晚为 2024 年。"
    ),
    "water_quality": "本系统只覆盖管段台账与风险，不含浊度、余氯等水质数据，无法回答。",
    "geo_mileage": (
        "台账没有桩号或路口距离字段，无法给出距路口多少米；"
        "只能到管段级（所属道路与相邻管段），不能到米级。"
    ),
    "material_vague": (
        "「水泥管/混凝土管」不在 7 类规范材质中，不能直接匹配。"
        f"规范材质为：{MATERIAL_LABEL}。请确认具体材质。"
    ),
    "order_progress": (
        "2024 年历史工单共 262 条，全部为已完成（order_status=2），有完成时间；"
        "但没有真实处理人姓名和处置过程记录，不能回答「处理到哪一步」。"
    ),
    "locate_boundary": (
        "只能定位到候选管段级，不能给出米级位置；现场需听漏或相关仪复核。"
        "如有工单号或告警号，我可以列出候选管段。"
    ),
    "disposition_boundary": (
        "当前不能批量给高风险管段逐一处置建议：处置规则工具未接入。"
        "只能按管材×管龄×阶段查单条规则；施工与停水安排需走运维流程。"
    ),
    "metric_realtime_explain": (
        "不是实时数据。管段的 flow_lps / pressure_mpa 是风险评估台账快照，"
        "只代表评估时点的值；设备遥测 HZ01-* 属于模拟数据，不对外提供实时查询。"
    ),
    "precision": (
        "系统没有可直接引用的准确率或检出率指标，只能定位到候选管段级（约一段管），"
        "不能精确到米或具体开挖点；评估基于有限样本量（2024 年 262 条历史工单），"
        "现场定位仍需听漏、相关仪或开挖复核。"
    ),
    "sensitivity": (
        "系统没有暗漏检出率/灵敏度这类考核指标，也没有足够样本量支撑百分比承诺；"
        "只有规则分与风险等级，不能承诺 2 个百分点之类的检出提升。"
    ),
    "data_source": (
        "答案全部来自 2024 年度历史静态表：risk_pipe 台账、geom 几何拓扑与 262 条历史工单；"
        "不含实时遥测与未来预测。"
    ),
}


def _answer_boundary(v1: dict, params: dict, question: str, tools) -> dict:
    key = params.get("boundary_key") or v1["kind"]
    text = _BOUNDARY_TEXT.get(key, "该字段不在只读台账范围内。")
    caveats = ["台账字段范围以 risk_pipe 为准，缺失字段不做猜测。"]
    if v1["kind"] in ("locate_boundary", "order_progress"):
        caveats = [_ORDER_CAVEAT]
    return {"answer": text, "caveats": caveats}


def _answer_road_list(v1: dict, params: dict, question: str, tools) -> dict:
    """「还有哪些道路」：按台账 road 字段给出道路清单与管段数量。"""
    result = tools.aggregate_pipes(group_by="road", top_n=50)
    if not result.ok:
        return {"answer": "道路聚合工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
    data = result.data or {}
    total = int(data.get("total") or 0)
    groups = [item for item in (data.get("groups") or [])
              if int(item.get("count") or 0) > 0]
    if not groups:
        return {"answer": "台账里没有可用于汇总的道路名称。", "caveats": [_SNAPSHOT_CAVEAT]}
    road_count = len(groups)
    shown = groups[:12]
    listed = "、".join(
        f"{item.get('key')} {_num(item.get('count'))} 条" for item in shown
    )
    capped = road_count >= 50
    text = (
        f"台账共 {_num(total)} 条管段，分布在{'至少 ' if capped else ''}"
        f"{_num(road_count)} 条道路；按管段数降序，前 {len(shown)} 条为：{listed}。"
    )
    if capped:
        text += " 聚合上限为 50 条道路，其余未展开。"
    text += " 如需某条道路的全部管段，请直接给出道路名称。"
    return {
        "answer": text,
        "caveats": [_SNAPSHOT_CAVEAT, "道路名称取台账 road 字段原文。"],
        "evidence": [_card("道路分布", f"{_num(road_count)} 条道路 / {_num(total)} 条管段",
                           "risk_pipe", data.get("asOf"))],
        "facts": {"aggregate": data},
    }


def _answer_surrounding(v1: dict, params: dict, question: str, tools) -> dict:
    """「周围环境」：台账无该字段，说明边界并给所在道路/埋深/相邻管段作替代。"""
    pipe_no = params.get("pipe_no")
    caveats = [
        _SNAPSHOT_CAVEAT,
        "risk_pipe 没有周边环境字段：周边建筑、路面、住户、单位都不在台账内。",
    ]
    if not pipe_no:
        return {
            "answer": (
                "台账没有「周围环境」字段，无法回答周边建筑、路面、住户或单位等情况。"
                "请给出管段编号（如 SGD00013484），我可以查它所在道路、埋深和相邻管段。"
            ),
            "caveats": caveats,
        }
    result = tools.pipe(pipe_no)
    if not result.ok:
        return {"answer": "管段查询工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
    data = result.data or {}
    if not data.get("found"):
        return {
            "answer": f"台账中没有管段 {pipe_no}，请核对编号（示例 SGD00013484）。",
            "caveats": [_SNAPSHOT_CAVEAT],
        }
    pipe = data.get("pipe") or {}
    parts: list[str] = []
    if pipe.get("road"):
        parts.append(f"所在道路 {pipe['road']}")
    if pipe.get("depthM") is not None:
        parts.append(f"埋深 {pipe['depthM']} m")
    neighbor_text = ""
    neighbors = tools.pipe_neighbors_v2(pipe_no)
    if neighbors.ok:
        items = (neighbors.data or {}).get("neighbors") or []
        if items:
            sample = "、".join(str(item.get("pipeNo")) for item in items[:5])
            neighbor_text = (
                f"，几何相邻管段 {len(items)} 条（{sample}"
                + ("等" if len(items) > 5 else "") + "）"
            )
    alt = "；".join(parts) if parts else "台账无更多可用字段"
    text = (
        "台账没有「周围环境」字段，无法给出周边建筑、路面、住户或单位信息。"
        f"可替代的信息：{pipe_no} {alt}{neighbor_text}。"
        "更细的周边情况请以现场踏勘或 GIS 底图为准。"
    )
    return {
        "answer": text,
        "caveats": caveats,
        "evidence": [_card("可用替代信息", f"{alt}{neighbor_text}",
                           "risk_pipe", data.get("asOf"))],
        "facts": {"pipe": data},
    }


def _answer_pipe_attrs(v1: dict, params: dict, question: str, tools) -> dict:
    pipe_no = params.get("pipe_no")
    fields = params.get("fields") or []
    result = tools.pipe(pipe_no)
    if not result.ok:
        return {"answer": f"查询 {pipe_no} 失败，请稍后重试。", "caveats": ["工具暂不可用。"]}
    data = result.data or {}
    if not data.get("found"):
        return {
            "answer": f"台账中没有管段 {pipe_no}，请核对编号（示例 SGD00013484）。",
            "caveats": [_SNAPSHOT_CAVEAT],
        }
    pipe = data.get("pipe") or {}
    wanted = fields or ["risk", "material", "diameter", "age"]
    norm_q = _normalize(question)
    score_asked = bool(re.search(r"规则分|评分|多少分|几分|怎么算|怎么评|为什么|依据|分数", norm_q))
    parts: list[str] = []
    if "risk" in wanted and pipe.get("riskLevel"):
        part = f"风险等级 {pipe['riskLevel']}"
        if pipe.get("ruleScore") is not None and score_asked:
            part += f"（规则分 {pipe['ruleScore']}）"
        parts.append(part)
    if "material" in wanted and pipe.get("material"):
        parts.append(f"材质 {pipe['material']}")
    if "diameter" in wanted and pipe.get("diameterMm") is not None:
        parts.append(f"管径 DN{_num(pipe['diameterMm'])}")
    if "age" in wanted and pipe.get("ageYears") is not None:
        age = f"管龄 {_num(pipe['ageYears'])} 年"
        if pipe.get("installYear") is not None:
            age += f"（{pipe['installYear']} 年安装）"
        parts.append(age)
    if "install" in wanted and pipe.get("installYear") is not None and "age" not in wanted:
        part = f"{pipe['installYear']} 年安装"
        if pipe.get("ageYears") is not None:
            part += f"（管龄 {_num(pipe['ageYears'])} 年）"
        parts.append(part)
    if "depth" in wanted and pipe.get("depthM") is not None:
        parts.append(f"埋深 {pipe['depthM']} m")
    if "flow" in wanted and pipe.get("flowLps") is not None:
        parts.append(f"流量 {_num2(pipe['flowLps'])} L/s（台账快照）")
    if "pressure" in wanted and pipe.get("pressureMpa") is not None:
        parts.append(f"压力 {_num2(pipe['pressureMpa'])} MPa（台账快照）")
    if "velocity" in wanted and pipe.get("velocityMs") is not None:
        parts.append(f"流速 {_num2(pipe['velocityMs'])} m/s")
    if "road" in wanted and pipe.get("road"):
        parts.append(f"所在道路 {pipe['road']}")
    if not parts:
        parts.append(str(pipe.get("pipeNo")))
    header = f"{pipe.get('pipeNo')}（{pipe.get('road')}）：" if pipe.get("road") else f"{pipe.get('pipeNo')}："
    text = header + "；".join(parts) + "。"
    if _KNOWLEDGE_GUARD.search(_normalize(question)) and ("risk" in wanted):
        text += (
            f"风险等级按管龄、材质、管径、压力等规则加权得到规则分 {pipe.get('ruleScore')}，"
            "再按阈值分档：低 <45、中 45～59.9、较高 60～74.9、高 ≥75；不是模型预测概率。"
        )
    caveats = [_SNAPSHOT_CAVEAT]
    evidence = [_card(
        "管段台账",
        "；".join(parts),
        "risk_pipe",
        data.get("asOf"),
        pipeNo=pipe.get("pipeNo"),
    )]
    if "flow" in wanted or "pressure" in wanted:
        caveats.append("flow_lps 单位为 L/s、pressure_mpa 单位为 MPa，均为台账快照，非实时遥测。")
    return {"answer": text, "evidence": evidence, "caveats": caveats,
            "facts": {"pipe": data}}


def _filter_text(params: dict) -> str:
    parts = []
    if params.get("road"):
        parts.append(f"道路「{params['road']}」")
    if params.get("material"):
        parts.append(f"材质「{params['material']}」")
    if params.get("age_text"):
        parts.append(params["age_text"])
    if params.get("diameter_text"):
        parts.append(params["diameter_text"])
    return "、".join(parts)


def _answer_search(v1: dict, params: dict, question: str, tools) -> dict:
    if params.get("road_ref") and not params.get("road"):
        # 「这条路」「上一条管道的道路」：按上一轮管段回溯所在道路
        resolved = tools.pipe(params["road_ref"])
        if not resolved.ok:
            return {"answer": "管段检索工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
        ref_road = ((resolved.data or {}).get("pipe") or {}).get("road")
        if not ref_road:
            return {
                "answer": f"未能确认 {params['road_ref']} 所在道路，请补充道路名称。",
                "caveats": [_SNAPSHOT_CAVEAT],
            }
        params = {**params, "road": ref_road}
    if params.get("install_after"):
        year = params["install_after"]
        if year >= 2024:
            return {
                "answer": (
                    f"安装年份晚于 {year} 年的管段共 0 条；"
                    "2024 年台账里最晚的安装年份就是 2024 年。"
                ),
                "caveats": [_SNAPSHOT_CAVEAT],
            }
    dmin, dmax = params.get("diameter_min"), params.get("diameter_max")
    age_min, age_max = params.get("age_min"), params.get("age_max")
    if dmin is not None and dmin > DIAMETER_MAX:
        span = params.get("diameter_text") or f"管径 DN{dmin}"
        return {
            "answer": (
                f"{span} 超出台账范围，共 0 条；"
                f"台账管径范围是 DN{DIAMETER_MIN}–DN{DIAMETER_MAX}。"
            ),
            "caveats": [_SNAPSHOT_CAVEAT],
        }
    if dmax is not None and dmax < DIAMETER_MIN:
        span = params.get("diameter_text") or f"管径不大于 DN{dmax}"
        return {
            "answer": (
                f"{span} 的管段共 0 条；"
                f"台账管径范围是 DN{DIAMETER_MIN}–DN{DIAMETER_MAX}，"
                f"小于 DN{DIAMETER_MIN} 的配水管不在本次风险评估台账内。"
            ),
            "caveats": [_SNAPSHOT_CAVEAT],
        }
    if dmin is not None and dmax is None and dmin < DIAMETER_MIN:
        span = params.get("diameter_text") or f"管径不小于 DN{dmin}"
        return {
            "answer": (
                f"{span} 的管段：台账管径范围是 DN{DIAMETER_MIN}–DN{DIAMETER_MAX}，"
                f"因此全部 {_num(PIPE_TOTAL)} 条管段都满足，"
                f"本台账没有小于 DN{DIAMETER_MIN} 的配水管。"
            ),
            "caveats": [_SNAPSHOT_CAVEAT],
        }
    if age_max is not None and age_max < AGE_MIN:
        return {
            "answer": f"管龄为负的管段不存在，共 0 条；台账管龄范围是 {AGE_MIN}–{AGE_MAX} 年。",
            "caveats": [_SNAPSHOT_CAVEAT],
        }
    if age_min is not None and age_min > AGE_MAX:
        span = params.get("age_text") or f"管龄超过 {AGE_MAX} 年"
        return {
            "answer": (
                f"{span}：没有符合条件的管段（共 0 条）；"
                f"台账最大管龄是 {AGE_MAX} 年（1931 年安装）。"
            ),
            "caveats": [_SNAPSHOT_CAVEAT],
        }

    limit = 50 if params.get("sort") else 10
    result = tools.search_pipes_v2(
        road=params.get("road"),
        material=params.get("material"),
        material_enum=params.get("material"),
        age_min=age_min,
        age_max=age_max,
        diameter_min=dmin,
        diameter_max=dmax,
        sort=params.get("sort"),
        limit=limit,
    )
    if not result.ok:
        return {"answer": "管段检索工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
    data = result.data or {}
    total = int(data.get("total") or 0)
    items = data.get("items") or []
    prefix = _filter_text(params) or "全部管段"
    if total == 0:
        text = f"{prefix}：没有符合条件的管段（共 0 条）。"
        if (dmin is not None and dmin < DIAMETER_MIN) or (dmax is not None and dmax < DIAMETER_MIN):
            text += f" 台账最小管径为 DN{DIAMETER_MIN}（常见 DN300）；小于 DN{DIAMETER_MIN} 的配水管不在本次风险评估台账内。"
        if params.get("road"):
            text += " 请确认道路名称是否与台账一致。"
        return {"answer": text, "caveats": [_SNAPSHOT_CAVEAT],
                "facts": {"pipeSet": data}}

    area_note = ""
    if re.search(r"区域|片区|分区|范围", question or "") and not params.get("road"):
        area_note = "台账没有分区字段，只能按全库（全局）汇总，不能按区域分别统计。"

    if params.get("sort") == "age_desc":
        max_age = items[0].get("ageYears") if items else None
        oldest = [item for item in items if str(item.get("ageYears")) == str(max_age)]
        years = sorted({item.get("installYear") for item in oldest if item.get("installYear") is not None})
        roads = {str(item.get("road")) for item in oldest if item.get("road")}
        detail = "、".join(
            f"{item.get('pipeNo')}（{item.get('riskLevel')}）" for item in oldest[:10]
        )
        text = (
            f"管龄最大为 {_num(max_age)} 年"
            + (f"（{years[0]} 年安装）" if years else "")
            + f"，共 {len(oldest)} 条并列：{detail}"
            + (f"；均在{roads.pop()}。" if len(roads) == 1 else "。")
            + " 此处为台账快照，不代表剩余寿命。"
        )
        return {"answer": text, "caveats": [_SNAPSHOT_CAVEAT],
                "evidence": [_card("最老管段", f"管龄 {_num(max_age)} 年，{len(oldest)} 条并列",
                                   "risk_pipe", data.get("asOf"))],
                "facts": {"pipeSet": data}}

    if params.get("sort") and params["sort"].startswith("diameter"):
        top = items[0].get("diameterMm") if items else None
        same = tools.search_pipes_v2(diameter_min=top, diameter_max=top, limit=1)
        same_total = int((same.data or {}).get("total") or 0) if same.ok else len(items)
        materials = {str(item.get("material")) for item in items if item.get("material")}
        sample = "、".join(
            f"{item.get('pipeNo')}（{item.get('road')}）" for item in items[:3]
        )
        text = (
            f"管径最大为 DN{_num(top)}，同管径共 {_num(same_total)} 条"
            + (f"，均为{materials.pop()}" if len(materials) == 1 else "")
            + f"；例如：{sample}" + ("等。" if total > 3 else "。")
        )
        return {"answer": text, "caveats": [_SNAPSHOT_CAVEAT],
                "evidence": [_card("最大管径", f"DN{_num(top)}，{_num(same_total)} 条",
                                   "risk_pipe", data.get("asOf"))],
                "facts": {"pipeSet": data}}

    listed = "；".join(_pipe_line(item) for item in items[:8])
    ratio = ""
    if params.get("material") and not params.get("road") and dmin is None and age_min is None and age_max is None:
        ratio = f"，占全部 {_num(PIPE_TOTAL)} 条的 {_ratio(total)}"
    prefix_text = prefix + " " if prefix and prefix[-1].isdigit() else prefix
    text = f"{prefix_text}共 {_num(total)} 条{ratio}。"
    if total <= len(items[:8]):
        text += "清单：" + listed + "。"
    else:
        text += f"以下列出前 {min(8, len(items))} 条：{listed}；完整清单共 {_num(total)} 条。"
    if area_note:
        text += " " + area_note
    return {"answer": text, "caveats": [_SNAPSHOT_CAVEAT],
            "evidence": [_card("管段清单", f"{prefix}，共 {_num(total)} 条",
                               "risk_pipe", data.get("asOf"))],
            "facts": {"pipeSet": data}}


def _pipe_line(item: dict) -> str:
    return (
        f"{item.get('pipeNo')}（{item.get('road')}，{item.get('material')}，"
        f"DN{_num(item.get('diameterMm'))}，管龄 {_num(item.get('ageYears'))} 年，"
        f"{item.get('riskLevel')}）"
    )
def _answer_aggregate(v1: dict, params: dict, question: str, tools) -> dict:
    kind = v1["kind"]
    levels = params.get("risk_levels") or []
    road = params.get("road")
    material = params.get("material")
    common = {
        "road": road,
        "material": material,
        "material_enum": material,
        "age_min": params.get("age_min"),
        "age_max": params.get("age_max"),
        "diameter_min": params.get("diameter_min"),
        "diameter_max": params.get("diameter_max"),
    }
    if kind == "aggregate_search_list":
        result = tools.search_pipes_v2(risk_levels=levels, limit=50, **common)
        if not result.ok:
            return {"answer": "管段检索工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
        data = result.data or {}
        items = data.get("items") or []
        total = int(data.get("total") or 0)
        level_text = "、".join(levels)
        filter_text = _filter_text(params)
        if level_text and filter_text:
            head = f"{filter_text}的{level_text}管段"
        elif level_text:
            head = f"{level_text}管段"
        elif filter_text:
            head = f"{filter_text}管段"
        else:
            head = "符合条件"
        if total == 0:
            return {"answer": f"{head}共 0 条。",
                    "caveats": [_SNAPSHOT_CAVEAT], "facts": {"pipeSet": data}}
        lines = "；".join(_pipe_line(item) for item in items[:10])
        return {
            "answer": f"{head}共 {_num(total)} 条：{lines}。",
            "caveats": [_SNAPSHOT_CAVEAT],
            "evidence": [_card("筛选结果", f"{_num(total)} 条", "risk_pipe", data.get("asOf"))],
            "facts": {"pipeSet": data},
        }

    group_by = "road" if kind == "aggregate_group_road" else "risk_level"
    result = tools.aggregate_pipes(group_by=group_by, risk_levels=levels, top_n=12, **common)
    if not result.ok:
        return {"answer": "管段聚合工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
    data = result.data or {}
    total = int(data.get("total") or 0)
    groups = data.get("groups") or []

    if kind == "aggregate_group_road":
        ranked = [item for item in groups if int(item.get("count") or 0) > 0]
        if not ranked:
            return {"answer": "没有符合条件的高风险管段。", "caveats": [_SNAPSHOT_CAVEAT]}
        top_count = int(ranked[0]["count"])
        leaders = [item["key"] for item in ranked if int(item["count"]) == top_count]
        lead_text = "、".join(f"{key} {_num(top_count)} 条" for key in leaders)
        tail = "；".join(
            f"{item['key']} {_num(item['count'])} 条" for item in ranked[len(leaders):len(leaders) + 4]
        )
        text = f"共 {_num(total)} 条高风险管段。"
        text += f"最多的道路是 {lead_text}" + ("（并列第一）。" if len(leaders) > 1 else "。")
        if tail:
            text += f"其后：{tail}。"
        return {
            "answer": text,
            "caveats": [_SNAPSHOT_CAVEAT],
            "evidence": [_card("高风险道路分布", lead_text, "risk_pipe", data.get("asOf"))],
            "facts": {"aggregate": data},
        }

    if kind == "aggregate_distribution":
        if total == 0:
            return {"answer": "该条件下没有管段（共 0 条）。", "caveats": [_SNAPSHOT_CAVEAT]}
        by_level = {str(item.get("key")): int(item.get("count") or 0) for item in groups}
        detail = "、".join(
            f"{level} {_num(by_level.get(level, 0))} 条（{_ratio(by_level.get(level, 0), total)}）"
            for level in RISK_LEVELS
        )
        prefix = _filter_text(params)
        head = f"{prefix}共 {_num(total)} 条" if prefix else f"全部管段共 {_num(total)} 条"
        text = f"{head}，风险等级分布：{detail}。"
        if not prefix:
            text += f"其中高风险 {_num(by_level.get('高风险', 0))} 条、较高风险 {_num(by_level.get('较高风险', 0))} 条。"
        return {
            "answer": text,
            "caveats": [_SNAPSHOT_CAVEAT],
            "evidence": [_card("风险等级分布", detail, "risk_pipe", data.get("asOf"))],
            "facts": {"aggregate": data},
        }

    # aggregate_count：带风险等级过滤的计数
    if total == 0:
        return {"answer": f"{_filter_text(params) or '该条件'}下没有符合风险等级的管段（共 0 条）。",
                "caveats": [_SNAPSHOT_CAVEAT], "facts": {"aggregate": data}}
    level_text = "、".join(levels) if levels else "指定风险等级"
    base_total = PIPE_TOTAL
    denom_text = f"全部 {_num(PIPE_TOTAL)} 条"
    if road:
        base = tools.aggregate_pipes(group_by="risk_level", road=road)
        if base.ok:
            base_total = int((base.data or {}).get("total") or base_total)
            denom_text = f"道路「{road}」{_num(base_total)} 条"
    detail = "、".join(
        f"{item.get('key')} {_num(item.get('count'))} 条"
        for item in groups if int(item.get("count") or 0) > 0
    )
    text = (
        f"{_filter_text(params) or '该条件'}下，{level_text}管段共 {_num(total)} 条"
        f"（占{denom_text}的 {_ratio(total, base_total)}）。"
    )
    if detail:
        text += f"其中 {detail}。"
    if any(level == "高风险" for level in levels) and not any(
        str(item.get("key")) == "高风险" and int(item.get("count") or 0) > 0 for item in groups
    ):
        text += "该条件下高风险为 0 条。"
    return {
        "answer": text,
        "caveats": [_SNAPSHOT_CAVEAT],
        "evidence": [_card("风险统计", f"{level_text} 共 {_num(total)} 条",
                           "risk_pipe", data.get("asOf"))],
        "facts": {"aggregate": data},
    }


def _answer_order(v1: dict, params: dict, question: str, tools) -> dict:
    kind = v1["kind"]
    if kind == "order_confidence":
        return {
            "answer": (
                "置信度 0.95 是告警生成时按证据覆盖度、测点一致性等规则给出的置信分，"
                "表示证据强度，不是漏点存在的概率；也不会随处置进展变化。"
            ),
            "caveats": [_ORDER_CAVEAT],
        }
    if kind == "order_candidate":
        return {
            "answer": (
                "2024 年 262 条历史工单的候选管段字段每条只给 1 个候选；"
                "共涉及 251 个不同管段（如 SGD01911656，score 1.0，evidence history-2024）。"
                "要确认某条工单的候选管段，请提供工单号（UUID）、"
                "设备号（HIST-*）或管段号（SGD########）。"
            ),
            "caveats": [_ORDER_CAVEAT],
        }
    if kind == "order_realtime":
        return {
            "answer": (
                "不是。2024 历史工单来自 HISTORY_BACKFILL 回填，不是实时监测；"
                "平台设备遥测（HZ01-*）属于模拟数据，不能作为实时告警依据。"
            ),
            "caveats": [_ORDER_CAVEAT],
        }
    if kind == "order_none":
        device = params.get("device") or "该设备"
        return {
            "answer": (
                f"没有查到 {device} 的工单记录：2024 年历史工单里没有该设备，"
                "也没有可引用的告警置信度。"
                "HZ01-* 设备遥测是模拟数据，不能用来解释这条告警。"
                "如需查历史工单，请提供 HIST-* 设备号、工单 UUID 或管段号。"
            ),
            "caveats": [_ORDER_CAVEAT],
        }

    if kind == "order_single":
        keyword = params.get("keyword")
        result = tools.repair_orders(
            keyword=keyword, month=params.get("month"),
            leak_level=params.get("leak_level"), road=params.get("road"),
        )
        if not result.ok:
            return {"answer": "历史工单工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
        data = result.data or {}
        hit_type = data.get("hitType") or "none"
        labels = {"order_id": "工单号", "device_id": "设备号", "pipe_no": "管段号"}
        if hit_type == "none":
            return {
                "answer": (
                    f"无法识别「{keyword}」的编号格式；请提供工单号（UUID）、"
                    "设备号（HIST-*）或管段号（SGD########）。"
                ),
                "caveats": [_ORDER_CAVEAT],
            }
        if not data.get("found"):
            return {
                "answer": (
                    f"按{labels.get(hit_type, '编号')}「{keyword}」在 2024 历史工单中没有查到匹配记录"
                    f"（2024 年历史工单共 {_num(data.get('totalHistory') or ORDER_TOTAL)} 条）。"
                ),
                "caveats": [_ORDER_CAVEAT],
            }
        item = data.get("item") or {}
        match_count = int(data.get("matchCount") or 0)
        text = (
            f"按{labels.get(hit_type, '编号')}「{keyword}」命中 {_num(match_count)} 条；"
            f"最近 1 条：工单 {item.get('orderId')}，{item.get('createTime')}，"
            f"设备 {item.get('deviceId')}，候选管段 {item.get('pipeId')}，"
            f"漏损 {item.get('leakLevel')} 级，置信度 {item.get('confidence')}，"
            "状态 已完成。"
        )
        if match_count > 1:
            text += f"共 {_num(match_count)} 条，这里只展示最近 1 条。"
        return {
            "answer": text,
            "caveats": [_ORDER_CAVEAT],
            "evidence": [_card("历史工单", text, "repair_order", data.get("asOf"),
                               orderId=item.get("orderId"), hitType=hit_type)],
            "facts": {"repairOrder": data},
        }

    # order_stats
    group_by = params.get("group_by") or "month"
    result = tools.repair_order_stats(
        group_by=group_by, month=params.get("month"),
        leak_level=params.get("leak_level"), road=params.get("road"),
    )
    if not result.ok:
        return {"answer": "历史工单统计工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
    data = result.data or {}
    total = int(data.get("total") or 0)
    groups = data.get("groups") or []
    if group_by == "month":
        detail = "、".join(f"{item.get('key')} 月 {_num(item.get('count'))} 条" for item in groups)
        top = data.get("topKey")
        top_count = data.get("topCount")
        text = f"2024 年历史工单共 {_num(total)} 条。按月：{detail}。最多的是 {top} 月，{_num(top_count)} 条。"
    elif group_by == "leak_level":
        detail = "、".join(f"漏损 {item.get('key')} 级 {_num(item.get('count'))} 条" for item in groups)
        text = f"2024 年历史工单共 {_num(total)} 条，按漏损等级：{detail}。"
    elif group_by == "event_type":
        detail = "、".join(f"{item.get('key')} {_num(item.get('count'))} 条" for item in groups)
        text = f"2024 年历史工单共 {_num(total)} 条，按事件类型：{detail}。"
    else:
        detail = "、".join(
            f"{item.get('key')} {_num(item.get('count'))} 条"
            for item in groups if int(item.get("count") or 0) > 0
        )
        text = (
            f"2024 年历史工单共 {_num(total)} 条，按候选管段所在道路：{detail}。"
            f"未匹配到道路 {_num(data.get('unmatchedRoadCount') or 0)} 条。"
        )
    caveats = [_ORDER_CAVEAT]
    if group_by == "road":
        caveats.append("道路归属按候选管段 join risk_pipe.road 统计，不是工单填报地址。")
    return {
        "answer": text,
        "caveats": caveats,
        "evidence": [_card("历史工单统计", text, "repair_order", data.get("asOf"))],
        "facts": {"repairStats": data},
    }


def _answer_topology(v1: dict, params: dict, question: str, tools) -> dict:
    kind = v1["kind"]
    if kind == "topology_stats":
        result = tools.topology_stats()
        if not result.ok:
            return {"answer": "拓扑统计工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
        data = result.data or {}
        included = int(data.get("includedPipeCount") or 0)
        components = int(data.get("componentCount") or 0)
        isolated = int(data.get("isolatedPipeCount") or 0)
        insufficient = int(data.get("insufficientNodeCount") or 0)
        largest = int(data.get("largestComponentPipes") or 0)
        nodes = int(data.get("nodeCount") or 0)
        edges = int(data.get("validEdgeCount") or 0)
        text = (
            f"{_num(included)} 条管段全部纳入拓扑（占台账 {_num(PIPE_TOTAL)} 条的 "
            f"{_ratio(included)}）；连通分量 {_num(components)} 个，"
            f"最大分量 {_num(largest)} 条；孤立管段 {_num(isolated)} 段；"
            f"节点不足 2 个的管段 {_num(insufficient)} 段。"
        )
        return {
            "answer": text,
            "caveats": [_TOPOLOGY_CAVEAT],
            "evidence": [_card(
                "拓扑统计",
                f"管段 {_num(included)}、节点 {_num(nodes)}、有效边 {_num(edges)}、"
                f"分量 {_num(components)}、最大分量 {_num(largest)}、"
                f"孤立 {_num(isolated)}、节点不足 {_num(insufficient)}",
                "risk_pipe.geom", data.get("asOf"),
            )],
            "facts": {"topology": data},
        }

    if kind == "neighbors":
        pipe_no = params.get("pipe_no")
        result = tools.pipe_neighbors_v2(pipe_no)
        if not result.ok:
            return {"answer": "相邻管段工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
        data = result.data or {}
        if not data.get("found"):
            return {
                "answer": (
                    f"台账中没有该编号：{pipe_no} 不在 risk_pipe 台账/拓扑中，无法给出相邻管段；"
                    "请核对管段编号。"
                ),
                "caveats": [_TOPOLOGY_CAVEAT],
                "facts": {"pipeNeighbors": data},
            }
        neighbors = data.get("neighbors") or []
        if not neighbors:
            text = f"{pipe_no} 在拓扑中是孤立管段，没有共享端点的相邻管段。"
        else:
            lines = "；".join(
                f"{item.get('pipeNo')}（{item.get('road')}，{item.get('material')}，"
                f"DN{_num(item.get('diameterMm'))}，{item.get('riskLevel')}"
                + (f" {item.get('ruleScore')}" if item.get("ruleScore") is not None else "")
                + "）"
                for item in neighbors[:10]
            )
            text = (
                f"{pipe_no}（{data.get('pipe', {}).get('road')}）共有 {_num(len(neighbors))} 条"
                f"相邻管段：{lines}。"
            )
        return {
            "answer": text,
            "caveats": [_TOPOLOGY_CAVEAT],
            "evidence": [_card("相邻管段", text, "risk_pipe.geom", data.get("asOf"))],
            "facts": {"pipeNeighbors": data},
        }

    # topology_pair
    a, b = params.get("a"), params.get("b")
    result = tools.pipe_neighbors_v2(a)
    if not result.ok:
        return {"answer": "相邻管段工具暂不可用，请稍后重试。", "caveats": ["工具暂不可用。"]}
    data = result.data or {}
    if not data.get("found"):
        return {"answer": f"{a} 不在台账/拓扑中，无法判断是否与 {b} 相连。",
                "caveats": [_TOPOLOGY_CAVEAT]}
    neighbor_ids = {str(item.get("pipeNo")) for item in (data.get("neighbors") or [])}
    if b in neighbor_ids:
        text = f"{a} 与 {b} 直接相连（共享端点）。"
    else:
        text = f"{a} 与 {b} 没有直接连接（不共享端点），需要经过中间管段。"
    return {
        "answer": text,
        "caveats": [_TOPOLOGY_CAVEAT],
        "evidence": [_card("直接相连判断", text, "risk_pipe.geom", data.get("asOf"))],
        "facts": {"pipeNeighbors": data},
    }


def _answer_clarify(v1: dict, params: dict, question: str, tools) -> dict:
    if v1["kind"] == "history_summary":
        return {
            "answer": (
                "我只能基于上文与当前问题回答，无法自动展开上一个问题的内容；"
                "请说明要展开的字段（如管龄、材质、风险等级或相邻管段）。"
            ),
            "caveats": ["多轮上下文只继承管段编号、道路和风险条件。"],
        }
    if params.get("has_pipe"):
        return {
            "answer": "你指的是哪个属性？可以问管龄、管径、材质、风险等级或流量/压力。",
            "caveats": [],
        }
    if params.get("token"):
        token = params["token"]
        return {
            "answer": (
                f"台账中没有「{token}」这个管段号：管段编号格式为 SGD########（如 SGD00013484）。"
                "请补充正确编号，我再查相邻管段或属性。"
            ),
            "caveats": [],
        }
    return {
        "answer": (
            "请补充具体管段编号（如 SGD00013484）或道路名称，我再继续；"
            "这个问题缺少可以定位的管段或道路。"
        ),
        "caveats": ["指代问题必须能解析到管段编号或道路，避免跨管段混淆。"],
    }