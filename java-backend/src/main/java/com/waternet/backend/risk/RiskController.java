package com.waternet.backend.risk;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.risk.rules.RiskRuleConfigService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** DemoPipes risk analysis. Source geometry has an assumed local CRS (SRID 0). */
@RestController
@RequestMapping("/api/risk")
@RequiredArgsConstructor
public class RiskController {
    private final JdbcTemplate jdbc;
    private final RiskScoringService scoring;
    private final RiskAnalysisService analysis;
    private final RiskBulkScoringService bulk;
    private final RiskRuleConfigService ruleConfig;

    @GetMapping("/summary")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> summary(@RequestParam(required = false) Integer year) {
        int targetYear = year == null ? RiskBulkScoringService.currentYear() : year;
        Map<String, Object> snapshot = bulk.summary(targetYear);
        Map<String, Object> data = new LinkedHashMap<>();
        // 等级分布统一取 risk_snapshot，和 /api/risk/overview/summary 同源（P0-8）
        data.put("pipes", snapshot.get("total"));
        data.put("levels", snapshot.get("levels"));
        data.put("byLevel", snapshot.get("by_level"));
        data.put("batchId", snapshot.get("batch_id"));
        data.put("sortSource", snapshot.get("sort_source"));
        data.put("year", targetYear);
        data.put("events2024", jdbc.queryForObject("SELECT count(*) FROM risk_burst_event", Integer.class));
        data.put("eventPipes", jdbc.queryForObject("SELECT count(DISTINCT pipe_id) FROM risk_burst_event", Integer.class));
        data.put("sourceOwner", "禾川水务");
        data.put("coordinateNote", "DemoPipes 假定本地坐标；不可直接叠加湖州地理底图");
        return ApiResponse.ok(data);
    }

    @GetMapping("/pipes")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> pipes(
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "") String level,
            @RequestParam(defaultValue = "") String q) {
        page = Math.max(1, page);
        size = Math.max(1, Math.min(100, size));
        q = q.trim();
        if (q.length() > 80) q = q.substring(0, 80);
        String where = " WHERE (? = '' OR risk_level = ?) AND (? = '' OR pipe_no ILIKE ? OR road ILIKE ?)";
        Object[] params = {level, level, q, "%" + q + "%", "%" + q + "%"};
        Integer total = jdbc.queryForObject("SELECT count(*) FROM risk_pipe" + where, Integer.class, params);
        List<Map<String, Object>> items = jdbc.queryForList(
                "SELECT pipe_id, pipe_no, road, material, diameter_mm, age_years, pressure_mpa, flow_lps, " +
                "rule_score, risk_level, historical_accidents, burst_2024_count " +
                "FROM risk_pipe" + where + " ORDER BY rule_score DESC, pipe_id LIMIT ? OFFSET ?",
                level, level, q, "%" + q + "%", "%" + q + "%", size, (page - 1) * size);
        return ApiResponse.ok(Map.of("total", total, "page", page, "size", size, "items", items));
    }

    @GetMapping("/map")
    @RequirePermission("api:risk:read")
    public ApiResponse<List<Map<String, Object>>> map() {
        return ApiResponse.ok(jdbc.queryForList(
                "SELECT pipe_id, risk_level, ST_AsGeoJSON(geom, 3) AS geojson FROM risk_pipe ORDER BY pipe_id"));
    }

    @GetMapping("/pipes/{id}")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> detail(@PathVariable long id) {
        try {
            Map<String, Object> pipe = jdbc.queryForMap(
                    "SELECT pipe_id, pipe_no, road, material, diameter_mm, age_years, depth_m, pressure_mpa, " +
                    "flow_lps, velocity_ms, owner_name, geo_condition, road_type, traffic, building_density, " +
                    "facility, joint_type, install_type, original_risk, rule_score, risk_level, base_score, " +
                    "hydraulic_score, maintenance_score, environment_score, historical_accidents, " +
                    "burst_2024_count, source_attributes::text AS source_attributes, ST_AsGeoJSON(geom, 3) AS geojson " +
                    "FROM risk_pipe WHERE pipe_id = ?", id);
            List<Map<String, Object>> events = jdbc.queryForList(
                    "SELECT event_no, burst_date, burst_time, road, material, diameter_mm " +
                    "FROM risk_burst_event WHERE pipe_id = ? ORDER BY burst_date, event_no", id);
            return ApiResponse.ok(Map.of("pipe", pipe, "events", events));
        } catch (EmptyResultDataAccessException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "管段不存在");
        }
    }

    @PostMapping("/score/calculate")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> calculateScore(
            @RequestBody Map<String, Object> input,
            @RequestParam(required = false) Integer year) {
        return ApiResponse.ok(scoring.calculate(input, year, null, ruleConfig.current()));
    }

    @GetMapping("/pipes/{id}/score")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> recalculatePipe(
            @PathVariable long id,
            @RequestParam(required = false) Integer year) {
        try {
            Map<String, Object> stored = jdbc.queryForMap(
                    "SELECT pipe_no, rule_score, base_score, hydraulic_score, maintenance_score, " +
                            "environment_score, install_year, source_attributes::text AS source_attributes " +
                            "FROM risk_pipe WHERE pipe_id = ?", id);
            Map<String, Object> result = new LinkedHashMap<>(
                    scoring.calculateSourceJson(String.valueOf(stored.get("source_attributes")),
                            stored.get("install_year"), year, null, ruleConfig.current()));
            result.put("pipeNo", stored.get("pipe_no"));
            result.put("referenceScore", stored.get("rule_score"));
            Map<String, Object> referenceComponents = new LinkedHashMap<>();
            referenceComponents.put("basic", stored.get("base_score"));
            referenceComponents.put("hydraulic", stored.get("hydraulic_score"));
            referenceComponents.put("operations", stored.get("maintenance_score"));
            referenceComponents.put("environment", stored.get("environment_score"));
            result.put("referenceComponents", referenceComponents);
            result.put("scoreDifference", Math.round((((Number) result.get("totalScore")).doubleValue()
                    - ((Number) stored.get("rule_score")).doubleValue()) * 100.0) / 100.0);
            return ApiResponse.ok(result);
        } catch (EmptyResultDataAccessException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "管段不存在");
        }
    }

    /**
     * 单管风险分析（P0-5）：一次返回评分 + 根因（含满分/规则编号/依据来源）+ 建议，
     * 供前端风险详情抽屉展示"为什么是它"。
     */
    @GetMapping("/pipes/{id}/analysis")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> analysis(
            @PathVariable long id,
            @RequestParam(required = false) Integer year) {
        try {
            Map<String, Object> stored = jdbc.queryForMap(
                    "SELECT pipe_no, road, install_year, source_attributes::text AS source_attributes " +
                            "FROM risk_pipe WHERE pipe_id = ?", id);
            Map<String, Object> result = scoring.calculateSourceJson(
                    String.valueOf(stored.get("source_attributes")), stored.get("install_year"), year,
                    null, ruleConfig.current());
            Map<String, Object> advice = analysis.decisionAdviceFromSourceJson(
                    String.valueOf(stored.get("source_attributes")), result);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("pipeNo", stored.get("pipe_no"));
            data.put("road", stored.get("road"));
            data.put("score", result);
            data.put("rootCauses", analysis.riskRootCauses(result));
            data.put("advice", advice);
            return ApiResponse.ok(data);
        } catch (EmptyResultDataAccessException e) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "管段不存在");
        }
    }
}
