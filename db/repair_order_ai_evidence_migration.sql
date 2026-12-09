-- AI 定位证据增量迁移（已有数据库执行一次即可）
-- 该脚本只追加列，不删除既有工单。
--
-- 为什么要落库而不是只留在告警消息里：
-- AI 输出的候选管段、置信度、事件类型一旦被工单丢弃，GIS 与工单详情就无法还原
-- 「算法当时判的是哪一段」，演示后的复盘和精度回测也就失去了依据。
-- 文件留痕（local-runtime/ai-alarms.jsonl）是本地演示产物，不能当生产追溯来源。

ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS zone_id         INTEGER;
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS event_type      VARCHAR(16);
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS confidence      NUMERIC(5, 4);
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS evidence_type   VARCHAR(32);
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS model_version   VARCHAR(64);
ALTER TABLE repair_order ADD COLUMN IF NOT EXISTS candidate_pipes JSONB;

COMMENT ON COLUMN repair_order.zone_id         IS 'DMA 分区 ID，工单按分区去重、GIS 按分区取层';
COMMENT ON COLUMN repair_order.event_type      IS '算法事件类型：GRADUAL 渐进渗漏 / BURST 突发爆管';
COMMENT ON COLUMN repair_order.confidence      IS 'AI 研判置信度 0.0000~1.0000';
COMMENT ON COLUMN repair_order.evidence_type   IS '证据类型：LEVEL_SHIFT / TREND / PRESSURE / COMBINED 等';
COMMENT ON COLUMN repair_order.model_version   IS '算法版本，用于演示与复盘时追溯';
COMMENT ON COLUMN repair_order.candidate_pipes IS 'AI 候选管段 Top-K JSON 数组，pipeNo 与 pipe_topology.pipe_no 对齐';

-- GIS 未结工单图层与按分区去重都要按 (zone_id, order_status) 查，
-- 且逻辑删除的行永远不参与，所以建成部分索引。
CREATE INDEX IF NOT EXISTS idx_repair_order_zone_open
    ON repair_order (zone_id, order_status, create_time DESC)
    WHERE is_delete = FALSE;

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_repair_order_confidence') THEN
        ALTER TABLE repair_order
            ADD CONSTRAINT chk_repair_order_confidence CHECK (confidence IS NULL OR confidence BETWEEN 0 AND 1);
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'chk_repair_order_event_type') THEN
        ALTER TABLE repair_order
            ADD CONSTRAINT chk_repair_order_event_type
                CHECK (event_type IS NULL OR event_type IN ('GRADUAL', 'BURST', 'UNKNOWN'));
    END IF;
END $$;
