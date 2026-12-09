-- 智能问答（管网哨兵）迁移脚本
-- 幂等执行：psql -U postgres -d waternet -f db/agent_qa_migration.sql
-- 说明：
--   1. kb_chunk 为知识库切片表，检索由 Python 侧字符 n-gram BM25 完成，不强制依赖 pgvector；
--      若数据库已安装 pgvector，则自动追加 embedding 列，后续可切换向量检索。
--   2. agent_chat_log 记录每一次问答的意图、工具调用、引用与耗时，便于审计与评测。

-- ── 知识库切片 ───────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS kb_chunk (
    chunk_id       VARCHAR(64)  PRIMARY KEY,
    doc_id         VARCHAR(64)  NOT NULL,
    domain         VARCHAR(32)  NOT NULL,
    title          VARCHAR(256) NOT NULL,
    section_path   VARCHAR(512) NOT NULL DEFAULT '',
    source_type    VARCHAR(16)  NOT NULL DEFAULT 'DOC',
    source_ref     VARCHAR(256) NOT NULL,
    source_id      VARCHAR(64),
    version        DATE         NOT NULL DEFAULT CURRENT_DATE,
    effective_from DATE         NOT NULL DEFAULT CURRENT_DATE,
    status         VARCHAR(16)  NOT NULL DEFAULT 'active',
    zone_scope     JSONB        NOT NULL DEFAULT '["*"]'::jsonb,
    role_scope     JSONB        NOT NULL DEFAULT '["SUPER_ADMIN","NORMAL_USER"]'::jsonb,
    sensitivity    VARCHAR(16)  NOT NULL DEFAULT 'public',
    content        TEXT         NOT NULL,
    keywords       TEXT         NOT NULL DEFAULT '',
    owner          VARCHAR(64)  NOT NULL DEFAULT '算法负责人',
    review_status  VARCHAR(16)  NOT NULL DEFAULT 'reviewed',
    updated_at     TIMESTAMP    NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_kb_chunk_domain ON kb_chunk (domain, status);
CREATE INDEX IF NOT EXISTS idx_kb_chunk_doc ON kb_chunk (doc_id);

-- 可选向量列：没有 pgvector 扩展时跳过，不影响关键词检索
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_extension WHERE extname = 'vector') THEN
        EXECUTE 'ALTER TABLE kb_chunk ADD COLUMN IF NOT EXISTS embedding vector(1024)';
    END IF;
END $$;

-- ── 问答审计 ─────────────────────────────────────────────────
CREATE TABLE IF NOT EXISTS agent_chat_log (
    log_id       BIGSERIAL PRIMARY KEY,
    user_id      INTEGER,
    user_name    VARCHAR(64),
    role_codes   VARCHAR(128),
    question     TEXT        NOT NULL,
    intent       VARCHAR(32),
    skill        VARCHAR(32),
    context      JSONB,
    tool_calls   JSONB,
    chunk_ids    JSONB,
    answer_json  JSONB,
    refused      BOOLEAN     NOT NULL DEFAULT FALSE,
    degraded     BOOLEAN     NOT NULL DEFAULT FALSE,
    latency_ms   INTEGER,
    model        VARCHAR(64),
    create_time  TIMESTAMP   NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX IF NOT EXISTS idx_agent_chat_log_time ON agent_chat_log (create_time DESC);
CREATE INDEX IF NOT EXISTS idx_agent_chat_log_user ON agent_chat_log (user_id, create_time DESC);

-- ── 菜单 / 接口权限（Java 启动时也会幂等补齐，这里提供手工迁移路径） ──
INSERT INTO sys_permission (permission_code, permission_name, permission_type, route_path, api_path, sort_order, is_delete)
SELECT 'menu:agent-chat', '智能问答', 1, '/ai/chat', NULL, 12, FALSE
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE permission_code = 'menu:agent-chat');

INSERT INTO sys_permission (permission_code, permission_name, permission_type, route_path, api_path, sort_order, is_delete)
SELECT 'api:agent:chat', '智能问答接口', 2, NULL, '/api/agent/*', 146, FALSE
WHERE NOT EXISTS (SELECT 1 FROM sys_permission WHERE permission_code = 'api:agent:chat');

INSERT INTO sys_role_permission (role_id, permission_id)
SELECT r.role_id, p.permission_id
FROM sys_role r, sys_permission p
WHERE r.role_id IN (0, 1)
  AND p.permission_code IN ('menu:agent-chat', 'api:agent:chat')
  AND NOT EXISTS (
      SELECT 1 FROM sys_role_permission rp
      WHERE rp.role_id = r.role_id AND rp.permission_id = p.permission_id
  );