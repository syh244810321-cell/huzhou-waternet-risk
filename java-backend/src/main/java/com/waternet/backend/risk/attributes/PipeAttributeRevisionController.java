package com.waternet.backend.risk.attributes;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.common.ApiResponse;
import com.waternet.backend.risk.attributes.dto.PipeAttrRevisionRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * L1 管段属性修订 API（改进设计 D6 / 实施路线图 P1-5）。
 *
 * <pre>
 *   GET /api/risk/pipes/{id}/attributes?year=   可修订字段当前值 + 修订历史
 *   PUT /api/risk/pipes/{id}/attributes         提交修订（原因必填，自动重算）
 * </pre>
 */
@RestController
@RequestMapping("/api/risk/pipes/{id}/attributes")
@RequiredArgsConstructor
public class PipeAttributeRevisionController {

    private final PipeAttributeRevisionService service;

    @GetMapping
    @RequirePermission("api:risk:read")
    public ApiResponse<Map<String, Object>> attributes(@PathVariable long id,
                                                       @RequestParam(required = false) Integer year) {
        return ApiResponse.ok(service.attributes(id, year));
    }

    @PutMapping
    @RequirePermission("api:risk:edit")
    public ApiResponse<Map<String, Object>> revise(@PathVariable long id,
                                                   @RequestBody PipeAttrRevisionRequest request) {
        return ApiResponse.ok(service.revise(id, request));
    }
}