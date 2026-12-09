-- ============================================================
-- 智慧水务 — 数据库一键重建脚本（统一版）
-- PostgreSQL + PostGIS + TimescaleDB
--
-- 合并来源：
--   1. create_base.sql + auth_schema.sql + dma_schema.sql + device_name_schema.sql
--   2. risk_setup.sql（管网风险评估模块：表结构 + RBAC 权限 + 历史工单回填）
--
-- 用法：
--   psql -U postgres -d postgres -f rebuild_database.sql
--
-- 说明：
--   1. 若 public 模式下已存在业务表，先移除 TimescaleDB 策略并 DROP 全部业务表
--   2. 再按最新结构从零创建（含 pipe_device.device_use / device_name 等字段）
--   3. 风险评估模块的菜单/API 权限由 java-backend AuthDataInitializer 启动时写入
--   4. 演示 DMA/设备数据由 Java 启动时 IotDemoDataInitializer 自动种子化
--   5. risk_pipe / risk_burst_event 演示数据由 _import_risk_data.py 单独导入
--   6. 历史抢修工单回填依赖 risk_burst_event，需先导入风险数据再重新执行本脚本
-- ============================================================

\encoding UTF8
SET client_encoding = 'UTF8';

-- ============================================================
-- 0. 编码校验（等同 MySQL utf8mb4）
-- ============================================================
DO $$
DECLARE
    db_encoding TEXT;
BEGIN
    SELECT pg_encoding_to_char(d.encoding)
      INTO db_encoding
      FROM pg_database AS d
     WHERE d.datname = current_database();

    IF db_encoding IS DISTINCT FROM 'UTF8' THEN
        RAISE EXCEPTION 'Current database encoding is %, required UTF8. Recreate with: CREATE DATABASE ... ENCODING ''UTF8'' TEMPLATE template0;', db_encoding;
    END IF;
END $$;

-- ============================================================
-- 1. 检测并清理已有业务表
-- ============================================================
DO $$
DECLARE
    app_table_count INTEGER;
BEGIN
    SELECT COUNT(*)
      INTO app_table_count
      FROM information_schema.tables
     WHERE table_schema = 'public'
       AND table_name IN (
           'sys_user', 'sys_role', 'sys_permission', 'sys_role_permission',
           'sys_user_session', 'sys_token_blacklist', 'sys_login_log', 'sys_role_change_log',
           'dma_zone', 'pipe_device', 'pipe_topology', 'repair_order', 'repair_order_photo',
           'device_flow_press', 'device_noise_data',
           'risk_pipe', 'risk_burst_event', 'risk_import_audit'
       );

    IF app_table_count > 0 THEN
        RAISE NOTICE '检测到 % 张已有业务表，开始清理...', app_table_count;
    ELSE
        RAISE NOTICE '未检测到业务表，跳过清理，直接构建';
        RETURN;
    END IF;
END $$;

-- TimescaleDB 保留策略（表存在时才移除）
-- 注意：remove_retention_policy() 第一个参数类型为 REGCLASS，直接传字符串时
-- PostgreSQL 会在解析阶段就尝试解析表名，if_exists 参数无法挽救，
-- 因此空库上必须先用 to_regclass() 判断表是否存在，否则会报“关系不存在”并中断脚本。
DO $$
BEGIN
    IF to_regclass('public.device_flow_press') IS NOT NULL THEN
        PERFORM remove_retention_policy('device_flow_press', if_exists => TRUE);
    END IF;

    IF to_regclass('public.device_noise_data') IS NOT NULL THEN
        PERFORM remove_retention_policy('device_noise_data', if_exists => TRUE);
    END IF;
END $$;

-- 按依赖顺序删除（子表 → 父表）
DROP TABLE IF EXISTS sys_token_blacklist       CASCADE;
DROP TABLE IF EXISTS sys_login_log             CASCADE;
DROP TABLE IF EXISTS sys_role_change_log       CASCADE;
DROP TABLE IF EXISTS sys_user_session          CASCADE;
DROP TABLE IF EXISTS sys_role_permission       CASCADE;
DROP TABLE IF EXISTS device_flow_press         CASCADE;
DROP TABLE IF EXISTS device_noise_data         CASCADE;
DROP TABLE IF EXISTS repair_order_photo        CASCADE;
DROP TABLE IF EXISTS repair_order              CASCADE;
DROP TABLE IF EXISTS pipe_topology             CASCADE;
DROP TABLE IF EXISTS pipe_device               CASCADE;
DROP TABLE IF EXISTS dma_zone                    CASCADE;
DROP TABLE IF EXISTS sys_permission            CASCADE;
DROP TABLE IF EXISTS sys_role                  CASCADE;
DROP TABLE IF EXISTS sys_user                  CASCADE;
-- 风险评估模块（与 repair_order 有隐式关联，单独先删）
DROP TABLE IF EXISTS risk_burst_event          CASCADE;
DROP TABLE IF EXISTS risk_pipe                 CASCADE;
DROP TABLE IF EXISTS risk_import_audit         CASCADE;

