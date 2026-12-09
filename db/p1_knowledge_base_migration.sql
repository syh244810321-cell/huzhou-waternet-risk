-- P1-7 / P1-8 / P1-9 知识库与建议快照迁移脚本
-- 依据：改进设计 D5 / D9，实施路线图 P1-7 ~ P1-9
-- 执行方式：psql "postgresql://postgres:123456@127.0.0.1:5432/postgres" -f db/p1_knowledge_base_migration.sql
-- 幂等：可重复执行（规则与来源种子使用 ON CONFLICT DO NOTHING，不覆盖页面上的手工修改）

BEGIN;

-- ── 标准来源 ────────────────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS kb_source (
    source_id    TEXT        PRIMARY KEY,
    title        TEXT        NOT NULL,
    issuer       TEXT,
    doc_no       TEXT,
    version      TEXT,
    publish_date DATE,
    status       VARCHAR(16) NOT NULL DEFAULT 'active',
    note         TEXT,
    created_at   TIMESTAMP   NOT NULL DEFAULT now(),
    updated_at   TIMESTAMP   NOT NULL DEFAULT now(),
    CONSTRAINT ck_kb_source_status CHECK (status IN ('active', 'disabled'))
);

COMMENT ON TABLE  kb_source              IS '知识库标准来源（规范/规程/内部办法），规则引用其 source_id';
COMMENT ON COLUMN kb_source.source_id    IS '来源编号，规则与建议证据引用该键';
COMMENT ON COLUMN kb_source.title        IS '文件名称';
COMMENT ON COLUMN kb_source.issuer       IS '发文机构';
COMMENT ON COLUMN kb_source.doc_no       IS '文号/标准号；v0 允许只到文件号，不强制精确到条';
COMMENT ON COLUMN kb_source.version      IS '版本或年份';
COMMENT ON COLUMN kb_source.publish_date IS '发布日期';
COMMENT ON COLUMN kb_source.status       IS 'active 可用 / disabled 停用（停用后不允许被新规则引用）';
COMMENT ON COLUMN kb_source.note         IS '备注：条款待补、适用范围等';

-- ── 规则（结构化列，不使用自由 JSON） ────────────────────────────────────
CREATE TABLE IF NOT EXISTS kb_rule (
    rule_id       TEXT        PRIMARY KEY,
    material      TEXT        NOT NULL,
    age_from      INT         NOT NULL,
    age_to        INT,
    stage         SMALLINT    NOT NULL,
    action_code   TEXT        NOT NULL,
    action_label  TEXT        NOT NULL,
    level_hint    TEXT,
    window_hours  INT,
    review_days   INT,
    owner_role    TEXT,
    cost_level    SMALLINT,
    shutdown      BOOLEAN     NOT NULL DEFAULT false,
    evidence_tpl  TEXT,
    source_id     TEXT        REFERENCES kb_source(source_id),
    version       INT         NOT NULL DEFAULT 1,
    status        VARCHAR(16) NOT NULL DEFAULT 'draft',
    effective_from DATE,
    created_at    TIMESTAMP   NOT NULL DEFAULT now(),
    updated_at    TIMESTAMP   NOT NULL DEFAULT now(),
    CONSTRAINT ck_kb_rule_status CHECK (status IN ('draft', 'published', 'disabled')),
    CONSTRAINT ck_kb_rule_stage CHECK (stage IN (1, 2, 3)),
    CONSTRAINT ck_kb_rule_age CHECK (age_from >= 0 AND (age_to IS NULL OR age_to >= age_from)),
    CONSTRAINT ck_kb_rule_cost CHECK (cost_level IS NULL OR (cost_level >= 1 AND cost_level <= 5))
);

