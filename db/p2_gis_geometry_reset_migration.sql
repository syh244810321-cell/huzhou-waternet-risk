-- P2-5 开发阶段辅助：一键还原地图的基线快照
-- 首次执行时把当前 risk_pipe 整行（含 geom）记为基线；之后的几何编辑都可通过
-- POST /api/gis/pipes/reset 把管段集合与几何还原到这份基线。

BEGIN;

CREATE TABLE IF NOT EXISTS risk_pipe_baseline (
    pipe_id BIGINT PRIMARY KEY,
    row_data JSONB NOT NULL,
    captured_at TIMESTAMP NOT NULL DEFAULT now()
);

COMMENT ON TABLE risk_pipe_baseline IS '一键还原地图的初始管段基线（to_jsonb(risk_pipe) 整行快照）';

-- 只在基线为空时初始化，重复执行不会覆盖已有基线
INSERT INTO risk_pipe_baseline (pipe_id, row_data)
SELECT t.pipe_id, to_jsonb(t)
FROM risk_pipe t
WHERE NOT EXISTS (SELECT 1 FROM risk_pipe_baseline);

COMMIT;