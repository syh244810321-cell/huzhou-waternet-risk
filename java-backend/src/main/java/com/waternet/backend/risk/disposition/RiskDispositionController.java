package com.waternet.backend.risk.disposition;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.risk.disposition.dto.DispositionActionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 风险处置台账 API（改进设计 D4 / 实施路线图 P1-3）。
 *
 * <pre>
 *   GET  /api/risk/disposition?status=&overdue=&page=&size=  台账列表（每管段取最新态）
 *   GET  /api/risk/disposition/{pipeNo}                      单管段当前态 + 历史
 *   POST /api/risk/disposition/{pipeNo}/dispatch             派单（生成 planned 工单）
 *   POST /api/risk/disposition/{pipeNo}/verify               核实无风险
 *   POST /api/risk/disposition/{pipeNo}/plan                 纳入改造计划
 *   POST /api/risk/disposition/{pipeNo}/ignore               忽略并说明
 * </pre>
 */
@RestController
@RequestMapping("/api/risk/disposition")
@RequiredArgsConstructor
public class RiskDispositionController {

    private final RiskDispositionService service;

    @GetMapping
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> page(
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "false") boolean overdue,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(service.page(status, overdue, page, size));
    }

    @GetMapping("/{pipeNo}")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> detail(@PathVariable String pipeNo) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("current", service.latest(pipeNo));
        data.put("history", service.history(pipeNo));
        return ApiResponse.ok(data);
    }

    @PostMapping("/{pipeNo}/dispatch")
    @RequirePermission("api:risk:disposition")
    public ApiResponse<Map<String, Object>> dispatch(@PathVariable String pipeNo,
                                                     @RequestBody DispositionActionRequest request) {
        return ApiResponse.ok(service.dispatch(pipeNo, request));
    }

    @PostMapping("/{pipeNo}/verify")
    @RequirePermission("api:risk:disposition")
    public ApiResponse<Map<String, Object>> verify(@PathVariable String pipeNo,
                                                   @RequestBody DispositionActionRequest request) {
        return ApiResponse.ok(service.verify(pipeNo, request));
    }

    @PostMapping("/{pipeNo}/plan")
    @RequirePermission("api:risk:disposition")
    public ApiResponse<Map<String, Object>> plan(@PathVariable String pipeNo,
                                                 @RequestBody DispositionActionRequest request) {
        return ApiResponse.ok(service.plan(pipeNo, request));
    }

    @PostMapping("/{pipeNo}/ignore")
    @RequirePermission("api:risk:disposition")
    public ApiResponse<Map<String, Object>> ignore(@PathVariable String pipeNo,
                                                   @RequestBody DispositionActionRequest request) {
        return ApiResponse.ok(service.ignore(pipeNo, request));
    }
}