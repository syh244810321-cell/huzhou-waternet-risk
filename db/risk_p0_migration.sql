-- P0 迁移脚本（改进设计 D2 / D3 / P0-2 / P0-3 / P0-8）
-- 执行方式：psql -U postgres -d postgres -f db/risk_p0_migration.sql
-- 幂等：可重复执行。

BEGIN;

-- ── P0-3 动态年份：install_year ──────────────────────────────
ALTER TABLE risk_pipe ADD COLUMN IF NOT EXISTS install_year INTEGER;

-- 优先取源属性里的建设年份 JSNF
UPDATE risk_pipe
SET install_year = NULLIF(regexp_replace(source_attributes->>'JSNF', '[^0-9]', '', 'g'), '')::int
WHERE install_year IS NULL
  AND source_attributes->>'JSNF' ~ '^(19|20)[0-9]{2}$';

-- 缺失时用 2024 - age_years 反推（按导入快照口径）
UPDATE risk_pipe
SET install_year = 2024 - age_years
WHERE install_year IS NULL AND age_years IS NOT NULL;

-- ── P0-2 排序口径：年度爆管概率 ─────────────────────────────
CREATE TABLE IF NOT EXISTS risk_prediction (
  batch_id      TEXT        NOT NULL,
  pipe_no       TEXT        NOT NULL,
  year          SMALLINT    NOT NULL,
  prob          NUMERIC(6,4) NOT NULL,
  rank_in_all   INTEGER,
  model_version TEXT        NOT NULL,
  scored_at     TIMESTAMP   NOT NULL DEFAULT now(),
  PRIMARY KEY (batch_id, pipe_no)
);
CREATE INDEX IF NOT EXISTS idx_risk_prediction_year ON risk_prediction (year, scored_at DESC);

-- ── P0-8 总览单一口径：快照 ─────────────────────────────────
CREATE TABLE IF NOT EXISTS risk_snapshot (
  batch_id    TEXT        NOT NULL,
  pipe_no     TEXT        NOT NULL,
  pipe_id     BIGINT,
  road        TEXT,
  year        SMALLINT    NOT NULL,
  score       NUMERIC(6,2) NOT NULL,
  level       TEXT        NOT NULL,
  prob        NUMERIC(6,4),
  sort_source TEXT        NOT NULL,
  rank_no     INTEGER     NOT NULL,
  scored_at   TIMESTAMP   NOT NULL DEFAULT now(),
  PRIMARY KEY (batch_id, pipe_no)
);
CREATE INDEX IF NOT EXISTS idx_risk_snapshot_year ON risk_snapshot (year, scored_at DESC);
CREATE INDEX IF NOT EXISTS idx_risk_snapshot_batch_rank ON risk_snapshot (batch_id, rank_no);

COMMIT;