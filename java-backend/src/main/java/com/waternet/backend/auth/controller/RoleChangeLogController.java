package com.waternet.backend.auth.controller;

import com.waternet.backend.auth.annotation.RequirePermission;
import com.waternet.backend.auth.dto.response.RoleChangeLogResponse;
import com.waternet.backend.auth.service.RoleChangeLogService;
import com.waternet.backend.common.ApiResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 角色变更审计日志查询接口（管理员审计）。
 */
@RestController
@RequestMapping("/api/role-change-logs")
@RequiredArgsConstructor
public class RoleChangeLogController {

    private final RoleChangeLogService roleChangeLogService;

    @GetMapping
    @RequirePermission("api:role-change-log:list")
    public ApiResponse<List<RoleChangeLogResponse>> list(@RequestParam(defaultValue = "50") int limit) {
        return ApiResponse.ok(roleChangeLogService.listRecent(limit));
    }
}
