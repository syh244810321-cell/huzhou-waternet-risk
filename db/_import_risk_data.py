"""
将 data/ 下的 xlsx + DemoPipes.geojson 灌入 risk_pipe / risk_burst_event。

执行：python db/_import_risk_data.py
依赖：pip install openpyxl psycopg2-binary
"""
import json
import os
from datetime import datetime

import openpyxl
import psycopg2

# 脚本位于 db/，数据目录在项目根 data/
SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.dirname(SCRIPT_DIR)
DATA_DIR = os.path.join(PROJECT_ROOT, 'data')
# 优先用 data/ 下副本；找不到就回落到 vue-frontend/public/gis/
GEOJSON_CANDIDATES = [
    os.path.join(DATA_DIR, 'DemoPipes.geojson'),
    os.path.join(PROJECT_ROOT, 'vue-frontend', 'public', 'gis', 'DemoPipes.geojson'),
]


def _resolve_geojson():
    for p in GEOJSON_CANDIDATES:
        if os.path.exists(p):
            return p
    raise FileNotFoundError('DemoPipes.geojson 未找到：' + ' / '.join(GEOJSON_CANDIDATES))
def _load_dsn():
    """读取项目根 PostgreSQL.env，允许用 PG* 环境变量覆盖，避免脚本里写死口令。"""
    cfg = dict(host='127.0.0.1', port=5432, dbname='postgres', user='postgres', password='')
    env_path = os.path.join(PROJECT_ROOT, 'PostgreSQL.env')
    key_map = {'usr': 'user', 'pwd': 'password', 'database': 'dbname', 'host': 'host', 'port': 'port'}
    if os.path.exists(env_path):
        with open(env_path, encoding='utf-8') as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith('#') or '=' not in line:
                    continue
                k, v = line.split('=', 1)
                k = k.strip().lower()
                if k in key_map and v.strip():
                    cfg[key_map[k]] = v.strip()
    overrides = {
        'host': 'PGHOST', 'port': 'PGPORT', 'dbname': 'PGDATABASE',
        'user': 'PGUSER', 'password': 'PGPASSWORD',
    }
    for key, env_key in overrides.items():
        if os.environ.get(env_key):
            cfg[key] = os.environ[env_key]
    cfg['port'] = int(cfg['port'])
    return cfg


DSN = _load_dsn()
PIPE_XLSX = os.path.join(DATA_DIR, 'DemoPipes属性数据.xlsx')
SCORE_XLSX = os.path.join(DATA_DIR, '历史爆管记录_2024.xlsx')

COLS = {
    'ID':     '唯一标识\n(ID)',
    'BH':     '管段编号\n(BH)',
    'CZ':     '管材\n(CZ)',
    'BURDEP': '埋深(m)\n(BURDEP)',
    'GJ':     '管径(mm)\n(GJ)',
    'QSDW':   '权属单位\n(QSDW)',
    'SZDL':   '所在道路\n(SZDL)',
    'JSNF':   '建设年份\n(JSNF)',
    'LMX':    '路面类型\n(LMX)',
    'PIPEAGE':'管龄(年)\n(PIPEAGE)',
    'INSTYPE':'敷设类型\n(INSTYPE)',
    'JOINTT': '接口类型\n(JOINTT)',
    'PRESS':  '运行压力(MPa)\n(PRESS)',
    'FLOW':   '管道流量(m³/h)\n(FLOW)',
    'VELOC':  '流速(m/s)\n(VELOC)',
    'OPSST':  '运行状态\n(OPSST)',
    'INSPF':  '巡检频次(次/年)\n(INSPF)',
    'REPCO2': '大修/改造次数\n(REPCO2)',
    'RENYR':  '最近改造年份\n(RENYR)',
    'ACCID':  '历史事故次数\n(ACCID)',
    'RISK':   '综合风险评分\n(RISK)',
    'GEO':    '地质条件\n(GEO)',
    'RDTYPE': '道路类型\n(RDTYPE)',
    'TRAF':   '交通负荷\n(TRAF)',
    'BLDENS': '建筑密度\n(BLDENS)',
    'FAC':    '周边设施\n(FAC)',
    'GWLEV':  '地下水位埋深(m)\n(GWLEV)',
}