COMMENT ON TABLE  kb_rule               IS '知识库规则：v0 为 4 材 × 3 阶段 = 12 条，按管材+管龄命中';
COMMENT ON COLUMN kb_rule.rule_id       IS '规则编号，建议证据必须回填该编号';
COMMENT ON COLUMN kb_rule.material      IS '管材：灰口铸铁 / 球墨铸铁 / 钢管 / PE';
COMMENT ON COLUMN kb_rule.age_from      IS '管龄下界（含）';
COMMENT ON COLUMN kb_rule.age_to        IS '管龄上界（含）；NULL 表示无上限';
COMMENT ON COLUMN kb_rule.stage         IS '阶段：1 早期 / 2 中期 / 3 后期';
COMMENT ON COLUMN kb_rule.action_code   IS '动作码白名单，例如 INSPECT_ROUTINE / CCTV_INSPECTION / FULL_REPLACE';
COMMENT ON COLUMN kb_rule.action_label  IS '动作中文名';
COMMENT ON COLUMN kb_rule.level_hint    IS '优先级提示 P0~P3，用于命中多条时的字典序首选';
COMMENT ON COLUMN kb_rule.window_hours  IS '建议处置窗口（小时）';
COMMENT ON COLUMN kb_rule.review_days   IS '复查间隔（天），建议输出 review.days 直接取该值';
COMMENT ON COLUMN kb_rule.owner_role    IS '建议责任角色/班组';
COMMENT ON COLUMN kb_rule.cost_level    IS '成本等级 1~5，仅用于排序与展示，不做加权';
COMMENT ON COLUMN kb_rule.shutdown      IS '是否涉及计划停水';
COMMENT ON COLUMN kb_rule.evidence_tpl  IS '证据模板，支持 {age} {material} {threshold} 占位';
COMMENT ON COLUMN kb_rule.status        IS 'draft 草稿 / published 生效 / disabled 停用；同一 material+stage 可有多个历史版本，仅 published 生效';

CREATE INDEX IF NOT EXISTS idx_kb_rule_match ON kb_rule (status, material, age_from, age_to);
CREATE INDEX IF NOT EXISTS idx_kb_rule_stage ON kb_rule (material, stage, status);

-- ── 工单建议快照（P1-9）：并入工单表，避免再开一套建议表 ─────────────────
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS advice_snapshot JSONB;
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS advice_kb_version INT;
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS advice_generated_at TIMESTAMP;

COMMENT ON COLUMN repair_order.advice_snapshot   IS '建单/派单时生成的决策建议快照（含 kb_version / rule_ids / actions / evidence）';
COMMENT ON COLUMN repair_order.advice_kb_version IS '生成快照时的知识库版本（kb_rule.version 最大值）';
COMMENT ON COLUMN repair_order.advice_generated_at IS '建议快照生成时间';

