"""按 risk_pipe + risk_burst_event 计算各属性对 2024 年爆管风险的贡献。

所有数字都由本脚本直接从数据库计算，不做人工填写或主观判断。
运行后同时产出两份结果：
  1) 终端 Markdown（可粘贴进 docs/风险知识库属性维度与案例清单.md）
  2) vue-frontend/public/data/kb-insight.json（知识中心「属性洞察」页面读取）

用法（在项目根目录）：
    python tools/attribute_risk_mining.py

可选环境变量：PGHOST / PGPORT / PGDATABASE / PGUSER / PGPASSWORD
默认与本机开发库一致：127.0.0.1:5432/postgres（postgres/123456）
"""

from __future__ import annotations

import json
import os
import warnings
from datetime import datetime
from pathlib import Path

import pandas as pd
import psycopg2

warnings.filterwarnings("ignore", message="pandas only supports SQLAlchemy")

ROOT = Path(__file__).resolve().parents[1]
JSON_OUT = ROOT / "vue-frontend" / "public" / "data" / "kb-insight.json"

DB = {
    "host": os.getenv("PGHOST", "127.0.0.1"),
    "port": int(os.getenv("PGPORT", "5432")),
    "dbname": os.getenv("PGDATABASE", "postgres"),
    "user": os.getenv("PGUSER", "postgres"),
    "password": os.getenv("PGPASSWORD", "123456"),
}

# 数值属性分箱：左闭右开，末端用足够大的上界
BINS = {
    "age_years": ([0, 10, 20, 30, 40, 200], ["0-10 年", "11-20 年", "21-30 年", "31-40 年", "41 年以上"]),
    "diameter_mm": ([0, 300, 400, 500, 800, 5000], ["≤300 mm", "301-400 mm", "401-500 mm", "501-800 mm", "800 mm 以上"]),
    "depth_m": ([0, 1.5, 2.0, 2.5, 3.0, 20], ["≤1.5 m", "1.6-2.0 m", "2.1-2.5 m", "2.6-3.0 m", "3.0 m 以上"]),
    "pressure_mpa": ([0, 0.30, 0.40, 0.50, 2], ["≤0.30 MPa", "0.31-0.40 MPa", "0.41-0.50 MPa", "0.50 MPa 以上"]),
    "velocity_ms": ([0, 0.9, 1.1, 1.3, 10], ["≤0.9 m/s", "0.91-1.1 m/s", "1.11-1.3 m/s", "1.3 m/s 以上"]),
}

# 属性展示名（顺序即输出顺序）
SINGLE_DIMS = [
    ("管材", "material"),
    ("管龄", "age_band"),
    ("管径", "dia_band"),
    ("接口型式", "joint_type"),
    ("敷设方式", "install_type"),
    ("埋深", "dep_band"),
    ("运行压力", "pres_band"),
    ("流速", "vel_band"),
    ("地质条件", "geo_condition"),
    ("道路等级", "road_type"),
    ("交通荷载", "traffic"),
    ("建筑密度", "building_density"),
]

# 组合维度：用来找“哪几类特征叠加最危险”
COMBO_DIMS = [
    ("管材 × 管龄", ["material", "age_band"]),
    ("管材 × 接口型式", ["material", "joint_type"]),
    ("接口型式 × 地质条件", ["joint_type", "geo_condition"]),
    ("道路等级 × 地质条件", ["road_type", "geo_condition"]),
    ("管径 × 管龄", ["dia_band", "age_band"]),
]

# 属性白话介绍（科普级，不涉及规范数值，业务可直接改）
ATTRIBUTE_DICT = [
    ("管材", "管子用什么材料做的，不同材料老化快慢和抗压能力差别很大。"),
    ("管龄", "管子已经用了多少年，越老越容易出问题。"),
    ("管径", "管子的粗细，细管更容易堵，粗管更经得起大流量。"),
    ("接口", "两段管子怎么接在一起，接口是漏水的常见部位。"),
    ("埋深", "管子埋在地下多深，埋得浅更容易被路面车辆压坏。"),
    ("敷设方式", "管子是怎么埋下去的，比如直接埋土里、穿管、架空或搭桥。"),
    ("运行压力", "管子里水的压力有多大，压力越高对管壁的负担越大。"),
    ("流量", "单位时间内流过多少水，反映这根管子承担多少供水任务。"),
    ("流速", "水在管子里流得多快，太快会冲刷管壁，太慢容易沉积。"),
    ("地质条件", "管子周围是黏土、砂土、软土还是岩石，土质会影响管子受力。"),
    ("道路等级", "管子上面是主干道、次干道还是小路，车越多荷载越大。"),
    ("建筑密度", "周边楼房密集程度，反映地面使用强度和施工开挖影响。"),
    ("权属单位", "这根管子归谁管理，便于确定责任和联系单位。"),
]

