package com.waternet.backend.risk.events;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.risk.events.dto.PipeEventCreateRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 管段风险事件 API（实施路线图 P2-1）。
 *
 * <pre>
 *   GET  /api/risk/events?pipeNo=&status=&page=&size=  事件列表
 *   GET  /api/risk/events/options                      事件类型字典
 *   POST /api/risk/events                              手工标注
 *   POST /api/risk/events/scan?year=                   规则扫描建事件
 *   GET  /api/risk/events/impact?pipeNo=               管段影响分析（复用爆管推演）
 *   POST /api/risk/events/{eventId}/impact             影响分析并写回事件快照
 * </pre>
 */
@RestController
@RequestMapping("/api/risk/events")
@RequiredArgsConstructor
public class PipeEventController {

    private final PipeEventService service;

    @GetMapping
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> page(
            @RequestParam(defaultValue = "") String pipeNo,
            @RequestParam(defaultValue = "") String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "20") int size) {
        return ApiResponse.ok(service.page(pipeNo, status, page, size));
    }

    @GetMapping("/options")
    @RequirePermission("api:risk:read")
    public ApiResponse<List<Map<String, Object>>> options() {
        return ApiResponse.ok(service.typeOptions());
    }

    @PostMapping
    @RequirePermission("api:risk:event")
    public ApiResponse<Map<String, Object>> create(@RequestBody PipeEventCreateRequest request) {
        return ApiResponse.ok(service.create(request));
    }

    @PostMapping("/scan")
    @RequirePermission("api:risk:event")
    public ApiResponse<Map<String, Object>> scan(@RequestParam(required = false) Integer year) {
        return ApiResponse.ok(service.scan(year == null ? LocalDate.now().getYear() : year));
    }

    @GetMapping("/impact")
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> impact(@RequestParam String pipeNo) {
        return ApiResponse.ok(service.impact(pipeNo));
    }

    @PostMapping("/{eventId}/impact")
    @RequirePermission("api:risk:event")
    public ApiResponse<Map<String, Object>> persistImpact(@PathVariable UUID eventId) {
        Map<String, Object> data = new LinkedHashMap<>(service.persistImpact(eventId));
        return ApiResponse.ok(data);
    }
}