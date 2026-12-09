-- P1-3 风险台账迁移脚本（改进设计 D4 / 路线图 P1-3）
-- 执行方式：psql "postgresql://postgres:123456@127.0.0.1:5432/postgres" -f db/p1_risk_disposition_migration.sql
-- 幂等：可重复执行。

BEGIN;

-- ── 风险处置台账：只表达“风险是否已处置”，不复制工单状态机 ──────────
-- 同一 pipe_no 允许多条历史，取 updated_at 最新一条作为当前态。
-- order_id 与 repair_order.order_id 同为 UUID（D4 文档写 BIGINT，以实际主键类型为准）。
CREATE TABLE IF NOT EXISTS risk_disposition (
    id                BIGSERIAL PRIMARY KEY,
    pipe_no           TEXT        NOT NULL,
    status            TEXT        NOT NULL,
    focus_level       SMALLINT,
    focus_reason      TEXT,
    owner_team        TEXT,
    owner_user        TEXT,
    due_at            TIMESTAMP,
    verify_conclusion TEXT,
    order_id          UUID,
    remark            TEXT,
    created_at        TIMESTAMP   NOT NULL DEFAULT now(),
    updated_at        TIMESTAMP   NOT NULL DEFAULT now()
);

COMMENT ON TABLE  risk_disposition IS '风险处置台账：派单/核实/改造/忽略四个动作的留痕，当前态取同一 pipe_no 的最新一条';
COMMENT ON COLUMN risk_disposition.pipe_no IS '管段业务主键，与 risk_pipe.pipe_no / repair_order.pipe_no 对齐';
COMMENT ON COLUMN risk_disposition.status IS
    'pending 待处置 / verified 已核实无风险 / dispatched 已派单 / handling 处置中 / resolved 已处置 / observing 观察中 / closed 已关闭';
COMMENT ON COLUMN risk_disposition.focus_level IS '关注级别：0 普通 / 1 关注 / 2 重点关注';
COMMENT ON COLUMN risk_disposition.focus_reason IS '关注原因：repeat_alarm / construction / key_user / single_source / complaint';
COMMENT ON COLUMN risk_disposition.owner_team IS '处置责任班组';
COMMENT ON COLUMN risk_disposition.owner_user IS '处置责任人姓名（派单时写入）';
COMMENT ON COLUMN risk_disposition.due_at IS '要求完成时间，超期判定依据';
COMMENT ON COLUMN risk_disposition.verify_conclusion IS '核实结论（核实无风险动作必填）';
COMMENT ON COLUMN risk_disposition.order_id IS '关联工单 ID，指向 repair_order.order_id；不复制工单状态';
COMMENT ON COLUMN risk_disposition.remark IS '操作说明；忽略风险时必须填写原因';

-- 同一管段取最新态 / 按状态与超期筛选
CREATE INDEX IF NOT EXISTS idx_risk_disposition_pipe
    ON risk_disposition (pipe_no, updated_at DESC);
CREATE INDEX IF NOT EXISTS idx_risk_disposition_status
    ON risk_disposition (status, due_at);

-- 取值约束幂等追加
DO $$
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'chk_risk_disposition_status'
    ) THEN
        ALTER TABLE risk_disposition
            ADD CONSTRAINT chk_risk_disposition_status CHECK (
                status IN ('pending', 'verified', 'dispatched', 'handling', 'resolved', 'observing', 'closed')
            );
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM pg_constraint WHERE conname = 'chk_risk_disposition_focus_level'
    ) THEN
        ALTER TABLE risk_disposition
            ADD CONSTRAINT chk_risk_disposition_focus_level CHECK (
                focus_level IS NULL OR focus_level BETWEEN 0 AND 2
            );
    END IF;
END $$;

-- ── 计划性工单允许无设备 ─────────────────────────────────────────
-- 风险台账里的管段（risk_pipe）来自导入数据，没有 pipe_device 映射；
-- 计划性维修按管段（pipe_no）下达，因此 device_id 允许为空。
-- 应急工单仍由告警链路写入真实 device_id，不变。
ALTER TABLE repair_order ALTER COLUMN device_id DROP NOT NULL;
COMMENT ON COLUMN repair_order.device_id IS
    '关联设备：应急工单来自告警设备；计划性工单按管段下达时为空，关联依据改用 pipe_no';

-- ── 权限：风险台账操作（管理端与普通账号均可用，沿用工单更新口径） ─────
INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, api_path, sort_order, is_delete)
VALUES ('api:risk:disposition', '风险处置台账操作', 3, '/api/risk/disposition/*', 141, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    api_path = EXCLUDED.api_path,
    is_delete = false;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r CROSS JOIN sys_permission p
WHERE r.role_id IN (0, 1)
  AND p.permission_code = 'api:risk:disposition'
ON CONFLICT DO NOTHING;

COMMIT;