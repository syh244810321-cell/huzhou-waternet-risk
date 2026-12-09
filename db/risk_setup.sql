-- =============================================================================
-- Unified risk-module setup: schema + permissions + optional history backfill.
-- =============================================================================
--
-- This file replaces four separate scripts:
--   - risk_schema.sql                  (CREATE TABLE IF NOT EXISTS)
--   - risk_permission_migration.sql    (RBAC menu + API permission)
--   - history_repair_order_migration.sql (history backfill of repair_order)
--   - _import_risk_data.py             (the actual data load - run separately
--                                       via setup_risk.cmd after this script)
--
-- Sections are separated by SELECT 'section-name'; banners so you can run any
-- portion individually if needed (psql \set ON_ERROR_STOP on).
--
-- Encoding: this file is intentionally pure-ASCII so it runs cleanly under
--           Windows PowerShell without GBK decode errors. Chinese strings in
--           leak_location are replaced with ASCII placeholders ('History-Burst:')
--           to keep it that way.
--
-- Run all sections:
--     psql -U postgres -d postgres -f risk_setup.sql
--
-- Run only a specific section (manually copy/paste the matching block).
-- =============================================================================

-- Force UTF-8 client encoding in case the OS codepage is GBK.
-- This must be the first executable statement so psql sends UTF-8 bytes
-- to the server for the rest of the file (including the Chinese
-- permission_name strings below).
SET client_encoding = 'UTF8';

-- =============================================================================
-- SECTION 1: risk_pipe / risk_burst_event / risk_import_audit tables
-- =============================================================================
SELECT '=== section 1: risk_schema ===' AS section;

CREATE EXTENSION IF NOT EXISTS postgis;

-- DemoPipes' .prj assumes a local CRS, so we cannot tag this column as WGS84
-- or overlay it on a real basemap.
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

-- =============================================================================
-- SECTION 2: RBAC menu + API permission for risk module
-- =============================================================================
SELECT '=== section 2: risk_permissions ===' AS section;