def _num(v):
    if v in (None, ''):
        return None
    if isinstance(v, (int, float)):
        return float(v)
    try:
        return float(str(v).strip().replace(',', ''))
    except (ValueError, TypeError):
        return None


def _int(v):
    n = _num(v)
    return int(n) if n is not None else None


def _txt(v):
    if v is None:
        return None
    s = str(v).strip()
    return s or None


def load_pipe_attrs():
    wb = openpyxl.load_workbook(PIPE_XLSX, data_only=True)
    ws = wb['全部属性']
    headers = [c.value for c in ws[1]]
    idx = {h: i for i, h in enumerate(headers)}
    extra_idx = {k: next((i for i,h in enumerate(headers) if str(h).endswith("("+k+")")), None) for k in ("QDMS","ZDMS","ISSUB")}
    if any(v is None for v in extra_idx.values()): raise ValueError("Model B requires QDMS, ZDMS and ISSUB source columns")
    out = {}
    for r in ws.iter_rows(min_row=2, values_only=True):
        if r is None:
            continue
        pid_raw = r[idx[COLS['ID']]]
        if pid_raw is None:
            continue
        try:
            pid = int(float(pid_raw))
        except (TypeError, ValueError):
            continue
        bh = r[idx[COLS['BH']]]
        if not bh:
            continue

        flow_raw = _num(r[idx[COLS['FLOW']]])
        flow_lps = flow_raw / 3.6 if flow_raw is not None else None

        by_raw = r[idx[COLS['JSNF']]]
        by = None
        if isinstance(by_raw, (int, float)):
            by = int(by_raw)
        elif isinstance(by_raw, str) and by_raw.strip():
            head = by_raw.strip().split('/')[0].split('-')[0]
            try:
                by = int(float(head))
            except ValueError:
                by = None

        a = {
            'pipe_id': pid,
            'pipe_no': _txt(bh),
            'road': _txt(r[idx[COLS['SZDL']]]),
            'material': _txt(r[idx[COLS['CZ']]]),
            'diameter_mm': _num(r[idx[COLS['GJ']]]),
            'age_years': _num(r[idx[COLS['PIPEAGE']]]),
            'depth_m': _num(r[idx[COLS['BURDEP']]]),
            'pressure_mpa': _num(r[idx[COLS['PRESS']]]),
            'flow_lps': flow_lps,
            'velocity_ms': _num(r[idx[COLS['VELOC']]]),
            'owner_name': _txt(r[idx[COLS['QSDW']]]),
            'geo_condition': _txt(r[idx[COLS['GEO']]]),
            'road_type': _txt(r[idx[COLS['RDTYPE']]]),
            'traffic': _txt(r[idx[COLS['TRAF']]]),
            'building_density': _txt(r[idx[COLS['BLDENS']]]),
            'facility': _txt(r[idx[COLS['FAC']]]),
            'joint_type': _txt(r[idx[COLS['JOINTT']]]),
            'install_type': _txt(r[idx[COLS['INSTYPE']]]),
            'original_risk': _num(r[idx[COLS['RISK']]]),
            'source_attributes': {
                'ID': pid, 'BH': _txt(bh),
                'CZ': _txt(r[idx[COLS['CZ']]]),
                'BURDEP': _num(r[idx[COLS['BURDEP']]]),
                'GJ': _num(r[idx[COLS['GJ']]]),
                'QSDW': _txt(r[idx[COLS['QSDW']]]),
                'SZDL': _txt(r[idx[COLS['SZDL']]]),
                'JSNF': by,
                'LMX': _txt(r[idx[COLS['LMX']]]),
                'PIPEAGE': _num(r[idx[COLS['PIPEAGE']]]),
                'INSTYPE': _txt(r[idx[COLS['INSTYPE']]]),
                'JOINTT': _txt(r[idx[COLS['JOINTT']]]),
                'PRESS': _num(r[idx[COLS['PRESS']]]),
                'FLOW': flow_lps, 'FLOW_m3h': flow_raw,
                'VELOC': _num(r[idx[COLS['VELOC']]]),
                'OPSST': _txt(r[idx[COLS['OPSST']]]),
                'INSPF': _num(r[idx[COLS['INSPF']]]),
                'REPCO2': _int(r[idx[COLS['REPCO2']]]),
                'RENYR': _int(r[idx[COLS['RENYR']]]),
                'ACCID': _int(r[idx[COLS['ACCID']]]),
                'RISK': _num(r[idx[COLS['RISK']]]),
                'GEO': _txt(r[idx[COLS['GEO']]]),
                'RDTYPE': _txt(r[idx[COLS['RDTYPE']]]),
                'TRAF': _txt(r[idx[COLS['TRAF']]]),
                'BLDENS': _txt(r[idx[COLS['BLDENS']]]),
                'FAC': _txt(r[idx[COLS['FAC']]]),
                'GWLEV': _num(r[idx[COLS['GWLEV']]]),
                'QDMS': _num(r[extra_idx['QDMS']]),
                'ZDMS': _num(r[extra_idx['ZDMS']]),
                'ISSUB': _txt(r[extra_idx['ISSUB']]),
            },
        }
        out[bh] = a
    return out


