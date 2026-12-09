package com.waternet.backend.gis.geometry;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.common.BusinessException;
import com.waternet.backend.common.ErrorCode;
import com.waternet.backend.gis.geometry.dto.PipeCreateRequest;
import com.waternet.backend.gis.geometry.dto.PipeCreateResult;
import com.waternet.backend.gis.geometry.dto.PipeCreateSegment;
import com.waternet.backend.gis.geometry.dto.PipeGeometryResetRequest;
import com.waternet.backend.gis.geometry.dto.PipeGeometryRollbackRequest;
import com.waternet.backend.gis.geometry.dto.PipeGeometryUpdateRequest;
import com.waternet.backend.gis.geometry.dto.PipeMergeRequest;
import com.waternet.backend.gis.geometry.dto.PipeSplitRequest;
import com.waternet.backend.risk.RiskBulkScoringService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * P2-5 GIS 几何编辑（路线图 P2-5 / 改进设计 D8）。
 *
 * <p>支持三种写入：拖动顶点改线、在指定点打断成两条、合并两条首尾相接的管段。
 * 几何唯一真源为 {@code risk_pipe.geom}（EPSG:4490），每次写入都留 {@code pipe_geom_revision} 审计；
 * 打断/合并会改变管段清单，完成后重算风险快照，避免列表仍显示已合并管段。</p>
 *
 * <p>前端地图读的是烘焙 GeoJSON，写库后需要重跑 {@code db/export_pipe_geojson.py} 才会在新会话中生效，
 * 接口返回 {@code bakedGeojsonStale=true} 供页面提示。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PipeGeometryService {

    /** 视为“端点相接”的距离阈值（米） */
    private static final double CONNECT_TOLERANCE_M = 1.0;
    /** 允许的最短管段长度（米） */
    private static final double MIN_PIPE_LENGTH_M = 0.2;

    /** 重复顶点判定阈值（米） */
    private static final double DUPLICATE_VERTEX_M = 0.05;
    /** 新增管道时相邻落点的最小间距（米），低于该值视为重复点 */
    private static final double MIN_DRAW_DISTANCE_M = 1.0;
    /** 新增管道时最多允许绘制的折点数 */
    private static final int MAX_CREATE_POINTS = 100;
    /**
     * 新增段起点附近（米）的管段视为节点处交叠，不判为穿越：
     * 老数据里常有两条紧贴/重复管段，从端点向外绘制会被误拦。前端同值。
     */
    private static final double NODE_CROSS_TOLERANCE_M = 3.0;
    /** 分段相交判定的叉积零值容差（经纬度） */
    private static final double SEGMENT_EPSILON = 1e-10;
    private static final int REASON_MAX_LENGTH = 200;
    private static final int REVISION_LIMIT = 20;
    private static final int MAX_VERTICES = 500;
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 库内管材中文名 → 前端配色用的英文规范名，与 db/export_pipe_geojson.py 保持一致 */
    private static final Map<String, String> MATERIAL_EN = Map.of(
            "球墨铸铁", "Ductile Iron", "钢管", "Steel", "PE管", "PE", "UPVC管", "UPVC",
            "铸铁管", "Cast Iron", "自应力管", "Self-stressing", "金属管", "Metal");

    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final RiskBulkScoringService bulkScoring;

    /** 单管几何详情：坐标、拓扑连通性、邻近管段、修订历史。 */
    public Map<String, Object> detail(String pipeNo) {
        return detailOf(loadGeom(pipeNo));
    }

    /** 拖动顶点后保存整条线。 */
    @Transactional
    public Map<String, Object> updateGeometry(String pipeNo, PipeGeometryUpdateRequest request) {
        String reason = requireReason(request == null ? null : request.getReason());
        List<double[]> coordinates = normalizeCoordinates(request == null ? null : request.getCoordinates());
        PipeGeom before = loadGeom(pipeNo);
        String wkt = toWkt(coordinates);

        Measure measure = measure(wkt);
        if (!measure.valid()) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "几何非法：" + measure.invalidReason());
        }
        if (measure.lengthM() < MIN_PIPE_LENGTH_M) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "管段长度不足 0.2 米，请检查顶点");
        }

        jdbc.update("UPDATE risk_pipe SET geom = ST_GeomFromText(?, 4490) WHERE pipe_no = ?", wkt, pipeNo);
        insertRevision(before.pipeNo(), before.pipeId(), "edit", null, before.wkt(), wkt,
                before.lengthM(), measure.lengthM(), reason);

        Map<String, Object> data = detailOf(loadGeom(pipeNo));
        data.put("bakedGeojsonStale", true);
        data.put("message", "几何已写库；页面已按新坐标刷新，重新烘焙 GeoJSON 后新会话生效");
        log.info("管段几何已更新: pipeNo={}, points={}, length={}m, operator={}",
                pipeNo, coordinates.size(), round2(measure.lengthM()), currentOperator());
        return data;
    }

    /**
     * 按“距端点的米数”打断：默认前段（起点侧）保留原管段号，后段（终点侧）使用新管段号；
     * {@code swapNames=true} 时对调，新管段号给前段、原管段号留给后段。
     */
    @Transactional
    public Map<String, Object> split(String pipeNo, PipeSplitRequest request) {
        String reason = requireReason(request == null ? null : request.getReason());
        String newPipeNo = requireNewPipeNo(pipeNo, request == null ? null : request.getNewPipeNo());
        boolean fromEnd = request != null && Boolean.TRUE.equals(request.getFromEnd());
        boolean swapNames = request != null && Boolean.TRUE.equals(request.getSwapNames());

        PipeGeom before = loadGeom(pipeNo);
        double totalM = before.lengthM();
        if (totalM < MIN_PIPE_LENGTH_M * 2) {
            throw new BusinessException(ErrorCode.GEOM_SPLIT_POINT_INVALID, "管段太短，无法打断");
        }
        double limitM = totalM - MIN_PIPE_LENGTH_M;
        double distanceM = requireDistance(request == null ? null : request.getDistanceM());
        if (distanceM < MIN_PIPE_LENGTH_M || distanceM > limitM) {
            throw new BusinessException(ErrorCode.GEOM_SPLIT_POINT_INVALID, String.format(Locale.ROOT,
                    "打断距离需在 %.1f ~ %.1f 米之间（管段全长 %.1f 米）",
                    MIN_PIPE_LENGTH_M, limitM, totalM));
        }

        // 先按米数在 geography 上取点，再转回几何比例，保证按米精确而不是按屏幕点选
        double fracFromStart = fromEnd ? 1.0 - distanceM / totalM : distanceM / totalM;
        Double frac = jdbc.queryForObject("""
                SELECT ST_LineLocatePoint(geom, ST_SetSRID(ST_LineInterpolatePoint(geom::geography, ?)::geometry, 4490))
                FROM risk_pipe WHERE pipe_no = ?
                """, Double.class, fracFromStart, pipeNo);
        if (frac == null || frac <= 0 || frac >= 1) {
            throw new BusinessException(ErrorCode.GEOM_SPLIT_POINT_INVALID, "打断位置不合法，请调整距离");
        }

        Map<String, Object> parts = jdbc.queryForMap("""
                SELECT ST_AsText(ST_LineSubstring(geom, 0, ?)) AS first_wkt,
                       ST_AsText(ST_LineSubstring(geom, ?, 1)) AS second_wkt,
                       ST_Length(ST_LineSubstring(geom, 0, ?)::geography) AS first_len,
                       ST_Length(ST_LineSubstring(geom, ?, 1)::geography) AS second_len
                FROM risk_pipe WHERE pipe_no = ?
                """, frac, frac, frac, frac, pipeNo);
        String firstWkt = (String) parts.get("first_wkt");
        String secondWkt = (String) parts.get("second_wkt");
        double firstLen = ((Number) parts.get("first_len")).doubleValue();
        double secondLen = ((Number) parts.get("second_len")).doubleValue();
        if (firstLen < MIN_PIPE_LENGTH_M || secondLen < MIN_PIPE_LENGTH_M) {
            throw new BusinessException(ErrorCode.GEOM_SPLIT_POINT_INVALID, "打断后存在过短的管段，请调整打断距离");
        }

        // 默认：前段保留原号、后段用新号；swapNames 时对调
        String keptWkt = swapNames ? secondWkt : firstWkt;
        String createdWkt = swapNames ? firstWkt : secondWkt;
        double keptLen = swapNames ? secondLen : firstLen;
        double createdLen = swapNames ? firstLen : secondLen;
        String keptSide = swapNames ? "end" : "start";
        String createdSide = swapNames ? "start" : "end";

        Long newPipeId = jdbc.queryForObject("""
                INSERT INTO risk_pipe (pipe_id, pipe_no, road, material, diameter_mm, age_years, depth_m,
                    pressure_mpa, flow_lps, velocity_ms, owner_name, geo_condition, road_type, traffic,
                    building_density, facility, joint_type, install_type, original_risk, rule_score,
                    risk_level, base_score, hydraulic_score, maintenance_score, environment_score,
                    historical_accidents, burst_2024_count, source_attributes, install_year, geom)
                SELECT (SELECT COALESCE(MAX(pipe_id), 0) + 1 FROM risk_pipe), ?, road, material, diameter_mm,
                    age_years, depth_m, pressure_mpa, flow_lps, velocity_ms, owner_name, geo_condition,
                    road_type, traffic, building_density, facility, joint_type, install_type, original_risk,
                    rule_score, risk_level, base_score, hydraulic_score, maintenance_score, environment_score,
                    historical_accidents, burst_2024_count, source_attributes, install_year,
                    ST_GeomFromText(?, 4490)
                FROM risk_pipe WHERE pipe_no = ?
                RETURNING pipe_id
                """, Long.class, newPipeNo, createdWkt, pipeNo);
        jdbc.update("UPDATE risk_pipe SET geom = ST_GeomFromText(?, 4490) WHERE pipe_no = ?", keptWkt, pipeNo);

        insertRevision(before.pipeNo(), before.pipeId(), "split", newPipeNo, before.wkt(), keptWkt,
                before.lengthM(), keptLen, reason);
        insertRevision(newPipeNo, newPipeId, "split", before.pipeNo(), null, createdWkt, null, createdLen, reason);

        refreshRiskSnapshot();

        Map<String, Object> kept = new LinkedHashMap<>();
        kept.put("pipeNo", pipeNo);
        kept.put("pipeId", before.pipeId());
        kept.put("lengthM", round2(keptLen));
        kept.put("side", keptSide);
        kept.put("coordinates", coordinatesOf(loadGeom(pipeNo)));
        Map<String, Object> created = new LinkedHashMap<>();
        created.put("pipeNo", newPipeNo);
        created.put("pipeId", newPipeId);
        created.put("lengthM", round2(createdLen));
        created.put("side", createdSide);
        created.put("coordinates", coordinatesOf(loadGeom(newPipeNo)));

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("kept", kept);
        data.put("created", created);
        data.put("totalLengthM", round2(totalM));
        data.put("distanceM", round2(distanceM));
        data.put("fromEnd", fromEnd);
        data.put("swapNames", swapNames);
        data.put("topology", topology(pipeNo));
        data.put("bakedGeojsonStale", true);
        data.put("message", String.format(Locale.ROOT,
                "已按距%s %.1f 米打断：%s保留原管段号，%s使用新管段号 %s",
                fromEnd ? "终点" : "起点", distanceM,
                swapNames ? "后段" : "前段", swapNames ? "前段" : "后段", newPipeNo));
        log.info("管段已打断: pipeNo={}, newPipeNo={}, distanceM={}, fromEnd={}, swapNames={}, operator={}",
                pipeNo, newPipeNo, round2(distanceM), fromEnd, swapNames, currentOperator());
        return data;
    }

    /** 合并两条首尾相接的管段：保留当前管段，删除被并入管段。 */
    @Transactional
    public Map<String, Object> merge(String pipeNo, PipeMergeRequest request) {
        String reason = requireReason(request == null ? null : request.getReason());
        String absorbPipeNo = request == null || request.getAbsorbPipeNo() == null
                ? "" : request.getAbsorbPipeNo().trim();
        if (absorbPipeNo.isEmpty() || absorbPipeNo.equals(pipeNo)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请选择另一条不同的管段进行合并");
        }

        PipeGeom kept = loadGeom(pipeNo);
        PipeGeom absorbed = loadGeom(absorbPipeNo);

        Double gap = jdbc.queryForObject("""
                SELECT ST_Distance(a.geom::geography, b.geom::geography)
                FROM risk_pipe a, risk_pipe b
                WHERE a.pipe_no = ? AND b.pipe_no = ?
                """, Double.class, pipeNo, absorbPipeNo);
        if (gap == null || gap > CONNECT_TOLERANCE_M) {
            throw new BusinessException(ErrorCode.GEOM_MERGE_NOT_CONNECTED,
                    String.format(Locale.ROOT, "两条管段相距 %.1f 米，超过 %d 米容差", gap == null ? 0 : gap,
                            (int) CONNECT_TOLERANCE_M));
        }

        List<String> blockers = blockersOf(absorbed);
        if (!blockers.isEmpty()) {
            throw new BusinessException(ErrorCode.GEOM_MERGE_HAS_RECORDS,
                    "被并入管段存在业务记录（" + String.join("、", blockers) + "），请改用打断或保留两条");
        }

        Map<String, Object> merged = jdbc.queryForMap("""
                SELECT GeometryType(ST_LineMerge(ST_Collect(a.geom, b.geom))) AS gtype,
                       ST_AsText(ST_LineMerge(ST_Collect(a.geom, b.geom))) AS wkt,
                       ST_Length(ST_LineMerge(ST_Collect(a.geom, b.geom))::geography) AS length_m
                FROM risk_pipe a, risk_pipe b
                WHERE a.pipe_no = ? AND b.pipe_no = ?
                """, pipeNo, absorbPipeNo);
        if (!"LINESTRING".equalsIgnoreCase(String.valueOf(merged.get("gtype")))) {
            throw new BusinessException(ErrorCode.GEOM_MERGE_INVALID_RESULT);
        }
        String mergedWkt = (String) merged.get("wkt");
        double mergedLen = ((Number) merged.get("length_m")).doubleValue();

        String absorbedSnapshot = jdbc.queryForObject(
                "SELECT to_jsonb(t)::text FROM risk_pipe t WHERE pipe_id = ?", String.class, absorbed.pipeId());

        jdbc.update("UPDATE risk_pipe SET geom = ST_GeomFromText(?, 4490) WHERE pipe_no = ?", mergedWkt, pipeNo);
        jdbc.update("DELETE FROM risk_pipe WHERE pipe_no = ?", absorbPipeNo);

        insertRevision(kept.pipeNo(), kept.pipeId(), "merge", absorbPipeNo, kept.wkt(), mergedWkt,
                kept.lengthM(), mergedLen, reason, absorbedSnapshot);
        insertRevision(absorbed.pipeNo(), absorbed.pipeId(), "merge", pipeNo, absorbed.wkt(), null,
                absorbed.lengthM(), null, reason);

        refreshRiskSnapshot();

        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipeNo", pipeNo);
        data.put("coordinates", coordinatesOf(loadGeom(pipeNo)));
        data.put("lengthM", round2(mergedLen));
        data.put("removedPipeNo", absorbPipeNo);
        data.put("topology", topology(pipeNo));
        data.put("bakedGeojsonStale", true);
        data.put("message", "已合并为一条管段，并按新管段清单重算风险快照");
        log.info("管段已合并: keep={}, absorb={}, operator={}", pipeNo, absorbPipeNo, currentOperator());
        return data;
    }

    // ── 内部实现 ──────────────────────────────────────────────────────

    /**
     * 回退到指定修订记录“修改前”的状态。
     *
     * <p>拖动/回退：只还原几何；打断：还原原管段几何并删除新建管段；
     * 新增：删除该批新增的全部管段；合并：还原保留管段几何并按快照还原被并入管段。
     * 回退本身也写一条 rollback 修订，保证历史可追溯。</p>
     */
    @Transactional
    public Map<String, Object> rollback(String pipeNo, PipeGeometryRollbackRequest request) {
        String reason = requireReason(request == null ? null : request.getReason());
        Long revisionId = request == null ? null : request.getRevisionId();
        if (revisionId == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请选择要回退的版本");
        }
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT action, related_pipe_no, ST_AsText(old_geom) AS old_wkt,
                       row_snapshot::text AS snapshot
                FROM pipe_geom_revision
                WHERE id = ? AND pipe_no = ?
                """, revisionId, pipeNo);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "修订记录不存在或不属于该管段");
        }
        String action = String.valueOf(rows.get(0).get("action"));
        String targetWkt = (String) rows.get(0).get("old_wkt");
        String snapshot = (String) rows.get(0).get("snapshot");
        String relatedPipeNo = (String) rows.get(0).get("related_pipe_no");

        PipeGeom before = loadGeom(pipeNo);
        List<String> removedPipeNos = new ArrayList<>();
        List<Map<String, Object>> restoredPipes = new ArrayList<>();
        Measure target;
        String message;

        switch (action) {
            case "edit", "rollback" -> {
                target = requireTargetGeom(targetWkt);
                applyGeom(pipeNo, targetWkt);
                message = "已回退到版本 #" + revisionId + " 修改前的几何，并记录本次回退";
            }
            case "split" -> {
                target = requireTargetGeom(targetWkt);
                applyGeom(pipeNo, targetWkt);
                removePipe(relatedPipeNo, removedPipeNos);
                refreshRiskSnapshot();
                message = "已撤销打断：恢复原管段几何"
                        + (removedPipeNos.isEmpty() ? "" : "，并删除新建管段 " + String.join("、", removedPipeNos));
            }
            case "create" -> {
                List<String> createdPipeNos = createdPipeNos(snapshot);
                if (createdPipeNos.isEmpty()) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST, "该新增记录缺少快照，无法一键回退");
                }
                for (String createdPipeNo : createdPipeNos) {
                    removePipe(createdPipeNo, removedPipeNos);
                }
                if (removedPipeNos.isEmpty()) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST, "该批新增管段已不存在，无需回退");
                }
                targetWkt = before.wkt();
                target = new Measure(before.lengthM(), before.valid(), before.invalidReason());
                refreshRiskSnapshot();
                message = "已撤销新增管道：删除 " + String.join("、", removedPipeNos);
            }
            case "merge" -> {
                target = requireTargetGeom(targetWkt);
                if (snapshot == null || snapshot.isBlank()) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST,
                            "该合并记录缺少被并入管段快照，无法一键回退");
                }
                applyGeom(pipeNo, targetWkt);
                String restoredPipeNo = reinsertPipe(snapshot);
                restoredPipes.add(featureOf(restoredPipeNo));
                refreshRiskSnapshot();
                message = "已撤销合并：恢复原管段几何，并还原被并入管段 " + restoredPipeNo;
            }
            default -> throw new BusinessException(ErrorCode.BAD_REQUEST, "该修订类型暂不支持回退");
        }

        insertRevision(before.pipeNo(), before.pipeId(), "rollback", relatedPipeNo,
                before.wkt(), targetWkt, before.lengthM(), target.lengthM(), reason);

        Map<String, Object> data = detailOf(loadGeom(pipeNo));
        data.put("removedPipeNos", removedPipeNos);
        data.put("restoredPipes", restoredPipes);
        data.put("bakedGeojsonStale", true);
        data.put("message", message);
        log.info("管段几何已回退: pipeNo={}, revisionId={}, action={}, removed={}, restored={}, operator={}",
                pipeNo, revisionId, action, removedPipeNos, restoredPipes.size(), currentOperator());
        return data;
    }

    /**
     * 一键还原地图（开发阶段辅助）：把 risk_pipe 恢复为基线快照。
     *
     * <p>先删除基线之外的新增管段，再整行还原已存在管段的属性与几何，最后补回被合并删除的管段；
     * 同时清空几何修订历史并重算风险快照。基线为空时先把当前库记录为基线，本次不做改动。</p>
     */
    @Transactional
    public Map<String, Object> resetAll(PipeGeometryResetRequest request) {
        String reason = requireReason(request == null ? null : request.getReason());
        // 重建数据库后基线表可能不存在：先建好，随后按“基线为空”记录当前库
        jdbc.execute("""
                CREATE TABLE IF NOT EXISTS risk_pipe_baseline (
                    pipe_id BIGINT PRIMARY KEY,
                    row_data JSONB NOT NULL,
                    captured_at TIMESTAMP NOT NULL DEFAULT now()
                )
                """);

        Long baseline = jdbc.queryForObject("SELECT count(*) FROM risk_pipe_baseline", Long.class);
        if (baseline == null || baseline == 0) {
            jdbc.update("""
                    INSERT INTO risk_pipe_baseline (pipe_id, row_data)
                    SELECT t.pipe_id, to_jsonb(t) FROM risk_pipe t
                    """);
            Long captured = jdbc.queryForObject("SELECT count(*) FROM risk_pipe_baseline", Long.class);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("initialized", true);
            data.put("baselinePipes", captured);
            data.put("totalPipes", countPipes());
            data.put("message", "基线尚未建立，已把当前 " + captured + " 段管段记录为基线；再次点击即可还原");
            log.info("一键还原地图：基线为空，已记录基线 baseline={}, operator={}", captured, currentOperator());
            return data;
        }

        // 新增管段可能被爆管记录引用，先清掉它们的记录，否则外键会阻止删除
        jdbc.update("DELETE FROM risk_burst_event WHERE pipe_id NOT IN (SELECT pipe_id FROM risk_pipe_baseline)");
        int removed = jdbc.update(
                "DELETE FROM risk_pipe WHERE pipe_id NOT IN (SELECT pipe_id FROM risk_pipe_baseline)");

        // 已存在管段整行还原；列清单取自 information_schema，避免后续加列时漏还原
        List<String> columns = jdbc.queryForList("""
                SELECT column_name FROM information_schema.columns
                WHERE table_schema = 'public' AND table_name = 'risk_pipe'
                ORDER BY ordinal_position
                """, String.class);
        String setClause = columns.stream().map(column -> column + " = r." + column)
                .collect(Collectors.joining(", "));
        int updated = jdbc.update("UPDATE risk_pipe p SET " + setClause
                + " FROM (SELECT (jsonb_populate_record(NULL::risk_pipe, row_data)).*"
                + " FROM risk_pipe_baseline) r WHERE p.pipe_id = r.pipe_id");
        // 被合并删除的基线管段补回
        int restored = jdbc.update("""
                INSERT INTO risk_pipe
                SELECT (jsonb_populate_record(NULL::risk_pipe, b.row_data)).*
                FROM risk_pipe_baseline b
                WHERE NOT EXISTS (SELECT 1 FROM risk_pipe p WHERE p.pipe_id = b.pipe_id)
                """);
        int cleared = jdbc.update("DELETE FROM pipe_geom_revision");
        refreshRiskSnapshot();

        int total = countPipes();
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("initialized", false);
        data.put("baselinePipes", baseline);
        data.put("removedPipes", removed);
        data.put("restoredPipes", restored);
        data.put("updatedPipes", updated);
        data.put("clearedRevisions", cleared);
        data.put("totalPipes", total);
        data.put("message", "已还原到初始基线：删除新增 " + removed + " 段、补回 " + restored
                + " 段、还原 " + updated + " 段属性/几何，现存 " + total + " 段");
        log.info("一键还原地图完成: reason={}, removed={}, restored={}, updated={}, total={}, operator={}",
                reason, removed, restored, updated, total, currentOperator());
        return data;
    }

    private int countPipes() {
        Integer count = jdbc.queryForObject("SELECT count(*) FROM risk_pipe", Integer.class);
        return count == null ? 0 : count;
    }

    private Measure requireTargetGeom(String targetWkt) {
        if (targetWkt == null) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "该版本没有可回退的几何");
        }
        Measure measure = measure(targetWkt);
        if (!measure.valid()) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "回退目标几何非法：" + measure.invalidReason());
        }
        if (measure.lengthM() < MIN_PIPE_LENGTH_M) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "回退目标长度不足 0.2 米");
        }
        return measure;
    }

    private void applyGeom(String pipeNo, String wkt) {
        jdbc.update("UPDATE risk_pipe SET geom = ST_GeomFromText(?, 4490) WHERE pipe_no = ?", wkt, pipeNo);
    }

    /** 回退时删除管段：存在业务记录时拒绝，避免把有台账的管段删掉。 */
    private void removePipe(String pipeNo, List<String> removed) {
        if (pipeNo == null || pipeNo.isBlank()) {
            return;
        }
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT pipe_id FROM risk_pipe WHERE pipe_no = ?", pipeNo);
        if (rows.isEmpty()) {
            return;
        }
        long pipeId = ((Number) rows.get(0).get("pipe_id")).longValue();
        List<String> blockers = blockersOfPipe(pipeNo, pipeId);
        if (!blockers.isEmpty()) {
            throw new BusinessException(ErrorCode.GEOM_MERGE_HAS_RECORDS,
                    "管段 " + pipeNo + " 存在业务记录（" + String.join("、", blockers) + "），无法回退删除");
        }
        jdbc.update("DELETE FROM risk_pipe WHERE pipe_no = ?", pipeNo);
        removed.add(pipeNo);
    }

    private List<String> createdPipeNos(String snapshotJson) {
        List<String> result = new ArrayList<>();
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return result;
        }
        try {
            JsonNode root = objectMapper.readTree(snapshotJson);
            JsonNode array = root.get("createdPipeNos");
            if (array != null && array.isArray()) {
                for (JsonNode node : array) {
                    if (node.isTextual()) {
                        result.add(node.asText());
                    }
                }
            }
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "新增记录快照解析失败");
        }
        return result;
    }

    /** 合并回退：按快照把被并入管段整行重新插回 risk_pipe。 */
    private String reinsertPipe(String snapshotJson) {
        Map<String, Object> row;
        try {
            row = jdbc.queryForMap(
                    "SELECT pipe_no FROM jsonb_populate_record(NULL::risk_pipe, CAST(? AS jsonb))", snapshotJson);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "合并快照解析失败，无法还原被并入管段");
        }
        jdbc.update("""
                INSERT INTO risk_pipe
                SELECT (jsonb_populate_record(NULL::risk_pipe, CAST(? AS jsonb))).*
                ON CONFLICT (pipe_id) DO NOTHING
                """, snapshotJson);
        return (String) row.get("pipe_no");
    }

    /** 回退后同步给前端的地图要素（属性键与烘焙 GeoJSON 保持一致）。 */
    private Map<String, Object> featureOf(String pipeNo) {
        PipeGeom row = loadGeom(pipeNo);
        Map<String, Object> feature = new LinkedHashMap<>();
        feature.put("pipeNo", row.pipeNo());
        feature.put("pipeId", row.pipeId());
        feature.put("coordinates", parseCoordinates(row.geojson()));
        feature.put("properties", mapProperties(pipeNo));
        return feature;
    }

    private Map<String, Object> mapProperties(String pipeNo) {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT pipe_id, pipe_no, road, material, diameter_mm, age_years, install_year, depth_m,
                       pressure_mpa, flow_lps, velocity_ms, owner_name, geo_condition, road_type, traffic,
                       building_density, facility, joint_type, install_type, original_risk, rule_score,
                       risk_level, historical_accidents,
                       COALESCE(source_attributes, '{}'::jsonb)::text AS source_attributes
                FROM risk_pipe WHERE pipe_no = ?
                """, pipeNo);
        JsonNode src;
        try {
            src = objectMapper.readTree(String.valueOf(row.get("source_attributes")));
        } catch (Exception e) {
            src = objectMapper.createObjectNode();
        }
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("id", row.get("pipe_id"));
        props.put("bh", row.get("pipe_no"));
        props.put("diameter", numberOrNull(row.get("diameter_mm")));
        props.put("pipeAge", numberOrNull(row.get("age_years")));
        props.put("installYear", row.get("install_year") == null ? "" : String.valueOf(row.get("install_year")));
        Double flow = numberOrNull(row.get("flow_lps"));
        props.put("flow", flow == null ? null : Math.round(flow * 3.6 * 100.0) / 100.0);
        props.put("pressure", numberOrNull(row.get("pressure_mpa")));
        props.put("velocity", numberOrNull(row.get("velocity_ms")));
        props.put("opsStatus", textOrNull(src.get("OPSST")));
        props.put("inspectFreq", src.hasNonNull("INSPF") ? src.get("INSPF").asDouble() : null);
        props.put("lastInspect", textOrNull(src.get("LSTINSP")));
        props.put("roadName", textOrNull(row.get("road")));
        props.put("surfaceType", textOrNull(src.get("LMX")));
        props.put("roadType", textOrNull(row.get("road_type")));
        String materialCn = textOrNull(row.get("material"));
        props.put("material", materialCn == null ? null : MATERIAL_EN.getOrDefault(materialCn, materialCn));
        props.put("materialCN", materialCn);
        props.put("jointType", textOrNull(row.get("joint_type")));
        Double depth = numberOrNull(row.get("depth_m"));
        boolean depthEstimated = depth == null || depth <= 0;
        props.put("buryDepth", depthEstimated ? null : depth);
        props.put("depthEstimated", depthEstimated);
        props.put("geo", textOrNull(row.get("geo_condition")));
        props.put("traffic", textOrNull(row.get("traffic")));
        props.put("bldDensity", textOrNull(row.get("building_density")));
        props.put("accidentCount", intOrNull(row.get("historical_accidents")));
        props.put("repairCount", src.hasNonNull("REPCO2") ? src.get("REPCO2").asInt() : null);
        props.put("renYear", src.hasNonNull("RENYR") ? src.get("RENYR").asInt() : null);
        props.put("risk", numberOrNull(row.get("rule_score")));
        props.put("riskLevel", textOrNull(row.get("risk_level")));
        props.put("originalRisk", numberOrNull(row.get("original_risk")));
        props.put("installType", textOrNull(row.get("install_type")));
        props.put("surrounding", textOrNull(row.get("facility")));
        props.put("owner", textOrNull(row.get("owner_name")));
        return props;
    }

    private static String textOrNull(Object value) {
        if (value == null) return null;
        if (value instanceof JsonNode node) return node.isNull() ? null : node.asText();
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    private static Integer intOrNull(Object value) {
        return value instanceof Number number ? number.intValue() : null;
    }

    /**
     * 新增管道：从锚点管段的一端出发，把连续绘制的折点拆成多条“两点一段”的新管段。
     *
     * <p>一条管段只有两个端点，因此 N 个新折点会生成 N 条管段；属性复制锚点管段，
     * 材质/管径/压力/埋深可由入参覆盖。任一段校验或插入失败整批回滚。</p>
     */
    @Transactional
    public PipeCreateResult create(String pipeNo, PipeCreateRequest request) {
        String reason = requireReason(request == null ? null : request.getReason());
        String anchorEnd = request == null || request.getAnchorEnd() == null
                ? "" : request.getAnchorEnd().trim().toLowerCase(Locale.ROOT);
        if (!"start".equals(anchorEnd) && !"end".equals(anchorEnd)) {
            throw new BusinessException(ErrorCode.GEOM_CREATE_ENDPOINT_INVALID,
                    "请选择锚点管段的起点或终点作为绘制起点");
        }
        PipeGeom anchor = loadGeom(pipeNo);
        List<double[]> anchorCoordinates = parseCoordinates(anchor.geojson());
        if (anchorCoordinates.size() < 2) {
            throw new BusinessException(ErrorCode.GEOM_CREATE_ENDPOINT_INVALID, "锚点管段几何不完整，无法新增");
        }
        List<double[]> newPoints = normalizeCreatePoints(request == null ? null : request.getPoints());
        double[] anchorPoint = "start".equals(anchorEnd)
                ? anchorCoordinates.get(0)
                : anchorCoordinates.get(anchorCoordinates.size() - 1);

        List<double[]> path = new ArrayList<>(newPoints.size() + 1);
        path.add(new double[]{anchorPoint[0], anchorPoint[1]});
        path.addAll(newPoints);

        for (int i = 1; i < path.size(); i++) {
            double gap = haversineMeters(path.get(i - 1)[1], path.get(i - 1)[0],
                    path.get(i)[1], path.get(i)[0]);
            if (gap < MIN_DRAW_DISTANCE_M) {
                throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID, "距离过短，可能为重复点，请重新确认");
            }
        }

        int segmentCount = path.size() - 1;
        List<String> segmentWkts = new ArrayList<>(segmentCount);
        List<Double> segmentLengths = new ArrayList<>(segmentCount);
        double totalLengthM = 0;
        for (int i = 0; i < segmentCount; i++) {
            String wkt = toWkt(List.of(path.get(i), path.get(i + 1)));
            Measure measure = measure(wkt);
            if (!measure.valid()) {
                throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID,
                        "第 " + (i + 1) + " 段几何非法：" + measure.invalidReason());
            }
            if (measure.lengthM() < MIN_PIPE_LENGTH_M) {
                throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID,
                        "第 " + (i + 1) + " 段长度不足 0.2 米，请调整绘制位置");
            }
            segmentWkts.add(wkt);
            segmentLengths.add(measure.lengthM());
            totalLengthM += measure.lengthM();
        }

        if (selfIntersects(path)) {
            throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID, "新增折线存在自相交，请调整绘制路径");
        }
        for (int i = 0; i < segmentWkts.size(); i++) {
            if (intersectsExisting(segmentWkts.get(i), path.get(i))) {
                throw new BusinessException(ErrorCode.GEOM_CREATE_INTERSECTS,
                        "第 " + (i + 1) + " 段与现有管段相交，请调整位置");
            }
        }

        double[] lastPoint = path.get(path.size() - 1);
        boolean excludeAnchor = haversineMeters(anchorPoint[1], anchorPoint[0],
                lastPoint[1], lastPoint[0]) <= CONNECT_TOLERANCE_M;
        boolean freeEnd = !endpointConnected(lastPoint, pipeNo, excludeAnchor);

        List<String> pipeNos = allocatePipeNos(segmentCount);
        String material = blankToNull(request.getMaterial());
        Integer diameterMm = request.getDiameterMm();
        Double pressureMpa = request.getPressureMpa();
        Double depthM = request.getDepthM();

        List<PipeCreateSegment> created = new ArrayList<>(segmentCount);
        for (int i = 0; i < segmentCount; i++) {
            String newPipeNo = pipeNos.get(i);
            String wkt = segmentWkts.get(i);
            List<String> nodeRoles = i == 0
                    ? List.of("existing_anchor", "turn_point")
                    : List.of("turn_point", "turn_point");
            String markerJson = segmentMarker(pipeNo, anchorEnd, nodeRoles, i, segmentCount);
            Long newPipeId = jdbc.queryForObject("""
                    INSERT INTO risk_pipe (pipe_id, pipe_no, road, material, diameter_mm, age_years, depth_m,
                        pressure_mpa, flow_lps, velocity_ms, owner_name, geo_condition, road_type, traffic,
                        building_density, facility, joint_type, install_type, original_risk, rule_score,
                        risk_level, base_score, hydraulic_score, maintenance_score, environment_score,
                        historical_accidents, burst_2024_count, source_attributes, install_year, geom)
                    SELECT (SELECT COALESCE(MAX(pipe_id), 0) + 1 FROM risk_pipe), ?, road,
                        COALESCE(CAST(? AS TEXT), material), COALESCE(CAST(? AS NUMERIC), diameter_mm), age_years,
                        COALESCE(CAST(? AS NUMERIC), depth_m), COALESCE(CAST(? AS NUMERIC), pressure_mpa),
                        flow_lps, velocity_ms, owner_name, geo_condition, road_type, traffic,
                        building_density, facility, joint_type, install_type, original_risk, rule_score,
                        risk_level, base_score, hydraulic_score, maintenance_score, environment_score,
                        historical_accidents, burst_2024_count,
                        COALESCE(source_attributes, '{}'::jsonb) || CAST(? AS jsonb), install_year,
                        ST_GeomFromText(?, 4490)
                    FROM risk_pipe WHERE pipe_no = ?
                    RETURNING pipe_id
                    """, Long.class, newPipeNo, material, diameterMm, depthM, pressureMpa,
                    markerJson, wkt, pipeNo);
            insertRevision(newPipeNo, newPipeId, "create", pipeNo, null, wkt, null,
                    segmentLengths.get(i), reason);

            PipeCreateSegment segment = new PipeCreateSegment();
            segment.setPipeNo(newPipeNo);
            segment.setPipeId(newPipeId);
            segment.setLengthM(round2(segmentLengths.get(i)));
            segment.setCoordinates(List.of(path.get(i), path.get(i + 1)));
            segment.setNodeRoles(nodeRoles);
            created.add(segment);
        }

        // 在锚点管段上也留一条新增记录：历史列表能看到“新增管道”，并可一键撤销整批新增
        Map<String, Object> batch = new LinkedHashMap<>();
        batch.put("createdPipeNos", pipeNos);
        batch.put("anchorEnd", anchorEnd);
        insertRevision(pipeNo, anchor.pipeId(), "create", pipeNos.get(0), anchor.wkt(), anchor.wkt(),
                anchor.lengthM(), anchor.lengthM(), reason, toJson(batch));

        refreshRiskSnapshot();

        PipeCreateResult result = new PipeCreateResult();
        result.setAnchorPipeNo(pipeNo);
        result.setAnchorEnd(anchorEnd);
        result.setCreated(created);
        result.setPipeNos(pipeNos);
        result.setTotalLengthM(round2(totalLengthM));
        result.setFreeEnd(freeEnd);
        result.setTopology(topology(pipeNo));
        result.setBakedGeojsonStale(true);
        result.setMessage(String.format(Locale.ROOT,
                "已新增 %d 段管道（合计 %.2f 米），重新烘焙 GeoJSON 后新会话生效",
                segmentCount, round2(totalLengthM)));
        log.info("新增管道完成: anchor={}, anchorEnd={}, segments={}, totalLength={}m, freeEnd={}, operator={}",
                pipeNo, anchorEnd, segmentCount, round2(totalLengthM), freeEnd, currentOperator());
        return result;
    }

    private Map<String, Object> detailOf(PipeGeom row) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("pipeNo", row.pipeNo());
        data.put("pipeId", row.pipeId());
        data.put("coordinates", parseCoordinates(row.geojson()));
        data.put("lengthM", round2(row.lengthM()));
        data.put("points", row.points());
        data.put("material", row.material());
        data.put("diameterMm", row.diameterMm());
        data.put("pressureMpa", row.pressureMpa());
        data.put("depthM", row.depthM());
        data.put("geomSource", "database");
        data.put("topology", topology(row.pipeNo()));
        data.put("revisions", revisions(row.pipeNo()));
        return data;
    }

    private List<double[]> coordinatesOf(PipeGeom row) {
        return parseCoordinates(row.geojson());
    }

    /** 拓扑校验：端点连通数、几何合法性、重复顶点、邻近管段。 */
    private Map<String, Object> topology(String pipeNo) {
        Map<String, Object> links = jdbc.queryForMap("""
                SELECT
                    (SELECT count(*) FROM risk_pipe o
                     WHERE o.pipe_no <> p.pipe_no
                       AND ST_DWithin(o.geom::geography, ST_StartPoint(p.geom)::geography, ?)) AS start_links,
                    (SELECT count(*) FROM risk_pipe o
                     WHERE o.pipe_no <> p.pipe_no
                       AND ST_DWithin(o.geom::geography, ST_EndPoint(p.geom)::geography, ?)) AS end_links
                FROM risk_pipe p WHERE p.pipe_no = ?
                """, CONNECT_TOLERANCE_M, CONNECT_TOLERANCE_M, pipeNo);
        int startLinks = ((Number) links.get("start_links")).intValue();
        int endLinks = ((Number) links.get("end_links")).intValue();

        PipeGeom row = loadGeom(pipeNo);
        List<double[]> coordinates = parseCoordinates(row.geojson());
        List<Integer> duplicates = duplicateVertexIndexes(coordinates);

        List<Map<String, Object>> issues = new ArrayList<>();
        if (!row.valid()) {
            issues.add(issue("invalid", "几何非法：" + row.invalidReason()));
        }
        if (startLinks == 0) {
            issues.add(issue("dangling_start", "起点 1 米内没有其他管段，形成孤立端点"));
        }
        if (endLinks == 0) {
            issues.add(issue("dangling_end", "终点 1 米内没有其他管段，形成孤立端点"));
        }
        if (!duplicates.isEmpty()) {
            issues.add(issue("duplicate_vertex", "存在重复顶点，索引 " + duplicates));
        }

        List<Map<String, Object>> neighbors = new ArrayList<>();
        jdbc.query("""
                SELECT o.pipe_no AS pipe_no,
                       round(ST_Distance(p.geom::geography, o.geom::geography)::numeric, 2) AS gap_m,
                       ST_AsGeoJSON(o.geom, 7) AS geojson
                FROM risk_pipe p JOIN risk_pipe o ON o.pipe_no <> p.pipe_no
                WHERE p.pipe_no = ?
                  AND ST_DWithin(p.geom::geography, o.geom::geography, ?)
                ORDER BY gap_m, o.pipe_no
                LIMIT 20
                """, rs -> {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("pipeNo", rs.getString("pipe_no"));
            item.put("gapM", rs.getDouble("gap_m"));
            // 合并范围外框要画出被并入管段的位置，这里顺带带上它的坐标
            item.put("coordinates", parseCoordinates(rs.getString("geojson")));
            neighbors.add(item);
        }, pipeNo, CONNECT_TOLERANCE_M);

        Map<String, Object> topology = new LinkedHashMap<>();
        topology.put("toleranceM", CONNECT_TOLERANCE_M);
        topology.put("valid", row.valid());
        topology.put("validReason", row.invalidReason());
        topology.put("startLinks", startLinks);
        topology.put("endLinks", endLinks);
        topology.put("duplicateVertexIndexes", duplicates);
        topology.put("neighbors", neighbors);
        topology.put("issues", issues);
        return topology;
    }

    private List<Map<String, Object>> revisions(String pipeNo) {
        List<Map<String, Object>> rows = new ArrayList<>();
        jdbc.query("""
                SELECT id, action, related_pipe_no, reason, operator, length_before, length_after,
                       revised_at, ST_AsText(old_geom) AS old_wkt, ST_AsText(new_geom) AS new_wkt,
                       row_snapshot::text AS snapshot
                FROM pipe_geom_revision
                WHERE pipe_no = ?
                ORDER BY revised_at DESC, id DESC
                LIMIT ?
                """, rs -> {
            Map<String, Object> item = new LinkedHashMap<>();
            String action = rs.getString("action");
            String relatedPipeNo = rs.getString("related_pipe_no");
            String oldWkt = rs.getString("old_wkt");
            String snapshot = rs.getString("snapshot");
            item.put("id", rs.getLong("id"));
            item.put("action", action);
            item.put("relatedPipeNo", relatedPipeNo);
            item.put("reason", rs.getString("reason"));
            item.put("operator", rs.getString("operator"));
            item.put("lengthBefore", rs.getObject("length_before"));
            item.put("lengthAfter", rs.getObject("length_after"));
            item.put("oldWkt", oldWkt);
            item.put("newWkt", rs.getString("new_wkt"));
            item.put("rollbackable", isRollbackable(action, oldWkt, snapshot));
            Timestamp revisedAt = rs.getTimestamp("revised_at");
            item.put("revisedAt", revisedAt == null ? null : revisedAt.toLocalDateTime().format(TIME_FORMAT));
            rows.add(item);
        }, pipeNo, REVISION_LIMIT);
        return rows;
    }

    private static boolean isRollbackable(String action, String oldWkt, String snapshot) {
        return switch (action) {
            case "edit", "rollback", "split" -> oldWkt != null;
            case "merge" -> oldWkt != null && snapshot != null && !snapshot.isBlank();
            case "create" -> snapshot != null && snapshot.contains("createdPipeNos");
            default -> false;
        };
    }

    private void insertRevision(String pipeNo, Long pipeId, String action, String relatedPipeNo,
                                String oldWkt, String newWkt, Double lengthBefore, Double lengthAfter,
                                String reason) {
        insertRevision(pipeNo, pipeId, action, relatedPipeNo, oldWkt, newWkt, lengthBefore, lengthAfter,
                reason, null);
    }

    private void insertRevision(String pipeNo, Long pipeId, String action, String relatedPipeNo,
                                String oldWkt, String newWkt, Double lengthBefore, Double lengthAfter,
                                String reason, String snapshotJson) {
        jdbc.update("""
                INSERT INTO pipe_geom_revision (pipe_id, pipe_no, action, related_pipe_no, old_geom, new_geom,
                    length_before, length_after, reason, operator, row_snapshot)
                VALUES (?, ?, ?, ?, ST_GeomFromText(?, 4490), ST_GeomFromText(?, 4490), ?, ?, ?, ?, CAST(? AS jsonb))
                """, pipeId, pipeNo, action, relatedPipeNo,
                oldWkt, newWkt, lengthBefore, lengthAfter, reason, currentOperator(), snapshotJson);
    }

    private PipeGeom loadGeom(String pipeNo) {
        List<PipeGeom> rows = jdbc.query("""
                SELECT pipe_id, pipe_no, ST_AsGeoJSON(geom, 7) AS geojson, ST_AsText(geom) AS wkt,
                       ST_Length(geom::geography) AS length_m, ST_NPoints(geom) AS points,
                       ST_IsValid(geom) AS valid, ST_IsValidReason(geom) AS invalid_reason,
                       material, diameter_mm, pressure_mpa, depth_m
                FROM risk_pipe WHERE pipe_no = ?
                """, (rs, rowNum) -> new PipeGeom(
                rs.getLong("pipe_id"),
                rs.getString("pipe_no"),
                rs.getString("geojson"),
                rs.getString("wkt"),
                rs.getDouble("length_m"),
                rs.getInt("points"),
                rs.getBoolean("valid"),
                rs.getString("invalid_reason"),
                rs.getString("material"),
                numberOrNull(rs.getObject("diameter_mm")),
                numberOrNull(rs.getObject("pressure_mpa")),
                numberOrNull(rs.getObject("depth_m"))), pipeNo);
        if (rows.isEmpty()) {
            throw new BusinessException(ErrorCode.GEOM_PIPE_NOT_FOUND, "管段 " + pipeNo + " 不存在");
        }
        return rows.get(0);
    }

    private Measure measure(String wkt) {
        Map<String, Object> row = jdbc.queryForMap("""
                SELECT ST_IsValid(g) AS valid, ST_IsValidReason(g) AS invalid_reason,
                       ST_Length(g::geography) AS length_m
                FROM (SELECT ST_GeomFromText(?, 4490) AS g) t
                """, wkt);
        return new Measure(((Number) row.get("length_m")).doubleValue(),
                (Boolean) row.get("valid"), (String) row.get("invalid_reason"));
    }

    /** 被并入管段的业务记录检查：有记录就不允许删除该管段。 */
    private List<String> blockersOf(PipeGeom absorbed) {
        return blockersOfPipe(absorbed.pipeNo(), absorbed.pipeId());
    }

    private List<String> blockersOfPipe(String pipeNo, long pipeId) {
        List<String> blockers = new ArrayList<>();
        blockers.addAll(checkTable("repair_order", "pipe_no", pipeNo, "抢修工单"));
        blockers.addAll(checkTable("risk_disposition", "pipe_no", pipeNo, "处置台账"));
        blockers.addAll(checkTable("pipe_event", "pipe_no", pipeNo, "管网事件"));
        blockers.addAll(checkTable("kb_case", "pipe_no", pipeNo, "知识库案例"));
        blockers.addAll(checkTable("risk_burst_event", "pipe_id", pipeId, "历史爆管记录"));
        return blockers;
    }

    private List<String> checkTable(String table, String column, Object value, String label) {
        if (!tableExists(table)) {
            return List.of();
        }
        Long count = jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE " + column + " = ?",
                Long.class, value);
        return count != null && count > 0 ? List.of(label + " " + count + " 条") : List.of();
    }

    private boolean tableExists(String table) {
        Boolean exists = jdbc.queryForObject("SELECT to_regclass(?) IS NOT NULL", Boolean.class, "public." + table);
        return Boolean.TRUE.equals(exists);
    }

    private void refreshRiskSnapshot() {
        int year = RiskBulkScoringService.currentYear();
        bulkScoring.refresh(year);
        log.info("几何编辑后已重算风险快照: year={}", year);
    }

    private List<double[]> parseCoordinates(String geojson) {
        try {
            JsonNode root = objectMapper.readTree(geojson);
            JsonNode coordinates = root.get("coordinates");
            if (coordinates == null || !coordinates.isArray()) {
                throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "管段几何不是 LineString");
            }
            List<double[]> result = new ArrayList<>(coordinates.size());
            for (JsonNode item : coordinates) {
                if (!item.isArray() || item.size() < 2) {
                    continue;
                }
                result.add(new double[]{item.get(0).asDouble(), item.get(1).asDouble()});
            }
            return result;
        } catch (BusinessException e) {
            throw e;
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "管段几何解析失败");
        }
    }

    private List<double[]> normalizeCoordinates(List<double[]> raw) {
        if (raw == null || raw.size() < 2) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "管段至少需要两个顶点");
        }
        if (raw.size() > MAX_VERTICES) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "顶点数超过 " + MAX_VERTICES + " 个");
        }
        List<double[]> result = new ArrayList<>(raw.size());
        for (double[] point : raw) {
            if (point == null || point.length < 2 || !finite(point[0]) || !finite(point[1])) {
                throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "存在非法坐标");
            }
            double lng = point[0];
            double lat = point[1];
            if (lng < -180 || lng > 180 || lat < -90 || lat > 90) {
                throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "坐标超出经纬度范围");
            }
            if (!result.isEmpty()) {
                double[] last = result.get(result.size() - 1);
                if (Math.abs(last[0] - lng) < 1e-9 && Math.abs(last[1] - lat) < 1e-9) {
                    continue;
                }
            }
            result.add(new double[]{lng, lat});
        }
        if (result.size() < 2) {
            throw new BusinessException(ErrorCode.GEOM_COORDINATE_INVALID, "去掉重复点后不足两个顶点");
        }
        return result;
    }

    /** 新增管道折点校验：非空、数量 1~100、经纬度合法；不做去重（重复点由间距校验拦截）。 */
    private List<double[]> normalizeCreatePoints(List<double[]> raw) {
        if (raw == null || raw.isEmpty()) {
            throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID, "请至少绘制一个新增折点");
        }
        if (raw.size() > MAX_CREATE_POINTS) {
            throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID,
                    "新增折点不能超过 " + MAX_CREATE_POINTS + " 个");
        }
        List<double[]> result = new ArrayList<>(raw.size());
        for (double[] point : raw) {
            if (point == null || point.length < 2 || !finite(point[0]) || !finite(point[1])) {
                throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID, "存在非法坐标");
            }
            if (point[0] < -180 || point[0] > 180 || point[1] < -90 || point[1] > 90) {
                throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID, "坐标超出经纬度范围");
            }
            result.add(new double[]{point[0], point[1]});
        }
        return result;
    }

    /** 纯 Java 分段相交判定：不相邻且不共享端点的线段才视为自相交。 */
    private boolean selfIntersects(List<double[]> path) {
        int segmentCount = path.size() - 1;
        for (int i = 0; i < segmentCount; i++) {
            for (int j = i + 1; j < segmentCount; j++) {
                double[] a1 = path.get(i);
                double[] a2 = path.get(i + 1);
                double[] b1 = path.get(j);
                double[] b2 = path.get(j + 1);
                if (samePoint(a1, b1) || samePoint(a1, b2) || samePoint(a2, b1) || samePoint(a2, b2)) {
                    continue;
                }
                if (segmentsCross(a1, a2, b1, b2)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean segmentsCross(double[] a1, double[] a2, double[] b1, double[] b2) {
        int d1 = orientation(a1, a2, b1);
        int d2 = orientation(a1, a2, b2);
        int d3 = orientation(b1, b2, a1);
        int d4 = orientation(b1, b2, a2);
        if (d1 != d2 && d3 != d4) {
            return true;
        }
        if (d1 == 0 && onSegment(a1, b1, a2)) {
            return true;
        }
        if (d2 == 0 && onSegment(a1, b2, a2)) {
            return true;
        }
        if (d3 == 0 && onSegment(b1, a1, b2)) {
            return true;
        }
        return d4 == 0 && onSegment(b1, a2, b2);
    }

    private static int orientation(double[] p, double[] q, double[] r) {
        double cross = (q[0] - p[0]) * (r[1] - p[1]) - (q[1] - p[1]) * (r[0] - p[0]);
        if (Math.abs(cross) <= SEGMENT_EPSILON) {
            return 0;
        }
        return cross > 0 ? 1 : -1;
    }

    private static boolean onSegment(double[] p, double[] q, double[] r) {
        return q[0] >= Math.min(p[0], r[0]) - SEGMENT_EPSILON
                && q[0] <= Math.max(p[0], r[0]) + SEGMENT_EPSILON
                && q[1] >= Math.min(p[1], r[1]) - SEGMENT_EPSILON
                && q[1] <= Math.max(p[1], r[1]) + SEGMENT_EPSILON;
    }

    private static boolean samePoint(double[] a, double[] b) {
        return Math.abs(a[0] - b[0]) <= SEGMENT_EPSILON && Math.abs(a[1] - b[1]) <= SEGMENT_EPSILON;
    }

    /**
     * 与现有管段的“内部相交”判定：端点相接（吸附 / T 接）放行。
     * 起点 {@link #NODE_CROSS_TOLERANCE_M} 米内的管段视为节点处交叠（吸附误差 / 紧贴的重复老管），
     * 同样放行——否则从端点出发的合理延伸会被紧贴管段误判为穿越。
     */
    private boolean intersectsExisting(String segmentWkt, double[] start) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM risk_pipe o
                WHERE ST_Intersects(o.geom, ST_GeomFromText(?, 4490))
                  AND ST_Relate(o.geom, ST_GeomFromText(?, 4490), 'T********')
                  AND NOT ST_DWithin(o.geom::geography,
                                     ST_SetSRID(ST_MakePoint(?, ?), 4490)::geography, ?)
                """, Long.class, segmentWkt, segmentWkt,
                start[0], start[1], NODE_CROSS_TOLERANCE_M);
        return count != null && count > 0;
    }

    /** 最后一个新点 1 米内是否有其他管段端点；excludeAnchor 用于排除与锚点共点的锚点管段。 */
    private boolean endpointConnected(double[] point, String anchorPipeNo, boolean excludeAnchor) {
        Long count = jdbc.queryForObject("""
                SELECT count(*) FROM risk_pipe o
                WHERE (CAST(? AS BOOLEAN) = FALSE OR o.pipe_no <> ?)
                  AND (ST_DWithin(ST_StartPoint(o.geom)::geography,
                                  ST_SetSRID(ST_MakePoint(?, ?), 4490)::geography, ?)
                    OR ST_DWithin(ST_EndPoint(o.geom)::geography,
                                  ST_SetSRID(ST_MakePoint(?, ?), 4490)::geography, ?))
                """, Long.class, excludeAnchor, anchorPipeNo,
                point[0], point[1], CONNECT_TOLERANCE_M,
                point[0], point[1], CONNECT_TOLERANCE_M);
        return count != null && count > 0;
    }

    /** 按 SGD%08d 分配连续流水号，插入前再查重，冲突即整批回滚。 */
    private List<String> allocatePipeNos(int count) {
        Long max = jdbc.queryForObject("""
                SELECT COALESCE(MAX(CAST(SUBSTRING(pipe_no FROM 4) AS BIGINT)), 0)
                FROM risk_pipe WHERE pipe_no ~ '^SGD[0-9]+$'
                """, Long.class);
        long start = (max == null ? 0 : max) + 1;
        List<String> pipeNos = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            String pipeNo = String.format(Locale.ROOT, "SGD%08d", start + i);
            Long exists = jdbc.queryForObject("SELECT count(*) FROM risk_pipe WHERE pipe_no = ?",
                    Long.class, pipeNo);
            if (exists != null && exists > 0) {
                throw new BusinessException(ErrorCode.GEOM_CREATE_INVALID,
                        "管段号 " + pipeNo + " 已存在，请重试");
            }
            pipeNos.add(pipeNo);
        }
        return pipeNos;
    }

    private String segmentMarker(String anchorPipeNo, String anchorEnd, List<String> nodeRoles,
                                 int segmentIndex, int segmentCount) {
        Map<String, Object> marker = new LinkedHashMap<>();
        marker.put("geomOrigin", "draw");
        marker.put("anchorPipeNo", anchorPipeNo);
        marker.put("anchorEnd", anchorEnd);
        marker.put("nodeRoles", nodeRoles);
        marker.put("segmentIndex", segmentIndex);
        marker.put("segmentCount", segmentCount);
        try {
            return objectMapper.writeValueAsString(marker);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "新增管段标记序列化失败");
        }
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static Double numberOrNull(Object value) {
        return value == null ? null : ((Number) value).doubleValue();
    }

    private List<Integer> duplicateVertexIndexes(List<double[]> coordinates) {
        List<Integer> duplicates = new ArrayList<>();
        for (int i = 1; i < coordinates.size(); i++) {
            double[] a = coordinates.get(i - 1);
            double[] b = coordinates.get(i);
            if (haversineMeters(a[1], a[0], b[1], b[0]) < DUPLICATE_VERTEX_M) {
                duplicates.add(i);
            }
        }
        return duplicates;
    }

    private static double haversineMeters(double lat1, double lng1, double lat2, double lng2) {
        double r = 6371000.0;
        double dLat = Math.toRadians(lat2 - lat1);
        double dLng = Math.toRadians(lng2 - lng1);
        double s = Math.sin(dLat / 2) * Math.sin(dLat / 2)
                + Math.cos(Math.toRadians(lat1)) * Math.cos(Math.toRadians(lat2))
                * Math.sin(dLng / 2) * Math.sin(dLng / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(s)));
    }

    private String requireReason(String reason) {
        String value = reason == null ? "" : reason.trim();
        if (value.length() < 2) {
            throw new BusinessException(ErrorCode.GEOM_REASON_REQUIRED);
        }
        if (value.length() > REASON_MAX_LENGTH) {
            throw new BusinessException(ErrorCode.GEOM_REASON_REQUIRED,
                    "原因不能超过 " + REASON_MAX_LENGTH + " 字");
        }
        return value;
    }

    private double requireDistance(Double value) {
        if (value == null || !finite(value) || value <= 0) {
            throw new BusinessException(ErrorCode.GEOM_SPLIT_POINT_INVALID, "请填写有效的打断距离（米）");
        }
        return value;
    }

    private String requireNewPipeNo(String sourcePipeNo, String newPipeNo) {
        String value = newPipeNo == null ? "" : newPipeNo.trim();
        if (value.isEmpty()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "请填写新建管段号");
        }
        if (value.length() > 40 || value.equals(sourcePipeNo)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "新建管段号不合法");
        }
        Long count = jdbc.queryForObject("SELECT count(*) FROM risk_pipe WHERE pipe_no = ?", Long.class, value);
        if (count != null && count > 0) {
            throw new BusinessException(ErrorCode.GEOM_SPLIT_PIPE_NO_EXISTS, "管段号 " + value + " 已存在");
        }
        return value;
    }

    private Map<String, Object> issue(String type, String message) {
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("type", type);
        item.put("message", message);
        return item;
    }

    private static boolean finite(double value) {
        return !Double.isNaN(value) && !Double.isInfinite(value);
    }

    private static String toWkt(List<double[]> coordinates) {
        StringBuilder sb = new StringBuilder("LINESTRING(");
        for (int i = 0; i < coordinates.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(String.format(Locale.ROOT, "%.7f %.7f", coordinates.get(i)[0], coordinates.get(i)[1]));
        }
        return sb.append(')').toString();
    }

    private String currentOperator() {
        return SecurityUtils.currentUser().getUsername();
    }

    private static double round2(double value) {
        return Math.round(value * 100.0) / 100.0;
    }

    private String toJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception e) {
            throw new BusinessException(ErrorCode.INTERNAL_ERROR, "快照序列化失败");
        }
    }

    private record PipeGeom(long pipeId, String pipeNo, String geojson, String wkt, double lengthM,
                            int points, boolean valid, String invalidReason, String material,
                            Double diameterMm, Double pressureMpa, Double depthM) {
    }

    private record Measure(double lengthM, boolean valid, String invalidReason) {
    }
}