-- 风险模块 RBAC 行由 java 启动器 AuthDataInitializer 统一写入；
-- 上方 DROP TABLE 已清空 sys_permission / sys_role_permission，无需再 DELETE。

DO $$ BEGIN RAISE NOTICE '业务表清理完成'; END $$;

-- ============================================================
-- 2. 扩展
-- ============================================================
CREATE EXTENSION IF NOT EXISTS postgis;
DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_available_extensions WHERE name='timescaledb') THEN CREATE EXTENSION IF NOT EXISTS timescaledb; ELSE RAISE NOTICE 'Static risk mode: ordinary PostgreSQL time tables; Timescale retention disabled'; END IF; END $$;

-- ============================================================
-- 3. 应用层（顶层）
-- ============================================================

CREATE TABLE sys_user (
    user_id             SERIAL          PRIMARY KEY,
    user_name           VARCHAR(32)     NOT NULL,
    user_pwd            VARCHAR(128)    NOT NULL,
    user_role           SMALLINT        NOT NULL DEFAULT 0,
    phone               VARCHAR(11),
    create_time         TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    user_status         BOOLEAN         NOT NULL DEFAULT TRUE,
    is_delete           BOOLEAN         NOT NULL DEFAULT FALSE,
    login_error_count   SMALLINT        NOT NULL DEFAULT 0,
    lock_end_time       TIMESTAMP,
    must_change_pwd     BOOLEAN         NOT NULL DEFAULT FALSE,
    pending_role        SMALLINT,

    CONSTRAINT uq_sys_user_user_name UNIQUE (user_name),
    CONSTRAINT chk_sys_user_role CHECK (user_role IN (0, 1)),
    CONSTRAINT chk_sys_user_pending_role CHECK (pending_role IS NULL OR pending_role IN (0, 1)),
    CONSTRAINT chk_sys_user_login_error_count CHECK (login_error_count >= 0 AND login_error_count <= 5)
);

COMMENT ON TABLE  sys_user IS '系统用户表（业务应用层）';
COMMENT ON COLUMN sys_user.user_pwd IS '密码加密存储（BCrypt/Argon2）';
COMMENT ON COLUMN sys_user.user_role IS '0=普通用户 1=超级管理员';
COMMENT ON COLUMN sys_user.must_change_pwd IS '是否强制下次登录修改密码';
COMMENT ON COLUMN sys_user.pending_role IS '待下次登录生效的角色';
COMMENT ON COLUMN sys_user.login_error_count IS '连续输错5次自动锁定账号';

CREATE TABLE repair_order (
    order_id            UUID            PRIMARY KEY DEFAULT gen_random_uuid(),
    device_id           VARCHAR(36)     NOT NULL,
    leak_level          SMALLINT        NOT NULL,
    leak_location       TEXT,
    order_status        SMALLINT        NOT NULL DEFAULT 0,
    assign_user_id      INTEGER,
    create_time         TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    finish_time         TIMESTAMP,
    zone_id             INTEGER,
    event_type          VARCHAR(16),
    confidence          NUMERIC(5, 4),
    evidence_type       VARCHAR(32),
    model_version       VARCHAR(64),
    candidate_pipes     JSONB,
    is_delete           BOOLEAN         NOT NULL DEFAULT FALSE,

    CONSTRAINT chk_repair_order_status CHECK (order_status IN (0, 1, 2)),
    CONSTRAINT chk_repair_order_confidence CHECK (confidence IS NULL OR confidence BETWEEN 0 AND 1),
    CONSTRAINT chk_repair_order_event_type CHECK (
        event_type IS NULL OR event_type IN ('GRADUAL', 'BURST', 'UNKNOWN')
    ),
    CONSTRAINT chk_repair_order_finish_time CHECK (
        finish_time IS NULL OR finish_time > create_time
    )
);