MIN_SAMPLE = 100   # 单组样本少于 100 根管段时不下结论
MIN_HITS = 10      # 单组爆管管段少于 10 根时不下结论
COMBO_MIN_SAMPLE = 100


def load_pipes() -> pd.DataFrame:
    sql = """
        SELECT p.pipe_id, p.pipe_no, p.road, p.material, p.age_years, p.diameter_mm,
               p.depth_m, p.pressure_mpa, p.velocity_ms, p.geo_condition, p.joint_type,
               p.install_type, p.road_type, p.traffic, p.building_density,
               COALESCE(e.cnt, 0) AS burst_cnt
        FROM risk_pipe p
        LEFT JOIN (
            SELECT pipe_id, COUNT(*) AS cnt FROM risk_burst_event WHERE burst_date >= DATE '2024-01-01' AND burst_date < DATE '2025-01-01' GROUP BY pipe_id
        ) e ON e.pipe_id = p.pipe_id
    """
    with psycopg2.connect(**DB) as conn:
        df = pd.read_sql(sql, conn)
    band_map = {
        "age_years": "age_band",
        "diameter_mm": "dia_band",
        "depth_m": "dep_band",
        "pressure_mpa": "pres_band",
        "velocity_ms": "vel_band",
    }
    for col, (edges, labels) in BINS.items():
        df[band_map[col]] = pd.cut(df[col], bins=edges, labels=labels, right=True, include_lowest=True)
    return df


def conclusion(lift: float, n: int, hits: int) -> str:
    if n < MIN_SAMPLE or hits < MIN_HITS:
        return "样本偏少，暂不下结论"
    if lift >= 1.5:
        return f"明显偏高（总体 {lift:.1f} 倍）"
    if lift >= 1.2:
        return f"偏高（总体 {lift:.1f} 倍）"
    if lift <= 0.5:
        return f"明显偏低（总体 {lift:.1f} 倍）"
    if lift <= 0.8:
        return f"偏低（总体 {lift:.1f} 倍）"
    return "接近总体水平"


def group_rows(groups, df: pd.DataFrame, overall_rate: float, total_events: int) -> list[dict]:
    rows = []
    for name, part in df.groupby(groups, observed=True):
        n = int(len(part))
        hits = int((part["burst_cnt"] > 0).sum())
        events = int(part["burst_cnt"].sum())
        raw_rate = hits / n * 100 if n else 0.0
        raw_lift = raw_rate / overall_rate if overall_rate else 0.0
        rows.append({
            "value": str(name),
            "n": n,
            "hits": hits,
            "rate": round(raw_rate, 2),
            "events": events,
            "event_share": round(events / total_events * 100, 1),
            "lift": round(raw_lift, 2),
            "conclusion": conclusion(raw_lift, n, hits),
            "significant": n >= MIN_SAMPLE and hits >= MIN_HITS,
        })
    return rows


def md_table(header: list[str], rows: list[list]) -> str:
    out = ["| " + " | ".join(header) + " |",
           "|" + "|".join(["---"] * len(header)) + "|"]
    for r in rows:
        out.append("| " + " | ".join(str(c) for c in r) + " |")
    return "\n".join(out)


