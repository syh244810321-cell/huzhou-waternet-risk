package com.waternet.backend.risk.plans;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Map;

/**
 * 处置方案比选 API（实施路线图 P2-3）。
 *
 * <pre>
 *   GET /api/risk/pipes/{pipeNo}/plans  四个固定方案的硬约束过滤与字典序推荐
 * </pre>
 */
@RestController
@RequestMapping("/api/risk/pipes")
@RequiredArgsConstructor
public class PipePlanController {

    private final PipePlanService service;

    @GetMapping("/{pipeNo}/plans")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> compare(@PathVariable String pipeNo, @RequestParam(required = false) Integer year) {
        return ApiResponse.ok(service.compare(pipeNo, year));
    }
}