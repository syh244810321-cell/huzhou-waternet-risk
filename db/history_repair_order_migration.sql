-- =============================================================================
-- History repair-order backfill: reverse-generate repair_order rows from
-- risk_burst_event (the 2024 burst event table).
-- =============================================================================
--
-- Context:
--   - The 7288 pipe attributes + 2024 burst history have already been imported
--     into risk_pipe / risk_burst_event via _import_risk_data.py.
--   - repair_order normally only gets rows from the Python AI_ALARM ZeroMQ
--     pipeline (real-time). This script backfills one completed "history"
--     order per burst event so the front-end kanban has data to display.
--
-- Rules:
--   1. Idempotent: sourceEventNo embedded in candidate_pipes[0].sourceEventNo
--      acts as the dedup key. Re-running is a no-op.
--   2. Status: 2 = completed, finish_time derived from burst_date + burst_time.
--   3. device_id: pick the most recently installed pipe_device in the same
--      zone (pressure meter first, then flow meter, then noise logger). If
--      none exists, fall back to 'HIST-' || pipe_no as a synthetic ID.
--   4. zone_id: taken from pipe_topology.zone_id via pipe_no.
--   5. AI evidence: candidate_pipes = [{pipeId, score: 1.0, evidence, sourceEventNo}]
--      model_version = 'history-backfill-2024'.
--   6. Real-time business untouched: this script ONLY inserts history rows.
--
-- Encoding: the file is intentionally pure-ASCII to avoid GBK decode errors
--           when psql reads it under Windows PowerShell (default codepage 936).
--
-- FK: repair_order.device_id has fk_repair_order_device -> pipe_device.
--     The HIST- fallback is not in pipe_device, so we bypass FK enforcement
--     for this transaction only via SET LOCAL session_replication_role='replica'.
--     PG reverts to 'origin' on COMMIT/ROLLBACK (no side-effect on other
--     sessions).
--
-- Run:
--     psql -U postgres -d postgres -f history_repair_order_migration.sql
-- =============================================================================

-- Force UTF-8 client encoding in case the OS codepage is GBK.
SET client_encoding = 'UTF8';

BEGIN;

-- Bypass FK checks for the lifetime of this transaction only;
-- session_replication_role reverts to 'origin' on COMMIT/ROLLBACK.
SET LOCAL session_replication_role = 'replica';

-- CTE: stage the burst events with derived columns.
WITH event_with_meta AS (
    SELECT
        e.event_no,
        e.pipe_id,
        e.burst_date,
        e.burst_time,
        e.road,
        pt.zone_id,
        COALESCE(rp.pipe_no, e.pipe_id::TEXT) AS pipe_no,
        -- device_id: prefer a real pipe_device in the same zone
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
        -- leak_level derived from risk_pipe.rule_score
        CASE
            WHEN rp.rule_score >= 75 THEN 3
            WHEN rp.rule_score >= 60 THEN 2
            WHEN rp.rule_score >= 45 THEN 2
            ELSE 1
        END AS leak_level,
        -- leak_location: road + burst_time
        'History-Burst: ' || COALESCE(e.road, rp.road, 'unknown-road') ||
            COALESCE(' ' || e.burst_time, '') AS leak_location,
        -- candidate_pipes JSON skeleton
        jsonb_build_array(
            jsonb_build_object(
                'pipeId', COALESCE(rp.pipe_no, e.pipe_id::TEXT),
                'fromNode', '',
                'toNode', '',
                'score', 1.0,
                'evidence', 'history-2024'
            )
        ) AS candidate_pipes,
        -- finish_time
        CASE
            WHEN e.burst_date IS NOT NULL AND e.burst_time IS NOT NULL
                 AND e.burst_time ~ '^[0-9]{1,2}:[0-9]{2}'
                THEN (e.burst_date::TEXT || ' ' || e.burst_time)::TIMESTAMP
            WHEN e.burst_date IS NOT NULL
                THEN e.burst_date::TIMESTAMP + INTERVAL '12 hours'
            ELSE NOW() - INTERVAL '1 year'
        END AS finish_time,
        -- create_time: 2 hours before finish_time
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
        candidate_pipes, pipe_no, pipe_no_source, is_delete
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
        em.pipe_no,
        'history_event' AS pipe_no_source,
        FALSE
    FROM event_with_meta em
    WHERE NOT EXISTS (
        SELECT 1 FROM repair_order ro
        WHERE ro.candidate_pipes #>> '{0,sourceEventNo}' = em.event_no::TEXT
    )
    RETURNING 1
)
SELECT COUNT(*) AS inserted_rows FROM inserted;

-- Summary
SELECT 'history_backfill_done' AS status,
       (SELECT COUNT(*) FROM repair_order WHERE model_version = 'history-backfill-2024') AS history_orders,
       (SELECT COUNT(*) FROM repair_order) AS total_orders;

COMMIT;