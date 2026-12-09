-- P2-5 GIS 几何编辑迁移脚本（路线图 P2-5 / 改进设计 D8）
-- 执行方式：psql "postgresql://postgres:123456@127.0.0.1:5432/postgres" -f db/p2_gis_geometry_edit_migration.sql
-- 幂等：可重复执行。

BEGIN;

-- ── 几何修订审计：拖动/打断/合并逐次留痕 ──────────────────────────────
CREATE TABLE IF NOT EXISTS pipe_geom_revision (
    id             BIGSERIAL PRIMARY KEY,
    pipe_id        BIGINT,
    pipe_no        TEXT        NOT NULL,
    action         TEXT        NOT NULL,
    related_pipe_no TEXT,
    old_geom       geometry(LineString, 4490),
    new_geom       geometry(LineString, 4490),
    length_before  NUMERIC(12,2),
    length_after   NUMERIC(12,2),
    reason         TEXT        NOT NULL,
    operator       TEXT        NOT NULL,
    revised_at     TIMESTAMP   NOT NULL DEFAULT now()
);

-- 一键回退所需的数据快照：merge=被并入管段的整行，create=本批新增管段号清单
ALTER TABLE pipe_geom_revision ADD COLUMN IF NOT EXISTS row_snapshot JSONB;

COMMENT ON TABLE  pipe_geom_revision IS 'GIS 几何编辑审计：拖动顶点 / 打断 / 合并的前后几何、原因与操作人';
COMMENT ON COLUMN pipe_geom_revision.pipe_no IS '被修改管段的业务主键（合并时为保留管段）';
COMMENT ON COLUMN pipe_geom_revision.action IS '动作：edit=顶点拖动，split=打断，merge=合并，create=新增，rollback=回退';
COMMENT ON COLUMN pipe_geom_revision.row_snapshot IS '一键回退快照：merge=被并入管段整行，create=本批新增管段号清单';
COMMENT ON COLUMN pipe_geom_revision.related_pipe_no IS '关联管段：split=新建管段号，merge=被并入管段号';
COMMENT ON COLUMN pipe_geom_revision.old_geom IS '修改前几何（WGS84/4490），合并时的被并入管段为 NULL';
COMMENT ON COLUMN pipe_geom_revision.new_geom IS '修改后几何（WGS84/4490）';
COMMENT ON COLUMN pipe_geom_revision.reason IS '操作原因（必填）';
COMMENT ON COLUMN pipe_geom_revision.operator IS '操作人登录名';

CREATE INDEX IF NOT EXISTS idx_pipe_geom_revision_pipe
    ON pipe_geom_revision (pipe_no, revised_at DESC);

-- ── 权限：几何编辑（仅超级管理员；与 api:gis:overview 读权限分离） ──
INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, api_path, sort_order, is_delete)
VALUES ('api:gis:edit', '管网几何编辑', 3, '/api/gis/pipes/*/geometry', 133, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    api_path = EXCLUDED.api_path,
    is_delete = false;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r CROSS JOIN sys_permission p
WHERE r.role_id = 0
  AND p.permission_code = 'api:gis:edit'
ON CONFLICT DO NOTHING;

COMMIT;