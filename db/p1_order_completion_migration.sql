-- P1-4 工单完工闭环回写：知识库案例表（kb_case）
-- 配套：db/p1_order_closed_loop_migration.sql（闭环字段）、db/p1_risk_disposition_migration.sql（风险台账）
-- 幂等：可重复执行

BEGIN;

CREATE TABLE IF NOT EXISTS kb_case (
    case_id        BIGSERIAL     PRIMARY KEY,
    order_id       UUID          NOT NULL,
    pipe_no        TEXT          NOT NULL,
    material       TEXT,
    age_years      NUMERIC,
    actual_cause   TEXT          NOT NULL,
    action_taken   TEXT          NOT NULL,
    outcome        TEXT,
    repair_cost    NUMERIC(12,2),
    downtime_hours NUMERIC(6,2),
    finish_time    TIMESTAMP,
    created_at     TIMESTAMP     NOT NULL DEFAULT now(),
    CONSTRAINT uk_kb_case_order UNIQUE (order_id)
);

COMMENT ON TABLE  kb_case                 IS '工单完工回写的处置案例（P1-4），供后续知识库检索与相似案例参考';
COMMENT ON COLUMN kb_case.order_id        IS '来源工单，一张工单只回写一条案例';
COMMENT ON COLUMN kb_case.pipe_no         IS '关联管段业务主键';
COMMENT ON COLUMN kb_case.material        IS '完工时管段材质快照';
COMMENT ON COLUMN kb_case.age_years       IS '完工时管段管龄快照';
COMMENT ON COLUMN kb_case.actual_cause    IS '实际故障原因';
COMMENT ON COLUMN kb_case.action_taken    IS '实际处置措施';
COMMENT ON COLUMN kb_case.outcome         IS '处置结论';
COMMENT ON COLUMN kb_case.finish_time     IS '工单完工时间';

CREATE INDEX IF NOT EXISTS idx_kb_case_pipe
    ON kb_case (pipe_no, finish_time DESC NULLS LAST);

COMMIT;