CREATE INDEX idx_repair_order_status ON repair_order (order_status);
CREATE INDEX idx_repair_order_zone_open
    ON repair_order (zone_id, order_status, create_time DESC)
    WHERE is_delete = FALSE;

COMMENT ON TABLE  repair_order IS '漏损抢修工单表（业务应用层）';
COMMENT ON COLUMN repair_order.order_status IS '0=待处理 1=处理中 2=已完成';
COMMENT ON COLUMN repair_order.zone_id IS 'DMA 分区 ID，工单按分区去重、GIS 按分区取层';
COMMENT ON COLUMN repair_order.event_type IS '算法事件类型：GRADUAL 渐进渗漏 / BURST 突发爆管';
COMMENT ON COLUMN repair_order.confidence IS 'AI 研判置信度 0~1';
COMMENT ON COLUMN repair_order.evidence_type IS '证据类型：LEVEL_SHIFT / TREND / PRESSURE / COMBINED 等';
COMMENT ON COLUMN repair_order.model_version IS '算法版本，用于演示与复盘时追溯';
COMMENT ON COLUMN repair_order.candidate_pipes IS 'AI 候选管段 Top-K JSON 数组，pipeNo 与 pipe_topology.pipe_no 对齐';

CREATE TABLE repair_order_photo (
    photo_id              UUID            PRIMARY KEY DEFAULT gen_random_uuid(),
    order_id              UUID            NOT NULL,
    photo_stage           VARCHAR(16)     NOT NULL,
    file_key              VARCHAR(512)    NOT NULL,
    original_name         VARCHAR(160),
    content_type          VARCHAR(64)     NOT NULL DEFAULT 'image/jpeg',
    file_size             BIGINT          NOT NULL,
    width                 INTEGER         NOT NULL,
    height                INTEGER         NOT NULL,
    sha256                CHAR(64)        NOT NULL,
    perceptual_hash       VARCHAR(64),
    latitude              NUMERIC(10, 7),
    longitude             NUMERIC(10, 7),
    location_accuracy_m   NUMERIC(10, 2),
    captured_at           TIMESTAMP,
    uploaded_at           TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    uploaded_by           INTEGER         NOT NULL,
    quality_status        VARCHAR(16)     NOT NULL DEFAULT 'WARN',
    quality_score         NUMERIC(5, 4),
    blur_score            NUMERIC(14, 4),
    brightness_score      NUMERIC(8, 4),
    quality_reasons       TEXT,
    model_version         VARCHAR(64),
    review_status         VARCHAR(16)     NOT NULL DEFAULT 'PENDING',
    review_remark         VARCHAR(500),
    is_delete             BOOLEAN         NOT NULL DEFAULT FALSE,

    CONSTRAINT chk_repair_order_photo_stage CHECK (photo_stage IN ('BEFORE', 'AFTER')),
    CONSTRAINT chk_repair_order_photo_status CHECK (quality_status IN ('PASS', 'WARN', 'REJECT')),
    CONSTRAINT chk_repair_order_photo_review CHECK (review_status IN ('PENDING', 'PASS', 'REJECT')),
    CONSTRAINT chk_repair_order_photo_size CHECK (file_size > 0),
    CONSTRAINT chk_repair_order_photo_dimension CHECK (width > 0 AND height > 0),
    CONSTRAINT chk_repair_order_photo_coordinate CHECK (
        (latitude IS NULL OR latitude BETWEEN -90 AND 90)
        AND (longitude IS NULL OR longitude BETWEEN -180 AND 180)
    )
);

CREATE INDEX idx_repair_order_photo_order_stage
    ON repair_order_photo (order_id, photo_stage, uploaded_at DESC);
CREATE INDEX idx_repair_order_photo_sha256
    ON repair_order_photo (sha256);
CREATE INDEX idx_repair_order_photo_phash
    ON repair_order_photo (perceptual_hash);

COMMENT ON TABLE repair_order_photo IS '抢修工单现场影像证据元数据，图片本体存储在受保护目录';
COMMENT ON COLUMN repair_order_photo.photo_stage IS 'BEFORE=到场照，AFTER=完工照';
COMMENT ON COLUMN repair_order_photo.quality_status IS 'Python图像质检：PASS/WARN/REJECT';

-- ============================================================
-- 4. 鉴权扩展表（RBAC / 会话 / 审计）
-- ============================================================

