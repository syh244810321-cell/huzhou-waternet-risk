-- =====================================================================
-- P1-10 几何单源：risk_pipe.geom 迁移到 EPSG:4490（CGCS2000 经纬度）
--
-- 现状：geom 为本地横轴墨卡托（CGCS2000_Local_Hechuan，SRID=0）：
--   +proj=tmerc +lat_0=30 +lon_0=106.25 +k=1 +x_0=0 +y_0=0
--   +ellps=GRS80 +units=m +no_defs
-- 目标：库内几何与烘焙 JSON 统一为 4490，前端不再需要 proj4 反算。
--
-- 幂等：已是 4490 时直接跳过；出现其它 SRID 时抛错，避免误转。
-- 执行：psql -h 127.0.0.1 -U postgres -d postgres -f db/p1_gis_geom_4490_migration.sql
-- =====================================================================
DO $$
DECLARE
  v_srid integer;
BEGIN
  SELECT ST_SRID(geom) INTO v_srid
  FROM risk_pipe
  WHERE geom IS NOT NULL
  LIMIT 1;

  IF v_srid IS NULL THEN
    RAISE NOTICE 'risk_pipe.geom 无有效几何，跳过迁移';
    RETURN;
  END IF;

  IF v_srid = 4490 THEN
    RAISE NOTICE 'risk_pipe.geom 已是 EPSG:4490，无需迁移';
    RETURN;
  END IF;

  IF v_srid <> 0 THEN
    RAISE EXCEPTION 'risk_pipe.geom 当前 SRID=%（仅支持 0 → 4490），请人工确认', v_srid;
  END IF;

  ALTER TABLE risk_pipe
    ALTER COLUMN geom TYPE geometry(LineString, 4490)
    USING ST_Transform(
      ST_SetSRID(geom, 0),
      '+proj=tmerc +lat_0=30 +lon_0=106.25 +k=1 +x_0=0 +y_0=0 +ellps=GRS80 +units=m +no_defs',
      4490
    );

  RAISE NOTICE 'risk_pipe.geom 已迁移：SRID 0 → 4490';
END
$$;

-- 校验：SRID 与样本坐标（经纬度量级）
SELECT ST_SRID(geom) AS srid, count(*) AS pipe_count
FROM risk_pipe
GROUP BY 1;

SELECT pipe_no,
       round(ST_X(ST_StartPoint(geom))::numeric, 6) AS lng,
       round(ST_Y(ST_StartPoint(geom))::numeric, 6) AS lat
FROM risk_pipe
WHERE geom IS NOT NULL
ORDER BY pipe_no
LIMIT 3;