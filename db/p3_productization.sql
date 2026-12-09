-- Product assessment provenance. Apply after risk_p0 and p1/p2 migrations.
BEGIN;
ALTER TABLE risk_prediction ALTER COLUMN prob TYPE DOUBLE PRECISION USING prob::double precision;
ALTER TABLE risk_snapshot ALTER COLUMN prob TYPE DOUBLE PRECISION USING prob::double precision;
ALTER TABLE risk_prediction ADD COLUMN IF NOT EXISTS calibrated_probability DOUBLE PRECISION;
CREATE TABLE IF NOT EXISTS risk_product_batch (
 batch_id TEXT PRIMARY KEY, prediction_batch TEXT, year INTEGER NOT NULL,
 source_revision TEXT NOT NULL, rule_version INTEGER NOT NULL,
 model_metadata JSONB NOT NULL, created_at TIMESTAMP NOT NULL DEFAULT now()
);
ALTER TABLE risk_product_batch ADD COLUMN IF NOT EXISTS input_snapshot TEXT;
CREATE INDEX IF NOT EXISTS idx_product_batch_year ON risk_product_batch(year,created_at DESC);
-- Import normalizes source FLOW (m3/h) to L/s; FLOW_m3h preserves original units.
COMMENT ON COLUMN risk_pipe.flow_lps IS 'Normalized L/s = original workbook FLOW_m3h / 3.6; static snapshot, not telemetry';
ALTER TABLE sys_user DROP CONSTRAINT IF EXISTS chk_sys_user_role;
ALTER TABLE sys_user ADD CONSTRAINT chk_sys_user_role CHECK (user_role IN (0,1,2,3));
COMMIT;