def load_score():
    wb = openpyxl.load_workbook(SCORE_XLSX, data_only=True)
    ws = wb['管段风险评分']
    headers = [c.value for c in ws[1]]
    idx = {h: i for i, h in enumerate(headers)}
    out = {}
    for r in ws.iter_rows(min_row=2, values_only=True):
        if r is None or r[idx['管段编号']] is None:
            continue
        bh = _txt(r[idx['管段编号']])
        if not bh:
            continue
        out[bh] = {
            'rule_score': _num(r[idx['综合风险评分']]),
            'risk_level': _txt(r[idx['风险等级']]),
            'base_score': _num(r[idx['基础属性分(30)']]),
            'hydraulic_score': _num(r[idx['水力运行分(25)']]),
            'maintenance_score': _num(r[idx['运维管理分(25)']]),
            'environment_score': _num(r[idx['周边环境分(20)']]),
            'historical_accidents': _int(r[idx['历史事故次数(ACCID)']]),
            'burst_2024_count': _int(r[idx['2024年爆管次数']]),
        }
    return out


def load_geom():
    with open(_resolve_geojson(), encoding='utf-8') as f:
        g = json.load(f)
    # 新导出文件带 crs_srid=4490；旧 shp 转换的 GeoJSON 没有该字段（本地投影，SRID=0）
    srid = int(g.get('crs_srid') or 0)
    out = {}
    for feat in g['features']:
        bh = (feat.get('properties') or {}).get('bh')
        if bh is None:
            continue
        out[bh] = feat['geometry']['coordinates']
    return out, srid


def load_bursts():
    wb = openpyxl.load_workbook(SCORE_XLSX, data_only=True)
    ws = wb['2024年爆管记录']
    headers = [c.value for c in ws[1]]
    idx = {h: i for i, h in enumerate(headers)}
    rows = []
    for r in ws.iter_rows(min_row=2, values_only=True):
        if r is None or r[idx['管道ID']] is None:
            continue
        try:
            pid = int(float(r[idx['管道ID']]))
        except (TypeError, ValueError):
            continue
        d = r[idx['爆管日期']]
        if isinstance(d, datetime):
            d_str = d.strftime('%Y-%m-%d')
        else:
            d_str = _txt(d)
        rows.append({
            'pipe_id': pid,
            'burst_date': d_str,
            'burst_time': _txt(r[idx['爆管时间']]),
            'road': _txt(r[idx['所在道路']]),
            'material': _txt(r[idx['管材']]),
            'diameter_mm': _num(r[idx['管径(mm)']]),
            'source_note': _txt(r[idx['数据来源']]),
        })
    return rows


