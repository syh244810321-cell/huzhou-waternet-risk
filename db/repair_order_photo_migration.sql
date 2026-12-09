-- 现场影像证据增量迁移（已有数据库执行一次即可）
-- 该脚本不删除既有工单和照片。

CREATE TABLE IF NOT EXISTS repair_order_photo (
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

CREATE INDEX IF NOT EXISTS idx_repair_order_photo_order_stage
    ON repair_order_photo (order_id, photo_stage, uploaded_at DESC);
CREATE INDEX IF NOT EXISTS idx_repair_order_photo_sha256
    ON repair_order_photo (sha256);
CREATE INDEX IF NOT EXISTS idx_repair_order_photo_phash
    ON repair_order_photo (perceptual_hash);

DO $$
BEGIN
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_repair_order_photo_order') THEN
        ALTER TABLE repair_order_photo
            ADD CONSTRAINT fk_repair_order_photo_order
                FOREIGN KEY (order_id) REFERENCES repair_order (order_id)
                ON UPDATE CASCADE ON DELETE RESTRICT;
    END IF;
    IF NOT EXISTS (SELECT 1 FROM pg_constraint WHERE conname = 'fk_repair_order_photo_user') THEN
        ALTER TABLE repair_order_photo
            ADD CONSTRAINT fk_repair_order_photo_user
                FOREIGN KEY (uploaded_by) REFERENCES sys_user (user_id)
                ON UPDATE CASCADE ON DELETE RESTRICT;
    END IF;
END $$;
