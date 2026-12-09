"""演示管网压力/流量基线模型（纯 Python，不做水力计算）。

只回答“演示数据长什么样”：

- **压力/流量基线**：直接读 PostgreSQL 的 `risk_pipe` 实际管段属性（默认取中位数
  p50）。实际数据没有分区归属，默认按**同一个分区**处理；代码仍支持多分区。
  日常只做小幅波动，发生泄漏时按“离漏点越近、压降越大”的简单线性系数下降。
- **流量**：每条管段都有独立的流量计，各自按“分区需水 × 管段份额”出数，
  叠加日内波动与量测噪声；注入泄漏时，漏点所在管段及其上游管段的流量计
  同步增加漏量读数。各表读数互不推导，也不需要产销差闭合。
- 不做 Darcy-Weisbach、Hardy-Cross 等任何水力平差。

使用方：
- `IOT-Simulate/iot_sim_demo.py`：生成遥测数据
- `scripts/ml/export_sensitivity.py`、`benchmark_pressure_localization.py`、
  `compare_pressure_rankers.py`：算演示用灵敏度矩阵

基线优先在启动时从 PostgreSQL 的 `risk_pipe` 现算（见 `load_from_postgres`）；
`pipe_baseline.json` 只是离线/无库时的快照兜底。
"""

from __future__ import annotations

import json
import os
from pathlib import Path

_BASELINE_PATH = Path(__file__).with_name("pipe_baseline.json")

# 无库时的兜底：risk_pipe 实际管段的 p50（压力 MPa、流量 m³/h）
_DEFAULT_BASELINE = {
    "pressure_mpa": {"p25": 0.32, "p50": 0.39, "p75": 0.45},
    "flow_m3h": {"p25": 77.0, "p50": 131.6, "p75": 261.6},
}


def _load_baseline() -> dict:
    try:
        data = json.loads(_BASELINE_PATH.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError):
        return _DEFAULT_BASELINE
    for key in ("pressure_mpa", "flow_m3h"):
        if key not in data:
            return _DEFAULT_BASELINE
    return data


BASELINE = _load_baseline()

# 分区 → 设备前缀（启动时以 PostgreSQL 的 pipe_device 为准覆盖）
ZONE_PREFIX: dict[int, str] = {1: "HZ01"}
# 分区 → 中文名（来自 dma_zone）
ZONE_NAMES: dict[int, str] = {1: "湖州水务DMA"}

# 实际数据同属一个分区，默认所有分区共用同一套实测基线（p50）
ZONE_BASELINE_MPA: dict[int, float] = {1: float(BASELINE["pressure_mpa"]["p50"])}
ZONE_DEMAND_M3H: dict[int, float] = {1: float(BASELINE["flow_m3h"]["p50"])}


def _pg_connect():
    """按 Java 后端同款环境变量连接 PostgreSQL。"""
    import psycopg2

    return psycopg2.connect(
        host=os.getenv("WATERNET_PG_HOST", "127.0.0.1"),
        port=int(os.getenv("WATERNET_PG_PORT", "5432")),
        dbname=os.getenv("WATERNET_PG_DB", "postgres"),
        user=os.getenv("WATERNET_PG_USER", "postgres"),
        password=os.getenv("WATERNET_PG_PASSWORD", "123456"),
        connect_timeout=3,
    )


def load_from_postgres() -> bool:
    """从 PostgreSQL 读取分区、设备前缀以及 risk_pipe 实测基线。

    返回 True 表示已用库里的数据覆盖模块默认值；失败时保留 JSON 兜底。
    """
    global ZONE_PREFIX, ZONE_NAMES, ZONE_BASELINE_MPA, ZONE_DEMAND_M3H

    try:
        with _pg_connect() as conn, conn.cursor() as cur:
            cur.execute("SELECT zone_id, zone_name FROM dma_zone ORDER BY zone_id")
            zones = cur.fetchall()
            cur.execute(
                "SELECT DISTINCT zone_id, split_part(device_id, '-', 1) "
                "FROM pipe_device ORDER BY zone_id"
            )
            prefixes = dict(cur.fetchall())
            # 实际数据没有分区归属：全库管段同属一个分区，统一取 p50
            cur.execute(
                "SELECT percentile_cont(0.5) WITHIN GROUP (ORDER BY pressure_mpa), "
                "       percentile_cont(0.5) WITHIN GROUP (ORDER BY flow_lps * 3.6) "
                "FROM risk_pipe "
                "WHERE pressure_mpa IS NOT NULL AND flow_lps IS NOT NULL"
            )
            pressure_p50, flow_p50 = cur.fetchone()
    except Exception:
        return False

    if not zones or pressure_p50 is None or flow_p50 is None:
        return False

    ZONE_NAMES = {int(zone_id): name for zone_id, name in zones}
    ZONE_PREFIX = {int(zone_id): prefixes[zone_id] for zone_id, _ in zones if zone_id in prefixes}
    ZONE_BASELINE_MPA = {int(zone_id): float(pressure_p50) for zone_id, _ in zones}
    ZONE_DEMAND_M3H = {int(zone_id): float(flow_p50) for zone_id, _ in zones}
    return True


