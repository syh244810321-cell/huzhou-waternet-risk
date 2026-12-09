CREATE EXTENSION IF NOT EXISTS postgis;

-- DemoPipes 的 prj 为假定本地坐标，不能标为 WGS84 或叠加湖州底图。
CREATE TABLE IF NOT EXISTS risk_pipe (
    pipe_id BIGINT PRIMARY KEY,
    pipe_no TEXT NOT NULL UNIQUE,
    road TEXT,
    material TEXT,
    diameter_mm NUMERIC,
    age_years NUMERIC,
    depth_m NUMERIC,
    pressure_mpa NUMERIC,
    flow_lps NUMERIC,
    velocity_ms NUMERIC,
    owner_name TEXT,
    geo_condition TEXT,
    road_type TEXT,
    traffic TEXT,
    building_density TEXT,
    facility TEXT,
    joint_type TEXT,
    install_type TEXT,
    original_risk NUMERIC,
    rule_score NUMERIC,
    risk_level TEXT,
    base_score NUMERIC,
    hydraulic_score NUMERIC,
    maintenance_score NUMERIC,
    environment_score NUMERIC,
    historical_accidents INTEGER,
    burst_2024_count INTEGER,
    source_attributes JSONB NOT NULL,
    -- EPSG:4490（CGCS2000 经纬度）：几何单源，前端直接按经纬度渲染（P1-10）
    geom geometry(LineString, 4490) NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_risk_pipe_score ON risk_pipe (rule_score DESC);
CREATE INDEX IF NOT EXISTS idx_risk_pipe_level ON risk_pipe (risk_level);
CREATE INDEX IF NOT EXISTS idx_risk_pipe_geom ON risk_pipe USING GIST (geom);

CREATE TABLE IF NOT EXISTS risk_burst_event (
    event_no INTEGER PRIMARY KEY,
    pipe_id BIGINT NOT NULL REFERENCES risk_pipe(pipe_id),
    burst_date DATE NOT NULL,
    burst_time TEXT,
    road TEXT,
    material TEXT,
    diameter_mm NUMERIC,
    source_note TEXT
);
CREATE INDEX IF NOT EXISTS idx_risk_event_pipe ON risk_burst_event(pipe_id);

CREATE TABLE IF NOT EXISTS risk_import_audit (
    key TEXT PRIMARY KEY,
    value JSONB NOT NULL
);
