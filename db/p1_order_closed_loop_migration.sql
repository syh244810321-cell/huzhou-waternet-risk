-- P1 组 1「闭环地基」迁移脚本（改进设计 D4 / 路线图 P1-1、P1-2）
-- 执行方式：psql -U postgres -d postgres -f db/p1_order_closed_loop_migration.sql
-- 幂等：可重复执行。

BEGIN;

-- ── P1-1 工单关联管段：pipe_no 为唯一业务主键 ─────────────────
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS pipe_no TEXT;
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS pipe_no_source VARCHAR(24);

COMMENT ON COLUMN repair_order.pipe_no IS
    '关联管段业务主键，与 risk_pipe.pipe_no / pipe_topology.pipe_no 对齐；统计与复发判定一律按此列';
COMMENT ON COLUMN repair_order.pipe_no_source IS
    'pipe_no 来源：alarm_candidate 告警候选 / backfill_candidate 历史回填候选 / history_event 爆管事件 / manual 人工确认';

-- 历史工单回填：取 candidate_pipes[0].pipeId（算法下发的候选管段即 pipe_no）
UPDATE repair_order
SET pipe_no = NULLIF(btrim(candidate_pipes #>> '{0,pipeId}'), ''),
    pipe_no_source = 'backfill_candidate'
WHERE pipe_no IS NULL
  AND candidate_pipes IS NOT NULL
  AND NULLIF(btrim(candidate_pipes #>> '{0,pipeId}'), '') IS NOT NULL;

CREATE INDEX IF NOT EXISTS idx_repair_order_pipe_no
    ON repair_order (pipe_no, create_time DESC)
    WHERE is_delete = FALSE;

-- ── P1-2 工单闭环字段：完工结果可统计、可归因 ─────────────────
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS order_type VARCHAR(16) NOT NULL DEFAULT 'emergency';
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS actual_cause TEXT;
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS action_taken TEXT;
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS repair_cost NUMERIC(12, 2);
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS downtime_hours NUMERIC(6, 2);
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS outcome TEXT;

COMMENT ON COLUMN repair_order.order_type IS
    '工单类型：emergency 应急抢修 / planned 计划性维修；当前仅告警建单，默认应急';
COMMENT ON COLUMN repair_order.actual_cause IS
    '完工时填写的实际故障原因，用于复发归因与知识库案例沉淀';
COMMENT ON COLUMN repair_order.action_taken IS
    '完工时填写的实际处置措施（如更换管段、打卡箍、封堵）';
COMMENT ON COLUMN repair_order.repair_cost IS
    '本次抢修运维成本（元）：材料 + 人工 + 机械台班；未知可空，不参与风险评分';
COMMENT ON COLUMN repair_order.downtime_hours IS
    '本次抢修造成的停水时长（小时）；未知可空';
COMMENT ON COLUMN repair_order.outcome IS
    '处置结论，如 已修复 / 临时处置 / 观察中';

-- 约束幂等追加（存在则跳过）
DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_repair_order_order_type') THEN
        ALTER TABLE repair_order
            ADD CONSTRAINT chk_repair_order_order_type CHECK (order_type IN ('emergency', 'planned'));
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_repair_order_repair_cost') THEN
        ALTER TABLE repair_order
            ADD CONSTRAINT chk_repair_order_repair_cost CHECK (repair_cost IS NULL OR repair_cost >= 0);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_repair_order_downtime_hours') THEN
        ALTER TABLE repair_order
            ADD CONSTRAINT chk_repair_order_downtime_hours CHECK (downtime_hours IS NULL OR downtime_hours >= 0);
    END IF;
END $$;

COMMIT;