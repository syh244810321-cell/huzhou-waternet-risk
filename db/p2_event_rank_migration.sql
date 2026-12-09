-- =====================================================================
-- P2-1 事件触发与影响分析 + P2-2 相对排名（rank_delta）
-- 执行方式：psql "postgresql://postgres:123456@127.0.0.1:5432/postgres" -f db/p2_event_rank_migration.sql
-- 本脚本可重复执行（IF NOT EXISTS / ON CONFLICT）
-- =====================================================================
BEGIN;

-- ---------------------------------------------------------------------
-- P2-1 pipe_event：手工标注与规则触发共用一张事件表
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS pipe_event (
  event_id      UUID PRIMARY KEY DEFAULT gen_random_uuid(),
  pipe_no       TEXT NOT NULL,
  event_type    TEXT NOT NULL,                 -- burst/leak/pressure/degradation/manual
  source        TEXT NOT NULL DEFAULT 'manual',-- manual / rule
  severity      SMALLINT NOT NULL DEFAULT 2,   -- 1 提示 2 关注 3 严重
  title         TEXT NOT NULL,
  description   TEXT,
  status        TEXT NOT NULL DEFAULT 'open',  -- open/acknowledged/closed
  trigger_rule  TEXT,                          -- 规则触发时的规则编码
  impact_summary JSONB,                        -- 影响分析结果快照
  occurred_at   TIMESTAMP NOT NULL DEFAULT now(),
  created_by    TEXT,
  created_at    TIMESTAMP NOT NULL DEFAULT now(),
  updated_at    TIMESTAMP NOT NULL DEFAULT now(),
  CONSTRAINT chk_pipe_event_source CHECK (source IN ('manual', 'rule')),
  CONSTRAINT chk_pipe_event_status CHECK (status IN ('open', 'acknowledged', 'closed')),
  CONSTRAINT chk_pipe_event_severity CHECK (severity BETWEEN 1 AND 3)
);

CREATE INDEX IF NOT EXISTS idx_pipe_event_pipe ON pipe_event (pipe_no, occurred_at DESC);
CREATE INDEX IF NOT EXISTS idx_pipe_event_status ON pipe_event (status, occurred_at DESC);
CREATE INDEX IF NOT EXISTS idx_pipe_event_rule ON pipe_event (trigger_rule, pipe_no, created_at DESC);

COMMENT ON TABLE pipe_event IS '管段风险事件：人工标注 + 规则触发 + 影响分析快照';

-- ---------------------------------------------------------------------
-- P2-2 risk_rank_snapshot：按批次留名次历史，供"较上期↑N 位"
-- ---------------------------------------------------------------------
CREATE TABLE IF NOT EXISTS risk_rank_snapshot (
  batch_id    TEXT NOT NULL,
  pipe_no     TEXT NOT NULL,
  year        SMALLINT NOT NULL,
  rank_no     INTEGER NOT NULL,
  score       NUMERIC(6,2) NOT NULL,
  prob        NUMERIC(6,4),
  recorded_at TIMESTAMP NOT NULL DEFAULT now(),
  PRIMARY KEY (batch_id, pipe_no)
);

CREATE INDEX IF NOT EXISTS idx_risk_rank_snapshot_year ON risk_rank_snapshot (year, recorded_at DESC);

ALTER TABLE risk_snapshot ADD COLUMN IF NOT EXISTS prev_rank INTEGER;
ALTER TABLE risk_snapshot ADD COLUMN IF NOT EXISTS rank_delta INTEGER;

COMMENT ON COLUMN risk_snapshot.prev_rank IS '上一批次名次（同目标年）';
COMMENT ON COLUMN risk_snapshot.rank_delta IS '名次变化：prev_rank - rank_no，正数=上升';

-- ---------------------------------------------------------------------
-- 权限：风险事件标注与影响分析
-- ---------------------------------------------------------------------
INSERT INTO sys_permission (permission_code, permission_name, permission_type, parent_id, route_path, api_path, sort_order, is_delete)
VALUES ('api:risk:event', '风险事件标注与影响分析', 3, NULL, NULL, '/api/risk/events/*', 145, false)
ON CONFLICT (permission_code) DO NOTHING;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r
JOIN sys_permission p ON p.permission_code = 'api:risk:event'
WHERE r.role_id IN (0, 1)
ON CONFLICT DO NOTHING;

COMMIT;