def build_insights(df: pd.DataFrame, single: list[dict]) -> list[str]:
    """把数据里的重叠与集中程度算成几条结论，避免把三个高度重合的因素当独立加成。"""
    ci = df[df["material"] == "铸铁管"]
    socket = df[df["joint_type"] == "承插接口"]
    aged = df[df["age_band"] == "41 年以上"]
    ci_socket = int((ci["joint_type"] == "承插接口").sum())
    socket_ci = int((socket["material"] == "铸铁管").sum())
    aged_ci = int((aged["material"] == "铸铁管").sum())

    def lift_of(attr: str, value: str) -> float:
        return next((r["lift"] for r in single if r["attr"] == attr and r["value"] == value), 0.0)

    def share_of(attr: str, value: str) -> float:
        return next((r["event_share"] for r in single if r["attr"] == attr and r["value"] == value), 0.0)

    tops = [lift_of("管龄", "41 年以上"), lift_of("接口型式", "承插接口"), lift_of("管材", "铸铁管")]
    tops = [t for t in tops if t > 0]
    spread = f"{min(tops):.1f}~{max(tops):.1f}" if tops else "—"

    traffic_mirrors = df.groupby("road_type")["traffic"].nunique().max() == 1

    lines = [
        "真正拉开差距的只有「老铸铁管 + 承插接口」这一组。但它们高度重合："
        f"铸铁管 {len(ci)} 根中 {ci_socket} 根是承插接口，"
        f"承插接口 {len(socket)} 根中 {socket_ci} 根是铸铁管，"
        f"管龄 41 年以上 {len(aged)} 根中 {aged_ci} 根是铸铁管。"
        f"{spread} 倍不能当作三个独立因素叠加。",
        "事件高度集中："
        f"铸铁管占 2024 年事件的 {share_of('管材', '铸铁管')}%，"
        f"承插接口占 {share_of('接口型式', '承插接口')}%，"
        f"41 年以上占 {share_of('管龄', '41 年以上')}%。",
        f"管径只有轻微差异：501-800 mm 为总体 {lift_of('管径', '501-800 mm')} 倍，"
        f"800 mm 以上反而为 {lift_of('管径', '800 mm 以上')} 倍。",
        "压力、流速、埋深、地质、道路等级、建筑密度基本都在总体附近，单看这些属性区分不出高风险管段。"
        + ("交通荷载与道路等级在数据里一一对应，属于重复字段。" if traffic_mirrors else ""),
    ]
    return lines


def load_cases() -> tuple[list[dict], list[dict]]:
    with psycopg2.connect(**DB) as conn:
        cases = pd.read_sql(
            """
            WITH ev AS (
                SELECT e.event_no, e.burst_date, e.burst_time, e.road, e.material,
                       e.diameter_mm, p.pipe_no, p.age_years, p.joint_type, p.geo_condition,
                       ROW_NUMBER() OVER (PARTITION BY e.road ORDER BY e.burst_date, e.event_no) AS rn_road,
                       ROW_NUMBER() OVER (PARTITION BY e.material ORDER BY e.burst_date, e.event_no) AS rn_mat
                FROM risk_burst_event e JOIN risk_pipe p ON p.pipe_id = e.pipe_id
            ), roads AS (
                SELECT road FROM ev GROUP BY road ORDER BY COUNT(*) DESC, road LIMIT 6
            )
            SELECT event_no, burst_date, burst_time, road, material, diameter_mm, pipe_no,
                   age_years, joint_type, geo_condition
            FROM ev
            WHERE (road IN (SELECT road FROM roads) AND rn_road = 1) OR rn_mat = 1
            ORDER BY burst_date, event_no
            """,
            conn,
        )
        road_counts = pd.read_sql(
            "SELECT road, COUNT(*) AS c FROM risk_burst_event GROUP BY road ORDER BY c DESC, road LIMIT 6",
            conn,
        )

    def to_int(v):
        return int(v) if pd.notna(v) else None

    case_rows = [{
        "date": str(r.burst_date),
        "time": str(r.burst_time),
        "pipe_no": r.pipe_no,
        "road": r.road,
        "material": r.material,
        "diameter": to_int(r.diameter_mm),
        "age": to_int(r.age_years),
        "joint": r.joint_type,
        "geo": r.geo_condition,
    } for r in cases.itertuples()]
    roads = [{"road": r.road, "count": int(r.c)} for r in road_counts.itertuples()]
    return case_rows, roads


