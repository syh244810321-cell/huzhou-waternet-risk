-- P1-5 L1 管段属性修订迁移脚本（改进设计 D6 / 路线图 P1-5）
-- 执行方式：psql "postgresql://postgres:123456@127.0.0.1:5432/postgres" -f db/p1_pipe_attr_revision_migration.sql
-- 幂等：可重复执行。

BEGIN;

-- ── 属性修订审计：只保留字段级，不另建 JSON 全量快照 ──────────────────
-- 一次提交修订多个字段时写入多行；同一事务内 revised_at 取事务时间，天然成组。
CREATE TABLE IF NOT EXISTS pipe_attr_revision (
    id             BIGSERIAL PRIMARY KEY,
    pipe_id        BIGINT,
    pipe_no        TEXT        NOT NULL,
    field          TEXT        NOT NULL,
    field_label    TEXT,
    old_value      TEXT,
    new_value      TEXT,
    reason         TEXT        NOT NULL,
    operator       TEXT        NOT NULL,
    reference_year SMALLINT,
    score_before   NUMERIC(6,2),
    score_after    NUMERIC(6,2),
    level_before   TEXT,
    level_after    TEXT,
    revised_at     TIMESTAMP   NOT NULL DEFAULT now()
);

COMMENT ON TABLE  pipe_attr_revision IS 'L1 管段属性修订审计：逐字段记录前后值、原因、操作人，并留存本次修订前后的规则分';
COMMENT ON COLUMN pipe_attr_revision.pipe_id IS 'risk_pipe.pipe_id，便于按主键回查';
COMMENT ON COLUMN pipe_attr_revision.pipe_no IS '管段业务主键，与 risk_pipe.pipe_no 对齐';
COMMENT ON COLUMN pipe_attr_revision.field IS '修订字段名（后端白名单 key，如 pressureMpa）';
COMMENT ON COLUMN pipe_attr_revision.field_label IS '修订字段中文名，冗余存储便于审计阅读';
COMMENT ON COLUMN pipe_attr_revision.old_value IS '修订前值；为空表示原值缺失';
COMMENT ON COLUMN pipe_attr_revision.new_value IS '修订后值；为空表示清空该属性（按缺失值计分）';
COMMENT ON COLUMN pipe_attr_revision.reason IS '修订原因（必填）';
COMMENT ON COLUMN pipe_attr_revision.operator IS '操作人登录名';
COMMENT ON COLUMN pipe_attr_revision.reference_year IS '本次修订后的重算基准年';
COMMENT ON COLUMN pipe_attr_revision.score_before IS '修订前规则分';
COMMENT ON COLUMN pipe_attr_revision.score_after IS '修订后规则分（自动重算结果）';
COMMENT ON COLUMN pipe_attr_revision.level_before IS '修订前风险等级';
COMMENT ON COLUMN pipe_attr_revision.level_after IS '修订后风险等级';
COMMENT ON COLUMN pipe_attr_revision.revised_at IS '修订时间';

-- 管段修订历史按时间倒序查询
CREATE INDEX IF NOT EXISTS idx_pipe_attr_revision_pipe
    ON pipe_attr_revision (pipe_no, revised_at DESC);

-- ── 权限：管段属性修订（仅超级管理员；如需放开给普通账号在权限管理里勾选） ──
INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, api_path, sort_order, is_delete)
VALUES ('api:risk:edit', '管段属性修订', 3, '/api/risk/pipes/*/attributes', 142, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    api_path = EXCLUDED.api_path,
    is_delete = false;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r CROSS JOIN sys_permission p
WHERE r.role_id = 0
  AND p.permission_code = 'api:risk:edit'
ON CONFLICT DO NOTHING;

COMMIT;