# 每条管段必备一台流量计：管段号 → 设备名后缀，仅用于文档说明与前端标注。
# 实际绑定以数据库中 pipe_device.pipe_no 为准，模拟器不再靠后缀推断管段。
PIPE_FLOW_METER = {
    "P-1": "IN",   # SRC → IN
    "P-2": "TA",   # IN  → TA
    "P-3": "TB",   # IN  → TB
    "P-4": "F4",   # IN  → PA
    "P-5": "F5",   # TA  → PB
    "P-6": "F6",   # TB  → NO
}

# 管段的上游管段（泄漏时漏量也会流经这些管段的流量计）。
PIPE_UPSTREAM_PIPES = {
    "P-1": (),
    "P-2": ("P-1",),
    "P-3": ("P-1",),
    "P-4": ("P-1",),
    "P-5": ("P-2", "P-1"),
    "P-6": ("P-3", "P-1"),
}

# 各管段流量计常态读数占分区需水的比例。P-1 为分区总进水，应等于
# P-2 + P-3 + P-4；P-5、P-6 是 P-2/P-3 下游支路，份额包含在母管之内。
FLOW_BASE_SHARES = {
    "P-1": 1.00,
    "P-2": 0.45,
    "P-3": 0.35,
    "P-4": 0.20,
    "P-5": 0.135,   # 0.45 × 0.30
    "P-6": 0.105,   # 0.35 × 0.30
}

# 管段模板：(相对管号偏移, 上游后缀, 下游后缀, 管长 m, 管径 mm)
# 绝对管号 = 1 + (zone-1)*6 + 偏移，与 DemoTopologyBuilder 的 P-{seq} 一致
# 当前实际数据只有一个分区，zone=1 时即为 P-1 ~ P-6
PIPE_TEMPLATE = (
    (0, "SRC", "IN", 120.0, 300),
    (1, "IN", "TA", 216.3, 200),
    (2, "IN", "TB", 216.3, 200),
    (3, "IN", "PA", 180.0, 150),
    (4, "TA", "PB", 178.9, 100),
    (5, "TB", "NO", 178.9, 100),
)

# 默认泄漏演示落在主管段（IN→TA）
PRIMARY_PIPE_OFFSET = 1

# 压力传感器 → 它测量的管网节点后缀
PRESSURE_SENSOR_NODE = {
    "PA": "PA",
    "PB": "PB",
    "PC": "TA",
    "PD": "TB",
    "PE": "NO",
}

# 流量计 → 它所在管段的取值节点（流量计本身不带压力，仅用于给同点压力兜底）
FLOW_METER_NODE = {
    "IN": "IN",
    "TA": "TA",
    "TB": "TB",
    "F4": "PA",   # P-4  IN→PA
    "F5": "PB",   # P-5  TA→PB
    "F6": "NO",   # P-6  TB→NO
}

# 常态下各节点相对分区基线的固定偏移（MPa），只体现“沿程略降”，不含水力计算
NODE_OFFSET_MPA = {
    "SRC": 0.020,
    "IN": 0.000,
    "TA": -0.008,
    "TB": -0.008,
    "PA": -0.012,
    "PB": -0.018,
    "NO": -0.018,
}

# 泄漏线性压降系数（MPa per m³/h）：漏点下游 > 上游 > 其他支路
DROP_COEFF_DOWNSTREAM = 0.0012
DROP_COEFF_UPSTREAM = 0.0004
DROP_COEFF_OTHER = 0.00015
DROP_COEFF_SOURCE = 0.00008
MIN_PRESSURE_MPA = 0.05


def pipe_no(zone_id: int, offset: int) -> str:
    return f"P-{1 + (zone_id - 1) * 6 + offset}"


def node_id(zone_id: int, suffix: str) -> str:
    return f"{ZONE_PREFIX[zone_id]}-{suffix}"


# ══════════════════════════════════════════════════════════════════
# 管网结构
# ══════════════════════════════════════════════════════════════════
class Network:
    """树状管网。节点 = 设备编号；管段 = 两设备之间的一段管。"""

    def __init__(self) -> None:
        self.segments: list[dict] = []
        self.parent: dict[str, str] = {}
        self.children: dict[str, list[str]] = {}
        self.order: list[str] = []          # 拓扑序（父在子前）
        self.source = ""


def build_network(zone_id: int) -> Network:
    net = Network()
    net.source = node_id(zone_id, "SRC")
    net.parent[net.source] = ""
    net.children[net.source] = []
    net.order.append(net.source)

    for offset, up, down, length, diameter in PIPE_TEMPLATE:
        u = node_id(zone_id, up)
        v = node_id(zone_id, down)
        net.segments.append(
            {
                "pipe_no": pipe_no(zone_id, offset),
                "u": u,
                "v": v,
                "length_m": length,
                "diameter_m": diameter / 1000.0,
            }
        )
        net.parent[v] = u
        net.children.setdefault(u, []).append(v)
        net.children.setdefault(v, [])
        net.order.append(v)
    return net