def main() -> None:
    df = load_pipes()
    n_total = len(df)
    hit_total = int((df["burst_cnt"] > 0).sum())
    event_total = int(df["burst_cnt"].sum())
    overall_rate = hit_total / n_total * 100

    print("# 属性对 2024 年爆管风险的贡献（脚本生成）\n")
    print(f"- 生成时间：{datetime.now():%Y-%m-%d %H:%M}")
    print(f"- 数据表：`risk_pipe`（{n_total} 根管段）+ `risk_burst_event`（{event_total} 条 2024 事件，涉及 {hit_total} 根管段）")
    print(f"- 总体故障率：{overall_rate:.2f}%（每百根管段 {hit_total} 根曾爆管）")
    print("- 指标口径：故障率 = 该组内有爆管记录的管段数 ÷ 该组管段数；事件占比 = 该组事件数 ÷ 全部事件数；相对总体 = 该组故障率 ÷ 总体故障率")
    print(f"- 样本阈值：单组管段数 < {MIN_SAMPLE} 或爆管管段 < {MIN_HITS} 时标注「样本偏少」，不下结论")
    print("- 说明：`historical_accidents`、`rule_score`、`risk_level` 等结果字段未参与分组，避免与 2024 标签构成循环。\n")

    single_all: list[dict] = []
    print("## 一、单属性分组（按属性内故障率降序）\n")
    for label, col in SINGLE_DIMS:
        rows = group_rows(df[col], df, overall_rate, event_total)
        rows.sort(key=lambda r: r["rate"], reverse=True)
        for r in rows:
            r["attr"] = label
        single_all.extend(rows)
        print(f"### {label}\n")
        print(md_table(
            ["取值", "管段数", "爆管管段", "故障率", "事件数", "事件占比", "相对总体", "结论"],
            [[r["value"], r["n"], r["hits"], f"{r['rate']:.2f}%", r["events"],
              f"{r['event_share']:.1f}%", f"{r['lift']:.2f}", r["conclusion"]] for r in rows],
        ))
        print()

    print("## 二、特征组合（管段数 ≥ 100，按故障率降序取前 15）\n")
    combos: list[dict] = []
    for label, cols in COMBO_DIMS:
        combo = df[cols].astype(str).agg(" × ".join, axis=1)
        for r in group_rows(combo, df, overall_rate, event_total):
            if r["n"] >= COMBO_MIN_SAMPLE:
                r["dims"] = label
                combos.append(r)
    combos.sort(key=lambda r: r["rate"], reverse=True)
    print(md_table(
        ["组合维度", "取值", "管段数", "爆管管段", "故障率", "事件数", "相对总体", "结论"],
        [[r["dims"], r["value"], r["n"], r["hits"], f"{r['rate']:.2f}%", r["events"],
          f"{r['lift']:.2f}", r["conclusion"]] for r in combos[:15]],
    ))
    print()

    print("## 三、2024 年爆管案例（数据库构造样例记录）\n")
    print("按「爆管次数最多的道路各取最早一条 + 每种管材各取最早一条」去重后按日期排序。\n")
    cases, roads = load_cases()
    print(md_table(
        ["日期", "时间", "管段编号", "道路", "管材", "管径(mm)", "管龄(年)", "接口型式", "地质"],
        [[c["date"], c["time"], c["pipe_no"], c["road"], c["material"],
          c["diameter"] if c["diameter"] is not None else "", c["age"] if c["age"] is not None else "",
          c["joint"], c["geo"]] for c in cases],
    ))
    print()
    print("道路爆管次数（前 6）：" + "，".join(f"{r['road']} {r['count']} 次" for r in roads))
    print()

    payload = {
        "generated_at": f"{datetime.now():%Y-%m-%d %H:%M}",
        "dataset": {
            "pipes": n_total,
            "events": event_total,
            "event_pipes": hit_total,
            "overall_rate": round(overall_rate, 2),
            "min_sample": MIN_SAMPLE,
            "min_hits": MIN_HITS,
        },
        "single": sorted(single_all, key=lambda r: r["rate"], reverse=True),
        "combos": combos[:10],
        "cases": cases,
        "road_top": roads,
        "insights": build_insights(df, single_all),
        "attributes": [{"name": name, "text": text} for name, text in ATTRIBUTE_DICT],
    }
    JSON_OUT.parent.mkdir(parents=True, exist_ok=True)
    JSON_OUT.write_text(json.dumps(payload, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"已写出前端数据：{JSON_OUT.relative_to(ROOT)}")


if __name__ == "__main__":
    main()