CREATE TABLE sys_role (
    role_id         SMALLINT        PRIMARY KEY,
    role_code       VARCHAR(32)     NOT NULL,
    role_name       VARCHAR(48)     NOT NULL,
    parent_role_id  SMALLINT,
    role_remark     VARCHAR(128),
    is_delete       BOOLEAN         NOT NULL DEFAULT FALSE,

    CONSTRAINT uq_sys_role_code UNIQUE (role_code),
    CONSTRAINT fk_sys_role_parent FOREIGN KEY (parent_role_id) REFERENCES sys_role (role_id)
        ON UPDATE CASCADE ON DELETE RESTRICT
);

COMMENT ON TABLE sys_role IS '系统角色表';
COMMENT ON COLUMN sys_role.parent_role_id IS '父角色ID，用于角色权限继承';

CREATE TABLE sys_permission (
    permission_id     SERIAL          PRIMARY KEY,
    permission_code   VARCHAR(64)     NOT NULL,
    permission_name   VARCHAR(64)     NOT NULL,
    permission_type   SMALLINT        NOT NULL,
    parent_id         INTEGER,
    route_path        VARCHAR(128),
    api_path          VARCHAR(128),
    sort_order        INTEGER         NOT NULL DEFAULT 0,
    is_delete         BOOLEAN         NOT NULL DEFAULT FALSE,

    CONSTRAINT uq_sys_permission_code UNIQUE (permission_code),
    CONSTRAINT chk_sys_permission_type CHECK (permission_type IN (1, 2, 3, 4))
);

COMMENT ON TABLE sys_permission IS '系统权限表';
COMMENT ON COLUMN sys_permission.permission_type IS '1=菜单 2=按钮 3=接口 4=数据';

CREATE TABLE sys_role_permission (
    role_id         SMALLINT        NOT NULL,
    permission_id   INTEGER         NOT NULL,

    PRIMARY KEY (role_id, permission_id),
    CONSTRAINT fk_role_perm_role FOREIGN KEY (role_id) REFERENCES sys_role (role_id)
        ON UPDATE CASCADE ON DELETE RESTRICT,
    CONSTRAINT fk_role_perm_perm FOREIGN KEY (permission_id) REFERENCES sys_permission (permission_id)
        ON UPDATE CASCADE ON DELETE RESTRICT
);

CREATE TABLE sys_user_session (
    session_id          UUID            PRIMARY KEY DEFAULT gen_random_uuid(),
    user_id             INTEGER         NOT NULL,
    refresh_token_hash  VARCHAR(128)    NOT NULL,
    access_jti          VARCHAR(64)     NOT NULL,
    device_id           VARCHAR(64),
    login_ip            VARCHAR(45),
    login_time          TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    expire_time         TIMESTAMP       NOT NULL,
    is_active           BOOLEAN         NOT NULL DEFAULT TRUE,

    CONSTRAINT fk_user_session_user FOREIGN KEY (user_id) REFERENCES sys_user (user_id)
        ON UPDATE CASCADE ON DELETE RESTRICT
);

CREATE UNIQUE INDEX uq_sys_user_session_user ON sys_user_session (user_id) WHERE is_active = TRUE;

COMMENT ON TABLE sys_user_session IS '用户登录会话，单用户仅保留一条活跃会话实现单设备登录';

-- ============================================================
-- 4.1 风险评估模块 RBAC 权限
-- ============================================================
-- 注意：menu:risk / api:risk:read 由 java-backend 启动时
-- AuthDataInitializer.seedPermissions() 统一写入，
-- 本节只建表，不重复插入，避免唯一约束冲突。