# ══════════════════════════════════════════════════════════════════
# 压力：基线 + 线性压降
# ══════════════════════════════════════════════════════════════════
def _descendants(net: Network, node: str) -> set[str]:
    out = {node}
    for child in net.children.get(node, []):
        out |= _descendants(net, child)
    return out


def _drop_coefficients(net: Network, leak_pipe: str) -> dict[str, float]:
    coeff = {node: DROP_COEFF_OTHER for node in net.order}
    if not leak_pipe:
        return coeff

    seg = next((item for item in net.segments if item["pipe_no"] == leak_pipe), None)
    if seg is None:
        return coeff

    for node in _descendants(net, seg["v"]):
        coeff[node] = DROP_COEFF_DOWNSTREAM

    node = seg["u"]
    while node and node != net.source:
        coeff[node] = DROP_COEFF_UPSTREAM
        node = net.parent[node]
    coeff[net.source] = DROP_COEFF_SOURCE
    return coeff


def node_pressures_mpa(
    zone_id: int,
    leak_pipe: str = "",
    leak_q_m3h: float = 0.0,
) -> dict[str, float]:
    """该分区各节点压力（MPa）。

    只做“基线 + 沿程固定偏移 − 泄漏线性压降”，不求解水力方程。
    泄漏压降按节点与漏点管段的上下游关系取不同系数，保证不同监测点
    看到的压降有差异，压力候选排序才有可用的输入。
    """
    net = build_network(zone_id)
    baseline = ZONE_BASELINE_MPA[zone_id]
    coeff = _drop_coefficients(net, leak_pipe)

    result: dict[str, float] = {}
    for node in net.order:
        suffix = node.split("-", 1)[1]
        value = (
            baseline
            + NODE_OFFSET_MPA.get(suffix, -0.01)
            - coeff[node] * max(0.0, leak_q_m3h)
        )
        result[node] = max(MIN_PRESSURE_MPA, value)
    return result


def pressure_sensor_node(device_id: str) -> str:
    """把设备号（如 HZ01-PC、HZ01-F4）映射到它所在/测量的管网节点后缀。"""
    suffix = device_id.rsplit("-", 1)[-1].upper()
    return PRESSURE_SENSOR_NODE.get(suffix) or FLOW_METER_NODE.get(suffix, suffix)


# ══════════════════════════════════════════════════════════════════
# 灵敏度矩阵（演示用，供压力候选排序）
# ══════════════════════════════════════════════════════════════════
def sensitivity_matrix(
    zone_id: int,
    monitor_nodes: list[str],
    leak_q_m3h: float = 30.0,
) -> tuple[list[list[float]], list[str]]:
    """S[i][j] = 第 j 条管段漏 leak_q 时，第 i 个监测点的压力降。

    单位 MPa/(m³/h)。模型是线性的，矩阵只反映“节点在漏点上游/下游”，
    用于演示排序，不代表真实水力灵敏度。
    """
    base = node_pressures_mpa(zone_id)
    net = build_network(zone_id)
    pipes = [seg["pipe_no"] for seg in net.segments]

    matrix: list[list[float]] = []
    for monitor in monitor_nodes:
        row: list[float] = []
        for pipe in pipes:
            now = node_pressures_mpa(zone_id, pipe, leak_q_m3h)
            row.append((base[monitor] - now[monitor]) / leak_q_m3h)
        matrix.append(row)
    return matrix, pipes


def monitor_nodes_for_zone(zone_id: int, sensors: list[str] | None = None) -> list[str]:
    """把压力传感器后缀映射成它测量的管网节点。"""
    sensors = sensors or list(PRESSURE_SENSOR_NODE)
    return [node_id(zone_id, PRESSURE_SENSOR_NODE[s]) for s in sensors]


def default_leak_pipe(zone_id: int, configured: str = "") -> str:
    """本分区注入泄漏的管段号；未配置时默认主管段 IN→TA。"""
    return configured or pipe_no(zone_id, PRIMARY_PIPE_OFFSET)


def leak_flow_m3h(injected_rate: float, zone_id: int | None = None) -> float:
    """把“注入泄漏占分区需水的比例”折算成漏量（m³/h）。

    不再按产销差口径反推进水量，直接以分区需水为基数。
    """
    if injected_rate <= 0.0:
        return 0.0
    if zone_id is None:
        demand = sum(ZONE_DEMAND_M3H.values()) / len(ZONE_DEMAND_M3H)
    else:
        demand = ZONE_DEMAND_M3H[zone_id]
    return demand * injected_rate


def describe(zone_id: int) -> str:
    net = build_network(zone_id)
    lines = [
        f"分区 {zone_id} {ZONE_NAMES.get(zone_id, '')} 演示管网（基线 "
        f"{ZONE_BASELINE_MPA[zone_id]:.2f} MPa / "
        f"{ZONE_DEMAND_M3H[zone_id]:.1f} m³/h，不做水力计算）："
    ]
    for seg in net.segments:
        lines.append(
            f"  {seg['pipe_no']:>5}  {seg['u']} → {seg['v']:<8} "
            f"L={seg['length_m']:6.1f} m  DN{int(seg['diameter_m'] * 1000)}"
        )
    return "\n".join(lines)