BEGIN;

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, route_path, sort_order, is_delete)
VALUES ('menu:risk', '管网风险评估', 1, '/risk/overview', 2, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    route_path = EXCLUDED.route_path,
    sort_order = EXCLUDED.sort_order,
    is_delete = false;

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, api_path, sort_order, is_delete)
VALUES ('api:risk:read', '查看管网风险数据', 3, '/api/risk/*', 140, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    api_path = EXCLUDED.api_path,
    is_delete = false;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r CROSS JOIN sys_permission p
WHERE r.role_id IN (0, 1)
  AND p.permission_code IN ('menu:risk', 'api:risk:read')
ON CONFLICT DO NOTHING;

COMMIT;

-- =============================================================================
-- SECTION 3: history repair-order backfill (reverse from risk_burst_event)
-- =============================================================================
-- This is the same logic as the old history_repair_order_migration.sql,
-- merged here so a single psql -f run bootstraps everything.
--
-- Idempotent: re-running is a no-op. To clear the history rows, run the
-- DELETE statement at the very end of this file manually.
-- =============================================================================
SELECT '=== section 3: history_backfill ===' AS section;

BEGIN;

-- Bypass FK checks for the lifetime of this transaction only;
-- session_replication_role reverts to 'origin' on COMMIT/ROLLBACK.
SET LOCAL session_replication_role = 'replica';

WITH event_with_meta AS (
    SELECT
        e.event_no,
        e.pipe_id,
        e.burst_date,
        e.burst_time,
        e.road,
        rp.pipe_no,
        pt.zone_id,
        COALESCE(
            (SELECT pd.device_id
               FROM pipe_device pd
              WHERE pd.zone_id = pt.zone_id
                AND pd.is_delete = FALSE
              ORDER BY CASE pd.device_type
                            WHEN 1 THEN 0  -- pressure meter first
                            WHEN 4 THEN 1  -- flow meter
                            WHEN 2 THEN 2  -- noise logger
                            ELSE 3 END,
                       pd.install_time DESC NULLS LAST
              LIMIT 1),
            'HIST-' || COALESCE(rp.pipe_no, e.pipe_id::TEXT)
        ) AS device_id,
        CASE
            WHEN rp.rule_score >= 75 THEN 3
            WHEN rp.rule_score >= 60 THEN 2
            WHEN rp.rule_score >= 45 THEN 2
            ELSE 1
        END AS leak_level,
        'History-Burst: ' || COALESCE(e.road, rp.road, 'unknown-road') ||
            COALESCE(' ' || e.burst_time, '') AS leak_location,
        jsonb_build_array(
            jsonb_build_object(
                'pipeId', COALESCE(rp.pipe_no, e.pipe_id::TEXT),
                'fromNode', '',
                'toNode', '',
                'score', 1.0,
                'evidence', 'history-2024'
            )
        ) AS candidate_pipes,
        CASE
            WHEN e.burst_date IS NOT NULL AND e.burst_time IS NOT NULL
                 AND e.burst_time ~ '^[0-9]{1,2}:[0-9]{2}'
                THEN (e.burst_date::TEXT || ' ' || e.burst_time)::TIMESTAMP
            WHEN e.burst_date IS NOT NULL
                THEN e.burst_date::TIMESTAMP + INTERVAL '12 hours'
            ELSE NOW() - INTERVAL '1 year'
        END AS finish_time,
        CASE
            WHEN e.burst_date IS NOT NULL AND e.burst_time IS NOT NULL
                 AND e.burst_time ~ '^[0-9]{1,2}:[0-9]{2}'
                THEN (e.burst_date::TEXT || ' ' || e.burst_time)::TIMESTAMP - INTERVAL '2 hours'
            WHEN e.burst_date IS NOT NULL
                THEN e.burst_date::TIMESTAMP + INTERVAL '10 hours'
            ELSE NOW() - INTERVAL '1 year'
        END AS create_time
    FROM risk_burst_event e
    LEFT JOIN risk_pipe rp ON rp.pipe_id = e.pipe_id
    LEFT JOIN pipe_topology pt ON pt.pipe_no = rp.pipe_no
    WHERE e.event_no IS NOT NULL
),
inserted AS (
    INSERT INTO repair_order (
        device_id, leak_level, leak_location, order_status,
        assign_user_id, create_time, finish_time, zone_id,
        event_type, confidence, evidence_type, model_version,
        candidate_pipes, is_delete
    )
    SELECT
        em.device_id,
        em.leak_level,
        em.leak_location,
        2 AS order_status,
        (SELECT user_id FROM sys_user
          WHERE user_role = 1
            AND is_delete = FALSE
            AND user_status = TRUE
          ORDER BY user_id LIMIT 1) AS assign_user_id,
        em.create_time,
        em.finish_time,
        em.zone_id,
        'BURST' AS event_type,
        0.95 AS confidence,
        'HISTORY_BACKFILL' AS evidence_type,
        'history-backfill-2024' AS model_version,
        jsonb_set(
            em.candidate_pipes,
            '{0,sourceEventNo}',
            to_jsonb(em.event_no),
            true
        ) AS candidate_pipes,
        FALSE
    FROM event_with_meta em
    WHERE NOT EXISTS (
        SELECT 1 FROM repair_order ro
        WHERE ro.candidate_pipes #>> '{0,sourceEventNo}' = em.event_no::TEXT
    )
    RETURNING 1
)
SELECT COUNT(*) AS inserted_rows FROM inserted;

SELECT 'history_backfill_done' AS status,
       (SELECT COUNT(*) FROM repair_order WHERE model_version = 'history-backfill-2024') AS history_orders,
       (SELECT COUNT(*) FROM repair_order) AS total_orders;

COMMIT;

-- =============================================================================
-- Final summary (read-only)
-- =============================================================================
SELECT '=== summary ===' AS section;
SELECT 'risk_pipe rows' AS table_name, COUNT(*) AS row_count FROM risk_pipe
UNION ALL
SELECT 'risk_burst_event rows', COUNT(*) FROM risk_burst_event
UNION ALL
SELECT 'repair_order rows (history backfill)', COUNT(*) FROM repair_order
 WHERE model_version = 'history-backfill-2024'
UNION ALL
SELECT 'repair_order rows (total)', COUNT(*) FROM repair_order;

-- =============================================================================
-- Manual rollback (uncomment to use):
--   DELETE FROM repair_order WHERE model_version = 'history-backfill-2024';
-- =============================================================================