-- P1-6 L2 规则配置迁移脚本（改进设计 D6 / 路线图 P1-6）
-- 执行方式：psql "postgresql://postgres:123456@127.0.0.1:5432/postgres" -f db/p1_rule_config_migration.sql
-- 幂等：可重复执行。

BEGIN;

-- ── 规则配置版本表：每次发布追加一条，只保留一个 published ──────────────
CREATE TABLE IF NOT EXISTS risk_rule_config (
    id           BIGSERIAL PRIMARY KEY,
    version      INT         NOT NULL,
    config       JSONB       NOT NULL,
    status       VARCHAR(16) NOT NULL DEFAULT 'draft',
    note         TEXT,
    publisher    VARCHAR(64),
    published_at TIMESTAMP,
    created_at   TIMESTAMP   NOT NULL DEFAULT now(),
    CONSTRAINT ck_risk_rule_config_status CHECK (status IN ('draft', 'published', 'archived'))
);

COMMENT ON TABLE  risk_rule_config IS 'L2 规则配置版本：因子权重与风险等级线，发布后立即参与评分，可回滚到任一历史版本';
COMMENT ON COLUMN risk_rule_config.version IS '单调递增版本号，发布与回滚都会生成新版本';
COMMENT ON COLUMN risk_rule_config.config IS '配置内容：{"factors":[{"key":"age","maxScore":10},...],"levels":{"high":75,"mediumHigh":60,"medium":45}}';
COMMENT ON COLUMN risk_rule_config.status IS 'draft 草稿 / published 生效中 / archived 历史版本';
COMMENT ON COLUMN risk_rule_config.note IS '发布说明或回滚来源';
COMMENT ON COLUMN risk_rule_config.publisher IS '发布人登录名，单机环境不做双人审批，仅留痕';
COMMENT ON COLUMN risk_rule_config.published_at IS '发布时间';

CREATE UNIQUE INDEX IF NOT EXISTS uq_risk_rule_config_version ON risk_rule_config (version);
-- 同一时刻只允许一条生效配置
CREATE UNIQUE INDEX IF NOT EXISTS uq_risk_rule_config_published
    ON risk_rule_config (status) WHERE status = 'published';

-- ── 权限：规则配置（仅超级管理员；普通账号只读评分结果） ────────────────
INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, api_path, sort_order, is_delete)
VALUES ('api:risk:rules', '风险规则配置发布', 3, '/api/risk/rules/*', 143, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    api_path = EXCLUDED.api_path,
    is_delete = false;

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, route_path, sort_order, is_delete)
VALUES ('menu:risk-rules', '风险规则配置', 1, '/risk/rules', 10, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    route_path = EXCLUDED.route_path,
    sort_order = EXCLUDED.sort_order,
    is_delete = false;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r CROSS JOIN sys_permission p
WHERE r.role_id = 0
  AND p.permission_code IN ('api:risk:rules', 'menu:risk-rules')
ON CONFLICT DO NOTHING;

COMMIT;