-- ── 权限：知识库（读复用 api:risk:read；写单独授权给超级管理员） ──────────
INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, api_path, sort_order, is_delete)
VALUES ('api:risk:kb', '风险知识库维护', 3, '/api/risk/kb/*', 144, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    api_path = EXCLUDED.api_path,
    is_delete = false;

INSERT INTO sys_permission
    (permission_code, permission_name, permission_type, route_path, sort_order, is_delete)
VALUES ('menu:risk-kb', '风险知识库', 1, '/risk/kb', 11, false)
ON CONFLICT (permission_code) DO UPDATE SET
    permission_name = EXCLUDED.permission_name,
    route_path = EXCLUDED.route_path,
    sort_order = EXCLUDED.sort_order,
    is_delete = false;

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r CROSS JOIN sys_permission p
WHERE r.role_id = 0
  AND p.permission_code IN ('api:risk:kb', 'menu:risk-kb')
ON CONFLICT DO NOTHING;

-- ── 标准来源种子 ────────────────────────────────────────────────────────
INSERT INTO kb_source (source_id, title, issuer, doc_no, version, publish_date, status, note) VALUES
    ('SRC-GB50268', '给水排水管道工程施工及验收规范', '住房和城乡建设部', 'GB 50268-2008', '2008', DATE '2008-10-15', 'active', '管道施工与验收通用要求'),
    ('SRC-CJJ207',  '城镇供水管网运行、维护及安全技术规程', '住房和城乡建设部', 'CJJ 207-2013', '2013', DATE '2013-12-01', 'active', '管网运行维护与巡检要求'),
    ('SRC-CJJ92',   '城镇供水管网漏损控制及评定标准', '住房和城乡建设部', 'CJJ 92-2016', '2016', DATE '2016-06-01', 'active', '漏损控制与检漏要求'),
    ('SRC-PLAN',    '年度管网更新改造计划管理办法（内部）', '本单位', '内部办法 v1', 'v1', DATE '2025-01-01', 'active', '内部改造计划编制口径，条款待补')
ON CONFLICT (source_id) DO NOTHING;

-- ── 规则种子：4 材 × 3 阶段 = 12 条 ────────────────────────────────────
INSERT INTO kb_rule (
    rule_id, material, age_from, age_to, stage, action_code, action_label,
    level_hint, window_hours, review_days, owner_role, cost_level, shutdown,
    evidence_tpl, source_id, version, status, effective_from
) VALUES
    -- 灰口铸铁
    ('KB-GCI-01', '灰口铸铁',  0,  20, 1, 'INSPECT_ROUTINE',   '常规巡检',      'P3', 720, 180, '巡检班组',   1, false,
     '灰口铸铁管龄 {age} 年处于早期（0–20 年），材质与服务年限匹配', 'SRC-CJJ207', 1, 'published', DATE '2026-01-01'),
    ('KB-GCI-02', '灰口铸铁', 21,  35, 2, 'CCTV_INSPECTION',   'CCTV/内窥检测', 'P2', 168,  90, '检测班组',   2, false,
     '灰口铸铁管龄 {age} 年进入劣化期（21–35 年），脆性断裂风险上升', 'SRC-GB50268', 1, 'published', DATE '2026-01-01'),
    ('KB-GCI-03', '灰口铸铁', 36, NULL, 3, 'FULL_REPLACE',     '整段改造',      'P1',  72,  30, '改造项目组', 5, true,
     '灰口铸铁管龄 {age} 年超过 35 年，进入更新期', 'SRC-PLAN', 1, 'published', DATE '2026-01-01'),
    -- 球墨铸铁
    ('KB-DCI-01', '球墨铸铁',  0,  25, 1, 'INSPECT_ROUTINE',   '常规巡检',      'P3', 720, 180, '巡检班组',   1, false,
     '球墨铸铁管龄 {age} 年处于早期（0–25 年），力学性能稳定', 'SRC-CJJ207', 1, 'published', DATE '2026-01-01'),
    ('KB-DCI-02', '球墨铸铁', 26,  40, 2, 'PRESSURE_TEST',     '压力试验',      'P2', 168,  90, '抢修班组',   2, false,
     '球墨铸铁管龄 {age} 年处于中期（26–40 年），接口密封性能需复核', 'SRC-CJJ207', 1, 'published', DATE '2026-01-01'),
    ('KB-DCI-03', '球墨铸铁', 41, NULL, 3, 'PARTIAL_REPLACE',  '局部更换',      'P1',  72,  30, '改造项目组', 4, true,
     '球墨铸铁管龄 {age} 年超过 40 年，进入更新期', 'SRC-PLAN', 1, 'published', DATE '2026-01-01'),
    -- 钢管
    ('KB-ST-01',  '钢管',  0,  15, 1, 'INSPECT_ROUTINE',      '常规巡检',      'P3', 720, 180, '巡检班组',   1, false,
     '钢管管龄 {age} 年处于早期（0–15 年），防腐层状态良好', 'SRC-CJJ207', 1, 'published', DATE '2026-01-01'),
    ('KB-ST-02',  '钢管', 16,  30, 2, 'CATHODIC_PROTECTION',  '防腐/阴极保护', 'P2', 168,  90, '防腐班组',   2, false,
     '钢管管龄 {age} 年处于中期（16–30 年），需检查防腐层与阴极保护', 'SRC-GB50268', 1, 'published', DATE '2026-01-01'),
    ('KB-ST-03',  '钢管', 31, NULL, 3, 'FULL_REPLACE',        '整段改造',      'P1',  72,  30, '改造项目组', 5, true,
     '钢管管龄 {age} 年超过 30 年，腐蚀穿孔风险显著', 'SRC-PLAN', 1, 'published', DATE '2026-01-01'),
    -- PE
    ('KB-PE-01',  'PE',  0,  20, 1, 'INSPECT_ROUTINE',        '常规巡检',      'P3', 720, 180, '巡检班组',   1, false,
     'PE 管龄 {age} 年处于早期（0–20 年），材料耐腐蚀性良好', 'SRC-CJJ207', 1, 'published', DATE '2026-01-01'),
    ('KB-PE-02',  'PE', 21,  30, 2, 'PRESSURE_TEST',          '压力试验',      'P2', 168,  90, '抢修班组',   2, false,
     'PE 管龄 {age} 年处于中期（21–30 年），接口热熔质量需复核', 'SRC-CJJ92', 1, 'published', DATE '2026-01-01'),
    ('KB-PE-03',  'PE', 31, NULL, 3, 'PARTIAL_REPLACE',       '局部更换',      'P1',  72,  30, '改造项目组', 4, true,
     'PE 管龄 {age} 年超过 30 年，进入更新期', 'SRC-PLAN', 1, 'published', DATE '2026-01-01')
ON CONFLICT (rule_id) DO NOTHING;

COMMIT;