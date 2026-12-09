package com.waternet.backend.risk;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * 管网风险总览 API（改进设计 D2 / P0-2 / P0-6 / P0-7 / P0-8）。
 *
 * <pre>
 *   GET  /api/risk/overview/summary?year=     总览统计（读同一批 risk_snapshot）
 *   GET  /api/risk/overview/priority?...      排查优先级（服务端分页）
 *   GET  /api/risk/overview/export?...        CSV 导出（不分页）
 *   POST /api/risk/overview/refresh?year=     全量重算并落快照
 * </pre>
 *
 * 与 {@link RiskController} 的区别：这里专门给前端总览页使用；单条明细、地图、单条重算仍在 RiskController。
 */
@RestController
@RequestMapping("/api/risk/overview")
@RequiredArgsConstructor
public class RiskOverviewController {

    private final RiskBulkScoringService bulk;

    @GetMapping("/summary")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> summary(
            @RequestParam(required = false) Integer year) {
        return ApiResponse.ok(bulk.summary(resolveYear(year)));
    }

    @GetMapping("/priority")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> priority(
            @RequestParam(required = false) Integer year,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(defaultValue = "") String level,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "prob") String sort) {
        return ApiResponse.ok(bulk.page(resolveYear(year), page, size, level, q, sort));
    }

    @PostMapping("/refresh")
    @RequirePermission("api:risk:rules")
    public ApiResponse<Map<String, Object>> refresh(@RequestParam(required = false) Integer year) {
        return ApiResponse.ok(bulk.refresh(resolveYear(year)));
    }

    @GetMapping("/export")
    @RequirePermission("api:risk:read")
    public ResponseEntity<byte[]> export(
            @RequestParam(required = false) Integer year,
            @RequestParam(defaultValue = "") String level,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "prob") String sort) {
        int targetYear = resolveYear(year);
        List<Map<String, Object>> rows = bulk.exportRows(targetYear, level, q, sort);
        StringBuilder csv = new StringBuilder("\uFEFF排名,管段编号,道路,规则分,等级,模型排序分（未校准）,优先级,排序来源\n");
        for (Map<String, Object> row : rows) {
            csv.append(csvValue(row.get("rank_no"))).append(',')
                    .append(csvValue(row.get("BH"))).append(',')
                    .append(csvValue(row.get("road"))).append(',')
                    .append(csvValue(row.get("total"))).append(',')
                    .append(csvValue(row.get("level"))).append(',')
                    .append(csvValue(row.get("prob"))).append(',')
                    .append(csvValue(row.get("priority"))).append(',')
                    .append(csvValue(row.get("sort_source"))).append('\n');
        }
        String filename = "risk-overview-" + targetYear + "-" + LocalDate.now() + ".csv";
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=\"" + filename + "\"")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csv.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static int resolveYear(Integer year) {
        return year == null ? RiskBulkScoringService.currentYear() : year;
    }

    private static String csvValue(Object value) {
        if (value == null) return "";
        String text = String.valueOf(value);
        if (text.contains(",") || text.contains("\"") || text.contains("\n")) {
            return '"' + text.replace("\"", "\"\"") + '"';
        }
        return text;
    }
}