def main():
    print('[1/4] 读取数据源 ...')
    pipe_attrs = load_pipe_attrs()
    score = load_score()
    geom, geom_srid = load_geom()
    bursts = load_bursts()
    print(f'  pipe attrs={len(pipe_attrs)}  scored={len(score)}  geom={len(geom)}  geom_srid={geom_srid}  bursts={len(bursts)}')

    print('[2/4] 合并字段 ...')
    rows = []
    miss_g = miss_s = 0
    for bh, a in pipe_attrs.items():
        sc = score.get(bh) or {}
        coords = geom.get(bh)
        if coords:
            # 两种数据源：新导出已是 EPSG:4490 经纬度；旧 GeoJSON/shp 是本地横轴墨卡托（SRID=0）。
            # 入库时统一落到 EPSG:4490，保证 risk_pipe.geom 与前端烘焙 JSON 同源（P1-10）
            coord_sql = ','.join(f'{x} {y}' for x, y in coords)
            wkt = f'SRID={geom_srid};LINESTRING({coord_sql})'
        else:
            miss_g += 1
            wkt = None
        if not sc:
            miss_s += 1
        rows.append((
            a['pipe_id'], a['pipe_no'], a['road'], a['material'],
            a['diameter_mm'], a['age_years'], a['depth_m'],
            a['pressure_mpa'], a['flow_lps'], a['velocity_ms'],
            a['owner_name'], a['geo_condition'], a['road_type'],
            a['traffic'], a['building_density'], a['facility'],
            a['joint_type'], a['install_type'], a['original_risk'],
            sc.get('rule_score'), sc.get('risk_level'),
            sc.get('base_score'), sc.get('hydraulic_score'),
            sc.get('maintenance_score'), sc.get('environment_score'),
            sc.get('historical_accidents'), sc.get('burst_2024_count'),
            json.dumps(a['source_attributes'], ensure_ascii=False),
            wkt,
        ))
    print(f'  总行={len(rows)}  缺几何={miss_g}  缺评分={miss_s}')

    print('[3/4] 写入 risk_pipe ...')
    conn = psycopg2.connect(**DSN)
    cur = conn.cursor()
    cur.execute('TRUNCATE risk_pipe, risk_burst_event RESTART IDENTITY')
    conn.commit()
    if geom_srid == 4490:
        # 新导出（库 → GeoJSON）本身就是 4490，直接入库
        geom_expr = 'ST_GeomFromEWKT(%s)'
    else:
        # 旧 GeoJSON / shp：本地横轴墨卡托（SRID=0）→ 4490
        geom_expr = (
            "ST_Transform(ST_SetSRID(ST_GeomFromEWKT(%s), 0), "
            "'+proj=tmerc +lat_0=30 +lon_0=106.25 +k=1 +x_0=0 +y_0=0 +ellps=GRS80 +units=m +no_defs', "
            "4490)"
        )
    sql = f"""
        INSERT INTO risk_pipe (
            pipe_id, pipe_no, road, material, diameter_mm, age_years, depth_m,
            pressure_mpa, flow_lps, velocity_ms, owner_name,
            geo_condition, road_type, traffic, building_density, facility,
            joint_type, install_type, original_risk, rule_score, risk_level,
            base_score, hydraulic_score, maintenance_score, environment_score,
            historical_accidents, burst_2024_count, source_attributes, geom
        ) VALUES (
            %s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,%s,
            %s,%s,%s,%s,%s,%s,%s,%s::jsonb,
            {geom_expr}
        )
    """
    BATCH = 500
    for i in range(0, len(rows), BATCH):
        cur.executemany(sql, rows[i:i + BATCH])
        if (i // BATCH) % 4 == 0:
            print(f'  ... {min(i + BATCH, len(rows))}/{len(rows)}')
    conn.commit()

    print('[4/4] 写入 risk_burst_event ...')
    cur.execute("""
        DO $$
        BEGIN
            IF NOT EXISTS (SELECT 1 FROM pg_class WHERE relname='risk_burst_event_seq') THEN
                CREATE SEQUENCE risk_burst_event_seq OWNED BY risk_burst_event.event_no;
            END IF;
        END$$;
    """)
    conn.commit()
    burst_rows = [(b['pipe_id'], b['burst_date'], b['burst_time'],
                   b['road'], b['material'], b['diameter_mm'], b['source_note'])
                  for b in bursts]
    cur.executemany("""
        INSERT INTO risk_burst_event
            (event_no, pipe_id, burst_date, burst_time, road, material, diameter_mm, source_note)
        VALUES (nextval('risk_burst_event_seq'), %s, %s, %s, %s, %s, %s, %s)
    """, burst_rows)
    conn.commit()

    cur.execute('SELECT count(*) FROM risk_pipe')
    print('  risk_pipe 总数 =', cur.fetchone()[0])
    cur.execute('SELECT count(*) FROM risk_burst_event')
    print('  risk_burst_event 总数 =', cur.fetchone()[0])
    cur.execute("SELECT risk_level, count(*) FROM risk_pipe GROUP BY risk_level ORDER BY 2 DESC")
    print('  等级分布:')
    for lv, n in cur.fetchall():
        print(f'    {lv}: {n}')
    conn.close()
    print('DONE')


if __name__ == '__main__':
    main()