CREATE TABLE sys_token_blacklist (
    jti             VARCHAR(64)     PRIMARY KEY,
    user_id         INTEGER         NOT NULL,
    expire_time     TIMESTAMP       NOT NULL,
    create_time     TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_token_blacklist_expire ON sys_token_blacklist (expire_time);

CREATE TABLE sys_login_log (
    log_id          BIGSERIAL       PRIMARY KEY,
    user_id         INTEGER,
    user_name       VARCHAR(32)     NOT NULL,
    login_ip        VARCHAR(45),
    login_time      TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,
    success         BOOLEAN         NOT NULL,
    fail_reason     VARCHAR(128)
);

CREATE INDEX idx_login_log_user_time ON sys_login_log (user_name, login_time);

CREATE TABLE sys_role_change_log (
    log_id          BIGSERIAL       PRIMARY KEY,
    user_id         INTEGER         NOT NULL,
    old_role        SMALLINT        NOT NULL,
    new_role        SMALLINT        NOT NULL,
    operator_id     INTEGER         NOT NULL,
    effect_mode     SMALLINT        NOT NULL,
    change_time     TIMESTAMP       NOT NULL DEFAULT CURRENT_TIMESTAMP,

    CONSTRAINT chk_role_change_effect CHECK (effect_mode IN (1, 2))
);

COMMENT ON COLUMN sys_role_change_log.effect_mode IS '1=即时生效 2=下次登录生效';

-- ============================================================
-- 5. 分析层（中间）
-- ============================================================

CREATE TABLE dma_zone (
    zone_id             SERIAL          PRIMARY KEY,
    zone_name           VARCHAR(48)     NOT NULL,
    zone_code           VARCHAR(20)     NOT NULL,
    admin_user_id       INTEGER,
    zone_remark         TEXT,
    is_delete           BOOLEAN         NOT NULL DEFAULT FALSE,

    CONSTRAINT uq_dma_zone_zone_code UNIQUE (zone_code)
);

COMMENT ON TABLE  dma_zone IS 'DMA分区表（计算分析层）';
COMMENT ON COLUMN dma_zone.zone_code IS '水务国标编码，全局唯一';

CREATE TABLE pipe_device (
    device_id           VARCHAR(36)     PRIMARY KEY,
    device_name         VARCHAR(48),
    device_type         SMALLINT        NOT NULL,
    zone_id             INTEGER         NOT NULL,
    install_time        TIMESTAMP,
    device_status       BOOLEAN         NOT NULL DEFAULT FALSE,
    mqtt_clientid       VARCHAR(64)     NOT NULL,
    device_use          SMALLINT        NOT NULL DEFAULT 0,
    pipe_no             VARCHAR(16),
    is_delete           BOOLEAN         NOT NULL DEFAULT FALSE,

    CONSTRAINT uq_pipe_device_mqtt_clientid UNIQUE (mqtt_clientid),
    CONSTRAINT chk_pipe_device_type CHECK (device_type BETWEEN 1 AND 4),
    CONSTRAINT chk_pipe_device_use CHECK (device_use IN (0, 1, 2))
);

COMMENT ON TABLE  pipe_device IS '管网资产设备表（计算分析层）';
COMMENT ON COLUMN pipe_device.device_id IS 'UUID 格式主键';
COMMENT ON COLUMN pipe_device.device_name IS '设备友好名称，供台账与看板展示';
COMMENT ON COLUMN pipe_device.device_type IS '设备类型值域 1-4';
COMMENT ON COLUMN pipe_device.device_use IS '设备用途: 0=通用/未分类, 1=分区进水监测, 2=用水终端计量';
COMMENT ON COLUMN pipe_device.pipe_no IS '设备安装的管段编号（对应 pipe_topology.pipe_no），用于把流量/压力读数绑定到具体管段';

CREATE TABLE pipe_topology (
    pipe_id             SERIAL          PRIMARY KEY,
    pipe_no             VARCHAR(30)     NOT NULL,
    pipe_diameter       INTEGER,
    pipe_material       VARCHAR(20),
    zone_id             INTEGER         NOT NULL,
    pipe_geom           geometry(LineString, 4326),
    node_start          VARCHAR(36),
    node_end            VARCHAR(36)
);

CREATE INDEX idx_pipe_topology_geom ON pipe_topology USING GIST (pipe_geom);

COMMENT ON TABLE  pipe_topology IS '管网拓扑空间表（计算分析层）';
COMMENT ON COLUMN pipe_topology.pipe_geom IS 'WGS84 坐标系 LineString';

-- ============================================================
-- 5.1 风险评估模块表（分析层扩展）
-- ============================================================

-- DemoPipes' .prj assumes a local CRS, so we cannot tag this column as WGS84
-- or overlay it on a real basemap.
CREATE TABLE risk_pipe (
    pipe_id BIGINT PRIMARY KEY,
    pipe_no TEXT NOT NULL UNIQUE,
    road TEXT,
    material TEXT,
    diameter_mm NUMERIC,
    age_years NUMERIC,
    depth_m NUMERIC,
    pressure_mpa NUMERIC,
    flow_lps NUMERIC,
    velocity_ms NUMERIC,
    owner_name TEXT,
    geo_condition TEXT,
    road_type TEXT,
    traffic TEXT,
    building_density TEXT,
    facility TEXT,
    joint_type TEXT,
    install_type TEXT,
    original_risk NUMERIC,
    rule_score NUMERIC,
    risk_level TEXT,
    base_score NUMERIC,
    hydraulic_score NUMERIC,
    maintenance_score NUMERIC,
    environment_score NUMERIC,
    historical_accidents INTEGER,
    burst_2024_count INTEGER,
    source_attributes JSONB NOT NULL,
    -- EPSG:4490（CGCS2000 经纬度）：几何单源，前端直接按经纬度渲染（P1-10）
    geom geometry(LineString, 4490) NOT NULL
);
CREATE INDEX idx_risk_pipe_score ON risk_pipe (rule_score DESC);
CREATE INDEX idx_risk_pipe_level ON risk_pipe (risk_level);
CREATE INDEX idx_risk_pipe_geom ON risk_pipe USING GIST (geom);

CREATE TABLE risk_burst_event (
    event_no INTEGER PRIMARY KEY,
    pipe_id BIGINT NOT NULL REFERENCES risk_pipe(pipe_id),
    burst_date DATE NOT NULL,
    burst_time TEXT,
    road TEXT,
    material TEXT,
    diameter_mm NUMERIC,
    source_note TEXT
);
CREATE INDEX idx_risk_event_pipe ON risk_burst_event(pipe_id);

CREATE TABLE risk_import_audit (
    key TEXT PRIMARY KEY,
    value JSONB NOT NULL
);

COMMENT ON TABLE risk_pipe IS '管网风险评估管段表（演示数据由 _import_risk_data.py 导入）';
COMMENT ON TABLE risk_burst_event IS '管网历史爆管事件表';
COMMENT ON TABLE risk_import_audit IS '风险数据导入审计表';

-- ============================================================
-- 6. 采集层（底层时序）
-- ============================================================

CREATE TABLE device_flow_press (
    device_id           VARCHAR(36)     NOT NULL,
    collect_time        TIMESTAMP       NOT NULL,
    flow_value          NUMERIC(8, 2),
    press_value         NUMERIC(6, 2),
    data_source         SMALLINT,

    CONSTRAINT pk_device_flow_press PRIMARY KEY (device_id, collect_time),
    CONSTRAINT chk_device_flow_press_flow CHECK (
        flow_value IS NULL OR (flow_value >= 0 AND flow_value <= 500)
    ),
    CONSTRAINT chk_device_flow_press_press CHECK (
        press_value IS NULL OR (press_value >= 0 AND press_value <= 1.6)
    )
);

CREATE INDEX idx_device_flow_press_time ON device_flow_press (collect_time);

COMMENT ON TABLE  device_flow_press IS '压力流量时序表（原始采集层）';
COMMENT ON COLUMN device_flow_press.flow_value IS '流量值域 0-500 m3/h';
COMMENT ON COLUMN device_flow_press.press_value IS '压力值域 0-1.6 MPa';

CREATE TABLE device_noise_data (
    device_id           VARCHAR(36)     NOT NULL,
    collect_time        TIMESTAMP       NOT NULL,
    noise_freq          NUMERIC(5, 1),
    noise_db            NUMERIC(4, 1),
    raw_binary          BYTEA,

    CONSTRAINT pk_device_noise_data PRIMARY KEY (device_id, collect_time),
    CONSTRAINT chk_device_noise_freq CHECK (
        noise_freq IS NULL OR (noise_freq >= 20 AND noise_freq <= 2000)
    )
);

CREATE INDEX idx_device_noise_data_time ON device_noise_data (collect_time);

COMMENT ON TABLE  device_noise_data IS '声波噪声时序表（原始采集层）';
COMMENT ON COLUMN device_noise_data.noise_freq IS '声波频率值域 20-2000 Hz';
COMMENT ON COLUMN device_noise_data.raw_binary IS '原始二进制裸数据，不建索引';

-- ============================================================
-- 7. 外键（无级联删除）
-- ============================================================

ALTER TABLE dma_zone
    ADD CONSTRAINT fk_dma_zone_admin_user
        FOREIGN KEY (admin_user_id) REFERENCES sys_user (user_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE pipe_device
    ADD CONSTRAINT fk_pipe_device_zone
        FOREIGN KEY (zone_id) REFERENCES dma_zone (zone_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE pipe_topology
    ADD CONSTRAINT fk_pipe_topology_zone
        FOREIGN KEY (zone_id) REFERENCES dma_zone (zone_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE pipe_topology
    ADD CONSTRAINT fk_pipe_topology_node_start
        FOREIGN KEY (node_start) REFERENCES pipe_device (device_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE pipe_topology
    ADD CONSTRAINT fk_pipe_topology_node_end
        FOREIGN KEY (node_end) REFERENCES pipe_device (device_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE repair_order
    ADD CONSTRAINT fk_repair_order_assign_user
        FOREIGN KEY (assign_user_id) REFERENCES sys_user (user_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE repair_order
    ADD CONSTRAINT fk_repair_order_device
        FOREIGN KEY (device_id) REFERENCES pipe_device (device_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE repair_order_photo
    ADD CONSTRAINT fk_repair_order_photo_order
        FOREIGN KEY (order_id) REFERENCES repair_order (order_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE repair_order_photo
    ADD CONSTRAINT fk_repair_order_photo_user
        FOREIGN KEY (uploaded_by) REFERENCES sys_user (user_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE device_flow_press
    ADD CONSTRAINT fk_device_flow_press_device
        FOREIGN KEY (device_id) REFERENCES pipe_device (device_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

ALTER TABLE device_noise_data
    ADD CONSTRAINT fk_device_noise_data_device
        FOREIGN KEY (device_id) REFERENCES pipe_device (device_id)
        ON UPDATE CASCADE ON DELETE RESTRICT;

-- ============================================================
-- 8. TimescaleDB 超表与保留策略
-- ============================================================

DO $$ BEGIN IF EXISTS (SELECT 1 FROM pg_extension WHERE extname='timescaledb') THEN
PERFORM create_hypertable(
    'device_flow_press',
    'collect_time',
    chunk_time_interval => INTERVAL '1 day',
    if_not_exists => TRUE
);

PERFORM create_hypertable(
    'device_noise_data',
    'collect_time',
    chunk_time_interval => INTERVAL '1 day',
    if_not_exists => TRUE
);

PERFORM add_retention_policy(
    'device_flow_press',
    INTERVAL '90 days',
    if_not_exists => TRUE
);

PERFORM add_retention_policy(
    'device_noise_data',
    INTERVAL '30 days',
    if_not_exists => TRUE
);

END IF; END $$;

-- ============================================================
-- 9. 历史抢修工单回填（依赖 risk_burst_event 已有数据）
-- ============================================================
-- 若 risk_burst_event 为空（例如尚未运行 _import_risk_data.py），则跳过本段。
-- 本段幂等：重复执行不会重复插入。

DO $body$
DECLARE
    has_event BOOLEAN;
    inserted_count INTEGER := 0;
BEGIN
    SELECT EXISTS (SELECT 1 FROM risk_burst_event LIMIT 1) INTO has_event;
    IF NOT has_event THEN
        RAISE NOTICE 'risk_burst_event 为空，跳过历史抢修工单回填；执行 _import_risk_data.py 后再次运行本脚本';
        RETURN;
    END IF;

    -- Bypass FK checks for the lifetime of this transaction only;
    -- session_replication_role reverts to 'origin' on COMMIT/ROLLBACK.
    SET LOCAL session_replication_role = 'replica';

    WITH event_with_meta AS (
        SELECT
            e.event_no,
            e.pipe_id,
            e.burst_date,
            e.burst_time,
            e.road,
            rp.pipe_no,
            pt.zone_id,
            COALESCE(
                (SELECT pd.device_id
                   FROM pipe_device pd
                  WHERE pd.zone_id = pt.zone_id
                    AND pd.is_delete = FALSE
                  ORDER BY CASE pd.device_type
                                WHEN 1 THEN 0  -- pressure meter first
                                WHEN 4 THEN 1  -- flow meter
                                WHEN 2 THEN 2  -- noise logger
                                ELSE 3 END,
                           pd.install_time DESC NULLS LAST
                  LIMIT 1),
                'HIST-' || COALESCE(rp.pipe_no, e.pipe_id::TEXT)
            ) AS device_id,
            CASE
                WHEN rp.rule_score >= 75 THEN 3
                WHEN rp.rule_score >= 60 THEN 2
                WHEN rp.rule_score >= 45 THEN 2
                ELSE 1
            END AS leak_level,
            'History-Burst: ' || COALESCE(e.road, rp.road, 'unknown-road') ||
                COALESCE(' ' || e.burst_time, '') AS leak_location,
            jsonb_build_array(
                jsonb_build_object(
                    'pipeId', COALESCE(rp.pipe_no, e.pipe_id::TEXT),
                    'fromNode', '',
                    'toNode', '',
                    'score', 1.0,
                    'evidence', 'history-2024'
                )
            ) AS candidate_pipes,
            CASE
                WHEN e.burst_date IS NOT NULL AND e.burst_time IS NOT NULL
                     AND e.burst_time ~ '^[0-9]{1,2}:[0-9]{2}'
                    THEN (e.burst_date::TEXT || ' ' || e.burst_time)::TIMESTAMP
                WHEN e.burst_date IS NOT NULL
                    THEN e.burst_date::TIMESTAMP + INTERVAL '12 hours'
                ELSE NOW() - INTERVAL '1 year'
            END AS finish_time,
            CASE
                WHEN e.burst_date IS NOT NULL AND e.burst_time IS NOT NULL
                     AND e.burst_time ~ '^[0-9]{1,2}:[0-9]{2}'
                    THEN (e.burst_date::TEXT || ' ' || e.burst_time)::TIMESTAMP - INTERVAL '2 hours'
                WHEN e.burst_date IS NOT NULL
                    THEN e.burst_date::TIMESTAMP + INTERVAL '10 hours'
                ELSE NOW() - INTERVAL '1 year'
            END AS create_time
        FROM risk_burst_event e
        LEFT JOIN risk_pipe rp ON rp.pipe_id = e.pipe_id
        LEFT JOIN pipe_topology pt ON pt.pipe_no = rp.pipe_no
        WHERE e.event_no IS NOT NULL
    ),
    inserted AS (
        INSERT INTO repair_order (
            device_id, leak_level, leak_location, order_status,
            assign_user_id, create_time, finish_time, zone_id,
            event_type, confidence, evidence_type, model_version,
            candidate_pipes, is_delete
        )
        SELECT
            em.device_id,
            em.leak_level,
            em.leak_location,
            2 AS order_status,
            (SELECT user_id FROM sys_user
              WHERE user_role = 1
                AND is_delete = FALSE
                AND user_status = TRUE
              ORDER BY user_id LIMIT 1) AS assign_user_id,
            em.create_time,
            em.finish_time,
            em.zone_id,
            'BURST' AS event_type,
            0.95 AS confidence,
            'HISTORY_BACKFILL' AS evidence_type,
            'history-backfill-2024' AS model_version,
            jsonb_set(
                em.candidate_pipes,
                '{0,sourceEventNo}',
                to_jsonb(em.event_no),
                true
            ) AS candidate_pipes,
            FALSE
        FROM event_with_meta em
        WHERE NOT EXISTS (
            SELECT 1 FROM repair_order ro
            WHERE ro.candidate_pipes #>> '{0,sourceEventNo}' = em.event_no::TEXT
        )
        RETURNING 1
    )
    SELECT COUNT(*) INTO inserted_count FROM inserted;

    RAISE NOTICE '历史抢修工单回填完成，新增 % 条', inserted_count;
END $body$;

-- ============================================================
-- 10. 最终汇总（只读）
-- ============================================================
SELECT 'risk_pipe rows' AS table_name, COUNT(*) AS row_count FROM risk_pipe
UNION ALL
SELECT 'risk_burst_event rows', COUNT(*) FROM risk_burst_event
UNION ALL
SELECT 'repair_order rows (history backfill)', COUNT(*) FROM repair_order
 WHERE model_version = 'history-backfill-2024'
UNION ALL
SELECT 'repair_order rows (total)', COUNT(*) FROM repair_order;

-- ============================================================
-- 完成
-- ============================================================
DO $$
BEGIN
    RAISE NOTICE '========================================';
    RAISE NOTICE '数据库重建完成（21 张业务表：18 张核心 + 3 张 risk_*）';
    RAISE NOTICE '下一步：';
    RAISE NOTICE '  1) 启动 java-backend，AuthDataInitializer / IotDemoDataInitializer 自动种子化';
    RAISE NOTICE '  2) 运行 _import_risk_data.py 导入 risk_pipe / risk_burst_event 演示数据';
    RAISE NOTICE '  3) 再次执行本脚本可补齐历史抢修工单回填';
    RAISE NOTICE '首次启动管理员密码由环境变量配置';
    RAISE NOTICE '========================================';
END $$;
