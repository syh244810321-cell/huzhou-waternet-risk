package com.waternet.backend.risk.product;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.security.SecurityUtils;
import com.waternet.backend.common.*;
import com.waternet.backend.risk.disposition.dto.DispositionActionRequest;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/risk/product")
@RequiredArgsConstructor
public class RiskProductController {
  private final org.springframework.jdbc.core.JdbcTemplate jdbc;
  private final com.fasterxml.jackson.databind.ObjectMapper mapper;
  private final ProductInsightService insights;

  @GetMapping("/insights")
  @RequirePermission("api:risk:read")
  public ApiResponse<Map<String, Object>> insights(
      @RequestParam(defaultValue = "300") int minDiameter) {
    return ApiResponse.ok(insights.insight(minDiameter));
  }

  private final RiskProductService product;
  private final ProductDispatchService dispatch;

  @GetMapping("/assignees")
  @RequirePermission("api:risk:disposition")
  public ApiResponse<List<Map<String, Object>>> assignees() {
    return ApiResponse.ok(
        jdbc.queryForList(
            "SELECT user_id AS \"userId\",user_name AS \"username\",TRUE AS \"userStatus\" FROM"
                + " sys_user WHERE is_delete=FALSE AND user_status=TRUE ORDER BY user_name"));
  }

  @GetMapping("/workspace")
  @RequirePermission("api:risk:read")
  public ApiResponse<Map<String, Object>> workspace(
      @RequestParam(defaultValue = "2024") int year,
      @RequestParam(defaultValue = "300") int minDiameter,
      @RequestParam(defaultValue = "") String material,
      @RequestParam(defaultValue = "") String road,
      @RequestParam(required = false) Integer minAge,
      @RequestParam(required = false) Integer maxAge,
      @RequestParam(defaultValue = "") String level,
      @RequestParam(defaultValue = "") String q,
      @RequestParam(defaultValue = "prob") String sort) {
    return ApiResponse.ok(
        product.workspace(
            new RiskProductService.Scope(
                year, minDiameter, material, road, minAge, maxAge, level, q, sort)));
  }

  public record RankReasonsRequest(int year, String batchId, List<String> pipeNos) {}

  @PostMapping("/rank-reasons")
  @RequirePermission("api:risk:read")
  public ApiResponse<Map<String, Object>> rankReasons(@RequestBody RankReasonsRequest request) {
    return ApiResponse.ok(
        product.rankReasons(request.year(), request.batchId(), request.pipeNos()));
  }

  @GetMapping("/geometry")
  @RequirePermission("api:risk:read")
  public ApiResponse<Map<String, Object>> geometry() {
    var rows =
        jdbc.queryForList(
            "SELECT"
                + " pipe_id,pipe_no,diameter_mm,age_years,material,pressure_mpa,flow_lps,rule_score,risk_level,source_attributes::text"
                + " AS attrs,ST_AsGeoJSON(geom) AS geometry FROM risk_pipe WHERE geom IS NOT NULL"
                + " ORDER BY pipe_id");
    List<Map<String, Object>> fs = new ArrayList<>();
    for (var row : rows)
      try {
        Map<String, Object> props = mapper.readValue(row.get("attrs").toString(), Map.class);
        props.put("id", row.get("pipe_id"));
        props.put("bh", row.get("pipe_no"));
        props.put("diameter", row.get("diameter_mm"));
        props.put("pipeAge", row.get("age_years"));
        props.put(
            "FLOW", row.get("flow_lps") instanceof Number value ? value.doubleValue() * 3.6 : null);
        props.put("risk", row.get("rule_score"));
        props.put("riskLevel", row.get("risk_level"));
        fs.add(
            Map.of(
                "type",
                "Feature",
                "properties",
                props,
                "geometry",
                mapper.readValue(row.get("geometry").toString(), Map.class)));
      } catch (Exception e) {
        throw new BusinessException(ErrorCode.INTERNAL_ERROR, "地图几何数据无法解析");
      }
    return ApiResponse.ok(
        Map.of(
            "type",
            "FeatureCollection",
            "crs_srid",
            4490,
            "geom_version",
            "database-current",
            "features",
            fs));
  }

  @GetMapping("/validation")
  @RequirePermission("api:risk:read")
  public ApiResponse<Map<String, Object>> validation() {
    return ApiResponse.ok(product.validation());
  }

  @PostMapping("/publish")
  @RequirePermission("api:risk:rules")
  public ApiResponse<Map<String, Object>> publish(@RequestParam(defaultValue = "2024") int year) {
    return ApiResponse.ok(product.publish(year));
  }

  @GetMapping("/decision")
  @RequirePermission("api:risk:read")
  public ApiResponse<Map<String, Object>> decision(
      @RequestParam String pipeNo,
      @RequestParam(defaultValue = "2024") int year,
      @RequestParam(defaultValue = "true") boolean explain) {
    return ApiResponse.ok(product.decision(pipeNo, year, explain));
  }

  @PostMapping("/inspection-plan")
  @RequirePermission("api:risk:read")
  public ApiResponse<Map<String, Object>> plan(@RequestBody PlanRequest request) {
    return ApiResponse.ok(product.inspectionPlan(request.scope(), request.quota()));
  }

  public record PlanRequest(RiskProductService.Scope scope, int quota) {}

  public record BatchRequest(
      int year, String batchId, List<String> pipeNos, DispositionActionRequest assignment) {}

  @PostMapping("/dispatch-batch")
  @RequirePermission("api:risk:disposition")
  public ApiResponse<Map<String, Object>> dispatchBatch(@RequestBody BatchRequest request) {
    if (!SecurityUtils.currentUser().hasPermission("api:risk:read"))
      throw new BusinessException(ErrorCode.FORBIDDEN);
    if (request.pipeNos() == null
        || request.pipeNos().isEmpty()
        || request.pipeNos().size() > 50
        || request.assignment() == null)
      throw new BusinessException(ErrorCode.BAD_REQUEST, "请选择 1–50 条管段并设置处理人");
    List<Map<String, Object>> result = new ArrayList<>();
    for (String pipe : new LinkedHashSet<>(request.pipeNos())) {
      try {
        var value =
            new LinkedHashMap<>(
                dispatch.dispatch(pipe, request.year(), request.batchId(), request.assignment()));
        value.put("pipeNo", pipe);
        value.put("success", true);
        result.add(value);
      } catch (BusinessException e) {
        result.add(Map.of("pipeNo", pipe, "success", false, "error", e.getMessage()));
      } catch (Exception e) {
        result.add(Map.of("pipeNo", pipe, "success", false, "error", "派单失败，该管段事务已回滚，请检查服务日志"));
      }
    }
    return ApiResponse.ok(
        Map.of(
            "items",
            result,
            "success",
            result.stream().filter(m -> Boolean.TRUE.equals(m.get("success"))).count(),
            "failed",
            result.stream().filter(m -> !Boolean.TRUE.equals(m.get("success"))).count()));
  }
}
