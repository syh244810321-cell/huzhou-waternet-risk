"""
P1-10 几何单源：从 risk_pipe 导出前端使用的 DemoPipes.geojson。

与旧版的区别：
  1. 几何直接取库内 EPSG:4490（CGCS2000 经纬度），文件头写 `crs_srid: 4490`，
     前端不再做 proj4 反算；
  2. 文件头写 `geom_version`（几何指纹），页面展示后可与库核对是否同源；
  3. 属性按旧 GeoJSON 的小写键名导出，前端 api/gis.ts 的 mapProps 无需改动；
  4. 埋深改用台账 BURDEP（depth_m），不再误用 GWLEV（地下水位）。

执行：python db/export_pipe_geojson.py
依赖：pip install psycopg2-binary
输出：vue-frontend/public/gis/DemoPipes.geojson（UTF-8）
"""
import json
import os
from datetime import datetime

import psycopg2

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))
PROJECT_ROOT = os.path.dirname(SCRIPT_DIR)
OUTPUT = os.path.join(PROJECT_ROOT, 'vue-frontend', 'public', 'gis', 'DemoPipes.geojson')

# 库内管材为中文，前端图例/配色使用英文规范名
MATERIAL_EN = {
    '球墨铸铁': 'Ductile Iron',
    '钢管': 'Steel',
    'PE管': 'PE',
    'UPVC管': 'UPVC',
    '铸铁管': 'Cast Iron',
    '自应力管': 'Self-stressing',
    '金属管': 'Metal',
}


def _load_dsn():
    """读取项目根 PostgreSQL.env，允许用 PG* 环境变量覆盖。"""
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


def _f(v):
    return float(v) if v is not None else None


def _i(v):
    return int(v) if v is not None else None


def _s(v):
    if v is None:
        return None
    s = str(v).strip()
    return s or None


def build_properties(row):
    src = row['source_attributes'] or {}
    material_cn = _s(row['material'])
    depth = _f(row['depth_m'])
    depth_estimated = depth is None or depth <= 0
    flow_lps = _f(row['flow_lps'])
    return {
        'id': row['pipe_id'],
        'bh': row['pipe_no'],
        'diameter': _f(row['diameter_mm']),
        'pipeAge': _f(row['age_years']),
        'installYear': str(row['install_year']) if row['install_year'] is not None else '',
        # 与旧文件一致：flow 为 m³/h
        'flow': round(flow_lps * 3.6, 2) if flow_lps is not None else None,
        'pressure': _f(row['pressure_mpa']),
        'velocity': _f(row['velocity_ms']),
        'opsStatus': _s(src.get('OPSST')),
        'inspectFreq': _f(src.get('INSPF')),
        'lastInspect': _s(src.get('LSTINSP')) or '',
        'roadName': _s(row['road']),
        'surfaceType': _s(src.get('LMX')),
        'roadType': _s(row['road_type']),
        'material': MATERIAL_EN.get(material_cn, material_cn),
        'materialCN': material_cn,
        'jointType': _s(row['joint_type']),
        'buryDepth': depth if not depth_estimated else None,
        'depthEstimated': depth_estimated,
        'geo': _s(row['geo_condition']),
        'traffic': _s(row['traffic']),
        'bldDensity': _s(row['building_density']),
        'accidentCount': _i(row['historical_accidents']),
        'repairCount': _i(src.get('REPCO2')),
        'renYear': _i(src.get('RENYR')),
        'risk': _f(row['rule_score']),
        'riskLevel': _s(row['risk_level']),
        'originalRisk': _f(row['original_risk']),
        'installType': _s(row['install_type']),
        'surrounding': _s(row['facility']),
        'owner': _s(row['owner_name']),
    }


def main():
    dsn = _load_dsn()
    with psycopg2.connect(**dsn) as conn:
        with conn.cursor() as cur:
            cur.execute("""
                SELECT pipe_id, pipe_no, road, material, diameter_mm, age_years,
                       install_year, depth_m, pressure_mpa, flow_lps, velocity_ms,
                       owner_name, geo_condition, road_type, traffic, building_density,
                       facility, joint_type, install_type, original_risk, rule_score,
                       risk_level, historical_accidents, source_attributes,
                       ST_AsGeoJSON(geom, 6) AS geojson
                FROM risk_pipe
                WHERE geom IS NOT NULL
                ORDER BY pipe_no
            """)
            cols = [d[0] for d in cur.description]
            rows = [dict(zip(cols, r)) for r in cur.fetchall()]

            cur.execute("""
                SELECT '4490-' || substr(
                         md5(string_agg(pipe_no || ':' || ST_AsText(geom), '|' ORDER BY pipe_no)),
                         1, 10)
                FROM risk_pipe
                WHERE geom IS NOT NULL
            """)
            geom_version = cur.fetchone()[0]

            cur.execute("SELECT DISTINCT ST_SRID(geom) FROM risk_pipe WHERE geom IS NOT NULL")
            srids = [r[0] for r in cur.fetchall()]

    if srids != [4490]:
        raise SystemExit(f'risk_pipe.geom 的 SRID 不是唯一 4490（实际 {srids}），请先执行 p1_gis_geom_4490_migration.sql')

    features = []
    for row in rows:
        features.append({
            'type': 'Feature',
            'properties': build_properties(row),
            'geometry': json.loads(row['geojson']),
        })

    fc = {
        'type': 'FeatureCollection',
        'crs_srid': 4490,
        'geom_version': geom_version,
        'generated_at': datetime.now().strftime('%Y-%m-%d %H:%M:%S'),
        'features': features,
    }

    os.makedirs(os.path.dirname(OUTPUT), exist_ok=True)
    with open(OUTPUT, 'w', encoding='utf-8') as f:
        json.dump(fc, f, ensure_ascii=False, separators=(',', ':'))

    print(f'已导出 {len(features)} 段 → {OUTPUT}')
    print(f'geom_version = {geom_version}')
    print(f'crs_srid = 4490')


if __name__ == '__main__':
    main()